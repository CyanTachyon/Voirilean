package dev.voirilyn.voirilean.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.TimeUnit

data class ProcessResult(
    val exitCode: Int,
    val timedOut: Boolean = false,
    val cancelled: Boolean = false,
    val outputTail: String = "",
)

/**
 * Shared subprocess execution helper with coroutine-based output streaming, wall-clock timeout,
 * cooperative cancellation, and full process-tree + optional systemd unit cleanup.
 */
object ProcessRunner {
    private val isWindows: Boolean
        get() = (System.getProperty("os.name") ?: "").lowercase().contains("win")

    /**
     * Merges [env] into [target] and removes [removeEnv]. On Windows, OpenJDK's
     * `ProcessBuilder.environment()` is a case-sensitive `HashMap<String, String>` (typically
     * containing mixed-case `Path`/`Temp`/`Tmp`), while Windows `CreateProcess` and Lean's
     * `process.cpp` break when both `Path` and `PATH` coexist. Deduplicating keys
     * case-insensitively before `putAll` ensures a single canonical key (e.g. `PATH`).
     */
    @JvmStatic
    @JvmOverloads
    fun mergeEnvironment(
        target: MutableMap<String, String>,
        env: Map<String, String>,
        removeEnv: Collection<String> = emptyList(),
        caseInsensitiveKeys: Boolean = isWindows,
    ) {
        if (caseInsensitiveKeys) {
            if (removeEnv.isNotEmpty() || env.isNotEmpty()) {
                val keysToRemove = target.keys.filter { existing ->
                    removeEnv.any { it.equals(existing, ignoreCase = true) } ||
                        env.keys.any { it.equals(existing, ignoreCase = true) }
                }
                for (k in keysToRemove) target.remove(k)
            }
        } else {
            for (k in removeEnv) target.remove(k)
        }
        target.putAll(env)
    }

    fun killProcessTree(proc: Process, systemdUnit: String? = null) {
        if (proc.isAlive) {
            runCatching { proc.descendants().forEach { runCatching { it.destroyForcibly() } } }
            runCatching { proc.destroyForcibly() }
        }
        if (systemdUnit != null) {
            runCatching {
                ProcessBuilder("systemctl", "--user", "kill", "--signal=SIGKILL", systemdUnit)
                    .redirectErrorStream(true).start().waitFor(3, TimeUnit.SECONDS)
            }
            runCatching {
                ProcessBuilder("systemctl", "--user", "stop", systemdUnit)
                    .redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS)
            }
        }
    }

    suspend fun runStreaming(
        command: List<String>,
        workDir: File? = null,
        env: Map<String, String> = emptyMap(),
        removeEnv: Collection<String> = emptyList(),
        timeoutMs: Long,
        isCancelled: () -> Boolean = { false },
        systemdUnit: String? = null,
        tailLimitChars: Int = 4000,
        onLine: (suspend (String) -> Unit)? = null,
    ): ProcessResult {
        val pb = ProcessBuilder(command).redirectErrorStream(true)
        if (workDir != null) pb.directory(workDir)
        mergeEnvironment(pb.environment(), env, removeEnv)

        val startMs = System.currentTimeMillis()
        val proc = pb.start()
        var timedOut = false
        var cancelled = false
        var killed = false
        val tail = StringBuilder()

        try {
            coroutineScope {
                val readerJob = launch(Dispatchers.IO) {
                    try {
                        proc.inputStream.bufferedReader().use { br ->
                            while (true) {
                                val line = br.readLine() ?: break
                                if (tailLimitChars > 0) {
                                    tail.append(line).append('\n')
                                    if (tail.length > tailLimitChars + 1024) {
                                        tail.delete(0, tail.length - tailLimitChars)
                                    }
                                }
                                onLine?.invoke(line)
                            }
                        }
                    } catch (_: java.io.IOException) {
                        // Pipe closed due to cancellation, timeout, or forced process termination.
                    }
                }
                while (!proc.waitFor(250, TimeUnit.MILLISECONDS)) {
                    if (isCancelled() || !isActive) {
                        cancelled = true
                        killed = true
                        killProcessTree(proc, systemdUnit)
                        runCatching { proc.inputStream.close() }
                        readerJob.cancel()
                        break
                    }
                    if (System.currentTimeMillis() - startMs > timeoutMs) {
                        timedOut = true
                        killed = true
                        killProcessTree(proc, systemdUnit)
                        runCatching { proc.inputStream.close() }
                        readerJob.cancel()
                        break
                    }
                }
                if (!cancelled && !timedOut) {
                    if (withTimeoutOrNull(5_000L) { readerJob.join() } == null) {
                        runCatching { proc.inputStream.close() }
                        readerJob.cancel()
                    }
                }
            }
        } finally {
            if (!killed && proc.isAlive) {
                killProcessTree(proc, systemdUnit)
            }
        }

        val exitCode = when {
            cancelled -> 143
            timedOut -> 124
            else -> proc.exitValue()
        }
        return ProcessResult(
            exitCode = exitCode,
            timedOut = timedOut,
            cancelled = cancelled,
            outputTail = tail.toString(),
        )
    }

    fun runQuick(
        command: List<String>,
        timeoutSeconds: Long = 30,
        tailLimitChars: Int = 4096,
    ): ProcessResult {
        val proc = ProcessBuilder(command).redirectErrorStream(true).start()
        val outBuf = StringBuilder()
        val reader = Thread {
            runCatching {
                proc.inputStream.bufferedReader().use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        if (outBuf.length < tailLimitChars) outBuf.append(line).append('\n')
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            killProcessTree(proc)
            reader.join(1000)
            return ProcessResult(exitCode = 124, timedOut = true, outputTail = outBuf.toString())
        }
        reader.join(2000)
        return ProcessResult(exitCode = proc.exitValue(), outputTail = outBuf.toString())
    }
}

/**
 * Shared guarded Lean/Lake subprocess runner (PATH/env assembly, CgroupGuard/bwrap wrapping,
 * and buffered streaming log flush) used by `LeanExecutor` (Phase 1 & 2) and `ProjectDependencyCache`.
 */
object LeanCommandRunner {
    fun buildRoBindDirs(
        execs: ToolchainManager.ResolvedExecutables,
        pkgEnvDirs: Collection<File>,
        extraReadOnlyDirs: Collection<File> = emptyList(),
    ): List<File> = buildList {
        execs.toolchainDir?.let { add(File(it)) }
        File(execs.lakeExe).parentFile?.let { add(it) }
        File(execs.leanExe).parentFile?.let { add(it) }
        for (dir in pkgEnvDirs) {
            if (dir.isDirectory) add(dir)
        }
        addAll(extraReadOnlyDirs)
    }

    fun buildEnv(
        execs: ToolchainManager.ResolvedExecutables,
        tmpDir: File,
        threads: Int,
    ): MutableMap<String, String> {
        val extraBins = buildList {
            execs.toolchainDir?.let { add(File(it, "bin")) }
            File(execs.lakeExe).parentFile?.let { add(it) }
            File(execs.leanExe).parentFile?.let { add(it) }
        }.filter { it.isDirectory }.map { it.canonicalPath }.distinct()
        val existingPath = System.getenv("PATH").orEmpty()
        val effectivePath = if (extraBins.isNotEmpty()) {
            (extraBins + listOf(existingPath).filter { it.isNotBlank() }).joinToString(File.pathSeparator)
        } else existingPath
        return linkedMapOf(
            "TMPDIR" to tmpDir.absolutePath,
            "TEMP" to tmpDir.absolutePath,
            "TMP" to tmpDir.absolutePath,
            "LEAN_NUM_THREADS" to threads.coerceAtLeast(1).toString(),
            "PATH" to effectivePath,
        ).also { ToolchainManager.applyPlatformLeanEnv(it) }
    }

    suspend fun runGuarded(
        jobId: String,
        rawCommand: List<String>,
        workDir: File,
        tmpDir: File,
        execs: ToolchainManager.ResolvedExecutables,
        threads: Int,
        budget: CgroupGuard.SlotBudget,
        cgroupGuard: CgroupGuard,
        roBindDirs: List<File>,
        timeoutMs: Long,
        isCancelled: () -> Boolean,
        tailLimitChars: Int = 0,
        flushIntervalMs: Long = 1000L,
        onLine: ((String) -> Unit)? = null,
        onChunk: suspend (String) -> Unit,
    ): ProcessResult {
        val cmdEnv = buildEnv(execs, tmpDir, threads)
        val (cmd, unitName) = cgroupGuard.wrapCommand(
            jobId = jobId,
            budget = budget,
            workDir = workDir,
            tmpDir = tmpDir,
            env = cmdEnv,
            command = rawCommand,
            roBindDirs = roBindDirs,
        )
        val buf = StringBuilder()
        var lastFlush = System.currentTimeMillis()
        val result = ProcessRunner.runStreaming(
            command = cmd,
            workDir = workDir,
            env = cmdEnv,
            removeEnv = listOf("ELAN_HOME"),
            timeoutMs = timeoutMs,
            isCancelled = isCancelled,
            systemdUnit = unitName,
            tailLimitChars = tailLimitChars,
        ) { line ->
            buf.append(line).append('\n')
            onLine?.invoke(line)
            val now = System.currentTimeMillis()
            if (buf.length >= 2048 || (flushIntervalMs > 0L && now - lastFlush >= flushIntervalMs)) {
                val chunk = buf.toString()
                buf.clear()
                lastFlush = now
                onChunk(chunk)
            }
        }
        if (buf.isNotEmpty()) {
            onChunk(buf.toString())
        }
        return result
    }
}
