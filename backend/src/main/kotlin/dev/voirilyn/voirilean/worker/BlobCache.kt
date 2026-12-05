package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.utils.FileUtils
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BlobCache(
    private val customBlobsDir: File? = null,
    private val fallbackReader: ((String) -> ByteArray?)? = null,
) {
    val blobsDir: File get() = (customBlobsDir ?: File(dataDir, "blobs")).apply { mkdirs() }
    private val tmpDir: File get() = File(blobsDir, ".tmp").apply { mkdirs() }
    private val pruneLock = Any()

    private data class PendingAssembly(
        val totalSize: Long,
        val tempFile: File,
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
        if (f.isFile) {
            runCatching { f.setLastModified(System.currentTimeMillis()) }
            return true
        }
        return fallbackReader != null
    }

    fun readBlob(sha256: String): ByteArray {
        val f = blobFile(sha256)
        if (f.isFile) {
            runCatching { f.setLastModified(System.currentTimeMillis()) }
            return f.readBytes()
        }
        return fallbackReader?.invoke(sha256) ?: error("Blob missing: $sha256")
    }

    fun putChunk(sha256Bytes: ByteArray, totalSize: Long, offset: Long, payload: ByteArray) {
        val shaHex = FileUtils.toHex(sha256Bytes)
        require(totalSize >= 0L && totalSize <= 128L * 1024 * 1024) { "Invalid blob totalSize: $totalSize" }
        require(offset >= 0L && offset + payload.size <= totalSize) {
            "Invalid blob chunk bounds: offset=$offset len=${payload.size} total=$totalSize"
        }
        val dst = blobFile(shaHex)
        if (totalSize == 0L) {
            if (!dst.isFile) FileUtils.atomicWriteBytes(dst, ByteArray(0))
            return
        }
        if (dst.isFile) {
            runCatching { dst.setLastModified(System.currentTimeMillis()) }
            return
        }
        val assembly = assembling.computeIfAbsent(shaHex) {
            val tf = File(tmpDir, "$shaHex-${UUID.randomUUID()}.part")
            PendingAssembly(totalSize, tf)
        }
        synchronized(assembly) {
            if (assembly.totalSize != totalSize) {
                error("Mismatched totalSize for $shaHex: expected=${assembly.totalSize} actual=$totalSize")
            }
            if (dst.isFile) {
                assembling.remove(shaHex, assembly)
                runCatching { assembly.tempFile.delete() }
                return
            }
            assembly.tempFile.parentFile?.mkdirs()
            RandomAccessFile(assembly.tempFile, "rw").use { raf ->
                if (raf.length() != totalSize) {
                    raf.setLength(totalSize)
                }
                raf.seek(offset)
                raf.write(payload)
            }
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
                val actual = sha256File(assembly.tempFile)
                if (actual != shaHex) {
                    runCatching { assembly.tempFile.delete() }
                    error("Corrupted blob received: expected=$shaHex actual=$actual")
                }
                dst.parentFile?.mkdirs()
                try {
                    Files.move(
                        assembly.tempFile.toPath(),
                        dst.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: Exception) {
                    Files.move(
                        assembly.tempFile.toPath(),
                        dst.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            }
        }
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return FileUtils.toHex(md.digest())
    }

    fun pruneIfNeeded() {
        if (fallbackReader != null) return
        synchronized(pruneLock) {
            val now = System.currentTimeMillis()
            val stale = assembling.entries.filter { (_, v) -> now - v.lastUpdatedMs > 5 * 60 * 1000L }
            for ((key, v) in stale) {
                if (assembling.remove(key, v)) {
                    runCatching { v.tempFile.delete() }
                }
            }
            val maxBytes = capacityConfig.blobCacheMaxBytes
            val all = blobsDir.walkTopDown()
                .onEnter { it.name != ".tmp" }
                .filter { it.isFile }
                .toList()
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
