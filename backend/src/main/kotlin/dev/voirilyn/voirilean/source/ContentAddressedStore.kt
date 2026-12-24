package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.utils.FileUtils
import java.io.File

/**
 * Shared content-addressed blob storage (`<rootDir>/<2hex>/<sha256>`),
 * used by both central [SourceStore] and worker [dev.voirilyn.voirilean.worker.BlobCache].
 */
class ContentAddressedStore(private val rootDirProvider: () -> File) {
    companion object {
        fun isHexSha256(s: String): Boolean =
            s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    constructor(rootDir: File) : this({ rootDir })

    val rootDir: File get() = rootDirProvider()

    private val shardLocks = Array(64) { Any() }

    private fun lockFor(sha256: String): Any = shardLocks[(sha256.lowercase().hashCode() and 0x3F)]

    fun ensureDir() {
        rootDir.mkdirs()
    }

    fun blobFile(sha256: String): File {
        require(isHexSha256(sha256)) { "Invalid sha256: $sha256" }
        val lower = sha256.lowercase()
        return File(File(rootDir, lower.substring(0, 2)), lower)
    }

    fun listBlobFiles(): Sequence<File> =
        if (!rootDir.isDirectory) emptySequence()
        else rootDir.walkTopDown().filter { it.isFile && !it.name.startsWith(".tmp-") && isHexSha256(it.name) }

    private fun writeOrTouchLocked(dst: File, bytes: ByteArray) {
        if (dst.isFile) {
            val touched = runCatching { dst.setLastModified(System.currentTimeMillis()) }.getOrDefault(false)
            if (touched && dst.isFile) return
        }
        FileUtils.atomicWriteBytes(dst, bytes)
    }

    fun put(bytes: ByteArray): FileEntry {
        val sha = FileUtils.sha256Hex(bytes)
        val dst = blobFile(sha)
        synchronized(lockFor(sha)) {
            writeOrTouchLocked(dst, bytes)
        }
        return FileEntry(sha256 = sha, size = bytes.size.toLong())
    }

    fun putVerified(expectedSha256: String, bytes: ByteArray): File {
        val dst = blobFile(expectedSha256)
        val actual = FileUtils.sha256Hex(bytes)
        require(actual == expectedSha256.lowercase()) {
            "Blob SHA-256 mismatch: expected=$expectedSha256 actual=$actual"
        }
        synchronized(lockFor(actual)) {
            writeOrTouchLocked(dst, bytes)
        }
        return dst
    }

    fun touchIfExists(sha256: String): Boolean {
        val dst = runCatching { blobFile(sha256) }.getOrNull() ?: return false
        return synchronized(lockFor(sha256)) {
            if (dst.isFile) {
                runCatching { dst.setLastModified(System.currentTimeMillis()) }
                true
            } else {
                false
            }
        }
    }

    fun readBytesAndTouch(sha256: String): ByteArray {
        val dst = blobFile(sha256)
        return synchronized(lockFor(sha256)) {
            if (!dst.isFile) error("Object blob missing: $sha256")
            runCatching { dst.setLastModified(System.currentTimeMillis()) }
            dst.readBytes()
        }
    }

    fun deleteIfOlderThan(sha256: String, cutoffMs: Long): Boolean {
        val dst = runCatching { blobFile(sha256) }.getOrNull() ?: return false
        return synchronized(lockFor(sha256)) {
            dst.isFile && dst.lastModified() < cutoffMs && dst.delete()
        }
    }

    fun readBytes(sha256: String): ByteArray {
        val f = blobFile(sha256)
        if (!f.isFile) error("Object blob missing: $sha256")
        return f.readBytes()
    }

    fun openFileOrNull(sha256: String): File? =
        runCatching { blobFile(sha256).takeIf { it.isFile } }.getOrNull()
}
