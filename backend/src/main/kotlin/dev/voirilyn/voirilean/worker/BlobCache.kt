package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.source.ContentAddressedStore
import java.io.File

class BlobCache @JvmOverloads constructor(
    private val customBlobsDir: File? = null,
    private val fallbackReader: ((String) -> ByteArray?)? = null,
    private val fallbackHas: ((String) -> Boolean)? = null,
) {
    val blobsDir: File get() = (customBlobsDir ?: File(dataDir, "blobs")).apply { mkdirs() }
    private val cas = ContentAddressedStore { blobsDir }
    private val pruneLock = Any()

    private fun isHexSha256(name: String): Boolean =
        name.length == 64 && name.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    fun hasBlob(sha256: String): Boolean {
        if (fallbackReader != null) return fallbackHas?.invoke(sha256) ?: true
        return cas.touchIfExists(sha256)
    }

    fun readBlob(sha256: String): ByteArray {
        fallbackReader?.let { reader ->
            return reader(sha256) ?: error("Blob missing: $sha256")
        }
        return cas.readBytesAndTouch(sha256)
    }

    fun putVerified(expectedSha256: String, bytes: ByteArray): File =
        cas.putVerified(expectedSha256, bytes)

    fun pruneIfNeeded() {
        if (fallbackReader != null) return
        synchronized(pruneLock) {
            val now = System.currentTimeMillis()
            val cutoffMs = now - 60_000L
            val maxBytes = capacityConfig.blobCacheMaxBytes
            val all = blobsDir.walkTopDown()
                .filter { it.isFile && !it.name.startsWith(".tmp-") && isHexSha256(it.name) }
                .toList()
            var total = all.sumOf { it.length() }
            if (total <= maxBytes) return
            for (f in all.sortedBy { it.lastModified() }) {
                if (f.lastModified() >= cutoffMs) continue
                val len = f.length()
                if (cas.deleteIfOlderThan(f.name, cutoffMs)) {
                    total -= len
                    if (total <= maxBytes) break
                }
            }
        }
    }
}
