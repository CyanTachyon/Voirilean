package dev.voirilyn.voirilean.utils

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

object FileUtils {
    data class TextLineSlice(
        val content: String,
        val startLine: Int,
        val endLine: Int,
        val totalLines: Int,
        val truncated: Boolean,
    )

    fun sliceTextLines(
        text: String,
        startLine: Int? = null,
        endLine: Int? = null,
        maxLines: Int? = null,
    ): TextLineSlice {
        val lines = text.split('\n')
        val totalLines = lines.size
        val start = (startLine ?: 1).coerceIn(1, totalLines.coerceAtLeast(1))
        val cap = maxLines?.coerceAtLeast(1)
        val requestedEnd = endLine ?: if (cap != null) (start + cap - 1) else totalLines
        require(requestedEnd >= start) { "endLine 不能小于 startLine" }
        var end = requestedEnd.coerceAtMost(totalLines)
        if (cap != null) end = end.coerceAtMost(start + cap - 1)
        val content = if (totalLines == 0) "" else lines.subList(start - 1, end).joinToString("\n")
        return TextLineSlice(
            content = content,
            startLine = start,
            endLine = end,
            totalLines = totalLines,
            truncated = end < totalLines,
        )
    }

    private val HEX = "0123456789abcdef".toCharArray()

    fun sha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String = toHex(sha256Bytes(bytes))

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        return String(out)
    }

    fun fromHex(hex: String): ByteArray {
        require(hex.length == 64) { "Expected 64 hex chars" }
        val out = ByteArray(32)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex digit" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun atomicWriteBytes(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: error("Missing parent dir for ${target.path}")
        parent.mkdirs()
        val tmp = Files.createTempFile(parent.toPath(), ".tmp-", "-" + target.name)
        try {
            Files.write(tmp, bytes)
            try {
                Files.move(tmp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(tmp, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun atomicWriteText(target: File, text: String) =
        atomicWriteBytes(target, text.toByteArray(Charsets.UTF_8))

    fun normalizeRelativePath(raw: String, allowEmpty: Boolean = false): String {
        val rawTrim = raw.trim()
        if (rawTrim.startsWith("/")) {
            throw IllegalArgumentException("不允许绝对路径: $raw")
        }
        val trimmed = rawTrim.trimEnd('/')
        if (trimmed.isEmpty()) {
            if (allowEmpty) return ""
            throw IllegalArgumentException("路径不能为空")
        }
        if (trimmed.length > 512 || '\\' in trimmed || '\u0000' in trimmed || ':' in trimmed) {
            throw IllegalArgumentException("非法路径字符: $raw")
        }
        val parts = trimmed.split('/')
        for (part in parts) {
            if (part.isEmpty() || part == "." || part == "..") {
                throw IllegalArgumentException("不允许包含空段、'.' 或 '..': $raw")
            }
        }
        return parts.joinToString("/")
    }

    fun resolveSafePath(baseDir: File, relative: String, allowEmpty: Boolean = false): File {
        val norm = normalizeRelativePath(relative, allowEmpty)
        val basePath = baseDir.toPath().toAbsolutePath().normalize()
        val resolved: Path = if (norm.isEmpty()) basePath else basePath.resolve(norm).normalize()
        if (!resolved.startsWith(basePath)) {
            throw SecurityException("路径越界: $relative")
        }
        // Check symlink traversal along path components that already exist
        var cursor: Path = basePath
        if (norm.isNotEmpty()) {
            for (part in norm.split('/')) {
                cursor = cursor.resolve(part)
                if (Files.isSymbolicLink(cursor)) {
                    throw SecurityException("禁止访问符号链接: $relative")
                }
            }
        }
        return resolved.toFile()
    }

    fun treeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        dir.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.forEach { file ->
            if (!Files.isSymbolicLink(file.toPath()) && file.isFile) {
                sum += file.length()
            }
        }
        return sum
    }

    fun copyDirectory(source: File, target: File) {
        if (!source.exists()) return
        target.mkdirs()
        val srcPath = source.toPath()
        source.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.forEach { entry ->
            if (Files.isSymbolicLink(entry.toPath())) return@forEach
            val rel = srcPath.relativize(entry.toPath()).toString()
            val dst = if (rel.isEmpty()) target else File(target, rel)
            if (entry.isDirectory) {
                dst.mkdirs()
            } else if (entry.isFile) {
                dst.parentFile?.mkdirs()
                Files.copy(entry.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    fun deleteRecursivelySafe(target: File) {
        val rootPath = target.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(rootPath) || !Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(rootPath)
            return
        }
        Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }
}
