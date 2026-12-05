package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.utils.FileUtils
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class BlobCache(
    private val customBlobsDir: File? = null,
    private val fallbackReader: ((String) -> ByteArray?)? = null,
) {
    val blobsDir: File get() = (customBlobsDir ?: File(dataDir, "blobs")).apply { mkdirs() }

    private data class PendingAssembly(
        val totalSize: Long,
        val bytes: ByteArray,
        val receivedOffsets: MutableMap<Long, Int> = hashMapOf(),
        var received: Long = 0L,
        @Volatile var lastUpdatedMs: Long = System.currentTimeMillis(),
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
        require(totalSize >= 0L && totalSize <= 128L * 1024 * 1024) { "Invalid blob totalSize: $totalSize" }
        require(offset >= 0L && offset + payload.size <= totalSize) { "Invalid blob chunk bounds: offset=$offset len=${payload.size} total=$totalSize" }
        if (totalSize == 0L) {
            FileUtils.atomicWriteBytes(blobFile(shaHex), ByteArray(0))
            return
        }
        if (blobFile(shaHex).isFile) return
        val assembly = assembling.computeIfAbsent(shaHex) {
            PendingAssembly(totalSize, ByteArray(totalSize.toInt()))
        }
        synchronized(assembly) {
            if (assembly.totalSize != totalSize) {
                error("Mismatched totalSize for $shaHex: expected=${assembly.totalSize} actual=$totalSize")
            }
            val off = offset.toInt()
            System.arraycopy(payload, 0, assembly.bytes, off, payload.size)
            val prevLen = assembly.receivedOffsets[offset]
            if (prevLen == null) {
                assembly.receivedOffsets[offset] = payload.size
                assembly.received += payload.size
            } else if (payload.size > prevLen) {
                assembly.receivedOffsets[offset] = payload.size
                assembly.received += (payload.size - prevLen)
            }
            assembly.lastUpdatedMs = System.currentTimeMillis()
            if (assembly.received >= assembly.totalSize) {
                assembling.remove(shaHex, assembly)
                val actual = FileUtils.sha256Hex(assembly.bytes)
                if (actual != shaHex) {
                    error("Corrupted blob received: expected=$shaHex actual=$actual")
                }
                FileUtils.atomicWriteBytes(blobFile(shaHex), assembly.bytes)
            }
        }
    }

    fun pruneIfNeeded() {
        val now = System.currentTimeMillis()
        assembling.entries.removeIf { (_, v) -> now - v.lastUpdatedMs > 5 * 60 * 1000L }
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
