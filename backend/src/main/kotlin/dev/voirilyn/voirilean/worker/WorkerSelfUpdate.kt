package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.utils.FileUtils
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Worker JAR automatic self-update helpers:
 * - enforces wrapper-script launch (`VOIRILEAN_WORKER_LAUNCHER=1`) so the outer supervisor loop can
 *   safely swap `voirilean.jar.new -> voirilean.jar` after JVM exit (`exit 75`),
 * - streams Central's JAR to a staging temp file while computing SHA-256,
 * - runs a pre-flight `-verifyJar` smoke test using the active Java 17 runtime before touching
 *   `voirilean.jar.new` (anti-bricking guard), and
 * - provides a 60-second duplicate-attempt loop-breaker in `dataDir/.last-self-update.txt`.
 */
object WorkerSelfUpdate {
    const val WORKER_LAUNCHER_ENV: String = "VOIRILEAN_WORKER_LAUNCHER"
    const val WORKER_JAR_ENV: String = "VOIRILEAN_WORKER_JAR"
    const val SELF_UPDATE_EXIT_CODE: Int = 75
    const val STAGED_JAR_NAME: String = "voirilean.jar.new"
    const val BACKUP_JAR_NAME: String = "voirilean.jar.bak"
    const val VERIFY_JAR_FLAG: String = "-verifyJar"
    const val VERIFY_JAR_OK_TOKEN: String = "VOIRILEAN_JAR_OK"
    private const val LOOP_GUARD_WINDOW_MS: Long = 60_000L

    data class VerifyJarOutcome(
        val ok: Boolean,
        val output: String,
    )

    @JvmStatic
    @JvmOverloads
    fun isLaunchedByWrapperScript(env: Map<String, String> = System.getenv()): Boolean =
        env[WORKER_LAUNCHER_ENV]?.trim() == "1"

    @JvmStatic
    fun sha256File(file: File): String = FileUtils.sha256File(file)

    @JvmStatic
    @JvmOverloads
    fun resolveRunningWorkerJar(env: Map<String, String> = System.getenv()): File? {
        val fromEnv = env[WORKER_JAR_ENV]?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
        if (fromEnv != null && fromEnv.isFile) {
            return runCatching { fromEnv.canonicalFile }.getOrDefault(fromEnv.absoluteFile)
        }
        val fromCodeSource = runCatching {
            WorkerSelfUpdate::class.java.protectionDomain?.codeSource?.location?.toURI()?.let(::File)
        }.getOrNull()
        if (fromCodeSource != null && fromCodeSource.isFile && fromCodeSource.name.endsWith(".jar", ignoreCase = true)) {
            return runCatching { fromCodeSource.canonicalFile }.getOrDefault(fromCodeSource.absoluteFile)
        }
        return null
    }

    @JvmStatic
    fun computeRunningWorkerJarSha256(): String? =
        resolveRunningWorkerJar()?.let { jar -> runCatching { sha256File(jar) }.getOrNull() }

    @JvmStatic
    fun resolveCurrentJavaBinary(): String {
        val fromHandle = runCatching { ProcessHandle.current().info().command().orElse(null) }.getOrNull()
        if (!fromHandle.isNullOrBlank() && File(fromHandle).isFile) {
            return fromHandle
        }
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val exeName = if (isWindows) "java.exe" else "java"
        val fromHome = File(System.getProperty("java.home"), "bin/$exeName")
        if (fromHome.isFile) {
            return fromHome.absolutePath
        }
        return exeName
    }

    @JvmStatic
    @JvmOverloads
    fun verifyStagedJarBootable(
        candidateJar: File,
        javaBin: String = resolveCurrentJavaBinary(),
        timeoutSec: Long = 30L,
    ): VerifyJarOutcome {
        if (!candidateJar.isFile || candidateJar.length() <= 0L) {
            return VerifyJarOutcome(false, "Candidate JAR missing or empty: ${candidateJar.absolutePath}")
        }
        val res = try {
            ProcessRunner.runQuick(
                command = listOf(javaBin, "-jar", candidateJar.absolutePath, VERIFY_JAR_FLAG),
                timeoutSeconds = timeoutSec.coerceAtLeast(5L),
                tailLimitChars = 8192,
            )
        } catch (e: Exception) {
            return VerifyJarOutcome(false, "Failed to launch pre-flight JVM ($javaBin): ${e.message}")
        }
        if (res.timedOut) {
            return VerifyJarOutcome(false, "Pre-flight $VERIFY_JAR_FLAG timed out after ${timeoutSec}s")
        }
        val text = res.outputTail.trim()
        return if (res.exitCode == 0 && text.contains(VERIFY_JAR_OK_TOKEN)) {
            VerifyJarOutcome(true, text)
        } else {
            VerifyJarOutcome(false, "Pre-flight $VERIFY_JAR_FLAG failed (exit=${res.exitCode}): $text")
        }
    }

    @JvmStatic
    @JvmOverloads
    fun isRecentDuplicateUpdateAttempt(
        markerFile: File,
        expectedSha256: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!markerFile.isFile) return false
        val raw = runCatching { markerFile.readText(Charsets.UTF_8).trim() }.getOrNull() ?: return false
        val idx = raw.indexOf(':')
        if (idx <= 0) return false
        val prevSha = raw.substring(0, idx).trim()
        val prevTs = raw.substring(idx + 1).trim().toLongOrNull() ?: return false
        return prevSha.equals(expectedSha256.trim(), ignoreCase = true) &&
            nowMs >= prevTs &&
            (nowMs - prevTs) < LOOP_GUARD_WINDOW_MS
    }

    @JvmStatic
    @JvmOverloads
    fun recordUpdateAttempt(
        markerFile: File,
        expectedSha256: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        FileUtils.atomicWriteText(markerFile.absoluteFile, "${expectedSha256.trim().lowercase()}:$nowMs\n")
    }

    suspend fun downloadVerifyAndStage(
        client: HttpClient,
        downloadUrl: String,
        userUuid: String,
        nodeName: String,
        expectedSha256: String,
        expectedSizeBytes: Long,
        targetJar: File,
        javaBin: String = resolveCurrentJavaBinary(),
    ): File {
        val dir = targetJar.absoluteFile.parentFile ?: error("Missing parent dir for ${targetJar.path}")
        dir.mkdirs()
        val downloadTmp = File(dir, ".voirilean.jar.download-${System.nanoTime()}.tmp")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            client.prepareGet(downloadUrl) {
                header("X-User-UUID", userUuid)
                header("X-Node-Name", nodeName)
                timeout {
                    connectTimeoutMillis = 15_000L
                    socketTimeoutMillis = 120_000L
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                }
            }.execute { resp ->
                if (!resp.status.isSuccess()) {
                    error("HTTP ${resp.status.value} downloading worker JAR from central")
                }
                val channel = resp.bodyAsChannel()
                val buf = ByteArray(64 * 1024)
                FileOutputStream(downloadTmp).use { out ->
                    while (true) {
                        val n = channel.readAvailable(buf, 0, buf.size)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        totalBytes += n
                    }
                    out.flush()
                }
            }

            if (expectedSizeBytes > 0L && totalBytes != expectedSizeBytes) {
                error("Downloaded JAR size mismatch: expected $expectedSizeBytes bytes, got $totalBytes bytes")
            }
            val actualSha = FileUtils.toHex(digest.digest())
            if (!actualSha.equals(expectedSha256.trim(), ignoreCase = true)) {
                error("Downloaded JAR SHA-256 mismatch: expected $expectedSha256, got $actualSha")
            }

            val verify = verifyStagedJarBootable(downloadTmp, javaBin)
            if (!verify.ok) {
                error(verify.output)
            }

            val stagedJar = File(dir, STAGED_JAR_NAME)
            FileUtils.moveAtomically(downloadTmp, stagedJar)
            return stagedJar
        } finally {
            runCatching { Files.deleteIfExists(downloadTmp.toPath()) }
        }
    }
}
