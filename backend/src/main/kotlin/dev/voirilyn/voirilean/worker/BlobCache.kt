package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.source.ContentAddressedStore
import java.io.File

class BlobCache(
    private val customBlobsDir: File? = null,
    private val fallbackReader: ((String) -> ByteArray?)? = null,
) {
    val blobsDir: File get() = (customBlobsDir ?: File(dataDir, "blobs")).apply { mkdirs() }
    private val cas = ContentAddressedStore { blobsDir }
    private val pruneLock = Any()

    fun blobFile(sha256: String): File = cas.blobFile(sha256)

    fun hasBlob(sha256: String): Boolean {
        if (fallbackReader != null) return true
        val f = cas.openFileOrNull(sha256)
        if (f != null) {
            runCatching { f.setLastModified(System.currentTimeMillis()) }
            return true
        }
        return false
    }

    fun readBlob(sha256: String): ByteArray {
        fallbackReader?.let { reader ->
            return reader(sha256) ?: error("Blob missing: $sha256")
        }
        val f = cas.openFileOrNull(sha256)
        if (f != null) {
            runCatching { f.setLastModified(System.currentTimeMillis()) }
            return f.readBytes()
        }
        error("Blob missing: $sha256")
    }

    fun putVerified(expectedSha256: String, bytes: ByteArray): File =
        cas.putVerified(expectedSha256, bytes)

    fun pruneIfNeeded() {
        if (fallbackReader != null) return
        synchronized(pruneLock) {
            val now = System.currentTimeMillis()
            val maxBytes = capacityConfig.blobCacheMaxBytes
            val all = blobsDir.walkTopDown().filter { it.isFile }.toList()
            var total = all.sumOf { it.length() }
            if (total <= maxBytes) return
            for (f in all.sortedBy { it.lastModified() }) {
                if (now - f.lastModified() < 60_000L) continue
                val len = f.length()
                if (f.delete()) {
                    total -= len
                    if (total <= maxBytes) break
                }
            }
        }
    }
}
