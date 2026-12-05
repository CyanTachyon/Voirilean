package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import java.io.File
import java.nio.file.Files

class WorkspaceManager(private val sourceStore: SourceStore) {

    fun workspaceDir(sessionId: SessionId): File = File(sourceStore.workspacesDir, sessionId.value)

    fun createWorkspace(
        projectId: ProjectId,
        sessionId: SessionId,
        revisionId: RevisionId,
        card: CardRecord,
    ): String {
        val dir = workspaceDir(sessionId)
        sourceStore.checkoutRevision(projectId, revisionId, dir)
        materializeCardTargetAndNote(dir, card)
        return "workspaces/${sessionId.value}"
    }

    fun materializeCardTargetAndNote(dir: File, card: CardRecord) {
        if (!card.targetPath.isNullOrBlank() && card.targetCode != null) {
            val targetFile = FileUtils.resolveSafePath(dir, card.targetPath)
            targetFile.setWritable(true)
            FileUtils.atomicWriteText(targetFile, card.targetCode)
            runCatching { targetFile.setReadOnly() }
        }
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

    fun isWritablePath(ownedPaths: List<String>, relPath: String, cardKind: CardKind = CardKind.PROOF): Boolean {
        if (relPath in fileConfig.protectedPaths) return false
        if (relPath.startsWith("src/Targets/")) return false
        if (relPath.startsWith("src/Specs/") && cardKind != CardKind.SPEC) return false
        if (relPath == "OVERVIEW.md" || relPath.startsWith("docs/")) return false
        if (relPath.startsWith(".")) return false
        if (relPath.startsWith(fileConfig.scratchPrefix)) return true
        if ((relPath.startsWith("src/Impl/") || relPath.startsWith("src/Specs/")) && !relPath.endsWith(".lean")) {
            return false
        }
        return ownsPath(ownedPaths, relPath)
    }

    fun listChangedFiles(session: SessionRecord, excludePaths: Set<String> = emptySet()): List<String> {
        val dir = workspaceDir(session.id)
        if (!dir.isDirectory) return emptyList()
        val base = sourceStore.revisionManifest(session.projectId, session.baseRevisionId).files
        val current = sourceStore.scanDirectoryHashes(dir)
        return (base.keys + current.keys)
            .distinct()
            .filter { it !in excludePaths && base[it]?.sha256 != current[it]?.sha256 }
            .sorted()
    }

    fun listFilesInProject(projectId: ProjectId, relDir: String = "", recursive: Boolean = false): List<WorkspaceFileEntry> {
        val root = sourceStore.mainlineDir(projectId)
        if (!root.isDirectory) return emptyList()
        return listFilesInDir(root, ownedPaths = emptyList(), rawDir = relDir, recursive = recursive, maxDepth = if (recursive) 6 else 1).entries
    }

    fun listAllProjectFilesWithTargets(projectId: ProjectId, projectCards: List<CardRecord>): List<WorkspaceFileEntry> {
        val map = linkedMapOf<String, WorkspaceFileEntry>()
        for (entry in listFilesInProject(projectId, "", recursive = true)) {
            map[entry.path] = entry
        }
        for (card in projectCards) {
            if (card.status.isVoided()) continue
            val tp = card.targetPath?.trim()?.takeIf { it.isNotBlank() } ?: continue
            val code = card.targetCode ?: continue
            if (tp !in map) {
                val parts = tp.split('/')
                for (i in 1 until parts.size) {
                    val dirPath = parts.subList(0, i).joinToString("/")
                    if (dirPath !in map) {
                        map[dirPath] = WorkspaceFileEntry(
                            path = dirPath,
                            name = parts[i - 1],
                            type = WorkspaceEntryType.DIRECTORY,
                            size = 0L,
                            owned = false,
                        )
                    }
                }
                map[tp] = WorkspaceFileEntry(
                    path = tp,
                    name = parts.last(),
                    type = WorkspaceEntryType.FILE,
                    size = code.toByteArray(Charsets.UTF_8).size.toLong(),
                    owned = false,
                )
            }
        }
        return map.values
            .map { e -> e.copy(owned = e.path == "docs" || e.path.startsWith("docs/")) }
            .sortedWith(compareBy({ it.type != WorkspaceEntryType.DIRECTORY }, { it.path }))
    }

    fun isLikelyBinary(path: String, bytes: ByteArray): Boolean {
        val dot = path.lastIndexOf('.')
        val ext = if (dot >= 0) path.substring(dot).lowercase() else ""
        if (ext in BINARY_EXTENSIONS) return true
        val sampleLen = minOf(bytes.size, 4096)
        for (i in 0 until sampleLen) {
            if (bytes[i].toInt() == 0) return true
        }
        return false
    }

    fun readProjectFile(projectId: ProjectId, rawPath: String, startLine: Int? = null, endLine: Int? = null): ProjectDocReadResponse {
        val root = sourceStore.mainlineDir(projectId)
        val norm = FileUtils.normalizeRelativePath(rawPath)
        val file = FileUtils.resolveSafePath(root, norm)
        if (!file.isFile) finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
        val headSample = ByteArray(minOf(file.length(), 4096L).toInt()).also { buf ->
            if (buf.isNotEmpty()) file.inputStream().use { it.read(buf) }
        }
        if (isLikelyBinary(norm, headSample)) {
            finishCall(
                HttpStatus.BadRequest.subStatus(
                    "该文件 ($norm) 为二进制文件，请使用下载接口 (GET /work/project/${projectId.value}/doc/download?path=$norm 或 scripts/vl.sh download --project ${projectId.value} $norm) 下载后查看"
                )
            )
        }
        if (file.length() > fileConfig.maxReadBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("文件大小超过文本读取限制，请使用下载接口"))
        }
        val bytes = file.readBytes()
        val text = bytes.toString(Charsets.UTF_8)
        val content = if (startLine != null || endLine != null) {
            val lines = text.split('\n')
            val s = (startLine ?: 1).coerceIn(1, lines.size.coerceAtLeast(1))
            val e = (endLine ?: lines.size).coerceIn(s, lines.size.coerceAtLeast(1))
            lines.subList(s - 1, e).joinToString("\n")
        } else {
            text
        }
        return ProjectDocReadResponse(
            projectId = projectId,
            path = norm,
            content = content,
            sha256 = FileUtils.sha256Hex(bytes),
            size = bytes.size.toLong(),
        )
    }

    fun readProjectFileRaw(projectId: ProjectId, rawPath: String): Pair<String, ByteArray> {
        val root = sourceStore.mainlineDir(projectId)
        val norm = FileUtils.normalizeRelativePath(rawPath)
        val file = FileUtils.resolveSafePath(root, norm)
        if (!file.isFile) finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
        if (file.length() > fileConfig.maxDocUploadBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("文件大小超过下载上限 (${fileConfig.maxDocUploadBytes} bytes)"))
        }
        return norm to file.readBytes()
    }

    companion object {
        private val BINARY_EXTENSIONS = setOf(
            ".pdf", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".ico",
            ".zip", ".tar", ".gz", ".zst", ".7z", ".xz", ".bin", ".exe", ".so",
            ".dylib", ".olean", ".docx", ".pptx", ".xlsx",
        )
    }

    fun listFiles(session: SessionRecord, ownedPaths: List<String>, req: ListFilesRequest, cardKind: CardKind = CardKind.PROOF): ListFilesResponse {
        val dir = workspaceDir(session.id)
        if (!dir.isDirectory) finishCall(HttpStatus.NotFound.subStatus("工作区目录不存在"))
        return listFilesInDir(
            dir = dir,
            ownedPaths = ownedPaths,
            rawDir = req.path,
            recursive = req.recursive,
            maxDepth = (req.maxDepth ?: if (req.recursive) 8 else 1).coerceIn(1, 8),
            cardKind = cardKind,
        )
    }

    private fun listFilesInDir(
        dir: File,
        ownedPaths: List<String>,
        rawDir: String,
        recursive: Boolean,
        maxDepth: Int,
        cardKind: CardKind = CardKind.PROOF,
    ): ListFilesResponse {
        val normDir = FileUtils.normalizeRelativePath(rawDir, allowEmpty = true)
        val target = FileUtils.resolveSafePath(dir, normDir, allowEmpty = true)
        if (!target.exists() || !target.isDirectory) {
            finishCall(HttpStatus.NotFound.subStatus("目录不存在: $normDir"))
        }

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
                        owned = isWritablePath(ownedPaths, rel, cardKind),
                    )
                )
                if (child.isDirectory && recursive && depth < maxDepth) {
                    walk(child, depth + 1)
                }
            }
        }

        walk(target, 1)
        return ListFilesResponse(path = normDir, truncated = truncated, entries = entries)
    }

    fun readFile(session: SessionRecord, ownedPaths: List<String>, req: ReadFileRequest, cardKind: CardKind = CardKind.PROOF): ReadFileResponse {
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
        val truncated = end < totalLines
        return ReadFileResponse(
            path = norm,
            content = sliceContent,
            startLine = start,
            endLine = end,
            totalLines = totalLines,
            truncated = truncated,
            size = size,
            sha256 = sha,
            owned = isWritablePath(ownedPaths, norm, cardKind),
        )
    }

    fun writeFile(session: SessionRecord, ownedPaths: List<String>, req: WriteFileRequest, cardKind: CardKind = CardKind.PROOF): WriteFileResponse {
        val dir = workspaceDir(session.id)
        val norm = FileUtils.normalizeRelativePath(req.path)
        if (!isWritablePath(ownedPaths, norm, cardKind)) {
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

    fun deleteFile(session: SessionRecord, ownedPaths: List<String>, req: DeleteFileRequest, cardKind: CardKind = CardKind.PROOF): DeleteFileResponse {
        val dir = workspaceDir(session.id)
        val norm = FileUtils.normalizeRelativePath(req.path)
        if (!isWritablePath(ownedPaths, norm, cardKind)) {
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

    fun replaceFile(session: SessionRecord, ownedPaths: List<String>, req: ReplaceFileRequest, cardKind: CardKind = CardKind.PROOF): ReplaceFileResponse {
        val dir = workspaceDir(session.id)
        val norm = FileUtils.normalizeRelativePath(req.path)
        if (!isWritablePath(ownedPaths, norm, cardKind)) {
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
