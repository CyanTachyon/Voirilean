package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.utils.FileUtils
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class BlobCache(
    private val fallbackReader: ((String) -> ByteArray?)? = null,
) {
    val blobsDir: File get() = File(dataDir, "blobs").apply { mkdirs() }

    private data class PendingAssembly(
        val totalSize: Long,
        val bytes: ByteArray,
        var received: Long = 0L,
    )

    private val assembling = ConcurrentHashMap<String, PendingAssembly>()

    fun blobFile(sha256: String): File {
        require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "Invalid sha256"
        }
        val lower = sha256.lowercase()
        return File(File(blobsDir, lower.substring(0, 2)), lower)
    }

    fun hasBlob(sha256: String): Boolean {
        val f = blobFile(sha256)
        return f.isFile || fallbackReader != null
    }

    fun readBlob(sha256: String): ByteArray {
        val f = blobFile(sha256)
        if (f.isFile) return f.readBytes()
        return fallbackReader?.invoke(sha256) ?: error("Blob missing: $sha256")
    }

    fun putChunk(sha256Bytes: ByteArray, totalSize: Long, offset: Long, payload: ByteArray) {
        val shaHex = FileUtils.toHex(sha256Bytes)
        if (totalSize == 0L) {
            FileUtils.atomicWriteBytes(blobFile(shaHex), ByteArray(0))
            return
        }
        require(totalSize <= 128L * 1024 * 1024) { "Blob too large: $totalSize" }
        val assembly = assembling.computeIfAbsent(shaHex) {
            PendingAssembly(totalSize, ByteArray(totalSize.toInt()))
        }
        synchronized(assembly) {
            val off = offset.toInt()
            System.arraycopy(payload, 0, assembly.bytes, off, payload.size)
            assembly.received += payload.size
            if (assembly.received >= assembly.totalSize) {
                assembling.remove(shaHex)
                val actual = FileUtils.sha256Hex(assembly.bytes)
                if (actual != shaHex) {
                    error("Corrupted blob received: expected=$shaHex actual=$actual")
                }
                FileUtils.atomicWriteBytes(blobFile(shaHex), assembly.bytes)
            }
        }
    }

    fun pruneIfNeeded() {
        val maxBytes = capacityConfig.blobCacheMaxBytes
        val all = blobsDir.walkTopDown().filter { it.isFile }.toList()
        var total = all.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in all.sortedBy { it.lastModified() }) {
            val len = f.length()
            if (f.delete()) {
                total -= len
                if (total <= maxBytes) break
            }
        }
    }
}
