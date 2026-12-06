package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.*
import java.io.File

class LeanExecutor(
    private val blobCache: BlobCache,
    private val buildSeedCache: BuildSeedCache,
    private val toolchainManager: ToolchainManager,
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
    ): ExecutionOutcome {
        val startMs = System.currentTimeMillis()
        val jobDir = File(dataDir, "executor-jobs/${assign.jobId}").apply { mkdirs() }
        val workDir = File(jobDir, "work")
        val tmpDir = File(jobDir, "tmp").apply { mkdirs() }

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

            // 4. Restore warm build seed
            onPhaseAndLog(JobPhase.SEEDING, "[Voirilean] Checking warm build seed...\n")
            val compatKey = buildSeedCache.compatibilityKey(assign.manifest, assign.runtimeEnvHash)
            val inputs = assign.manifest
                .filterKeys(SourceStore::isLeanBuildPath)
                .mapValues { it.value.sha256 }
            val seeded = buildSeedCache.restoreSeed(
                workDir = workDir,
                verifiedOnly = assign.kind == JobKind.ACCEPTANCE,
                compatKey = compatKey,
                inputs = inputs,
            )
            onPhaseAndLog(JobPhase.SEEDING, "[Voirilean] Build seed restored: $seeded\n")

            // 5. Resolve runtime executables from ToolchainManager
            val leanToolchain = toolchainManager.envVersion(assign.runtimeEnvHash)
                ?: error("Unknown leanToolchain for ready env ${assign.runtimeEnvHash.take(12)}")
            val execs = toolchainManager.resolveExecutables(assign.runtimeEnvHash, leanToolchain)
            val lakeExe = execs.lakeExe
            val leanExe = execs.leanExe

            val commands = mutableListOf<Pair<JobPhase, List<String>>>()
            val auditPath = "test/${LeanImportsGenerator.AXIOM_AUDIT_MODULE}"
            val auditEntry = assign.manifest[auditPath]
            val freshAuditFile = File(tmpDir, "VoirileanAxiomAudit.lean")
            when (assign.kind) {
                JobKind.LEAN -> {
                    val target = assign.targetPaths.firstOrNull() ?: error("Missing targetPath for LEAN job")
                    commands.add(JobPhase.COMPILING to listOf(lakeExe, "lean", target, "--", "-j${budget.threads}"))
                }
                JobKind.SPLIT_TYPECHECK, JobKind.TERMINAL_TYPECHECK -> {
                    commands.add(JobPhase.FULL_BUILD to listOf(lakeExe, "build", "Main"))
                    for (tp in assign.targetPaths) {
                        commands.add(JobPhase.COMPILING to listOf(lakeExe, "env", "lean", "-j${budget.threads}", tp))
                    }
                }
                JobKind.CHECK, JobKind.ACCEPTANCE -> {
                    commands.add(JobPhase.FULL_BUILD to listOf(lakeExe, "build", "Main"))
                    val targetFiles = assign.manifest.keys
                        .filter { it.startsWith("src/Targets/") && it.endsWith(".lean") && File(workDir, it).isFile }
                        .sorted()
                    val targetMods = targetFiles.map { LeanImportsGenerator.toLeanModuleName("Targets", it, "src/Targets/") }
                    if (targetMods.isNotEmpty()) {
                        commands.add(JobPhase.COMPILING to (listOf(lakeExe, "build") + targetMods))
                    } else if (assign.targetPaths.isNotEmpty() && File(workDir, assign.targetPaths.first()).isFile) {
                        commands.add(JobPhase.COMPILING to listOf(lakeExe, "env", "lean", "-j${budget.threads}", assign.targetPaths.first()))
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
                    commands.add(JobPhase.AXIOM_AUDIT to listOf(lakeExe, "env", "lean", "-j${budget.threads}", freshAuditFile.canonicalPath))
                }
            }

            val roBindDirs = buildList {
                execs.toolchainDir?.let { add(File(it)) }
                File(lakeExe).parentFile?.let { add(it) }
                File(leanExe).parentFile?.let { add(it) }
                val pkgEnvDir = toolchainManager.packagesEnvDir(assign.runtimeEnvHash)
                if (pkgEnvDir.isDirectory) add(pkgEnvDir)
            }

            val commandsStartMs = System.currentTimeMillis()
            val prepareMs = (commandsStartMs - startMs).coerceAtLeast(0L)
            var buildAccumMs = 0L
            var hasBuild = false
            var auditAccumMs = 0L
            var hasAudit = false

            val auditOutput = StringBuilder()
            var lastExit = 0
            for ((phase, rawCmd) in commands) {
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
                val cmdStartMs = System.currentTimeMillis()
                onPhaseAndLog(phase, "\n+ ${rawCmd.joinToString(" ")}\n")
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
                    "LEAN_NUM_THREADS" to budget.threads.toString(),
                    "PATH" to effectivePath,
                )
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
                    val tamperErr = verifyProtectedFilesIntact(workDir, assign.manifest)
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
            if (assign.kind == JobKind.CHECK || assign.kind == JobKind.ACCEPTANCE) {
                val match = auditRegex.find(auditOutput.toString())
                if (match != null) {
                    declCount = match.groupValues[1].toIntOrNull() ?: 0
                    auditOk = declCount > 0
                }
            }

            val finalPassed = lastExit == 0 && auditOk
            if (finalPassed && !assign.kind.isTypecheck()) {
                buildSeedCache.saveSeed(
                    workDir = workDir,
                    verified = assign.kind == JobKind.ACCEPTANCE,
                    compatKey = compatKey,
                    inputs = inputs,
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
            runCatching { FileUtils.deleteRecursivelySafe(jobDir) }
        }
    }

    private fun isProtectedBuildPath(relPath: String): Boolean =
        relPath == "lean-toolchain" ||
            relPath == "lakefile.toml" ||
            relPath == "lakefile.lean" ||
            relPath == "lake-manifest.json" ||
            relPath == "src/Main.lean" ||
            relPath == "test/${LeanImportsGenerator.AXIOM_AUDIT_MODULE}" ||
            relPath.startsWith("src/Specs/") ||
            relPath.startsWith("src/Targets/")

    private fun verifyProtectedFilesIntact(workDir: File, manifest: Map<String, FileEntry>): String? {
        for ((relPath, entry) in manifest) {
            if (!isProtectedBuildPath(relPath)) continue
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
        val expectedSpecsAndTargets = manifest.keys.filter { it.startsWith("src/Specs/") || it.startsWith("src/Targets/") }.toSet()
        for (dirRel in listOf("src/Specs", "src/Targets")) {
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
        val leanTexts = linkedMapOf<String, String>()
        for ((relPath, _) in assign.manifest) {
            if (!relPath.endsWith(".lean")) continue
            if (relPath in LeanImportsGenerator.GENERATED_PATHS) continue
            val file = File(workDir, relPath)
            if (file.isFile) {
                leanTexts[relPath] = file.readText()
            }
        }
        val scan = SourceChecks.scanTexts(leanTexts, assign.forbiddenTokens, assign.allowSorryPaths.toSet())
        return scan.violations.map { v -> "${v.path}:${v.line}: forbidden '${v.token}'" }
    }
}
