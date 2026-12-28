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

class LeanExecutor(
    private val blobCache: BlobCache,
    private val buildSeedCache: BuildSeedCache,
    private val toolchainManager: ToolchainManager,
    private val artifactBlobCache: BlobCache = BlobCache(File(dataDir, "artifact-blobs")),
    private val projectDependencyCache: ProjectDependencyCache = ProjectDependencyCache(),
) {
    private val logger = VoirileanLogger.getLogger<LeanExecutor>()
    private val auditRegex = Regex("""Axiom audit passed:\s*(\d+)\s*declarations""")
    private val lakeBuiltModRegex = Regex("""(?:^|\s)\[\d+/\d+\]\s+Built\s+(\S+)""")

    private data class ExecCommand(
        val phase: JobPhase,
        val stepKey: String,
        val stepDetail: String,
        val isLakeBuild: Boolean,
        val targetIdx: Long? = null,
        val targetTotal: Long? = null,
        val multiModuleBuild: Boolean = isLakeBuild,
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
        budgetProvider: () -> CgroupGuard.SlotBudget = { budget },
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
        var seeded = false
        var prepareMs: Long? = null
        var buildAccumMs = 0L
        var hasBuild = false
        var auditAccumMs = 0L
        var hasAudit = false

        fun finish(
            state: String,
            exitCode: Int?,
            reason: String? = null,
            retryable: Boolean = false,
            decls: Int = 0,
            prepOverride: Long? = prepareMs,
            seedOverride: Boolean = seeded,
        ) = ExecutionOutcome(
            state = state,
            exitCode = exitCode,
            auditedDeclarations = decls,
            buildSeedUsed = seedOverride,
            retryable = retryable,
            durationMs = System.currentTimeMillis() - startMs,
            reason = reason,
            prepareMs = prepOverride,
            buildMs = if (hasBuild) buildAccumMs else null,
            auditMs = if (hasAudit) auditAccumMs else null,
        )

        fun materializeStagedStubs(implPfx: String): String? {
            for ((stubPath, _) in assign.stagedStubs) {
                if (!stubPath.startsWith(implPfx) || !stubPath.endsWith(".lean") || stubPath in assign.manifest) {
                    return "Unsafe or conflicting stub path: $stubPath"
                }
            }
            blobCache.materializeFiles(workDir, assign.stagedStubs)
            return null
        }

        try {
            // 1. Materialize work tree from BlobCache
            FileUtils.deleteRecursivelySafe(workDir)
            workDir.mkdirs()
            blobCache.materializeFiles(workDir, assign.manifest)

            // 2. Link/copy isolated Lake packages for this project's runtimeEnvHash
            toolchainManager.linkOrCopyPackages(assign.runtimeEnvHash, workDir)

            // 2b. Verify runtime env & precompiled Mathlib cache integrity before invoking Lake
            val brokenEnvReason = toolchainManager.ensureReadyEnvHealthy(assign.runtimeEnvHash)
            if (brokenEnvReason != null) {
                emit(JobPhase.FINISHED, "[Voirilean] Aborting local build to prevent from-source Mathlib recompilation: $brokenEnvReason. Invalidating worker runtime env and re-queueing job...\n")
                return finish("RESOURCE_FAILED", 125, brokenEnvReason, retryable = true, prepOverride = (System.currentTimeMillis() - startMs).coerceAtLeast(0L))
            }

            // 3. Lexical source checks (ACCEPTANCE is already scanned by Central before dispatch)
            if (assign.kind != JobKind.ACCEPTANCE) {
                emit(
                    JobPhase.SOURCE_CHECK,
                    "[Voirilean] Running source checks (project=${assign.projectId})...\n",
                    JobStepUpdate("source_check", "running", "词法与安全白名单检查"),
                )
                val sourceErrors = checkWorkspaceSources(assign)
                if (sourceErrors.isNotEmpty()) {
                    emit(JobPhase.FINISHED, sourceErrors.joinToString("\n", postfix = "\n"))
                    return finish("FAILED", 1, sourceErrors.first())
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
                        threadsProvider = { budgetProvider().buildThreads },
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
            seeded = seedRes.restored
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
            var remoteAppliedPaths: Set<String> = emptySet()
            if (!assign.forceClean &&
                artifactTransport != null &&
                minGap > 0 &&
                gapModules >= minGap &&
                assign.artifactCacheCompatibilityKey == portableCompatKey
            ) {
                val (appliedPaths, fetchedManifest) = pullRemoteVerifiedArtifacts(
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
                remoteAppliedPaths = appliedPaths
                if (appliedPaths.isNotEmpty()) seeded = true
            }

            val moduleRoot = assign.moduleRoot
            val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
            val commands = mutableListOf<ExecCommand>()
            val auditPath = "test/${LeanImportsGenerator.AXIOM_AUDIT_MODULE}"
            val splitAuditEntry = when (assign.kind) {
                JobKind.SPLIT_TYPECHECK -> assign.manifest[LeanImportsGenerator.SPLIT_REDUCTION_AUDIT_PATH]
                JobKind.REFUTATION_CHECK -> assign.manifest[LeanImportsGenerator.REFUTATION_AUDIT_PATH]
                else -> null
            }
            val auditEntry = splitAuditEntry ?: assign.manifest[auditPath]
            val freshAuditFile = File(tmpDir, "VoirileanAxiomAudit.lean")
            var expectedTargetsUmbrellaSha: String? = null
            when (assign.kind) {
                JobKind.LEAN -> {
                    val target = assign.targetPaths.firstOrNull() ?: error("Missing targetPath for LEAN job")
                    if (assign.stagedStubs.isNotEmpty()) {
                        materializeStagedStubs(implPfx)?.let { error(it) }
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
                JobKind.SPLIT_TYPECHECK, JobKind.TERMINAL_TYPECHECK, JobKind.REFUTATION_CHECK -> {
                    commands.add(ExecCommand(JobPhase.FULL_BUILD, "build_lib", "lake build 主库", isLakeBuild = true) { _ ->
                        listOf(lakeExe, "build", moduleRoot)
                    })
                    if (splitAuditEntry != null) {
                        val targetMods = assign.targetPaths
                            .filter { it.startsWith("src/Targets/") && it.endsWith(".lean") && File(workDir, it).isFile }
                            .sorted()
                            .map { LeanImportsGenerator.toLeanModuleName("Targets", it, "src/Targets/") }
                        if (targetMods.isNotEmpty()) {
                            commands.add(ExecCommand(JobPhase.COMPILING, "build_targets", "lake build Targets", isLakeBuild = true) { _ ->
                                listOf(lakeExe, "build") + targetMods
                            })
                        }
                        val auditLabel = if (assign.kind == JobKind.REFUTATION_CHECK) "运行 RefutationAudit.lean" else "运行 SplitReductionAudit.lean"
                        commands.add(ExecCommand(JobPhase.AXIOM_AUDIT, "axiom_audit", auditLabel, isLakeBuild = false) { t ->
                            listOf(lakeExe, "env", "lean", "-j$t", freshAuditFile.canonicalPath)
                        })
                    } else {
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
                }
                JobKind.CHECK, JobKind.ACCEPTANCE, JobKind.REBUILD -> {
                    val existingTargets = assign.manifest.filterKeys {
                        it.startsWith(LeanImportsGenerator.TARGETS_PREFIX) && it.endsWith(".lean") && File(workDir, it).isFile
                    }
                    val targetsUmbrella = LeanImportsGenerator.generateTargetsUmbrellaLean(existingTargets)
                    if (targetsUmbrella != null) {
                        val bytes = targetsUmbrella.toByteArray(Charsets.UTF_8)
                        File(workDir, LeanImportsGenerator.TARGETS_UMBRELLA_PATH).apply { parentFile?.mkdirs(); writeBytes(bytes) }
                        expectedTargetsUmbrellaSha = FileUtils.sha256Hex(bytes)
                        commands.add(ExecCommand(JobPhase.FULL_BUILD, "build_lib", "lake build 主库与目标契约", isLakeBuild = true) { _ ->
                            listOf(lakeExe, "build", moduleRoot, "Targets")
                        })
                    } else {
                        commands.add(ExecCommand(JobPhase.FULL_BUILD, "build_lib", "lake build 主库", isLakeBuild = true) { _ ->
                            listOf(lakeExe, "build", moduleRoot)
                        })
                        if (assign.targetPaths.isNotEmpty() && File(workDir, assign.targetPaths.first()).isFile) {
                            val firstTarget = assign.targetPaths.first()
                            commands.add(ExecCommand(JobPhase.COMPILING, "build_targets", firstTarget, isLakeBuild = false) { t ->
                                listOf(lakeExe, "env", "lean", "-j$t", firstTarget)
                            })
                        }
                    }
                    if (auditEntry == null || !File(workDir, auditPath).isFile) {
                        return finish("FAILED", 1, "Missing mandatory explicit axiom audit file: $auditPath", prepOverride = (System.currentTimeMillis() - startMs).coerceAtLeast(0L))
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

            prepareMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            val auditOutput = StringBuilder()
            val builtModNames = hashSetOf<String>()

            suspend fun runCommandSequence(
                seq: List<ExecCommand>,
                declsSoFar: Int = 0,
            ): Pair<Int, ExecutionOutcome?> {
                var exit = 0
                var groupAccumMs = 0L
                for (cmd in seq) {
                    if (isCancelled()) return 143 to finish("CANCELLED", 143, "Cancelled", decls = declsSoFar)
                    if (cmd.phase == JobPhase.AXIOM_AUDIT && auditEntry != null) {
                        // Materialize verified audit script bytes fresh into tmpDir right before execution,
                        // preventing any compile-time macro/metaprogram from tampering with the audit driver.
                        freshAuditFile.writeBytes(blobCache.readBlob(auditEntry.sha256))
                    }
                    val stepBudget = budgetProvider()
                    val leanThreads = stepBudget.threads.coerceAtLeast(1)
                    val envThreads = (if (cmd.multiModuleBuild) stepBudget.buildThreads else stepBudget.threads).coerceAtLeast(1)
                    val rawCmd = cmd.buildCmd(leanThreads)
                    val cmdStartMs = System.currentTimeMillis()
                    val stepUpdate = cmd.stepKey.takeIf { it.isNotEmpty() }?.let { key ->
                        JobStepUpdate(
                            key = key,
                            status = "running",
                            detail = cmd.stepDetail,
                            progressCurrent = cmd.targetIdx,
                            progressTotal = cmd.targetTotal,
                            progressUnit = if (cmd.targetIdx != null) "files" else null,
                            isLakeBuild = cmd.isLakeBuild,
                        )
                    }
                    val header = "\n+ ${rawCmd.joinToString(" ")} [LEAN_NUM_THREADS=$envThreads, ${stepBudget.formatMemorySummary()}]\n"
                    if (stepUpdate != null) emit(cmd.phase, header, stepUpdate) else emit(cmd.phase, header)
                    val remainingMs = (stepBudget.maxSeconds * 1000L - (System.currentTimeMillis() - startMs)).coerceAtLeast(1000L)
                    val procResult = LeanCommandRunner.runGuarded(
                        jobId = assign.jobId,
                        rawCommand = rawCmd,
                        workDir = workDir,
                        tmpDir = tmpDir,
                        execs = execs,
                        threads = envThreads,
                        budget = stepBudget,
                        cgroupGuard = cgroupGuard,
                        roBindDirs = roBindDirs,
                        timeoutMs = remainingMs,
                        isCancelled = isCancelled,
                        onLine = when {
                            cmd.phase == JobPhase.AXIOM_AUDIT -> { line -> if (auditOutput.length < 1_048_576) auditOutput.append(line).append('\n') }
                            cmd.isLakeBuild -> { line -> lakeBuiltModRegex.find(line)?.let { builtModNames.add(it.groupValues[1]) } }
                            else -> null
                        },
                        onChunk = { chunk -> emit(cmd.phase, chunk) },
                    )
                    if (procResult.cancelled) return 143 to finish("CANCELLED", 143, "Cancelled", decls = declsSoFar)
                    if (procResult.timedOut) return 124 to finish("RESOURCE_FAILED", 124, "Job runtime limit exceeded", decls = declsSoFar)
                    val cmdElapsed = (System.currentTimeMillis() - cmdStartMs).coerceAtLeast(0L)
                    when (cmd.phase) {
                        JobPhase.FULL_BUILD, JobPhase.COMPILING -> { hasBuild = true; buildAccumMs += cmdElapsed }
                        JobPhase.AXIOM_AUDIT -> { hasAudit = true; auditAccumMs += cmdElapsed }
                        else -> Unit
                    }
                    if (cmd.targetIdx != null) groupAccumMs += cmdElapsed
                    exit = procResult.exitCode
                    if (exit != 0) break
                    if (cmd.stepKey.isEmpty() || cmd.stepKey == "axiom_audit") continue
                    when {
                        cmd.isLakeBuild -> emit(cmd.phase, "", JobStepUpdate(cmd.stepKey, "passed", durationMs = cmdElapsed, isLakeBuild = true))
                        cmd.targetIdx == null -> emit(cmd.phase, "", JobStepUpdate(cmd.stepKey, "passed", durationMs = cmdElapsed))
                        cmd.targetIdx == cmd.targetTotal -> emit(
                            cmd.phase,
                            "",
                            JobStepUpdate(cmd.stepKey, "passed", progressCurrent = cmd.targetTotal, progressTotal = cmd.targetTotal, progressUnit = "files", durationMs = groupAccumMs),
                        )
                    }
                }
                return exit to null
            }

            var (lastExit, earlyOutcome) = runCommandSequence(commands)
            if (earlyOutcome != null) return earlyOutcome

            if (lastExit == 0 && (assign.kind == JobKind.CHECK || assign.kind == JobKind.ACCEPTANCE || assign.kind == JobKind.REBUILD || splitAuditEntry != null)) {
                val tamperErr = verifyProtectedFilesIntact(workDir, assign.moduleRoot, assign.manifest, expectedLakeManifestSha, expectedTargetsUmbrellaSha)
                if (tamperErr != null) {
                    emit(JobPhase.FINISHED, "\n[Security Error] $tamperErr\n")
                    return finish("FAILED", 1, tamperErr)
                }
            }

            val hasPreSeedStubs = assign.kind == JobKind.LEAN && assign.stagedStubs.isNotEmpty()
            if (lastExit != 0) {
                val isOom = lastExit == 137
                if ((assign.kind == JobKind.LEAN || assign.kind == JobKind.CHECK) && !hasPreSeedStubs && !isOom && !isCancelled()) {
                    val builtPaths = builtModNames.mapTo(hashSetOf()) { "src/${it.replace("«", "").replace("»", "").replace('.', '/')}.lean" }
                    val safeInputs = inputs.filterKeys { p ->
                        (assign.kind != JobKind.LEAN || p !in assign.targetPaths) &&
                            (p in seedRes.matchedPaths || p in remoteAppliedPaths || p in builtPaths)
                    }
                    if (BuildSeedCache.filterBuiltInputs(File(workDir, ".lake/build"), safeInputs).size > localMatched) {
                        buildSeedCache.saveSeed(workDir, verified = false, compatKey = compatKey, inputs = safeInputs, slotKey = "$compatKey:${assign.sessionId ?: assign.jobId}")
                    }
                }
                return finish(
                    state = if (isOom) "RESOURCE_FAILED" else "FAILED",
                    exitCode = lastExit,
                    reason = if (isOom) "Lean/Lake terminated by OOM (exit 137)" else "Lean/Lake exited with code $lastExit",
                    retryable = isOom,
                )
            }

            var auditOk = assign.kind == JobKind.LEAN || (assign.kind.isTypecheck() && splitAuditEntry == null)
            var declCount = 0
            if (splitAuditEntry != null) {
                auditOk = auditOutput.toString().contains("Split reduction audit passed")
                if (auditOk) {
                    emit(JobPhase.AXIOM_AUDIT, "", JobStepUpdate("axiom_audit", "passed", "拆卡归约证明审计通过", durationMs = auditAccumMs))
                }
            } else if (assign.kind == JobKind.CHECK || assign.kind == JobKind.ACCEPTANCE || assign.kind == JobKind.REBUILD) {
                val match = auditRegex.find(auditOutput.toString())
                if (match != null) {
                    declCount = match.groupValues[1].toIntOrNull() ?: 0
                    auditOk = declCount > 0
                }
                if (auditOk) {
                    emit(JobPhase.AXIOM_AUDIT, "", JobStepUpdate("axiom_audit", "passed", "通过 · $declCount 条声明", durationMs = auditAccumMs))
                }
            }

            if (isCancelled()) return finish("CANCELLED", 143, "Cancelled", decls = declCount)
            val phase1Passed = lastExit == 0 && auditOk
            var preScannedArtifacts: Map<String, BuildArtifactLayout.LocalModuleScan>? = null
            if (phase1Passed && !assign.kind.isTypecheck() && !hasPreSeedStubs) {
                // Save build seed strictly from clean Phase 1 BEFORE any Phase 2 temporary stubs are materialized.
                val verifiedSeed = assign.kind.canPublishArtifacts()
                buildSeedCache.saveSeed(
                    workDir = workDir,
                    verified = verifiedSeed,
                    compatKey = compatKey,
                    inputs = inputs,
                    slotKey = if (verifiedSeed) compatKey else "$compatKey:${assign.sessionId ?: assign.jobId}",
                )
                if (canPublishVerifiedArtifacts && artifactTransport != null && assign.stagedStubs.isNotEmpty()) {
                    preScannedArtifacts = BuildArtifactLayout.scanBuildDir(File(workDir, ".lake/build"), srcModuleShas)
                }
            }

            if (phase1Passed && (assign.kind == JobKind.CHECK || assign.kind == JobKind.ACCEPTANCE) && assign.stagedTargets.isNotEmpty()) {
                val stagedTargetTotal = assign.stagedTargets.size.toLong()
                emit(
                    JobPhase.COMPILING,
                    "\n[Voirilean] Phase 2: Typechecking ${assign.stagedTargets.size} staged target(s) (${assign.stagedStubs.size} temporary stub(s))...\n",
                    JobStepUpdate("phase2_targets", "running", "校验 ${assign.stagedTargets.size} 个暂存目标", 0L, stagedTargetTotal, "files"),
                )
                materializeStagedStubs(implPfx)?.let { err ->
                    emit(JobPhase.FINISHED, "\n[Security Error] $err\n")
                    return finish("FAILED", 1, err, decls = declCount)
                }
                blobCache.materializeFiles(workDir, assign.stagedTargets)
                val phase2Commands = buildList {
                    val stubMods = assign.stagedStubs.keys.sorted()
                        .map { LeanImportsGenerator.toLeanModuleName("$moduleRoot.Impl", it, implPfx) }
                    if (stubMods.isNotEmpty()) {
                        // Do NOT set isLakeBuild = true on Phase 2 stub build so it never overwrites the files progress bar.
                        add(ExecCommand(JobPhase.COMPILING, "", "", isLakeBuild = false, multiModuleBuild = true) { _ -> listOf(lakeExe, "build") + stubMods })
                    }
                    assign.stagedTargets.keys.sorted().forEachIndexed { idx, tp ->
                        add(ExecCommand(JobPhase.COMPILING, "phase2_targets", tp, isLakeBuild = false, (idx + 1).toLong(), stagedTargetTotal) { t ->
                            listOf(lakeExe, "env", "lean", "-j$t", tp)
                        })
                    }
                }
                val (p2Exit, p2Early) = runCommandSequence(phase2Commands, declsSoFar = declCount)
                if (p2Early != null) return p2Early
                lastExit = p2Exit
                if (lastExit != 0) {
                    val isOom = lastExit == 137
                    return finish(
                        state = if (isOom) "RESOURCE_FAILED" else "FAILED",
                        exitCode = lastExit,
                        reason = if (isOom) "Staged target typecheck OOM (exit 137)" else "Staged target typecheck failed (exit $lastExit)",
                        retryable = isOom,
                        decls = declCount,
                    )
                }
            }

            if (isCancelled()) return finish("CANCELLED", 143, "Cancelled", decls = declCount)
            val finalPassed = phase1Passed && lastExit == 0
            if (finalPassed && canPublishVerifiedArtifacts && artifactTransport != null) {
                publishVerifiedArtifacts(
                    assign = assign,
                    workDir = workDir,
                    portableCompatKey = portableCompatKey,
                    srcModuleShas = srcModuleShas,
                    preScanned = preScannedArtifacts,
                    cachedRemoteManifest = cachedRemoteManifest,
                    artifactTransport = artifactTransport,
                    onProgress = onProgress,
                    isCancelled = isCancelled,
                )
            }
            return finish(
                state = if (finalPassed) "PASSED" else "FAILED",
                exitCode = lastExit,
                reason = if (finalPassed) null else if (splitAuditEntry != null) "Split reduction audit failed" else "Explicit axiom audit failed or returned 0 declarations",
                decls = declCount,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warning("LeanExecutor error for job ${assign.jobId}", t)
            runCatching { emit(JobPhase.FINISHED, "\n[Worker Error] ${t.message}\n") }
            return finish("RESOURCE_FAILED", 125, t.message, retryable = true, prepOverride = null, seedOverride = false)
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
    ): Pair<Set<String>, VerifiedArtifactManifestDto?> {
        return try {
            val remoteManifest = artifactTransport.fetchArtifactManifest(assign.jobId)
                ?: return emptySet<String>() to null
            val res = BuildArtifactSync.syncRemoteBundles(
                jobId = assign.jobId,
                remoteManifest = remoteManifest,
                expectedPortableCompatKey = portableCompatKey,
                srcModuleShas = srcModuleShas,
                buildDir = File(workDir, ".lake/build"),
                artifactBlobCache = artifactBlobCache,
                artifactTransport = artifactTransport,
                isCancelled = isCancelled,
                onBatchProgress = { batchNum, batchCount, downloadedBlobs, totalMissing, fetchedBytes ->
                    val sizeText = formatBytes(fetchedBytes)
                    onProgress(
                        JobPhase.SEEDING,
                        "[Voirilean] Artifact cache sync progress: batch $batchNum/$batchCount ($downloadedBlobs/$totalMissing blobs, $sizeText)\n",
                        listOf(JobStepUpdate("sync_cache", "running", "拉取中央缓存第 $batchNum/$batchCount 批 · $sizeText", downloadedBlobs.toLong(), totalMissing.toLong(), "blobs")),
                    )
                },
            ) ?: return emptySet<String>() to null
            if (res.appliedModules == 0) return emptySet<String>() to remoteManifest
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
            res.appliedPaths to remoteManifest
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warning("Remote artifact cache sync skipped for job ${assign.jobId}: ${t.message}")
            onProgress(JobPhase.SEEDING, "[Voirilean] Remote artifact cache sync skipped: ${t.message}\n", emptyList())
            emptySet<String>() to null
        }
    }

    private suspend fun publishVerifiedArtifacts(
        assign: WorkerFrame.CentralJobAssign,
        workDir: File,
        portableCompatKey: String,
        srcModuleShas: Map<String, String>,
        preScanned: Map<String, BuildArtifactLayout.LocalModuleScan>?,
        cachedRemoteManifest: VerifiedArtifactManifestDto?,
        artifactTransport: WorkerTransport,
        onProgress: suspend (phase: JobPhase, logChunk: String, stepUpdates: List<JobStepUpdate>) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        val publishStartMs = System.currentTimeMillis()
        suspend fun emitPublish(
            phase: JobPhase,
            log: String,
            status: String,
            detail: String,
            cur: Long? = null,
            tot: Long? = null,
            durMs: Long? = null,
        ) = onProgress(
            phase,
            log,
            listOf(JobStepUpdate("publish_cache", status, detail, cur, tot, if (cur != null) "blobs" else null, durMs)),
        )
        try {
            val scanned = preScanned ?: BuildArtifactLayout.scanBuildDir(File(workDir, ".lake/build"), srcModuleShas)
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
                val missingList = artifactTransport.filterMissingArtifactBlobs(assign.jobId, filesToUpload.keys.toList())
                    ?: error("Central rejected artifact blob preflight check")
                val missingSet = missingList.mapTo(hashSetOf()) { it.lowercase() }
                filesToUpload.filterKeys { it in missingSet }
            } else emptyMap()
            val skippedExisting = candidateCount - missingFilesToUpload.size
            val uploadBatches = ArtifactBatchCodec.chunkHashesBySize(missingFilesToUpload.entries.map { it.key to it.value.first })
            val totalRawBytes = missingFilesToUpload.values.sumOf { it.first }
            if (candidateCount > 0) {
                if (uploadBatches.isNotEmpty()) {
                    val rawSize = "${formatBytes(totalRawBytes)} raw"
                    emitPublish(
                        JobPhase.AXIOM_AUDIT,
                        "[Voirilean] Uploading verified build cache: ${missingFilesToUpload.size} new blob(s) ($rawSize, $skippedExisting already cached on central) in ${uploadBatches.size} ZIP batch(es)...\n",
                        "running", "$rawSize · 复用中枢 $skippedExisting 个 Blob · 共 ${uploadBatches.size} 批",
                        0L, missingFilesToUpload.size.toLong(),
                    )
                } else if (skippedExisting > 0) {
                    emitPublish(
                        JobPhase.AXIOM_AUDIT,
                        "[Voirilean] All $skippedExisting changed artifact blob(s) already cached on central; staging manifest...\n",
                        "passed", "全部 $skippedExisting 个 Blob 已命中中枢缓存",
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
                    val progressSize = "${formatBytes(uploadedRawBytes)}/${formatBytes(totalRawBytes)} raw"
                    emitPublish(
                        JobPhase.AXIOM_AUDIT,
                        "[Voirilean] Artifact upload progress: batch ${idx + 1}/${uploadBatches.size} ($uploadedBlobs/${missingFilesToUpload.size} blobs, $progressSize)\n",
                        "running", "第 ${idx + 1}/${uploadBatches.size} 批 · $progressSize",
                        uploadedBlobs.toLong(), missingFilesToUpload.size.toLong(),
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
            emitPublish(
                JobPhase.FINISHED,
                "[Voirilean] Published verified build cache delta: ${changedModules.size}/${scanned.size} changed module(s), ${missingFilesToUpload.size} new blob(s) uploaded ($skippedExisting reused)\n",
                "passed", "${changedModules.size}/${scanned.size} 个变化模块",
                durMs = (System.currentTimeMillis() - publishStartMs).coerceAtLeast(0L),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warning("Failed publishing verified build artifacts for job ${assign.jobId}: ${t.message}")
            runCatching {
                emitPublish(JobPhase.FINISHED, "[Voirilean] Warning: skipped verified artifact upload (${t.message})\n", "skipped", "跳过上传: ${t.message}", durMs = 0L)
            }
        }
    }

    private fun isProtectedBuildPath(relPath: String, moduleRoot: String): Boolean =
        relPath == "lean-toolchain" ||
            relPath == "lakefile.toml" ||
            relPath == "lakefile.lean" ||
            relPath == LeanImportsGenerator.umbrellaPath(moduleRoot) ||
            relPath == "test/${LeanImportsGenerator.AXIOM_AUDIT_MODULE}" ||
            relPath == LeanImportsGenerator.SPLIT_REDUCTION_AUDIT_PATH ||
            relPath.startsWith(LeanImportsGenerator.specsPrefix(moduleRoot)) ||
            relPath.startsWith("src/Targets/")

    private fun verifyProtectedFilesIntact(
        workDir: File,
        moduleRoot: String,
        manifest: Map<String, FileEntry>,
        expectedLakeManifestSha: String?,
        expectedTargetsUmbrellaSha: String? = null,
    ): String? {
        fun checkFileSha(relPath: String, expectedSha: String): String? {
            val file = runCatching { FileUtils.resolveSafePath(workDir, relPath) }.getOrElse {
                return "Protected build file path compromised after compilation: $relPath (${it.message})"
            }
            if (!file.isFile) return "Protected build file missing after compilation: $relPath"
            if (!FileUtils.sha256Hex(file.readBytes()).equals(expectedSha, ignoreCase = true)) {
                return "Protected build file modified during compilation: $relPath"
            }
            return null
        }
        for ((relPath, entry) in manifest) {
            if (!isProtectedBuildPath(relPath, moduleRoot)) continue
            checkFileSha(relPath, entry.sha256)?.let { return it }
        }
        if (expectedLakeManifestSha != null) checkFileSha("lake-manifest.json", expectedLakeManifestSha)?.let { return it }
        if (expectedTargetsUmbrellaSha != null) checkFileSha(LeanImportsGenerator.TARGETS_UMBRELLA_PATH, expectedTargetsUmbrellaSha)?.let { return it }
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

    private fun checkWorkspaceSources(assign: WorkerFrame.CentralJobAssign): List<String> {
        val generated = LeanImportsGenerator.generatedPaths(assign.moduleRoot)
        val leanTexts = linkedMapOf<String, String>()
        for ((relPath, entry) in assign.manifest.asSequence().filter { it.key !in generated } +
            assign.stagedTargets.asSequence() +
            assign.stagedStubs.asSequence()
        ) {
            if (!relPath.endsWith(".lean")) continue
            leanTexts[relPath] = blobCache.readBlob(entry.sha256).toString(Charsets.UTF_8)
        }
        val exemptPaths = assign.allowSorryPaths.toSet() + assign.stagedStubs.keys
        val scan = SourceChecks.scanTexts(leanTexts, assign.forbiddenTokens, exemptPaths)
        return scan.violations.map { v -> "${v.path}:${v.line}: forbidden '${v.token}'" }
    }
}
