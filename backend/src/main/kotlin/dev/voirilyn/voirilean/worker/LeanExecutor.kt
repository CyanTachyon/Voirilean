package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.*
import java.io.File

class LeanExecutor @JvmOverloads constructor(
    private val blobCache: BlobCache,
    private val buildSeedCache: BuildSeedCache,
    private val toolchainManager: ToolchainManager,
    private val artifactBlobCache: BlobCache = BlobCache(File(dataDir, "artifact-blobs")),
    private val projectDependencyCache: ProjectDependencyCache = ProjectDependencyCache(),
) {
    private val logger = VoirileanLogger.getLogger<LeanExecutor>()
    private val auditRegex = Regex("""Axiom audit passed:\s*(\d+)\s*declarations""")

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
        onPhaseAndLog: suspend (JobPhase, String) -> Unit,
        isCancelled: () -> Boolean,
        threadsProvider: () -> Int = { budget.threads },
        artifactTransport: WorkerTransport? = null,
        canPublishVerifiedArtifacts: Boolean = false,
    ): ExecutionOutcome {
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
            val envHealthErr = toolchainManager.ensureReadyEnvHealthy(assign.runtimeEnvHash)
            val wsLakefile = File(workDir, "lakefile.toml").takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }.orEmpty()
            val wsManifest = File(workDir, "lake-manifest.json").takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
            val wsMathlibErr = if (ToolchainManager.requiresMathlibCache(wsLakefile, wsManifest, workDir) &&
                !ToolchainManager.isMathlibCacheHealthy(workDir)
            ) {
                val msg = "Workspace Mathlib precompiled cache is missing or incomplete (.lake/packages/mathlib/.lake/build/lib/Mathlib.olean)"
                toolchainManager.invalidateEnv(assign.runtimeEnvHash, msg)
                msg
            } else {
                null
            }
            val brokenEnvReason = envHealthErr ?: wsMathlibErr
            if (brokenEnvReason != null) {
                val logMsg = "[Voirilean] Aborting local build to prevent from-source Mathlib recompilation: $brokenEnvReason. Invalidating worker runtime env and re-queueing job...\n"
                onPhaseAndLog(JobPhase.FINISHED, logMsg)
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

            // 3. Lexical source checks (Targets are never exempt from sorry/axiom checks)
            onPhaseAndLog(JobPhase.SOURCE_CHECK, "[Voirilean] Running source checks (project=${assign.projectId})...\n")
            val sourceErrors = checkWorkspaceSources(workDir, assign)
            if (sourceErrors.isNotEmpty()) {
                val msg = sourceErrors.joinToString("\n", postfix = "\n")
                onPhaseAndLog(JobPhase.FINISHED, msg)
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

            // 4. Resolve runtime executables & hydrate upstream project dependencies (topological order)
            val leanToolchain = toolchainManager.envVersion(assign.runtimeEnvHash)
                ?: error("Unknown leanToolchain for ready env ${assign.runtimeEnvHash.take(12)}")
            val execs = toolchainManager.resolveExecutables(assign.runtimeEnvHash, leanToolchain)
            val lakeExe = execs.lakeExe
            val leanExe = execs.leanExe

            if (assign.dependencies.isNotEmpty()) {
                onPhaseAndLog(
                    JobPhase.SEEDING,
                    "[Voirilean] Preparing ${assign.dependencies.size} upstream project dependency snapshot(s)...\n",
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
                        onPhaseAndLog = onPhaseAndLog,
                        isCancelled = isCancelled,
                    )
                    acquiredDeps.add(acq)
                    acquiredBySlug[dep.projectId.value] = acq
                }
                ProjectDependencyCache.linkDependenciesIntoWorkDir(workDir, acquiredDeps)
                val directSlugs = extractDirectDepSlugsFromLakefile(wsLakefile)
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
            onPhaseAndLog(JobPhase.SEEDING, "[Voirilean] Checking warm build seed...\n")
            val compatKey = buildSeedCache.compatibilityKey(assign.manifest, assign.runtimeEnvHash, assign.depsFingerprint)
            val portableCompatKey = BuildArtifactLayout.portableCompatibilityKey(assign.manifest, assign.runtimeEnvHash, assign.depsFingerprint)
            val inputs = assign.manifest
                .filterKeys(SourceStore::isLeanBuildPath)
                .mapValues { it.value.sha256 }
            val srcModuleShas = inputs.filterKeys(BuildArtifactLayout::isCompilableSrcModule)
            val seedRes = if (assign.forceClean) {
                onPhaseAndLog(JobPhase.SEEDING, "[Voirilean] Clean rebuild requested: skipping warm build seed & remote artifact pull\n")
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
                val seedDetail = if (seedRes.restored) {
                    "true (pool=${seedRes.pool}, matched=${seedRes.matchedModules}/${seedRes.seedModules} modules)"
                } else {
                    "false"
                }
                onPhaseAndLog(JobPhase.SEEDING, "[Voirilean] Build seed restored: $seedDetail\n")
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
                    onPhaseAndLog = onPhaseAndLog,
                    isCancelled = isCancelled,
                )
                cachedRemoteManifest = fetchedManifest
                if (synced) seeded = true
            }

            val moduleRoot = assign.moduleRoot
            val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
            val commands = mutableListOf<Pair<JobPhase, (Int) -> List<String>>>()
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
                        commands.add(JobPhase.COMPILING to { _ -> listOf(lakeExe, "build", moduleRoot) + stubMods })
                        commands.add(JobPhase.COMPILING to { t -> listOf(lakeExe, "env", "lean", "-j$t", target) })
                    } else {
                        commands.add(JobPhase.COMPILING to { t -> listOf(lakeExe, "lean", target, "--", "-j$t") })
                    }
                }
                JobKind.SPLIT_TYPECHECK, JobKind.TERMINAL_TYPECHECK -> {
                    commands.add(JobPhase.FULL_BUILD to { _ -> listOf(lakeExe, "build", moduleRoot) })
                    for (tp in assign.targetPaths) {
                        commands.add(JobPhase.COMPILING to { t -> listOf(lakeExe, "env", "lean", "-j$t", tp) })
                    }
                }
                JobKind.CHECK, JobKind.ACCEPTANCE, JobKind.REBUILD -> {
                    commands.add(JobPhase.FULL_BUILD to { _ -> listOf(lakeExe, "build", moduleRoot) })
                    val targetFiles = assign.manifest.keys
                        .filter { it.startsWith("src/Targets/") && it.endsWith(".lean") && File(workDir, it).isFile }
                        .sorted()
                    val targetMods = targetFiles.map { LeanImportsGenerator.toLeanModuleName("Targets", it, "src/Targets/") }
                    if (targetMods.isNotEmpty()) {
                        commands.add(JobPhase.COMPILING to { _ -> listOf(lakeExe, "build") + targetMods })
                    } else if (assign.targetPaths.isNotEmpty() && File(workDir, assign.targetPaths.first()).isFile) {
                        val firstTarget = assign.targetPaths.first()
                        commands.add(JobPhase.COMPILING to { t -> listOf(lakeExe, "env", "lean", "-j$t", firstTarget) })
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
                    commands.add(JobPhase.AXIOM_AUDIT to { t -> listOf(lakeExe, "env", "lean", "-j$t", freshAuditFile.canonicalPath) })
                }
            }

            val roBindDirs = buildList {
                execs.toolchainDir?.let { add(File(it)) }
                File(lakeExe).parentFile?.let { add(it) }
                File(leanExe).parentFile?.let { add(it) }
                val pkgEnvDir = toolchainManager.packagesEnvDir(assign.runtimeEnvHash)
                if (pkgEnvDir.isDirectory) add(pkgEnvDir)
                for (acq in acquiredDeps) add(acq.dir)
            }

            val commandsStartMs = System.currentTimeMillis()
            val prepareMs = (commandsStartMs - startMs).coerceAtLeast(0L)
            var buildAccumMs = 0L
            var hasBuild = false
            var auditAccumMs = 0L
            var hasAudit = false

            val auditOutput = StringBuilder()
            var lastExit = 0
            for ((phase, cmdBuilder) in commands) {
                if (isCancelled()) {
                    return ExecutionOutcome(
                        "CANCELLED", 143, 0, seeded, false,
                        System.currentTimeMillis() - startMs, "Cancelled",
                        prepareMs = prepareMs,
                        buildMs = if (hasBuild) buildAccumMs else null,
                        auditMs = if (hasAudit) auditAccumMs else null,
                    )
                }
                if (phase == JobPhase.AXIOM_AUDIT && auditEntry != null) {
                    // Materialize verified audit script bytes fresh into tmpDir right before execution,
                    // preventing any compile-time macro/metaprogram from tampering with the audit driver.
                    freshAuditFile.writeBytes(blobCache.readBlob(auditEntry.sha256))
                }
                val stepThreads = threadsProvider().coerceAtLeast(1)
                val rawCmd = cmdBuilder(stepThreads)
                val cmdStartMs = System.currentTimeMillis()
                onPhaseAndLog(phase, "\n+ ${rawCmd.joinToString(" ")} [LEAN_NUM_THREADS=$stepThreads]\n")
                val extraBins = buildList {
                    execs.toolchainDir?.let { add(File(it, "bin")) }
                    File(lakeExe).parentFile?.let { add(it) }
                    File(leanExe).parentFile?.let { add(it) }
                }
                    .filter { it.isDirectory }
                    .map { it.canonicalPath }
                    .distinct()
                val existingPath = System.getenv("PATH").orEmpty()
                val effectivePath = if (extraBins.isNotEmpty()) {
                    (extraBins + listOf(existingPath).filter { it.isNotBlank() }).joinToString(File.pathSeparator)
                } else existingPath
                val cmdEnv = linkedMapOf(
                    "TMPDIR" to tmpDir.absolutePath,
                    "TEMP" to tmpDir.absolutePath,
                    "TMP" to tmpDir.absolutePath,
                    "LEAN_NUM_THREADS" to stepThreads.toString(),
                    "PATH" to effectivePath,
                ).also { ToolchainManager.applyPlatformLeanEnv(it) }
                val (cmd, unitName) = cgroupGuard.wrapCommand(
                    jobId = assign.jobId,
                    budget = budget,
                    workDir = workDir,
                    tmpDir = tmpDir,
                    env = cmdEnv,
                    command = rawCmd,
                    roBindDirs = roBindDirs,
                )
                val remainingMs = (budget.maxSeconds * 1000L - (System.currentTimeMillis() - startMs)).coerceAtLeast(1000L)
                val buf = StringBuilder()
                var lastFlush = System.currentTimeMillis()
                val procResult = ProcessRunner.runStreaming(
                    command = cmd,
                    workDir = workDir,
                    env = cmdEnv,
                    removeEnv = listOf("ELAN_HOME"),
                    timeoutMs = remainingMs,
                    isCancelled = isCancelled,
                    systemdUnit = unitName,
                    tailLimitChars = 0,
                ) { line ->
                    buf.append(line).append('\n')
                    if (phase == JobPhase.AXIOM_AUDIT && auditOutput.length < 1_048_576) {
                        auditOutput.append(line).append('\n')
                    }
                    val now = System.currentTimeMillis()
                    if (buf.length >= 2048 || now - lastFlush >= 1000) {
                        val chunk = buf.toString()
                        buf.clear()
                        lastFlush = now
                        onPhaseAndLog(phase, chunk)
                    }
                }
                if (buf.isNotEmpty()) {
                    onPhaseAndLog(phase, buf.toString())
                }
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
                when (phase) {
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
                lastExit = procResult.exitCode
                if (lastExit != 0) break
                if (phase == JobPhase.FULL_BUILD || phase == JobPhase.COMPILING) {
                    val tamperErr = verifyProtectedFilesIntact(workDir, assign.moduleRoot, assign.manifest, expectedLakeManifestSha)
                    if (tamperErr != null) {
                        onPhaseAndLog(JobPhase.FINISHED, "\n[Security Error] $tamperErr\n")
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
                onPhaseAndLog(JobPhase.COMPILING, "\n[Voirilean] Phase 2: Typechecking ${assign.stagedTargets.size} staged target(s) (${assign.stagedStubs.size} temporary stub(s))...\n")
                for ((stubPath, stubEntry) in assign.stagedStubs) {
                    if (!stubPath.startsWith(implPfx) || !stubPath.endsWith(".lean") || stubPath in assign.manifest) {
                        val err = "Unsafe or conflicting temporary stub path in Phase 2: $stubPath"
                        onPhaseAndLog(JobPhase.FINISHED, "\n[Security Error] $err\n")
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
                val phase2Commands = mutableListOf<List<String>>()
                val stubMods = assign.stagedStubs.keys.sorted()
                    .map { LeanImportsGenerator.toLeanModuleName("$moduleRoot.Impl", it, implPfx) }
                if (stubMods.isNotEmpty()) {
                    phase2Commands.add(listOf(lakeExe, "build") + stubMods)
                }
                for (tp in assign.stagedTargets.keys.sorted()) {
                    phase2Commands.add(listOf(lakeExe, "env", "lean", "-j${budget.threads}", tp))
                }
                val extraBins2 = buildList {
                    execs.toolchainDir?.let { add(File(it, "bin")) }
                    File(lakeExe).parentFile?.let { add(it) }
                    File(leanExe).parentFile?.let { add(it) }
                }.filter { it.isDirectory }.map { it.canonicalPath }.distinct()
                val existingPath2 = System.getenv("PATH").orEmpty()
                val effectivePath2 = if (extraBins2.isNotEmpty()) {
                    (extraBins2 + listOf(existingPath2).filter { it.isNotBlank() }).joinToString(File.pathSeparator)
                } else existingPath2
                val cmdEnv2 = linkedMapOf(
                    "TMPDIR" to tmpDir.absolutePath,
                    "TEMP" to tmpDir.absolutePath,
                    "TMP" to tmpDir.absolutePath,
                    "LEAN_NUM_THREADS" to budget.threads.toString(),
                    "PATH" to effectivePath2,
                ).also { ToolchainManager.applyPlatformLeanEnv(it) }
                for (rawCmd in phase2Commands) {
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
                    onPhaseAndLog(JobPhase.COMPILING, "\n+ ${rawCmd.joinToString(" ")}\n")
                    val (cmd, unitName) = cgroupGuard.wrapCommand(
                        jobId = assign.jobId,
                        budget = budget,
                        workDir = workDir,
                        tmpDir = tmpDir,
                        env = cmdEnv2,
                        command = rawCmd,
                        roBindDirs = roBindDirs,
                    )
                    val remainingMs = (budget.maxSeconds * 1000L - (System.currentTimeMillis() - startMs)).coerceAtLeast(1000L)
                    val buf = StringBuilder()
                    var lastFlush = System.currentTimeMillis()
                    val procResult = ProcessRunner.runStreaming(
                        command = cmd,
                        workDir = workDir,
                        env = cmdEnv2,
                        removeEnv = listOf("ELAN_HOME"),
                        timeoutMs = remainingMs,
                        isCancelled = isCancelled,
                        systemdUnit = unitName,
                        tailLimitChars = 0,
                    ) { line ->
                        buf.append(line).append('\n')
                        val now = System.currentTimeMillis()
                        if (buf.length >= 2048 || now - lastFlush >= 1000) {
                            val chunk = buf.toString()
                            buf.clear()
                            lastFlush = now
                            onPhaseAndLog(JobPhase.COMPILING, chunk)
                        }
                    }
                    if (buf.isNotEmpty()) onPhaseAndLog(JobPhase.COMPILING, buf.toString())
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
                    onPhaseAndLog = onPhaseAndLog,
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
            runCatching { onPhaseAndLog(JobPhase.FINISHED, "\n[Worker Error] ${t.message}\n") }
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
        onPhaseAndLog: suspend (JobPhase, String) -> Unit,
        isCancelled: () -> Boolean,
    ): Pair<Boolean, VerifiedArtifactManifestDto?> {
        return try {
            val remoteManifest = artifactTransport.fetchArtifactManifest(assign.jobId)
                ?: return false to null
            if (remoteManifest.portableCompatKey != portableCompatKey) return false to null

            val buildDir = File(workDir, ".lake/build").apply { mkdirs() }
            val bundlesToApply = mutableListOf<ModuleArtifactBundle>()
            for ((srcPath, expectedSrcSha) in srcModuleShas) {
                val bundle = remoteManifest.modules[srcPath] ?: continue
                if (!bundle.sourceSha256.equals(expectedSrcSha, ignoreCase = true)) continue
                if (!BuildArtifactLayout.isBundleComplete(srcPath, bundle.files)) continue
                if (BuildArtifactLayout.computeBundleHash(bundle.sourceSha256, bundle.files) != bundle.bundleHash) continue
                if (BuildArtifactLayout.isBundleAlreadyMaterialized(buildDir, bundle)) continue
                bundlesToApply.add(bundle)
            }
            if (bundlesToApply.isEmpty()) return false to remoteManifest

            val missingMap = linkedMapOf<String, Long>()
            for (bundle in bundlesToApply) {
                for (ref in bundle.files) {
                    val sha = ref.sha256.lowercase()
                    if (!artifactBlobCache.hasBlob(sha)) {
                        missingMap[sha] = ref.size
                    }
                }
            }
            var fetchedBytes = 0L
            var downloadedBlobs = 0
            var lastSyncProgressMs = System.currentTimeMillis()
            val batches = ArtifactBatchCodec.chunkHashesBySize(
                missingMap.entries.map { it.key to it.value }
            )
            for ((idx, batchShas) in batches.withIndex()) {
                if (isCancelled()) throw CancellationException("Cancelled")
                val fetched = artifactTransport.fetchArtifactBlobs(assign.jobId, batchShas)
                    ?: error("Central rejected artifact blob batch")
                val fetchedShas = hashSetOf<String>()
                for ((sha, bytes) in fetched) {
                    artifactBlobCache.putVerified(sha, bytes)
                    fetchedShas.add(sha.lowercase())
                    fetchedBytes += bytes.size.toLong()
                }
                require(fetchedShas == batchShas.toSet()) {
                    "Incomplete artifact blob batch from central (expected=${batchShas.size}, got=${fetchedShas.size})"
                }
                downloadedBlobs += fetched.size
                val nowMs = System.currentTimeMillis()
                if (batches.isNotEmpty() && (idx == batches.lastIndex || nowMs - lastSyncProgressMs >= 2000L)) {
                    lastSyncProgressMs = nowMs
                    onPhaseAndLog(
                        JobPhase.SEEDING,
                        "[Voirilean] Artifact cache sync progress: batch ${idx + 1}/${batches.size} " +
                            "($downloadedBlobs/${missingMap.size} blobs, ${"%.1f".format(fetchedBytes / 1_048_576.0)} MiB)\n",
                    )
                }
            }
            for (bundle in bundlesToApply) {
                if (isCancelled()) throw CancellationException("Cancelled")
                try {
                    BuildArtifactLayout.cleanModuleArtifactsInBuildDir(buildDir, bundle.srcPath)
                    for (ref in bundle.files) {
                        val dst = FileUtils.resolveSafePath(buildDir, ref.relBuildPath)
                        dst.parentFile?.mkdirs()
                        dst.writeBytes(artifactBlobCache.readBlob(ref.sha256))
                    }
                } catch (e: Throwable) {
                    BuildArtifactLayout.cleanModuleArtifactsInBuildDir(buildDir, bundle.srcPath)
                    throw e
                }
            }
            onPhaseAndLog(
                JobPhase.SEEDING,
                "[Voirilean] Incremental artifact sync: applied ${bundlesToApply.size} module(s) from central verified cache " +
                    "(downloaded ${missingMap.size} blob(s), $fetchedBytes B; gap=$gapModules >= $minGap)\n"
            )
            runCatching { artifactBlobCache.pruneIfNeeded() }
            true to remoteManifest
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warning("Remote artifact cache sync skipped for job ${assign.jobId}: ${t.message}")
            onPhaseAndLog(JobPhase.SEEDING, "[Voirilean] Remote artifact cache sync skipped: ${t.message}\n")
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
        onPhaseAndLog: suspend (JobPhase, String) -> Unit,
        isCancelled: () -> Boolean,
    ) {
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
                    onPhaseAndLog(
                        JobPhase.AXIOM_AUDIT,
                        "[Voirilean] Uploading verified build cache: ${missingFilesToUpload.size} new blob(s) " +
                            "(${"%.1f".format(totalRawBytes / 1_048_576.0)} MiB raw, $skippedExisting already cached on central) " +
                            "in ${uploadBatches.size} gzip batch(es)...\n"
                    )
                } else if (skippedExisting > 0) {
                    onPhaseAndLog(
                        JobPhase.AXIOM_AUDIT,
                        "[Voirilean] All $skippedExisting changed artifact blob(s) already cached on central; staging manifest...\n"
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
                    onPhaseAndLog(
                        JobPhase.AXIOM_AUDIT,
                        "[Voirilean] Artifact upload progress: batch ${idx + 1}/${uploadBatches.size} " +
                            "($uploadedBlobs/${missingFilesToUpload.size} blobs, " +
                            "${"%.1f".format(uploadedRawBytes / 1_048_576.0)}/${"%.1f".format(totalRawBytes / 1_048_576.0)} MiB raw)\n"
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
            onPhaseAndLog(
                JobPhase.FINISHED,
                "[Voirilean] Published verified build cache delta: ${changedModules.size}/${scanned.size} changed module(s), " +
                    "${missingFilesToUpload.size} new blob(s) uploaded ($skippedExisting reused)\n"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warning("Failed publishing verified build artifacts for job ${assign.jobId}: ${t.message}")
            runCatching {
                onPhaseAndLog(JobPhase.FINISHED, "[Voirilean] Warning: skipped verified artifact upload (${t.message})\n")
            }
        }
    }

    private fun extractDirectDepSlugsFromLakefile(lakefileToml: String): Set<String> {
        val pathRegex = Regex("""^path\s*=\s*(?:"([^"]+)"|'([^']+)')\s*$""")
        val out = linkedSetOf<String>()
        for ((header, lines) in SourceStore.parseTomlTables(lakefileToml)) {
            if (header != "[[require]]" && header != "[require]") continue
            for (line in lines) {
                val m = pathRegex.matchEntire(line) ?: continue
                val p = (m.groupValues[1].ifBlank { m.groupValues[2] }).trim().removePrefix("./")
                val prefix = "${LeanImportsGenerator.INTERNAL_DEPS_DIR}/"
                if (p.startsWith(prefix)) {
                    val slug = p.removePrefix(prefix).trimEnd('/')
                    if (slug.isNotEmpty() && '/' !in slug) out.add(slug)
                }
            }
        }
        return out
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
