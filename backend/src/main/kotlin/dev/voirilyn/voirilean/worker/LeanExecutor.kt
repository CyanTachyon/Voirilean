package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.jobs.SourceChecks
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.*
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class LeanExecutor(
    private val blobCache: BlobCache,
    private val buildSeedCache: BuildSeedCache,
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
    )

    suspend fun execute(
        assign: WorkerFrame.CentralJobAssign,
        budget: CgroupGuard.SlotBudget,
        cgroupGuard: CgroupGuard,
        onPhaseAndLog: suspend (JobPhase, String) -> Unit,
        isCancelled: () -> Boolean,
    ): ExecutionOutcome {
        val startMs = System.currentTimeMillis()
        val jobDir = File(dataDir, "jobs/${assign.jobId}").apply { mkdirs() }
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

            // 2. Link shared read-only .lake/packages if configured
            val sharedPackages = File(runtimeConfig.packagesDir).let {
                if (it.isAbsolute) it else File(dev.voirilyn.voirilean.workDir, runtimeConfig.packagesDir)
            }
            if (sharedPackages.isDirectory) {
                val lakeDir = File(workDir, ".lake").apply { mkdirs() }
                val pkgLink = File(lakeDir, "packages").toPath()
                if (!Files.exists(pkgLink)) {
                    runCatching { Files.createSymbolicLink(pkgLink, sharedPackages.toPath().toAbsolutePath()) }
                }
            }

            // 3. Lexical & reachability source checks
            onPhaseAndLog(JobPhase.SOURCE_CHECK, "[Voirilean] Running source checks...\n")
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

            // 5. Build commands
            val lakeExe = resolveExecutable(runtimeConfig.lakePath)
            val leanExe = resolveExecutable(runtimeConfig.leanPath)
            val commands = mutableListOf<Pair<JobPhase, List<String>>>()
            when (assign.kind) {
                "LEAN" -> {
                    val target = assign.targetPath ?: error("Missing targetPath for LEAN job")
                    commands.add(JobPhase.COMPILING to listOf(lakeExe, "lean", target, "--", "-j${budget.threads}"))
                }
                "CHECK", "ACCEPTANCE_FULL" -> {
                    val libs = assign.libraries.ifEmpty { listOf("DeformationQuantization") }
                    commands.add(JobPhase.FULL_BUILD to (listOf(lakeExe, "build") + libs))
                    if (assign.axiomAuditModule.isNotBlank() && File(workDir, assign.axiomAuditModule).isFile) {
                        commands.add(JobPhase.AXIOM_AUDIT to listOf(lakeExe, "env", "lean", "-j${budget.threads}", assign.axiomAuditModule))
                    }
                }
                else -> error("Unsupported job kind: ${assign.kind}")
            }

            val fullOutput = StringBuilder()
            var lastExit = 0
            for ((phase, rawCmd) in commands) {
                if (isCancelled()) {
                    return ExecutionOutcome("CANCELLED", 143, false, 0, seeded, false, false, System.currentTimeMillis() - startMs, "Cancelled")
                }
                onPhaseAndLog(phase, "\n+ ${rawCmd.joinToString(" ")}\n")
                val (cmd, _) = cgroupGuard.wrapCommand(assign.jobId, budget, rawCmd)
                val pb = ProcessBuilder(cmd).directory(workDir).redirectErrorStream(true)
                pb.environment()["TMPDIR"] = tmpDir.absolutePath
                pb.environment()["LEAN_NUM_THREADS"] = budget.threads.toString()
                pb.environment().remove("ELAN_HOME")
                val extraBins = listOfNotNull(File(lakeExe).parentFile, File(leanExe).parentFile)
                    .filter { it.isDirectory }
                    .map { it.canonicalPath }
                    .distinct()
                if (extraBins.isNotEmpty()) {
                    val existingPath = pb.environment()["PATH"] ?: System.getenv("PATH").orEmpty()
                    pb.environment()["PATH"] = (extraBins + listOf(existingPath).filter { it.isNotBlank() }).joinToString(File.pathSeparator)
                }

                val proc = pb.start()
                val readerJob = CoroutineScope(Dispatchers.IO).launch {
                    proc.inputStream.bufferedReader().use { br ->
                        val buf = StringBuilder()
                        var lastFlush = System.currentTimeMillis()
                        while (true) {
                            val line = br.readLine() ?: break
                            buf.append(line).append('\n')
                            fullOutput.append(line).append('\n')
                            logFile.appendText(line + "\n")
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
                    }
                }

                while (!proc.waitFor(500, TimeUnit.MILLISECONDS)) {
                    if (isCancelled()) {
                        proc.destroyForcibly()
                        readerJob.cancel()
                        return ExecutionOutcome("CANCELLED", 143, false, 0, seeded, false, false, System.currentTimeMillis() - startMs, "Cancelled")
                    }
                    if (System.currentTimeMillis() - startMs > budget.maxSeconds * 1000L) {
                        proc.destroyForcibly()
                        readerJob.cancel()
                        return ExecutionOutcome("RESOURCE_FAILED", 124, false, 0, seeded, false, false, System.currentTimeMillis() - startMs, "Job runtime limit exceeded")
                    }
                }
                readerJob.join()
                lastExit = proc.exitValue()
                if (lastExit != 0) break
            }

            if (lastExit != 0) {
                return ExecutionOutcome(
                    state = "FAILED",
                    exitCode = lastExit,
                    auditPassed = false,
                    auditedDeclarations = 0,
                    buildSeedUsed = seeded,
                    oomKilled = false,
                    retryable = false,
                    durationMs = System.currentTimeMillis() - startMs,
                    reason = "Lean/Lake exited with code $lastExit",
                )
            }

            // Check axiom audit output for acceptance / full check
            var auditPassed = assign.kind == "LEAN"
            var declCount = 0
            if (assign.kind != "LEAN") {
                val match = auditRegex.find(fullOutput.toString())
                if (match != null) {
                    declCount = match.groupValues[1].toIntOrNull() ?: 0
                    auditPassed = declCount > 0
                } else if (assign.axiomAuditModule.isBlank() || !File(workDir, assign.axiomAuditModule).isFile) {
                    auditPassed = true
                    declCount = 1
                }
            }

            val finalPassed = lastExit == 0 && (assign.category != JobCategory.ACCEPTANCE || auditPassed)
            if (finalPassed) {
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
            )
        } catch (t: Throwable) {
            logger.warning("LeanExecutor error for job ${assign.jobId}", t)
            onPhaseAndLog(JobPhase.FINISHED, "\n[Worker Error] ${t.message}\n")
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
        }
    }

    private fun resolveExecutable(raw: String): String {
        if (!raw.contains('/') && !raw.contains('\\')) return raw
        val f = File(raw)
        return if (f.isAbsolute) f.absolutePath else File(dev.voirilyn.voirilean.workDir, raw).canonicalPath
    }

    private fun checkWorkspaceSources(workDir: File, assign: WorkerFrame.CentralJobAssign): List<String> {
        val errors = mutableListOf<String>()
        val libs = assign.libraries.toSet()
        val forbidden = if (assign.forbiddenTokens.isEmpty()) null
        else Regex("""\b(${assign.forbiddenTokens.joinToString("|") { Regex.escape(it) }})\b""")
        for ((relPath, _) in assign.manifest) {
            if (!relPath.endsWith(".lean")) continue
            if (libs.isNotEmpty() && libs.none { relPath == "$it.lean" || relPath.startsWith("$it/") }) continue
            val file = File(workDir, relPath)
            if (!file.isFile) continue
            val code = runCatching { SourceChecks.maskLeanCommentsAndStrings(file.readText()) }.getOrElse {
                errors.add("$relPath: ${it.message}")
                continue
            }
            if (forbidden != null) {
                for (m in forbidden.findAll(code)) {
                    val line = code.substring(0, m.range.first).count { it == '\n' } + 1
                    errors.add("$relPath:$line: forbidden '${m.value}'")
                }
            }
        }
        return errors
    }
}
