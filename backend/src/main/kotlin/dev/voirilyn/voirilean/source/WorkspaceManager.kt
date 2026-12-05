package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.SessionFiles
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus

/**
 * 100% virtual overlay workspace manager backed by PostgreSQL (`revisions.manifest_json` + `session_files`)
 * and immutable blobs in `SourceStore.objectsDir`.
 *
 * Zero physical checkouts (`mainline/` or `workspaces/`) exist on the central server disk.
 */
class WorkspaceManager(
    private val sourceStore: SourceStore,
    private val sessionFiles: SessionFiles,
) {
    suspend fun deleteWorkspace(sessionId: SessionId): Boolean =
        sessionFiles.deleteBySession(sessionId) > 0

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

    /**
     * Computes the session's virtual file tree:
     * base revision manifest + `session_files` overlay + authoritative `card.targetCode` from DB.
     */
    suspend fun effectiveSessionFiles(
        session: SessionRecord,
        card: CardRecord,
        includeScratch: Boolean = true,
        baseFilesOverride: Map<String, FileEntry>? = null,
    ): MutableMap<String, FileEntry> {
        val merged = (baseFilesOverride ?: sourceStore.revisionManifest(session.baseRevisionId)).toMutableMap()
        val scratchPrefix = fileConfig.scratchPrefix
        for (row in sessionFiles.listBySession(session.id)) {
            if (!includeScratch && row.path.startsWith(scratchPrefix)) continue
            if (row.deleted || row.blobSha256 == null) {
                merged.remove(row.path)
            } else {
                merged[row.path] = FileEntry(sha256 = row.blobSha256, size = row.size)
            }
        }
        if (!card.targetPath.isNullOrBlank() && card.targetCode != null) {
            merged[card.targetPath] = sourceStore.putObjectBytes(card.targetCode.toByteArray(Charsets.UTF_8))
        }
        return merged
    }

    /**
     * Fast single-path lookup inside a session's virtual overlay without loading all overlay rows
     * or hashing `card.targetCode` on unrelated files.
     */
    private suspend fun resolveSessionFileEntry(
        session: SessionRecord,
        card: CardRecord,
        normPath: String,
    ): FileEntry? {
        if (normPath == card.targetPath && card.targetCode != null) {
            val bytes = card.targetCode.toByteArray(Charsets.UTF_8)
            return FileEntry(sha256 = FileUtils.sha256Hex(bytes), size = bytes.size.toLong())
        }
        val overlayRow = sessionFiles.find(session.id, normPath)
        if (overlayRow != null) {
            return if (overlayRow.deleted || overlayRow.blobSha256 == null) {
                null
            } else {
                FileEntry(sha256 = overlayRow.blobSha256, size = overlayRow.size)
            }
        }
        return sourceStore.revisionManifest(session.baseRevisionId)[normPath]
    }

    /**
     * Returns overlay changes (excluding `scratch/` and [excludePaths]) directly from `session_files`
     * in O(overlay size) with zero filesystem scanning or SHA-256 rehashing.
     */
    suspend fun sessionOverlayChanges(
        session: SessionRecord,
        excludePaths: Set<String> = emptySet(),
    ): Map<String, FileEntry?> {
        val scratchPrefix = fileConfig.scratchPrefix
        val baseFiles = sourceStore.revisionManifest(session.baseRevisionId)
        val out = linkedMapOf<String, FileEntry?>()
        for (row in sessionFiles.listBySession(session.id)) {
            if (row.path.startsWith(scratchPrefix) || row.path in excludePaths) continue
            if (row.deleted || row.blobSha256 == null) {
                if (row.path in baseFiles) out[row.path] = null
            } else {
                val baseEntry = baseFiles[row.path]
                if (baseEntry?.sha256 != row.blobSha256) {
                    out[row.path] = FileEntry(row.blobSha256, row.size)
                }
            }
        }
        return out
    }

    suspend fun pruneUnchangedOverlay(
        session: SessionRecord,
        oldBase: Map<String, FileEntry>,
    ): Set<String> {
        val scratchPrefix = fileConfig.scratchPrefix
        val rows = sessionFiles.listBySession(session.id)
        val stalePaths = mutableListOf<String>()
        val remainingChangedKeys = linkedSetOf<String>()
        for (row in rows) {
            if (row.path.startsWith(scratchPrefix)) continue
            val matchesOldBase = if (row.deleted || row.blobSha256 == null) {
                row.path !in oldBase
            } else {
                oldBase[row.path]?.sha256 == row.blobSha256
            }
            if (matchesOldBase) {
                stalePaths.add(row.path)
            } else {
                remainingChangedKeys.add(row.path)
            }
        }
        if (stalePaths.isNotEmpty()) {
            sessionFiles.deletePaths(session.id, stalePaths)
        }
        return remainingChangedKeys
    }

    suspend fun listChangedFiles(session: SessionRecord, excludePaths: Set<String> = emptySet()): List<String> =
        sessionOverlayChanges(session, excludePaths).keys.sorted()

    suspend fun listFiles(
        session: SessionRecord,
        card: CardRecord,
        req: ListFilesRequest,
    ): ListFilesResponse {
        val files = effectiveSessionFiles(session, card)
        return listFilesFromMap(
            files = files,
            rawDir = req.path,
            recursive = req.recursive,
            maxDepth = (req.maxDepth ?: if (req.recursive) 8 else 1).coerceIn(1, 8),
            isOwned = { path -> isWritablePath(card.ownedPaths, path, card.kind) },
        )
    }

    suspend fun readFile(
        session: SessionRecord,
        card: CardRecord,
        req: ReadFileRequest,
    ): ReadFileResponse {
        val norm = FileUtils.normalizeRelativePath(req.path)
        val (text, entry) = if (norm == card.targetPath && card.targetCode != null) {
            val bytes = card.targetCode.toByteArray(Charsets.UTF_8)
            card.targetCode to FileEntry(sha256 = FileUtils.sha256Hex(bytes), size = bytes.size.toLong())
        } else {
            val resolved = resolveSessionFileEntry(session, card, norm)
                ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
            if (resolved.size > fileConfig.maxReadBytes) {
                finishCall(HttpStatus.PayloadTooLarge.subStatus("文件大小超过读取限制 (${fileConfig.maxReadBytes} bytes)"))
            }
            sourceStore.readObjectBytes(resolved.sha256).toString(Charsets.UTF_8) to resolved
        }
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
            size = entry.size,
            sha256 = entry.sha256,
            owned = isWritablePath(card.ownedPaths, norm, card.kind),
        )
    }

    suspend fun writeFile(
        session: SessionRecord,
        card: CardRecord,
        req: WriteFileRequest,
    ): WriteFileResponse {
        val norm = FileUtils.normalizeRelativePath(req.path)
        if (!isWritablePath(card.ownedPaths, norm, card.kind)) {
            finishCall(HttpStatus.PathNotOwned.subStatus("路径 '$norm' 不在当前任务允许修改范围内"))
        }
        val bytes = req.content.toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > fileConfig.maxWriteBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("写入内容超过限制 (${fileConfig.maxWriteBytes} bytes)"))
        }
        val existing = resolveSessionFileEntry(session, card, norm)
        if (req.expectedSha256 != null) {
            if (existing == null) {
                finishCall(HttpStatus.PreconditionConflict.subStatus("文件不存在，与 expectedSha256 不匹配"))
            }
            if (existing.sha256 != req.expectedSha256) {
                finishCall(HttpStatus.PreconditionConflict.subStatus("文件已被修改 (current=${existing.sha256})"))
            }
        }
        val blob = sourceStore.putObjectBytes(bytes)
        sessionFiles.upsert(session.id, norm, blob.sha256, blob.size, deleted = false)
        return WriteFileResponse(
            path = norm,
            created = existing == null,
            size = blob.size,
            totalLines = req.content.split('\n').size,
            sha256 = blob.sha256,
        )
    }

    suspend fun deleteFile(
        session: SessionRecord,
        card: CardRecord,
        req: DeleteFileRequest,
    ): DeleteFileResponse {
        val norm = FileUtils.normalizeRelativePath(req.path)
        if (!isWritablePath(card.ownedPaths, norm, card.kind)) {
            finishCall(HttpStatus.PathNotOwned.subStatus("路径 '$norm' 不在当前任务允许删除范围内"))
        }
        val existing = resolveSessionFileEntry(session, card, norm)
            ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
        if (req.expectedSha256 != null && existing.sha256 != req.expectedSha256) {
            finishCall(HttpStatus.PreconditionConflict.subStatus("文件 SHA-256 不匹配，拒绝删除"))
        }
        sessionFiles.upsert(session.id, norm, blobSha256 = null, size = 0L, deleted = true)
        return DeleteFileResponse(path = norm, deleted = true)
    }

    suspend fun replaceFile(
        session: SessionRecord,
        card: CardRecord,
        req: ReplaceFileRequest,
    ): ReplaceFileResponse {
        val norm = FileUtils.normalizeRelativePath(req.path)
        if (!isWritablePath(card.ownedPaths, norm, card.kind)) {
            finishCall(HttpStatus.PathNotOwned.subStatus("路径 '$norm' 不在当前任务允许修改范围内"))
        }
        if (req.oldText.isEmpty()) {
            finishCall(HttpStatus.BadRequest.subStatus("oldText 不能为空"))
        }
        val existing = resolveSessionFileEntry(session, card, norm)
            ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
        if (req.expectedSha256 != null && existing.sha256 != req.expectedSha256) {
            finishCall(HttpStatus.PreconditionConflict.subStatus("文件 SHA-256 已变化"))
        }
        val original = sourceStore.readObjectBytes(existing.sha256).toString(Charsets.UTF_8)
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
        val blob = sourceStore.putObjectBytes(newBytes)
        sessionFiles.upsert(session.id, norm, blob.sha256, blob.size, deleted = false)
        return ReplaceFileResponse(
            path = norm,
            replacements = count,
            size = blob.size,
            totalLines = updated.split('\n').size,
            sha256 = blob.sha256,
        )
    }

    companion object {
        fun listFilesFromMap(
            files: Map<String, FileEntry>,
            rawDir: String,
            recursive: Boolean,
            maxDepth: Int,
            isOwned: (String) -> Boolean,
        ): ListFilesResponse {
            val normDir = FileUtils.normalizeRelativePath(rawDir, allowEmpty = true)
            val prefix = if (normDir.isEmpty()) "" else "$normDir/"
            val matched = files.entries.filter { (path, _) ->
                (prefix.isEmpty() || path.startsWith(prefix)) &&
                    !path.startsWith(".git/") && !path.startsWith(".lake/")
            }
            if (normDir.isNotEmpty() && matched.isEmpty()) {
                finishCall(HttpStatus.NotFound.subStatus("目录不存在: $normDir"))
            }

            val dirs = linkedSetOf<String>()
            val fileEntries = linkedMapOf<String, FileEntry>()
            for ((path, entry) in matched) {
                val rel = if (prefix.isEmpty()) path else path.removePrefix(prefix)
                val parts = rel.split('/')
                val effectiveMax = if (recursive) maxDepth else 1
                for (d in 1 until minOf(parts.size, effectiveMax + 1)) {
                    val dirRel = parts.subList(0, d).joinToString("/")
                    val fullDir = if (prefix.isEmpty()) dirRel else "$prefix$dirRel"
                    dirs.add(fullDir)
                }
                if (parts.size <= effectiveMax) {
                    fileEntries[path] = entry
                }
            }

            val allEntries = mutableListOf<WorkspaceFileEntry>()
            for (d in dirs) {
                allEntries.add(
                    WorkspaceFileEntry(
                        path = d,
                        name = d.substringAfterLast('/'),
                        type = WorkspaceEntryType.DIRECTORY,
                        size = 0L,
                        owned = isOwned(d),
                    )
                )
            }
            for ((p, entry) in fileEntries) {
                allEntries.add(
                    WorkspaceFileEntry(
                        path = p,
                        name = p.substringAfterLast('/'),
                        type = WorkspaceEntryType.FILE,
                        size = entry.size,
                        owned = isOwned(p),
                    )
                )
            }
            allEntries.sortWith(compareBy({ it.type != WorkspaceEntryType.DIRECTORY }, { it.path }))

            val maxEntries = fileConfig.maxListEntries
            val truncated = allEntries.size > maxEntries
            val limited = if (truncated) allEntries.take(maxEntries) else allEntries
            return ListFilesResponse(path = normDir, truncated = truncated, entries = limited)
        }
    }
}
