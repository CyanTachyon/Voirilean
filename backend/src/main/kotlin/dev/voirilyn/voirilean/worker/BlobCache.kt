package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.source.ContentAddressedStore
import dev.voirilyn.voirilean.utils.FileUtils
import java.io.File

class BlobCache(
    private val customBlobsDir: File? = null,
    private val fallbackReader: ((String) -> ByteArray?)? = null,
    private val fallbackHas: ((String) -> Boolean)? = null,
) {
    val blobsDir: File get() = (customBlobsDir ?: File(dataDir, "blobs")).apply { mkdirs() }
    private val cas = ContentAddressedStore { blobsDir }
    private val pruneLock = Any()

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

    fun materializeFiles(targetDir: File, entries: Map<String, FileEntry>) {
        for ((relPath, entry) in entries) {
            val dst = FileUtils.resolveSafePath(targetDir, relPath)
            dst.parentFile?.mkdirs()
            dst.writeBytes(readBlob(entry.sha256))
        }
    }

    fun pruneIfNeeded() {
        if (fallbackReader != null) return
        synchronized(pruneLock) {
            val cutoffMs = System.currentTimeMillis() - 60_000L
            val maxBytes = capacityConfig.blobCacheMaxBytes
            val all = cas.listBlobFiles().toList()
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
