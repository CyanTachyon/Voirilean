package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.LakefileToml
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.*
import java.io.File
import java.util.Locale

class LeanExecutor @JvmOverloads constructor(
    private val blobCache: BlobCache,
    private val buildSeedCache: BuildSeedCache,
    private val toolchainManager: ToolchainManager,
    private val artifactBlobCache: BlobCache = BlobCache(File(dataDir, "artifact-blobs")),
    private val projectDependencyCache: ProjectDependencyCache = ProjectDependencyCache(),
) {
    private val logger = VoirileanLogger.getLogger<LeanExecutor>()
    private val auditRegex = Regex("""Axiom audit passed:\s*(\d+)\s*declarations""")

    private data class ExecCommand(
        val phase: JobPhase,
        val stepKey: String,
        val stepDetail: String,
        val isLakeBuild: Boolean,
        val targetIdx: Long? = null,
        val targetTotal: Long? = null,
        val buildCmd: (Int) -> List<String>,
    )

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MiB", bytes / 1_048_576.0)
        bytes >= 1024L -> String.format(Locale.US, "%.1f KiB", bytes / 1024.0)
        else -> "$bytes B"
    }

    data class ExecutionOutcome(
        val state: String,
        val exitCode: Int?,
        val auditedDeclarations: Int,
        val buildSeedUsed: Boolean,
        val retryable: Boolean,
        val durationMs: Long,
        val reason: String?,
        val prepareMs: Long? = null,
        val buildMs: Long? = null,
        val auditMs: Long? = null,
    )

    fun cleanupStaleJobDirs() {
        val root = File(dataDir, "executor-jobs")
        if (!root.isDirectory) return
        root.listFiles()?.forEach { child ->
            runCatching { FileUtils.deleteRecursivelySafe(child) }
        }
    }

    suspend fun execute(
        assign: WorkerFrame.CentralJobAssign,
        budget: CgroupGuard.SlotBudget,
        cgroupGuard: CgroupGuard,
        onProgress: suspend (phase: JobPhase, logChunk: String, stepUpdates: List<JobStepUpdate>) -> Unit,
        isCancelled: () -> Boolean,
        threadsProvider: () -> Int = { budget.threads },
        artifactTransport: WorkerTransport? = null,
        canPublishVerifiedArtifacts: Boolean = false,
    ): ExecutionOutcome {
        suspend fun emit(phase: JobPhase, log: String = "", vararg steps: JobStepUpdate) {
            onProgress(phase, log, steps.toList())
        }
        val startMs = System.currentTimeMillis()
        val jobDir = File(dataDir, "executor-jobs/${assign.jobId}").apply { mkdirs() }
        val workDir = File(jobDir, "work")
        val tmpDir = File(jobDir, "tmp").apply { mkdirs() }
        val acquiredDeps = mutableListOf<ProjectDependencyCache.AcquiredDependency>()

        try {
            // 1. Materialize work tree from BlobCache
            FileUtils.deleteRecursivelySafe(workDir)
            workDir.mkdirs()
            for ((relPath, entry) in assign.manifest) {
                val dst = FileUtils.resolveSafePath(workDir, relPath)
                dst.parentFile?.mkdirs()
                dst.writeBytes(blobCache.readBlob(entry.sha256))
            }

            // 2. Link/copy isolated Lake packages for this project's runtimeEnvHash
            toolchainManager.linkOrCopyPackages(assign.runtimeEnvHash, workDir)

            // 2b. Verify runtime env & precompiled Mathlib cache integrity before invoking Lake
            val brokenEnvReason = toolchainManager.ensureReadyEnvHealthy(assign.runtimeEnvHash)
            if (brokenEnvReason != null) {
                val logMsg = "[Voirilean] Aborting local build to prevent from-source Mathlib recompilation: $brokenEnvReason. Invalidating worker runtime env and re-queueing job...\n"
                emit(JobPhase.FINISHED, logMsg)
                return ExecutionOutcome(
                    state = "RESOURCE_FAILED",
                    exitCode = 125,
                    auditedDeclarations = 0,
                    buildSeedUsed = false,
                    retryable = true,
                    durationMs = System.currentTimeMillis() - startMs,
                    reason = brokenEnvReason,
                    prepareMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                )
            }

            // 3. Lexical source checks (ACCEPTANCE is already scanned by Central before dispatch)
            if (assign.kind != JobKind.ACCEPTANCE) {
                emit(
                    JobPhase.SOURCE_CHECK,
                    "[Voirilean] Running source checks (project=${assign.projectId})...\n",
                    JobStepUpdate("source_check", "running", "词法与安全白名单检查"),
                )
                val sourceErrors = checkWorkspaceSources(workDir, assign)
                if (sourceErrors.isNotEmpty()) {
                    val msg = sourceErrors.joinToString("\n", postfix = "\n")
                    emit(JobPhase.FINISHED, msg)
                    return ExecutionOutcome(
                        state = "FAILED",
                        exitCode = 1,
                        auditedDeclarations = 0,
                        buildSeedUsed = false,
                        retryable = false,
                        durationMs = System.currentTimeMillis() - startMs,
                        reason = sourceErrors.first(),
                    )
                }
            }

            // 4. Resolve runtime executables & hydrate upstream project dependencies (topological order)
            val leanToolchain = toolchainManager.envVersion(assign.runtimeEnvHash)
                ?: error("Unknown leanToolchain for ready env ${assign.runtimeEnvHash.take(12)}")
            val execs = toolchainManager.resolveExecutables(assign.runtimeEnvHash, leanToolchain)
            val lakeExe = execs.lakeExe

            if (assign.dependencies.isNotEmpty()) {
                emit(
                    JobPhase.SEEDING,
                    "[Voirilean] Preparing ${assign.dependencies.size} upstream project dependency snapshot(s)...\n",
                    JobStepUpdate("sync_cache", "running", "准备 ${assign.dependencies.size} 个上游项目依赖"),
                )
                val acquiredBySlug = linkedMapOf<String, ProjectDependencyCache.AcquiredDependency>()
                for (dep in assign.dependencies) {
                    if (isCancelled()) throw CancellationException("Cancelled")
                    val acq = projectDependencyCache.acquireOrHydrate(
                        dep = dep,
                        priorAcquired = acquiredBySlug,
                        jobId = assign.jobId,
                        runtimeEnvHash = assign.runtimeEnvHash,
                        execs = execs,
                        blobCache = blobCache,
                        artifactBlobCache = artifactBlobCache,
                        toolchainManager = toolchainManager,
                        budget = budget,
                        cgroupGuard = cgroupGuard,
                        artifactTransport = artifactTransport,
                        threadsProvider = threadsProvider,
                        onPhaseAndLog = { phase, log -> onProgress(phase, log, emptyList()) },
                        isCancelled = isCancelled,
                    )
                    acquiredDeps.add(acq)
                    acquiredBySlug[dep.projectId.value] = acq
                }
                ProjectDependencyCache.linkDependenciesIntoWorkDir(workDir, acquiredDeps)
                val wsLakefile = File(workDir, "lakefile.toml").takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }.orEmpty()
                val directSlugs = LakefileToml.extractDirectDepSlugs(wsLakefile)
                ProjectDependencyCache.mergeLocalPathPackagesIntoLakeManifest(
                    workDir = workDir,
                    packageName = LeanImportsGenerator.lakePackageName(assign.projectId),
                    deps = assign.dependencies,
                    directDepSlugs = directSlugs,
                )
            }
            val expectedLakeManifestSha = File(workDir, "lake-manifest.json")
                .takeIf { it.isFile }
                ?.let { FileUtils.sha256Hex(it.readBytes()) }

            // 5. Restore warm build seed + lazy incremental pull from central verified cache when gap >= K
            emit(
                JobPhase.SEEDING,
                "[Voirilean] Checking warm build seed...\n",
                JobStepUpdate("sync_cache", "running", "检查本地构建种子"),
            )
            val compatKey = buildSeedCache.compatibilityKey(assign.manifest, assign.runtimeEnvHash, assign.depsFingerprint)
            val portableCompatKey = BuildArtifactLayout.portableCompatibilityKey(assign.manifest, assign.runtimeEnvHash, assign.depsFingerprint)
            val inputs = assign.manifest
                .filterKeys(SourceStore::isLeanBuildPath)
                .mapValues { it.value.sha256 }
            val srcModuleShas = inputs.filterKeys(BuildArtifactLayout::isCompilableSrcModule)
            val seedRes = if (assign.forceClean) {
                emit(
                    JobPhase.SEEDING,
                    "[Voirilean] Clean rebuild requested: skipping warm build seed & remote artifact pull\n",
                    JobStepUpdate("sync_cache", "skipped", "强制全量重编，跳过缓存", durationMs = 0L),
                )
                SeedRestoreResult(restored = false, pool = null, matchedModules = 0, seedModules = 0)
            } else {
                buildSeedCache.restoreSeed(
                    workDir = workDir,
                    verifiedOnly = assign.kind.canPublishArtifacts(),
                    compatKey = compatKey,
                    inputs = inputs,
                    moduleRoot = assign.moduleRoot,
                )
            }
            var seeded = seedRes.restored
            if (!assign.forceClean) {
                if (seedRes.restored) {
                    val seedInfo = "pool=${seedRes.pool}, matched=${seedRes.matchedModules}/${seedRes.seedModules} modules"
                    emit(
                        JobPhase.SEEDING,
                        "[Voirilean] Build seed restored: true ($seedInfo)\n",
                        JobStepUpdate(
                            key = "sync_cache",
                            status = "running",
                            detail = "本地种子命中 ($seedInfo)",
                            progressCurrent = seedRes.matchedModules.toLong(),
                            progressTotal = seedRes.seedModules.toLong(),
                            progressUnit = "modules",
                        ),
                    )
                } else {
                    emit(
                        JobPhase.SEEDING,
                        "[Voirilean] Build seed restored: false\n",
                        JobStepUpdate("sync_cache", "running", "未命中本地种子"),
                    )
                }
            }

            val localMatched = if (seedRes.restored) seedRes.matchedModules else 0
            val gapModules = (srcModuleShas.size - localMatched).coerceAtLeast(0)
            val minGap = capacityConfig.remoteCacheSyncMinGapModules
            var cachedRemoteManifest: VerifiedArtifactManifestDto? = null
            if (!assign.forceClean &&
                artifactTransport != null &&
                minGap > 0 &&
                gapModules >= minGap &&
                assign.artifactCacheCompatibilityKey == portableCompatKey
            ) {
                val (synced, fetchedManifest) = pullRemoteVerifiedArtifacts(
                    assign = assign,
                    workDir = workDir,
                    portableCompatKey = portableCompatKey,
                    srcModuleShas = srcModuleShas,
                    gapModules = gapModules,
                    minGap = minGap,
                    artifactTransport = artifactTransport,
                    onProgress = onProgress,
                    isCancelled = isCancelled,
                )
                cachedRemoteManifest = fetchedManifest
                if (synced) seeded = true
            }

            val moduleRoot = assign.moduleRoot
            val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
            val commands = mutableListOf<ExecCommand>()
            val auditPath = "test/${LeanImportsGenerator.AXIOM_AUDIT_MODULE}"
            val auditEntry = assign.manifest[auditPath]
            val freshAuditFile = File(tmpDir, "VoirileanAxiomAudit.lean")
            when (assign.kind) {
                JobKind.LEAN -> {
                    val target = assign.targetPaths.firstOrNull() ?: error("Missing targetPath for LEAN job")
                    if (assign.stagedStubs.isNotEmpty()) {
                        for ((stubPath, stubEntry) in assign.stagedStubs) {
                            require(stubPath.startsWith(implPfx) && stubPath.endsWith(".lean") && stubPath !in assign.manifest) {
                                "Unsafe or conflicting stub path: $stubPath"
                            }
                            val dst = FileUtils.resolveSafePath(workDir, stubPath)
                            dst.parentFile?.mkdirs()
                            dst.writeBytes(blobCache.readBlob(stubEntry.sha256))
                        }
                        val stubMods = assign.stagedStubs.keys.sorted()
                            .map { LeanImportsGenerator.toLeanModuleName("$moduleRoot.Impl", it, implPfx) }
                        commands.add(ExecCommand(JobPhase.COMPILING, "build_lean", "lake build", isLakeBuild = true) { _ ->
                            listOf(lakeExe, "build", moduleRoot) + stubMods
                        })
                        commands.add(ExecCommand(JobPhase.COMPILING, "build_lean", target, isLakeBuild = false) { t ->
                            listOf(lakeExe, "env", "lean", "-j$t", target)
                        })
                    } else {
                        commands.add(ExecCommand(JobPhase.COMPILING, "build_lean", "lake lean", isLakeBuild = true) { t ->
                            listOf(lakeExe, "lean", target, "--", "-j$t")
                        })
                    }
                }
                JobKind.SPLIT_TYPECHECK, JobKind.TERMINAL_TYPECHECK -> {
                    commands.add(ExecCommand(JobPhase.FULL_BUILD, "build_lib", "lake build 主库", isLakeBuild = true) { _ ->
                        listOf(lakeExe, "build", moduleRoot)
                    })
                    val targetTotal = assign.targetPaths.size.toLong()
                    assign.targetPaths.forEachIndexed { idx, tp ->
                        commands.add(
                            ExecCommand(
                                phase = JobPhase.COMPILING,
                                stepKey = "typecheck_targets",
                                stepDetail = tp,
                                isLakeBuild = false,
                                targetIdx = (idx + 1).toLong(),
                                targetTotal = targetTotal,
                            ) { t -> listOf(lakeExe, "env", "lean", "-j$t", tp) }
                        )
                    }
                }
                JobKind.CHECK, JobKind.ACCEPTANCE, JobKind.REBUILD -> {
                    commands.add(ExecCommand(JobPhase.FULL_BUILD, "build_lib", "lake build 主库", isLakeBuild = true) { _ ->
                        listOf(lakeExe, "build", moduleRoot)
                    })
                    val targetFiles = assign.manifest.keys
                        .filter { it.startsWith("src/Targets/") && it.endsWith(".lean") && File(workDir, it).isFile }
                        .sorted()
                    val targetMods = targetFiles.map { LeanImportsGenerator.toLeanModuleName("Targets", it, "src/Targets/") }
                    if (targetMods.isNotEmpty()) {
                        commands.add(ExecCommand(JobPhase.COMPILING, "build_targets", "lake build Targets", isLakeBuild = true) { _ ->
                            listOf(lakeExe, "build") + targetMods
                        })
                    } else if (assign.targetPaths.isNotEmpty() && File(workDir, assign.targetPaths.first()).isFile) {
                        val firstTarget = assign.targetPaths.first()
                        commands.add(ExecCommand(JobPhase.COMPILING, "build_targets", firstTarget, isLakeBuild = false) { t ->
                            listOf(lakeExe, "env", "lean", "-j$t", firstTarget)
                        })
                    }
                    if (auditEntry == null || !File(workDir, auditPath).isFile) {
                        return ExecutionOutcome(
                            state = "FAILED",
                            exitCode = 1,
                            auditedDeclarations = 0,
                            buildSeedUsed = seeded,
                            retryable = false,
                            durationMs = System.currentTimeMillis() - startMs,
                            reason = "Missing mandatory explicit axiom audit file: $auditPath",
                            prepareMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                        )
                    }
                    commands.add(ExecCommand(JobPhase.AXIOM_AUDIT, "axiom_audit", "运行 VoirileanAxiomAudit.lean", isLakeBuild = false) { t ->
                        listOf(lakeExe, "env", "lean", "-j$t", freshAuditFile.canonicalPath)
                    })
                }
            }

            val roBindDirs = LeanCommandRunner.buildRoBindDirs(
                execs = execs,
                pkgEnvDirs = toolchainManager.roBindDirsForEnv(assign.runtimeEnvHash),
                extraReadOnlyDirs = acquiredDeps.map { it.dir },
            )

            val commandsStartMs = System.currentTimeMillis()
            val prepareMs = (commandsStartMs - startMs).coerceAtLeast(0L)
            var buildAccumMs = 0L
            var hasBuild = false
            var auditAccumMs = 0L
            var hasAudit = false
            var typecheckAccumMs = 0L

            val auditOutput = StringBuilder()
            var lastExit = 0
            for (cmd in commands) {
                if (isCancelled()) {
                    return ExecutionOutcome(
                        "CANCELLED", 143, 0, seeded, false,
                        System.currentTimeMillis() - startMs, "Cancelled",
                        prepareMs = prepareMs,
                        buildMs = if (hasBuild) buildAccumMs else null,
                        auditMs = if (hasAudit) auditAccumMs else null,
                    )
                }
                if (cmd.phase == JobPhase.AXIOM_AUDIT && auditEntry != null) {
                    // Materialize verified audit script bytes fresh into tmpDir right before execution,
                    // preventing any compile-time macro/metaprogram from tampering with the audit driver.
                    freshAuditFile.writeBytes(blobCache.readBlob(auditEntry.sha256))
                }
                val stepThreads = threadsProvider().coerceAtLeast(1)
                val rawCmd = cmd.buildCmd(stepThreads)
                val cmdStartMs = System.currentTimeMillis()
                emit(
                    cmd.phase,
                    "\n+ ${rawCmd.joinToString(" ")} [LEAN_NUM_THREADS=$stepThreads]\n",
                    JobStepUpdate(
                        key = cmd.stepKey,
                        status = "running",
                        detail = cmd.stepDetail,
                        progressCurrent = cmd.targetIdx,
                        progressTotal = cmd.targetTotal,
                        progressUnit = if (cmd.targetIdx != null) "files" else null,
                        isLakeBuild = cmd.isLakeBuild,
                    ),
                )
                val remainingMs = (budget.maxSeconds * 1000L - (System.currentTimeMillis() - startMs)).coerceAtLeast(1000L)
                val procResult = LeanCommandRunner.runGuarded(
                    jobId = assign.jobId,
                    rawCommand = rawCmd,
                    workDir = workDir,
                    tmpDir = tmpDir,
                    execs = execs,
                    threads = stepThreads,
                    budget = budget,
                    cgroupGuard = cgroupGuard,
                    roBindDirs = roBindDirs,
                    timeoutMs = remainingMs,
                    isCancelled = isCancelled,
                    onLine = if (cmd.phase == JobPhase.AXIOM_AUDIT) {
                        { line -> if (auditOutput.length < 1_048_576) auditOutput.append(line).append('\n') }
                    } else null,
                    onChunk = { chunk -> emit(cmd.phase, chunk) },
                )
                if (procResult.cancelled) {
                    return ExecutionOutcome(
                        "CANCELLED", 143, 0, seeded, false,
                        System.currentTimeMillis() - startMs, "Cancelled",
                        prepareMs = prepareMs,
                        buildMs = if (hasBuild) buildAccumMs else null,
                        auditMs = if (hasAudit) auditAccumMs else null,
                    )
                }
                if (procResult.timedOut) {
                    return ExecutionOutcome(
                        "RESOURCE_FAILED", 124, 0, seeded, false,
                        System.currentTimeMillis() - startMs, "Job runtime limit exceeded",
                        prepareMs = prepareMs,
                        buildMs = if (hasBuild) buildAccumMs else null,
                        auditMs = if (hasAudit) auditAccumMs else null,
                    )
                }
                val cmdElapsed = (System.currentTimeMillis() - cmdStartMs).coerceAtLeast(0L)
                when (cmd.phase) {
                    JobPhase.FULL_BUILD, JobPhase.COMPILING -> {
                        hasBuild = true
                        buildAccumMs += cmdElapsed
                    }
                    JobPhase.AXIOM_AUDIT -> {
                        hasAudit = true
                        auditAccumMs += cmdElapsed
                    }
                    else -> Unit
                }
                if (cmd.stepKey == "typecheck_targets") {
                    typecheckAccumMs += cmdElapsed
                }
                lastExit = procResult.exitCode
                if (lastExit != 0) break
                when {
                    cmd.isLakeBuild -> emit(
                        cmd.phase,
                        "",
                        JobStepUpdate(cmd.stepKey, "passed", durationMs = cmdElapsed, isLakeBuild = true),
                    )
                    cmd.stepKey == "axiom_audit" -> Unit // emitted below once declCount > 0 is verified
                    cmd.targetIdx == null -> emit(
                        cmd.phase,
                        "",
                        JobStepUpdate(cmd.stepKey, "passed", durationMs = cmdElapsed),
                    )
                    cmd.targetIdx == cmd.targetTotal -> emit(
                        cmd.phase,
                        "",
                        JobStepUpdate(
                            key = cmd.stepKey,
                            status = "passed",
                            progressCurrent = cmd.targetTotal,
                            progressTotal = cmd.targetTotal,
                            progressUnit = "files",
                            durationMs = typecheckAccumMs,
                        ),
                    )
                }
            }

            if (lastExit == 0 && (assign.kind == JobKind.CHECK || assign.kind == JobKind.ACCEPTANCE || assign.kind == JobKind.REBUILD)) {
                val tamperErr = verifyProtectedFilesIntact(workDir, assign.moduleRoot, assign.manifest, expectedLakeManifestSha)
                if (tamperErr != null) {
                    emit(JobPhase.FINISHED, "\n[Security Error] $tamperErr\n")
                    return ExecutionOutcome(
                        state = "FAILED",
                        exitCode = 1,
                        auditedDeclarations = 0,
                        buildSeedUsed = seeded,
                        retryable = false,
                        durationMs = System.currentTimeMillis() - startMs,
                        reason = tamperErr,
                        prepareMs = prepareMs,
                        buildMs = if (hasBuild) buildAccumMs else null,
                        auditMs = if (hasAudit) auditAccumMs else null,
                    )
                }
            }

            if (lastExit != 0) {
                val isOom = lastExit == 137
                return ExecutionOutcome(
                    state = if (isOom) "RESOURCE_FAILED" else "FAILED",
                    exitCode = lastExit,
                    auditedDeclarations = 0,
                    buildSeedUsed = seeded,
                    retryable = isOom,
                    durationMs = System.currentTimeMillis() - startMs,
                    reason = if (isOom) "Lean/Lake terminated by OOM (exit 137)" else "Lean/Lake exited with code $lastExit",
                    prepareMs = prepareMs,
                    buildMs = if (hasBuild) buildAccumMs else null,
                    auditMs = if (hasAudit) auditAccumMs else null,
                )
            }

            var auditOk = assign.kind == JobKind.LEAN || assign.kind.isTypecheck()
            var declCount = 0
            if (assign.kind == JobKind.CHECK || assign.kind == JobKind.ACCEPTANCE || assign.kind == JobKind.REBUILD) {
                val match = auditRegex.find(auditOutput.toString())
                if (match != null) {
                    declCount = match.groupValues[1].toIntOrNull() ?: 0
                    auditOk = declCount > 0
                }
                if (auditOk) {
                    emit(
                        JobPhase.AXIOM_AUDIT,
                        "",
                        JobStepUpdate("axiom_audit", "passed", "通过 · $declCount 条声明", durationMs = auditAccumMs),
                    )
                }
            }

            val phase1Passed = lastExit == 0 && auditOk
            val hasPreSeedStubs = assign.kind == JobKind.LEAN && assign.stagedStubs.isNotEmpty()
            var phase1BundleHashes: Map<String, String>? = null
            if (phase1Passed && !assign.kind.isTypecheck() && !hasPreSeedStubs) {
                // Save build seed strictly from clean Phase 1 BEFORE any Phase 2 temporary stubs are materialized.
                buildSeedCache.saveSeed(
                    workDir = workDir,
                    verified = assign.kind.canPublishArtifacts(),
                    compatKey = compatKey,
                    inputs = inputs,
                )
                if (canPublishVerifiedArtifacts && artifactTransport != null && assign.stagedStubs.isNotEmpty()) {
                    phase1BundleHashes = BuildArtifactLayout.scanBuildDir(File(workDir, ".lake/build"), srcModuleShas)
                        .mapValues { it.value.bundle.bundleHash }
                }
            }

            if (phase1Passed && (assign.kind == JobKind.CHECK || assign.kind == JobKind.ACCEPTANCE) && assign.stagedTargets.isNotEmpty()) {
                val phase2StartMs = System.currentTimeMillis()
                val stagedTargetTotal = assign.stagedTargets.size.toLong()
                emit(
                    JobPhase.COMPILING,
                    "\n[Voirilean] Phase 2: Typechecking ${assign.stagedTargets.size} staged target(s) (${assign.stagedStubs.size} temporary stub(s))...\n",
                    JobStepUpdate(
                        key = "phase2_targets",
                        status = "running",
                        detail = "校验 ${assign.stagedTargets.size} 个暂存目标",
                        progressCurrent = 0L,
                        progressTotal = stagedTargetTotal,
                        progressUnit = "files",
                    ),
                )
                for ((stubPath, stubEntry) in assign.stagedStubs) {
                    if (!stubPath.startsWith(implPfx) || !stubPath.endsWith(".lean") || stubPath in assign.manifest) {
                        val err = "Unsafe or conflicting temporary stub path in Phase 2: $stubPath"
                        emit(JobPhase.FINISHED, "\n[Security Error] $err\n")
                        return ExecutionOutcome(
                            state = "FAILED",
                            exitCode = 1,
                            auditedDeclarations = declCount,
                            buildSeedUsed = seeded,
                            retryable = false,
                            durationMs = System.currentTimeMillis() - startMs,
                            reason = err,
                            prepareMs = prepareMs,
                            buildMs = if (hasBuild) buildAccumMs else null,
                            auditMs = if (hasAudit) auditAccumMs else null,
                        )
                    }
                    val dst = FileUtils.resolveSafePath(workDir, stubPath)
                    dst.parentFile?.mkdirs()
                    dst.writeBytes(blobCache.readBlob(stubEntry.sha256))
                }
                for ((targetRel, targetEntry) in assign.stagedTargets) {
                    val dst = FileUtils.resolveSafePath(workDir, targetRel)
                    dst.parentFile?.mkdirs()
                    dst.writeBytes(blobCache.readBlob(targetEntry.sha256))
                }
                val phase2Commands = mutableListOf<Pair<List<String>, JobStepUpdate?>>()
                val stubMods = assign.stagedStubs.keys.sorted()
                    .map { LeanImportsGenerator.toLeanModuleName("$moduleRoot.Impl", it, implPfx) }
                if (stubMods.isNotEmpty()) {
                    // Do NOT set isLakeBuild = true on Phase 2 stub build so it never overwrites the files progress bar.
                    phase2Commands.add((listOf(lakeExe, "build") + stubMods) to null)
                }
                assign.stagedTargets.keys.sorted().forEachIndexed { idx, tp ->
                    phase2Commands.add(
                        listOf(lakeExe, "env", "lean", "-j${budget.threads}", tp) to JobStepUpdate(
                            key = "phase2_targets",
                            status = "running",
                            detail = tp,
                            progressCurrent = (idx + 1).toLong(),
                            progressTotal = stagedTargetTotal,
                            progressUnit = "files",
                        )
                    )
                }
                for ((rawCmd, stepUpdate) in phase2Commands) {
                    if (isCancelled()) {
                        return ExecutionOutcome(
                            "CANCELLED", 143, declCount, seeded, false,
                            System.currentTimeMillis() - startMs, "Cancelled",
                            prepareMs = prepareMs,
                            buildMs = if (hasBuild) buildAccumMs else null,
                            auditMs = if (hasAudit) auditAccumMs else null,
                        )
                    }
                    val cmdStartMs = System.currentTimeMillis()
                    if (stepUpdate != null) {
                        emit(JobPhase.COMPILING, "\n+ ${rawCmd.joinToString(" ")}\n", stepUpdate)
                    } else {
                        emit(JobPhase.COMPILING, "\n+ ${rawCmd.joinToString(" ")}\n")
                    }
                    val remainingMs = (budget.maxSeconds * 1000L - (System.currentTimeMillis() - startMs)).coerceAtLeast(1000L)
                    val procResult = LeanCommandRunner.runGuarded(
                        jobId = assign.jobId,
                        rawCommand = rawCmd,
                        workDir = workDir,
                        tmpDir = tmpDir,
                        execs = execs,
                        threads = budget.threads,
                        budget = budget,
                        cgroupGuard = cgroupGuard,
                        roBindDirs = roBindDirs,
                        timeoutMs = remainingMs,
                        isCancelled = isCancelled,
                        onChunk = { chunk -> emit(JobPhase.COMPILING, chunk) },
                    )
                    if (procResult.cancelled) {
                        return ExecutionOutcome(
                            "CANCELLED", 143, declCount, seeded, false,
                            System.currentTimeMillis() - startMs, "Cancelled",
                            prepareMs = prepareMs,
                            buildMs = if (hasBuild) buildAccumMs else null,
                            auditMs = if (hasAudit) auditAccumMs else null,
                        )
                    }
                    if (procResult.timedOut) {
                        return ExecutionOutcome(
                            "RESOURCE_FAILED", 124, declCount, seeded, false,
                            System.currentTimeMillis() - startMs, "Job runtime limit exceeded",
                            prepareMs = prepareMs,
                            buildMs = if (hasBuild) buildAccumMs else null,
                            auditMs = if (hasAudit) auditAccumMs else null,
                        )
                    }
                    hasBuild = true
                    buildAccumMs += (System.currentTimeMillis() - cmdStartMs).coerceAtLeast(0L)
                    lastExit = procResult.exitCode
                    if (lastExit != 0) break
                }
                if (lastExit != 0) {
                    val isOom = lastExit == 137
                    return ExecutionOutcome(
                        state = if (isOom) "RESOURCE_FAILED" else "FAILED",
                        exitCode = lastExit,
                        auditedDeclarations = declCount,
                        buildSeedUsed = seeded,
                        retryable = isOom,
                        durationMs = System.currentTimeMillis() - startMs,
                        reason = if (isOom) "Staged target typecheck OOM (exit 137)" else "Staged target typecheck failed (exit $lastExit)",
                        prepareMs = prepareMs,
                        buildMs = if (hasBuild) buildAccumMs else null,
                        auditMs = if (hasAudit) auditAccumMs else null,
                    )
                }
                emit(
                    JobPhase.COMPILING,
                    "",
                    JobStepUpdate(
                        key = "phase2_targets",
                        status = "passed",
                        progressCurrent = stagedTargetTotal,
                        progressTotal = stagedTargetTotal,
                        progressUnit = "files",
                        durationMs = (System.currentTimeMillis() - phase2StartMs).coerceAtLeast(0L),
                    ),
                )
            }

            val finalPassed = phase1Passed && lastExit == 0
            if (finalPassed && canPublishVerifiedArtifacts && artifactTransport != null) {
                publishVerifiedArtifacts(
                    assign = assign,
                    workDir = workDir,
                    portableCompatKey = portableCompatKey,
                    srcModuleShas = srcModuleShas,
                    phase1BundleHashes = phase1BundleHashes,
                    cachedRemoteManifest = cachedRemoteManifest,
                    artifactTransport = artifactTransport,
                    onProgress = onProgress,
                    isCancelled = isCancelled,
                )
            }
            return ExecutionOutcome(
                state = if (finalPassed) "PASSED" else "FAILED",
                exitCode = lastExit,
                auditedDeclarations = declCount,
                buildSeedUsed = seeded,
                retryable = false,
                durationMs = System.currentTimeMillis() - startMs,
                reason = if (finalPassed) null else "Explicit axiom audit failed or returned 0 declarations",
                prepareMs = prepareMs,
                buildMs = if (hasBuild) buildAccumMs else null,
                auditMs = if (hasAudit) auditAccumMs else null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warning("LeanExecutor error for job ${assign.jobId}", t)
            runCatching { emit(JobPhase.FINISHED, "\n[Worker Error] ${t.message}\n") }
            return ExecutionOutcome(
                state = "RESOURCE_FAILED",
                exitCode = 125,
                auditedDeclarations = 0,
                buildSeedUsed = false,
                retryable = true,
                durationMs = System.currentTimeMillis() - startMs,
                reason = t.message,
            )
        } finally {
            for (acq in acquiredDeps) {
                runCatching { acq.close() }
            }
            runCatching { FileUtils.deleteRecursivelySafe(jobDir) }
        }
    }

    private suspend fun pullRemoteVerifiedArtifacts(
        assign: WorkerFrame.CentralJobAssign,
        workDir: File,
        portableCompatKey: String,
        srcModuleShas: Map<String, String>,
        gapModules: Int,
        minGap: Int,
        artifactTransport: WorkerTransport,
        onProgress: suspend (phase: JobPhase, logChunk: String, stepUpdates: List<JobStepUpdate>) -> Unit,
        isCancelled: () -> Boolean,
    ): Pair<Boolean, VerifiedArtifactManifestDto?> {
        return try {
            val remoteManifest = artifactTransport.fetchArtifactManifest(assign.jobId)
                ?: return false to null
            val res = BuildArtifactSync.syncRemoteBundles(
                jobId = assign.jobId,
                remoteManifest = remoteManifest,
                expectedPortableCompatKey = portableCompatKey,
                srcModuleShas = srcModuleShas,
                buildDir = File(workDir, ".lake/build"),
                artifactBlobCache = artifactBlobCache,
                artifactTransport = artifactTransport,
                skipAlreadyMaterialized = true,
                cleanBeforeWrite = true,
                verifyBatchCompleteness = true,
                isCancelled = isCancelled,
                onBatchProgress = { batchNum, batchCount, downloadedBlobs, totalMissing, fetchedBytes ->
                    onProgress(
                        JobPhase.SEEDING,
                        "[Voirilean] Artifact cache sync progress: batch $batchNum/$batchCount " +
                            "($downloadedBlobs/$totalMissing blobs, ${"%.1f".format(Locale.US, fetchedBytes / 1_048_576.0)} MiB)\n",
                        listOf(
                            JobStepUpdate(
                                key = "sync_cache",
                                status = "running",
                                detail = "拉取中央缓存第 $batchNum/$batchCount 批 · ${formatBytes(fetchedBytes)}",
                                progressCurrent = downloadedBlobs.toLong(),
                                progressTotal = totalMissing.toLong(),
                                progressUnit = "blobs",
                            )
                        ),
                    )
                },
            ) ?: return false to null
            if (res.appliedModules == 0) return false to remoteManifest
            onProgress(
                JobPhase.SEEDING,
                "[Voirilean] Incremental artifact sync: applied ${res.appliedModules} module(s) from central verified cache " +
                    "(downloaded ${res.missingBlobs} blob(s), ${res.fetchedBytes} B; gap=$gapModules >= $minGap)\n",
                listOf(
                    JobStepUpdate(
                        key = "sync_cache",
                        status = "passed",
                        detail = "已从中枢回放 ${res.appliedModules} 个模块",
                    )
                ),
            )
            runCatching { artifactBlobCache.pruneIfNeeded() }
            true to remoteManifest
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warning("Remote artifact cache sync skipped for job ${assign.jobId}: ${t.message}")
            onProgress(JobPhase.SEEDING, "[Voirilean] Remote artifact cache sync skipped: ${t.message}\n", emptyList())
            false to null
        }
    }

    private suspend fun publishVerifiedArtifacts(
        assign: WorkerFrame.CentralJobAssign,
        workDir: File,
        portableCompatKey: String,
        srcModuleShas: Map<String, String>,
        phase1BundleHashes: Map<String, String>?,
        cachedRemoteManifest: VerifiedArtifactManifestDto?,
        artifactTransport: WorkerTransport,
        onProgress: suspend (phase: JobPhase, logChunk: String, stepUpdates: List<JobStepUpdate>) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        val publishStartMs = System.currentTimeMillis()
        try {
            val scannedAll = BuildArtifactLayout.scanBuildDir(File(workDir, ".lake/build"), srcModuleShas)
            val scanned = if (phase1BundleHashes != null) {
                scannedAll.filter { (srcPath, scan) -> phase1BundleHashes[srcPath] == scan.bundle.bundleHash }
            } else {
                scannedAll
            }
            if (scanned.isEmpty()) return

            val remoteExisting = cachedRemoteManifest
                ?: if (assign.artifactCacheCompatibilityKey == portableCompatKey) {
                    runCatching { artifactTransport.fetchArtifactManifest(assign.jobId) }
                        .getOrNull()
                        ?.takeIf { it.portableCompatKey == portableCompatKey }
                } else null
            val knownRemoteBlobs = remoteExisting?.modules?.values
                ?.flatMap { m -> m.files.map { it.sha256.lowercase() } }
                ?.toHashSet()
                .orEmpty()
            val changedModules = scanned.values.filter {
                remoteExisting?.modules?.get(it.bundle.srcPath)?.bundleHash != it.bundle.bundleHash
            }
            val filesToUpload = linkedMapOf<String, Pair<Long, File>>()
            for (modScan in changedModules) {
                for (ref in modScan.bundle.files) {
                    val sha = ref.sha256.lowercase()
                    if (sha !in knownRemoteBlobs && sha !in filesToUpload) {
                        val diskFile = modScan.filesByRelPath[ref.relBuildPath] ?: continue
                        filesToUpload[sha] = ref.size to diskFile
                    }
                }
            }
            val candidateCount = filesToUpload.size
            val missingFilesToUpload = if (filesToUpload.isNotEmpty()) {
                val missingList = artifactTransport.filterMissingArtifactBlobs(
                    assign.jobId,
                    filesToUpload.keys.toList(),
                ) ?: error("Central rejected artifact blob preflight check")
                val missingSet = missingList.mapTo(hashSetOf()) { it.lowercase() }
                filesToUpload.filterKeys { it in missingSet }
            } else {
                emptyMap()
            }
            val skippedExisting = candidateCount - missingFilesToUpload.size
            val uploadBatches = ArtifactBatchCodec.chunkHashesBySize(
                missingFilesToUpload.entries.map { it.key to it.value.first }
            )
            val totalRawBytes = missingFilesToUpload.values.sumOf { it.first }
            if (candidateCount > 0) {
                if (uploadBatches.isNotEmpty()) {
                    val rawSize = "${String.format(Locale.US, "%.1f", totalRawBytes / 1_048_576.0)} MiB raw"
                    onProgress(
                        JobPhase.AXIOM_AUDIT,
                        "[Voirilean] Uploading verified build cache: ${missingFilesToUpload.size} new blob(s) " +
                            "($rawSize, $skippedExisting already cached on central) " +
                            "in ${uploadBatches.size} gzip batch(es)...\n",
                        listOf(
                            JobStepUpdate(
                                key = "publish_cache",
                                status = "running",
                                detail = "$rawSize · 复用中枢 $skippedExisting 个 Blob · 共 ${uploadBatches.size} 批",
                                progressCurrent = 0L,
                                progressTotal = missingFilesToUpload.size.toLong(),
                                progressUnit = "blobs",
                            )
                        ),
                    )
                } else if (skippedExisting > 0) {
                    onProgress(
                        JobPhase.AXIOM_AUDIT,
                        "[Voirilean] All $skippedExisting changed artifact blob(s) already cached on central; staging manifest...\n",
                        listOf(
                            JobStepUpdate(
                                key = "publish_cache",
                                status = "passed",
                                detail = "全部 $skippedExisting 个 Blob 已命中中枢缓存",
                            )
                        ),
                    )
                }
            }
            var uploadedBlobs = 0
            var uploadedRawBytes = 0L
            var lastProgressLogMs = System.currentTimeMillis()
            for ((idx, batchShas) in uploadBatches.withIndex()) {
                if (isCancelled()) throw CancellationException("Cancelled")
                val batchPairs = batchShas.map { sha -> sha to missingFilesToUpload.getValue(sha).second.readBytes() }
                if (!artifactTransport.uploadArtifactBlobs(assign.jobId, batchPairs)) {
                    error("Central rejected artifact blob upload batch (${batchPairs.size} blob(s))")
                }
                uploadedBlobs += batchPairs.size
                uploadedRawBytes += batchPairs.sumOf { it.second.size.toLong() }
                val nowMs = System.currentTimeMillis()
                if (idx == uploadBatches.lastIndex || (nowMs - lastProgressLogMs) >= 5_000L) {
                    lastProgressLogMs = nowMs
                    val progressSize = "${String.format(Locale.US, "%.1f", uploadedRawBytes / 1_048_576.0)}/${String.format(Locale.US, "%.1f", totalRawBytes / 1_048_576.0)} MiB raw"
                    onProgress(
                        JobPhase.AXIOM_AUDIT,
                        "[Voirilean] Artifact upload progress: batch ${idx + 1}/${uploadBatches.size} " +
                            "($uploadedBlobs/${missingFilesToUpload.size} blobs, $progressSize)\n",
                        listOf(
                            JobStepUpdate(
                                key = "publish_cache",
                                status = "running",
                                detail = "第 ${idx + 1}/${uploadBatches.size} 批 · $progressSize",
                                progressCurrent = uploadedBlobs.toLong(),
                                progressTotal = missingFilesToUpload.size.toLong(),
                                progressUnit = "blobs",
                            )
                        ),
                    )
                }
            }
            val stageReq = VerifiedArtifactStageRequest(
                attempt = assign.attempt,
                portableCompatKey = portableCompatKey,
                modules = scanned.mapValues { it.value.bundle },
            )
            if (!artifactTransport.stageVerifiedArtifacts(assign.jobId, stageReq)) {
                error("Central rejected staged artifact manifest")
            }
            onProgress(
                JobPhase.FINISHED,
                "[Voirilean] Published verified build cache delta: ${changedModules.size}/${scanned.size} changed module(s), " +
                    "${missingFilesToUpload.size} new blob(s) uploaded ($skippedExisting reused)\n",
                listOf(
                    JobStepUpdate(
                        key = "publish_cache",
                        status = "passed",
                        detail = "${changedModules.size}/${scanned.size} 个变化模块",
                        durationMs = (System.currentTimeMillis() - publishStartMs).coerceAtLeast(0L),
                    )
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warning("Failed publishing verified build artifacts for job ${assign.jobId}: ${t.message}")
            runCatching {
                onProgress(
                    JobPhase.FINISHED,
                    "[Voirilean] Warning: skipped verified artifact upload (${t.message})\n",
                    listOf(
                        JobStepUpdate(
                            key = "publish_cache",
                            status = "skipped",
                            detail = "跳过上传: ${t.message}",
                            durationMs = 0L,
                        )
                    ),
                )
            }
        }
    }

    private fun isProtectedBuildPath(relPath: String, moduleRoot: String): Boolean =
        relPath == "lean-toolchain" ||
            relPath == "lakefile.toml" ||
            relPath == "lakefile.lean" ||
            relPath == LeanImportsGenerator.umbrellaPath(moduleRoot) ||
            relPath == "test/${LeanImportsGenerator.AXIOM_AUDIT_MODULE}" ||
            relPath.startsWith(LeanImportsGenerator.specsPrefix(moduleRoot)) ||
            relPath.startsWith("src/Targets/")

    private fun verifyProtectedFilesIntact(
        workDir: File,
        moduleRoot: String,
        manifest: Map<String, FileEntry>,
        expectedLakeManifestSha: String?,
    ): String? {
        for ((relPath, entry) in manifest) {
            if (!isProtectedBuildPath(relPath, moduleRoot)) continue
            val file = runCatching { FileUtils.resolveSafePath(workDir, relPath) }.getOrElse {
                return "Protected build file path compromised after compilation: $relPath (${it.message})"
            }
            if (!file.isFile) {
                return "Protected build file missing after compilation: $relPath"
            }
            val actualSha = FileUtils.sha256Hex(file.readBytes())
            if (!actualSha.equals(entry.sha256, ignoreCase = true)) {
                return "Protected build file modified during compilation: $relPath"
            }
        }
        if (expectedLakeManifestSha != null) {
            val lmFile = File(workDir, "lake-manifest.json")
            if (!lmFile.isFile) {
                return "Protected build file missing after compilation: lake-manifest.json"
            }
            val actualLmSha = FileUtils.sha256Hex(lmFile.readBytes())
            if (!actualLmSha.equals(expectedLakeManifestSha, ignoreCase = true)) {
                return "Protected build file modified during compilation: lake-manifest.json"
            }
        }
        val specsPfx = LeanImportsGenerator.specsPrefix(moduleRoot)
        val expectedSpecsAndTargets = manifest.keys.filter { it.startsWith(specsPfx) || it.startsWith("src/Targets/") }.toSet()
        for (dirRel in listOf("src/$moduleRoot/Specs", "src/Targets")) {
            val dir = File(workDir, dirRel)
            if (!dir.isDirectory) continue
            val basePath = workDir.toPath().toAbsolutePath().normalize()
            dir.walkTopDown().forEach { f ->
                if (f.isFile && f.name.endsWith(".lean")) {
                    val rel = basePath.relativize(f.toPath().toAbsolutePath().normalize()).toString().replace('\\', '/')
                    if (rel !in expectedSpecsAndTargets) {
                        return "Unexpected file injected into protected directory during compilation: $rel"
                    }
                }
            }
        }
        return null
    }

    private fun checkWorkspaceSources(workDir: File, assign: WorkerFrame.CentralJobAssign): List<String> {
        val generated = LeanImportsGenerator.generatedPaths(assign.moduleRoot)
        val leanTexts = linkedMapOf<String, String>()
        for ((relPath, _) in assign.manifest) {
            if (!relPath.endsWith(".lean")) continue
            if (relPath in generated) continue
            val file = File(workDir, relPath)
            if (file.isFile) {
                leanTexts[relPath] = file.readText()
            }
        }
        for ((relPath, entry) in assign.stagedTargets) {
            if (!relPath.endsWith(".lean")) continue
            leanTexts[relPath] = blobCache.readBlob(entry.sha256).toString(Charsets.UTF_8)
        }
        for ((relPath, entry) in assign.stagedStubs) {
            if (!relPath.endsWith(".lean")) continue
            leanTexts[relPath] = blobCache.readBlob(entry.sha256).toString(Charsets.UTF_8)
        }
        val exemptPaths = assign.allowSorryPaths.toSet() + assign.stagedStubs.keys
        val scan = SourceChecks.scanTexts(leanTexts, assign.forbiddenTokens, exemptPaths)
        return scan.violations.map { v -> "${v.path}:${v.line}: forbidden '${v.token}'" }
    }
}
