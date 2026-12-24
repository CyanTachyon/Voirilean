package dev.voirilyn.voirilean.utils

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

enum class ArchiveKind { GZIP_TAR, ZSTD_TAR, ZIP }

/**
 * Shared HTTP archive downloader & magic-byte validator used by both
 * `ToolchainManager` (Lean 4 release tarballs/zips) and `WorkerBundleService` (OpenJDK 17 JREs).
 */
object ArchiveDownloader {
    private val sharedHttpClient: HttpClient by lazy {
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.ALWAYS)
            .connectTimeout(Duration.ofSeconds(30))
            .build()
    }

    fun detectArchiveKind(file: File): ArchiveKind? {
        if (!file.isFile || file.length() < 4L) return null
        val b = ByteArray(4)
        file.inputStream().use { ins ->
            if (ins.read(b) < 4) return null
        }
        return when {
            b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() && b[2] == 0x03.toByte() && b[3] == 0x04.toByte() -> ArchiveKind.ZIP
            b[0] == 0x28.toByte() && b[1] == 0xB5.toByte() && b[2] == 0x2F.toByte() && b[3] == 0xFD.toByte() -> ArchiveKind.ZSTD_TAR
            b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte() -> ArchiveKind.GZIP_TAR
            else -> null
        }
    }

    suspend fun downloadFirstValid(
        urls: List<String>,
        destFileForUrl: (String) -> File,
        timeoutSeconds: Long,
        userAgent: String? = null,
        minBytes: Long = 1025L,
        validateArchive: (File, String) -> Boolean,
        onAttempt: (suspend (String) -> Unit)? = null,
        errorPrefix: String,
    ): Pair<File, String> {
        var lastErr: String? = null
        for (url in urls) {
            if (url.isBlank()) continue
            onAttempt?.invoke(url)
            val tmp = destFileForUrl(url)
            try {
                val reqBuilder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .GET()
                if (!userAgent.isNullOrBlank()) {
                    reqBuilder.header("User-Agent", userAgent)
                }
                val resp = sharedHttpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofFile(tmp.toPath()))
                val contentType = resp.headers().firstValue("content-type").orElse("").lowercase()
                if (resp.statusCode() in 200..299 &&
                    !contentType.startsWith("text/") &&
                    tmp.length() >= minBytes &&
                    validateArchive(tmp, url)
                ) {
                    return tmp to url
                }
                val sz = tmp.length()
                tmp.delete()
                lastErr = "Invalid archive or HTTP ${resp.statusCode()} (content-type=${contentType.ifBlank { "unknown" }}, size=$sz) from $url"
            } catch (e: Throwable) {
                tmp.delete()
                lastErr = "${e.message ?: e.javaClass.simpleName} ($url)"
            }
        }
        error("$errorPrefix: ${lastErr ?: "no download URLs configured"}")
    }
}
