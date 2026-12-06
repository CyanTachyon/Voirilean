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
        for (k in removeEnv) pb.environment().remove(k)
        pb.environment().putAll(env)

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
