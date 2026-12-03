package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import java.io.File
import java.nio.file.Files

class WorkspaceManager(private val sourceStore: SourceStore) {

    fun workspaceDir(sessionId: SessionId): File = File(sourceStore.workspacesDir, sessionId.value)

    fun createWorkspace(sessionId: SessionId, revisionId: RevisionId): String {
        val dir = workspaceDir(sessionId)
        sourceStore.checkoutRevision(revisionId, dir)
        return "workspaces/${sessionId.value}"
    }

    fun deleteWorkspace(sessionId: SessionId): Boolean {
        val dir = workspaceDir(sessionId)
        val existed = dir.exists()
        FileUtils.deleteRecursivelySafe(dir)
        return existed
    }

    fun ownsPath(ownedPaths: List<String>, relPath: String): Boolean {
        return ownedPaths.any { pattern ->
            val p = pattern.trimEnd('/')
            relPath == pattern || (pattern.endsWith("/") && relPath.startsWith(pattern)) || relPath.startsWith("$p/")
        }
    }

    fun isWritablePath(ownedPaths: List<String>, relPath: String): Boolean {
        if (relPath in fileConfig.protectedPaths) return false
        if (relPath.startsWith(".")) return false
        if (relPath.startsWith(fileConfig.scratchPrefix)) return true
        return ownsPath(ownedPaths, relPath)
    }

    fun listChangedFiles(session: SessionRecord): List<String> {
        val dir = workspaceDir(session.id)
        if (!dir.isDirectory) return emptyList()
        val base = sourceStore.revisionManifest(session.baseRevisionId).files
        val current = sourceStore.ingestDirectory(dir).files
        return (base.keys + current.keys)
            .distinct()
            .filter { base[it]?.sha256 != current[it]?.sha256 }
            .sorted()
    }

    fun listFiles(session: SessionRecord, ownedPaths: List<String>, req: ListFilesRequest): ListFilesResponse {
        val dir = workspaceDir(session.id)
        if (!dir.isDirectory) finishCall(HttpStatus.NotFound.subStatus("工作区目录不存在"))

        val normDir = FileUtils.normalizeRelativePath(req.path, allowEmpty = true)
        val target = FileUtils.resolveSafePath(dir, normDir, allowEmpty = true)
        if (!target.exists() || !target.isDirectory) {
            finishCall(HttpStatus.NotFound.subStatus("目录不存在: $normDir"))
        }

        val maxDepth = (req.maxDepth ?: if (req.recursive) 8 else 1).coerceIn(1, 8)
        val maxEntries = fileConfig.maxListEntries
        val basePath = dir.toPath().toAbsolutePath().normalize()
        val entries = mutableListOf<WorkspaceFileEntry>()
        var truncated = false

        fun walk(current: File, depth: Int) {
            if (entries.size >= maxEntries) {
                truncated = true
                return
            }
            val children = current.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name })) ?: return
            for (child in children) {
                if (entries.size >= maxEntries) {
                    truncated = true
                    return
                }
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.name == ".git" || child.name == ".lake") continue
                val rel = basePath.relativize(child.toPath().toAbsolutePath().normalize()).toString().replace('\\', '/')
                val type = if (child.isDirectory) WorkspaceEntryType.DIRECTORY else WorkspaceEntryType.FILE
                entries.add(
                    WorkspaceFileEntry(
                        path = rel,
                        name = child.name,
                        type = type,
                        size = if (child.isFile) child.length() else 0L,
                        owned = isWritablePath(ownedPaths, rel),
                    )
                )
                if (child.isDirectory && req.recursive && depth < maxDepth) {
                    walk(child, depth + 1)
                }
            }
        }

        walk(target, 1)
        return ListFilesResponse(path = normDir, truncated = truncated, entries = entries)
    }

    fun readFile(session: SessionRecord, ownedPaths: List<String>, req: ReadFileRequest): ReadFileResponse {
        val dir = workspaceDir(session.id)
        val norm = FileUtils.normalizeRelativePath(req.path)
        val file = FileUtils.resolveSafePath(dir, norm)
        if (!file.exists() || !file.isFile) {
            finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
        }
        val size = file.length()
        if (size > fileConfig.maxReadBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("文件大小超过读取限制 (${fileConfig.maxReadBytes} bytes)"))
        }
        val bytes = file.readBytes()
        val sha = FileUtils.sha256Hex(bytes)
        val text = bytes.toString(Charsets.UTF_8)
        val lines = text.split('\n')
        val totalLines = lines.size
        val start = (req.startLine ?: 1).coerceIn(1, totalLines.coerceAtLeast(1))
        val maxLines = fileConfig.maxReadLines.coerceAtLeast(1)
        val requestedEnd = req.endLine ?: (start + maxLines - 1)
        if (requestedEnd < start) finishCall(HttpStatus.BadRequest.subStatus("endLine 不能小于 startLine"))
        val end = requestedEnd.coerceAtMost(totalLines).coerceAtMost(start + maxLines - 1)
        val sliceContent = if (totalLines == 0) "" else lines.subList(start - 1, end).joinToString("\n")
        val truncated = end < totalLines && req.endLine == null
        return ReadFileResponse(
            path = norm,
            content = sliceContent,
            startLine = start,
            endLine = end,
            totalLines = totalLines,
            truncated = truncated,
            size = size,
            sha256 = sha,
            owned = isWritablePath(ownedPaths, norm),
        )
    }

    fun writeFile(session: SessionRecord, ownedPaths: List<String>, req: WriteFileRequest): WriteFileResponse {
        val dir = workspaceDir(session.id)
        val norm = FileUtils.normalizeRelativePath(req.path)
        if (!isWritablePath(ownedPaths, norm)) {
            finishCall(HttpStatus.PathNotOwned.subStatus("路径 '$norm' 不在当前任务允许修改范围内"))
        }
        val bytes = req.content.toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > fileConfig.maxWriteBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("写入内容超过限制 (${fileConfig.maxWriteBytes} bytes)"))
        }
        val file = FileUtils.resolveSafePath(dir, norm)
        val existed = file.exists()
        if (existed && !file.isFile) {
            finishCall(HttpStatus.BadRequest.subStatus("目标路径是目录，不能覆盖写入: $norm"))
        }
        if (req.expectedSha256 != null) {
            if (!existed) {
                finishCall(HttpStatus.PreconditionConflict.subStatus("文件不存在，与 expectedSha256 不匹配"))
            }
            val currentSha = FileUtils.sha256File(file)
            if (currentSha != req.expectedSha256) {
                finishCall(HttpStatus.PreconditionConflict.subStatus("文件已被修改 (current=$currentSha)"))
            }
        }
        FileUtils.atomicWriteBytes(file, bytes)
        val totalLines = req.content.split('\n').size
        return WriteFileResponse(
            path = norm,
            created = !existed,
            size = bytes.size.toLong(),
            totalLines = totalLines,
            sha256 = FileUtils.sha256Hex(bytes),
        )
    }

    fun deleteFile(session: SessionRecord, ownedPaths: List<String>, req: DeleteFileRequest): DeleteFileResponse {
        val dir = workspaceDir(session.id)
        val norm = FileUtils.normalizeRelativePath(req.path)
        if (!isWritablePath(ownedPaths, norm)) {
            finishCall(HttpStatus.PathNotOwned.subStatus("路径 '$norm' 不在当前任务允许删除范围内"))
        }
        val file = FileUtils.resolveSafePath(dir, norm)
        if (!file.exists()) {
            finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
        }
        if (!file.isFile) {
            finishCall(HttpStatus.BadRequest.subStatus("仅允许删除普通文件: $norm"))
        }
        if (req.expectedSha256 != null) {
            val currentSha = FileUtils.sha256File(file)
            if (currentSha != req.expectedSha256) {
                finishCall(HttpStatus.PreconditionConflict.subStatus("文件 SHA-256 不匹配，拒绝删除"))
            }
        }
        val deleted = file.delete()
        return DeleteFileResponse(path = norm, deleted = deleted)
    }

    fun replaceFile(session: SessionRecord, ownedPaths: List<String>, req: ReplaceFileRequest): ReplaceFileResponse {
        val dir = workspaceDir(session.id)
        val norm = FileUtils.normalizeRelativePath(req.path)
        if (!isWritablePath(ownedPaths, norm)) {
            finishCall(HttpStatus.PathNotOwned.subStatus("路径 '$norm' 不在当前任务允许修改范围内"))
        }
        if (req.oldText.isEmpty()) {
            finishCall(HttpStatus.BadRequest.subStatus("oldText 不能为空"))
        }
        val file = FileUtils.resolveSafePath(dir, norm)
        if (!file.exists() || !file.isFile) {
            finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
        }
        val oldBytes = file.readBytes()
        val currentSha = FileUtils.sha256Hex(oldBytes)
        if (req.expectedSha256 != null && currentSha != req.expectedSha256) {
            finishCall(HttpStatus.PreconditionConflict.subStatus("文件 SHA-256 已变化"))
        }
        val original = oldBytes.toString(Charsets.UTF_8)
        var count = 0
        var idx = original.indexOf(req.oldText)
        while (idx >= 0) {
            count++
            idx = original.indexOf(req.oldText, idx + req.oldText.length)
        }
        if (!req.replaceAll) {
            if (count != req.expectedOccurrences) {
                finishCall(
                    HttpStatus.PreconditionConflict.subStatus("匹配次数不符合预期 (actual=$count, expected=${req.expectedOccurrences})"),
                    mapOf("actualOccurrences" to count, "expectedOccurrences" to req.expectedOccurrences)
                )
            }
        } else if (count == 0) {
            finishCall(
                HttpStatus.PreconditionConflict.subStatus("未找到待替换文本"),
                mapOf("actualOccurrences" to 0)
            )
        }

        val updated = original.replace(req.oldText, req.newText)
        val newBytes = updated.toByteArray(Charsets.UTF_8)
        if (newBytes.size.toLong() > fileConfig.maxWriteBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("替换后文件超过写入大小限制"))
        }
        FileUtils.atomicWriteBytes(file, newBytes)
        return ReplaceFileResponse(
            path = norm,
            replacements = count,
            size = newBytes.size.toLong(),
            totalLines = updated.split('\n').size,
            sha256 = FileUtils.sha256Hex(newBytes),
        )
    }
}
