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
import java.util.concurrent.TimeUnit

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
        val content = lines.subList(start - 1, end).joinToString("\n")
        return TextLineSlice(
            content = content,
            startLine = start,
            endLine = end,
            totalLines = totalLines,
            truncated = end < totalLines,
        )
    }

    fun countLines(text: String): Int =
        if (text.isEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith('\n')) 0 else 1

    fun resolvePath(baseDir: File, raw: String): File {
        val f = File(raw)
        return (if (f.isAbsolute) f else File(baseDir, raw)).canonicalFile
    }

    private val HEX = "0123456789abcdef".toCharArray()

    fun sha256Hex(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return toHex(digest.digest())
    }

    fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        return String(out)
    }

    fun moveAtomically(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun atomicWriteBytes(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: error("Missing parent dir for ${target.path}")
        parent.mkdirs()
        val tmp = Files.createTempFile(parent.toPath(), ".tmp-", "-" + target.name)
        try {
            Files.write(tmp, bytes)
            moveAtomically(tmp.toFile(), target)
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
        if (trimmed.length > 512 || '\\' in trimmed || ':' in trimmed || trimmed.any { it.code < 0x20 || it.code == 0x7F }) {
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

    private fun tryNativeCowCopyDirectory(source: File, target: File): Boolean {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        val cmd = when {
            "mac" in os -> listOf("/bin/cp", "-cRp", "--", source.absolutePath, target.absolutePath)
            "linux" in os -> listOf("cp", "-R", "-P", "--preserve=mode,timestamps", "--reflink=auto", "--", source.absolutePath, target.absolutePath)
            else -> return false
        }
        if (!source.isDirectory || Files.isSymbolicLink(source.toPath())) return false
        val dstPath = target.toPath()
        if (Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS) &&
            !(target.isDirectory && !Files.isSymbolicLink(dstPath) && target.list().isNullOrEmpty() && target.delete())
        ) return false
        target.parentFile?.mkdirs()
        var proc: Process? = null
        return try {
            proc = ProcessBuilder(cmd).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val ok = proc.waitFor(10, TimeUnit.MINUTES) && proc.exitValue() == 0 && target.isDirectory
            if (!ok) { proc.destroyForcibly(); deleteRecursivelySafe(target) }
            ok
        } catch (e: InterruptedException) {
            proc?.destroyForcibly(); deleteRecursivelySafe(target); Thread.currentThread().interrupt(); throw e
        } catch (_: Throwable) {
            proc?.destroyForcibly(); deleteRecursivelySafe(target); false
        }
    }

    fun copyDirectory(source: File, target: File) {
        if (!source.exists()) return
        if (tryNativeCowCopyDirectory(source, target)) return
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

    private fun deletePathClearingReadOnly(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (_: IOException) {
            runCatching { path.toFile().setWritable(true) }
            Files.deleteIfExists(path)
        }
    }

    fun deleteRecursivelySafe(target: File) {
        val rootPath = target.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(rootPath) || !Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            deletePathClearingReadOnly(rootPath)
            return
        }
        Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                deletePathClearingReadOnly(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                deletePathClearingReadOnly(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }
}
