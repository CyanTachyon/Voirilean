package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.utils.FileUtils
import java.io.File

/**
 * Shared content-addressed blob storage (`<rootDir>/<2hex>/<sha256>`),
 * used by both central [SourceStore] and worker [dev.voirilyn.voirilean.worker.BlobCache].
 */
class ContentAddressedStore(private val rootDirProvider: () -> File) {
    constructor(rootDir: File) : this({ rootDir })

    val rootDir: File get() = rootDirProvider()

    fun ensureDir() {
        rootDir.mkdirs()
    }

    fun blobFile(sha256: String): File {
        require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "Invalid sha256: $sha256"
        }
        val lower = sha256.lowercase()
        return File(File(rootDir, lower.substring(0, 2)), lower)
    }

    fun has(sha256: String): Boolean =
        runCatching { blobFile(sha256).isFile }.getOrDefault(false)

    fun put(bytes: ByteArray): FileEntry {
        val sha = FileUtils.sha256Hex(bytes)
        val dst = blobFile(sha)
        if (!dst.exists()) {
            FileUtils.atomicWriteBytes(dst, bytes)
        } else {
            runCatching { dst.setLastModified(System.currentTimeMillis()) }
        }
        return FileEntry(sha256 = sha, size = bytes.size.toLong())
    }

    fun putVerified(expectedSha256: String, bytes: ByteArray): File {
        val dst = blobFile(expectedSha256)
        val actual = FileUtils.sha256Hex(bytes)
        require(actual == expectedSha256.lowercase()) {
            "Blob SHA-256 mismatch: expected=$expectedSha256 actual=$actual"
        }
        if (!dst.exists()) {
            FileUtils.atomicWriteBytes(dst, bytes)
        } else {
            runCatching { dst.setLastModified(System.currentTimeMillis()) }
        }
        return dst
    }

    fun readBytes(sha256: String): ByteArray {
        val f = blobFile(sha256)
        if (!f.isFile) error("Object blob missing: $sha256")
        return f.readBytes()
    }

    fun openFileOrNull(sha256: String): File? =
        runCatching { blobFile(sha256).takeIf { it.isFile } }.getOrNull()
}
