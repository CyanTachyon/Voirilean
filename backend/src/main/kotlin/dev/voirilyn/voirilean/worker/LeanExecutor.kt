package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.TimeUnit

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
        val auditPassed: Boolean,
        val auditedDeclarations: Int,
        val buildSeedUsed: Boolean,
        val oomKilled: Boolean,
        val retryable: Boolean,
        val durationMs: Long,
        val reason: String?,
        val prepareMs: Long? = null,
        val buildMs: Long? = null,
        val auditMs: Long? = null,
    )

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
        val logFile = File(jobDir, "output.log")

        try {
            // 1. Materialize work tree from BlobCache
            FileUtils.deleteRecursivelySafe(workDir)
            workDir.mkdirs()
            for ((relPath, entry) in assign.manifest) {
                val dst = FileUtils.resolveSafePath(workDir, relPath)
                dst.parentFile?.mkdirs()
                dst.writeBytes(blobCache.readBlob(entry.sha256))
            }

            // 2. Link/copy isolated Lake packages for this project's runtimeLockSha256
            toolchainManager.linkOrCopyPackages(assign.runtimeLockSha256, workDir)

            // 3. Lexical source checks (Targets are never exempt from sorry/axiom checks)
            onPhaseAndLog(JobPhase.SOURCE_CHECK, "[Voirilean] Running source checks (project=${assign.projectId})...\n")
            val sourceErrors = checkWorkspaceSources(workDir, assign)
            if (sourceErrors.isNotEmpty()) {
                val msg = sourceErrors.joinToString("\n", postfix = "\n")
                onPhaseAndLog(JobPhase.FINISHED, msg)
                return ExecutionOutcome(
                    state = "FAILED",
                    exitCode = 1,
                    auditPassed = false,
                    auditedDeclarations = 0,
                    buildSeedUsed = false,
                    oomKilled = false,
                    retryable = false,
                    durationMs = System.currentTimeMillis() - startMs,
                    reason = sourceErrors.first(),
                )
            }

            if (assign.kind == "SOURCE") {
                onPhaseAndLog(JobPhase.FINISHED, "[Voirilean] Source checks passed.\n")
                return ExecutionOutcome(
                    state = "PASSED",
                    exitCode = 0,
                    auditPassed = true,
                    auditedDeclarations = 0,
                    buildSeedUsed = false,
                    oomKilled = false,
                    retryable = false,
                    durationMs = System.currentTimeMillis() - startMs,
                    reason = null,
                )
            }

            // 4. Restore warm build seed
            onPhaseAndLog(JobPhase.SEEDING, "[Voirilean] Checking warm build seed...\n")
            val compatKey = buildSeedCache.compatibilityKey(workDir, assign.runtimeLockSha256)
            val inputs = assign.manifest.mapValues { it.value.sha256 }
            val seeded = buildSeedCache.restoreSeed(
                workDir = workDir,
                verifiedOnly = assign.category == JobCategory.ACCEPTANCE,
                compatKey = compatKey,
                inputs = inputs,
            )
            onPhaseAndLog(JobPhase.SEEDING, "[Voirilean] Build seed restored: $seeded\n")

            // 5. Resolve runtime executables from ToolchainManager
            val execs = toolchainManager.resolveExecutables(assign.runtimeLockSha256, assign.leanToolchain)
            val lakeExe = execs.lakeExe
            val leanExe = execs.leanExe

            val commands = mutableListOf<Pair<JobPhase, List<String>>>()
            when (assign.kind) {
                "LEAN" -> {
                    val target = assign.targetPath ?: error("Missing targetPath for LEAN job")
                    commands.add(JobPhase.COMPILING to listOf(lakeExe, "lean", target, "--", "-j${budget.threads}"))
                }
                "SPLIT_TYPECHECK" -> {
                    commands.add(JobPhase.FULL_BUILD to listOf(lakeExe, "build", "Main"))
                    val targets = assign.targetPath
                        ?.split(',')
                        ?.map { it.trim() }
                        ?.filter { it.isNotBlank() }
                        .orEmpty()
                    for (tp in targets) {
                        commands.add(JobPhase.COMPILING to listOf(lakeExe, "env", "lean", "-j${budget.threads}", tp))
                    }
                }
                "CHECK", "ACCEPTANCE_FULL" -> {
                    commands.add(JobPhase.FULL_BUILD to listOf(lakeExe, "build", "Main"))
                    val targetFiles = assign.manifest.keys
                        .filter { it.startsWith("src/Targets/") && it.endsWith(".lean") && File(workDir, it).isFile }
                        .sorted()
                    val targetMods = targetFiles.map { LeanImportsGenerator.toLeanModuleName("Targets", it, "src/Targets/") }
                    if (targetMods.isNotEmpty()) {
                        commands.add(JobPhase.COMPILING to (listOf(lakeExe, "build") + targetMods))
                    } else if (!assign.targetPath.isNullOrBlank() && File(workDir, assign.targetPath).isFile) {
                        commands.add(JobPhase.COMPILING to listOf(lakeExe, "env", "lean", "-j${budget.threads}", assign.targetPath))
                    }
                    val auditPath = "test/${LeanImportsGenerator.AXIOM_AUDIT_MODULE}"
                    if (!File(workDir, auditPath).isFile) {
                        return ExecutionOutcome(
                            state = "FAILED",
                            exitCode = 1,
                            auditPassed = false,
                            auditedDeclarations = 0,
                            buildSeedUsed = seeded,
                            oomKilled = false,
                            retryable = false,
                            durationMs = System.currentTimeMillis() - startMs,
                            reason = "Missing mandatory explicit axiom audit file: $auditPath",
                            prepareMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                        )
                    }
                    commands.add(JobPhase.AXIOM_AUDIT to listOf(lakeExe, "env", "lean", "-j${budget.threads}", auditPath))
                }
                else -> error("Unsupported job kind: ${assign.kind}")
            }

            val commandsStartMs = System.currentTimeMillis()
            val prepareMs = (commandsStartMs - startMs).coerceAtLeast(0L)
            var buildAccumMs = 0L
            var hasBuild = false
            var auditAccumMs = 0L
            var hasAudit = false

            val auditOutput = StringBuilder()
            var lastExit = 0
            logFile.bufferedWriter(Charsets.UTF_8).use { logWriter ->
                for ((phase, rawCmd) in commands) {
                    if (isCancelled()) {
                        return ExecutionOutcome(
                            "CANCELLED", 143, false, 0, seeded, false, false,
                            System.currentTimeMillis() - startMs, "Cancelled",
                            prepareMs = prepareMs,
                            buildMs = if (hasBuild) buildAccumMs else null,
                            auditMs = if (hasAudit) auditAccumMs else null,
                        )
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
                        "LEAN_NUM_THREADS" to budget.threads.toString(),
                        "PATH" to effectivePath,
                    )
                    val (cmd, unitName) = cgroupGuard.wrapCommand(assign.jobId, budget, workDir, tmpDir, cmdEnv, rawCmd)
                    val pb = ProcessBuilder(cmd).directory(workDir).redirectErrorStream(true)
                    pb.environment().putAll(cmdEnv)
                    pb.environment().remove("ELAN_HOME")

                    val proc = pb.start()
                    var timedOut = false
                    var cancelled = false
                    try {
                        coroutineScope {
                            val readerJob = launch(Dispatchers.IO) {
                                proc.inputStream.bufferedReader().use { br ->
                                    val buf = StringBuilder()
                                    var lastFlush = System.currentTimeMillis()
                                    while (true) {
                                        val line = br.readLine() ?: break
                                        buf.append(line).append('\n')
                                        if (phase == JobPhase.AXIOM_AUDIT && auditOutput.length < 1_048_576) {
                                            auditOutput.append(line).append('\n')
                                        }
                                        logWriter.write(line)
                                        logWriter.newLine()
                                        val now = System.currentTimeMillis()
                                        if (buf.length >= 2048 || now - lastFlush >= 1000) {
                                            logWriter.flush()
                                            val chunk = buf.toString()
                                            buf.clear()
                                            lastFlush = now
                                            onPhaseAndLog(phase, chunk)
                                        }
                                    }
                                    logWriter.flush()
                                    if (buf.isNotEmpty()) {
                                        onPhaseAndLog(phase, buf.toString())
                                    }
                                }
                            }

                            while (!proc.waitFor(500, TimeUnit.MILLISECONDS)) {
                                if (isCancelled()) {
                                    cancelled = true
                                    readerJob.cancel()
                                    break
                                }
                                if (System.currentTimeMillis() - startMs > budget.maxSeconds * 1000L) {
                                    timedOut = true
                                    readerJob.cancel()
                                    break
                                }
                            }
                            if (!cancelled && !timedOut) {
                                readerJob.join()
                            }
                        }
                    } finally {
                        if (proc.isAlive) {
                            runCatching { proc.descendants().forEach { runCatching { it.destroyForcibly() } } }
                            runCatching { proc.destroyForcibly() }
                        }
                        if (unitName != null && (cancelled || timedOut || proc.isAlive)) {
                            runCatching {
                                ProcessBuilder("systemctl", "--user", "stop", unitName)
                                    .redirectErrorStream(true)
                                    .start()
                                    .waitFor(5, TimeUnit.SECONDS)
                            }
                        }
                    }
                    if (cancelled) {
                        return ExecutionOutcome(
                            "CANCELLED", 143, false, 0, seeded, false, false,
                            System.currentTimeMillis() - startMs, "Cancelled",
                            prepareMs = prepareMs,
                            buildMs = if (hasBuild) buildAccumMs else null,
                            auditMs = if (hasAudit) auditAccumMs else null,
                        )
                    }
                    if (timedOut) {
                        return ExecutionOutcome(
                            "RESOURCE_FAILED", 124, false, 0, seeded, false, false,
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
                    lastExit = proc.exitValue()
                    if (lastExit != 0) break
                }
            }

            if (lastExit != 0) {
                val isOom = lastExit == 137
                return ExecutionOutcome(
                    state = if (isOom) "RESOURCE_FAILED" else "FAILED",
                    exitCode = lastExit,
                    auditPassed = false,
                    auditedDeclarations = 0,
                    buildSeedUsed = seeded,
                    oomKilled = isOom,
                    retryable = isOom,
                    durationMs = System.currentTimeMillis() - startMs,
                    reason = if (isOom) "Lean/Lake terminated by OOM (exit 137)" else "Lean/Lake exited with code $lastExit",
                    prepareMs = prepareMs,
                    buildMs = if (hasBuild) buildAccumMs else null,
                    auditMs = if (hasAudit) auditAccumMs else null,
                )
            }

            var auditPassed = assign.kind == "LEAN" || assign.kind == "SPLIT_TYPECHECK"
            var declCount = 0
            if (assign.kind != "LEAN" && assign.kind != "SPLIT_TYPECHECK") {
                val match = auditRegex.find(auditOutput.toString())
                if (match != null) {
                    declCount = match.groupValues[1].toIntOrNull() ?: 0
                    auditPassed = declCount > 0
                }
            }

            val finalPassed = lastExit == 0 && (assign.category != JobCategory.ACCEPTANCE || auditPassed)
            if (finalPassed && assign.kind != "SPLIT_TYPECHECK") {
                buildSeedCache.saveSeed(
                    workDir = workDir,
                    verified = assign.category == JobCategory.ACCEPTANCE,
                    compatKey = compatKey,
                    treeHash = assign.sourceTreeHash,
                    inputs = inputs,
                )
            }

            return ExecutionOutcome(
                state = if (finalPassed) "PASSED" else "FAILED",
                exitCode = lastExit,
                auditPassed = auditPassed,
                auditedDeclarations = declCount,
                buildSeedUsed = seeded,
                oomKilled = false,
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
                auditPassed = false,
                auditedDeclarations = 0,
                buildSeedUsed = false,
                oomKilled = false,
                retryable = true,
                durationMs = System.currentTimeMillis() - startMs,
                reason = t.message,
            )
        } finally {
            runCatching { FileUtils.deleteRecursivelySafe(jobDir) }
        }
    }

    private fun checkWorkspaceSources(workDir: File, assign: WorkerFrame.CentralJobAssign): List<String> {
        val leanTexts = linkedMapOf<String, String>()
        for ((relPath, _) in assign.manifest) {
            if (!relPath.endsWith(".lean")) continue
            if (relPath == "test/Test/AxiomAudit.lean") continue
            val file = File(workDir, relPath)
            if (file.isFile) {
                leanTexts[relPath] = file.readText()
            }
        }
        val scan = SourceChecks.scanTexts(leanTexts, assign.forbiddenTokens, assign.allowSorryPaths.toSet())
        return scan.violations.map { v -> "${v.path}:${v.line}: forbidden '${v.token}'" }
    }
}
