package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Cards
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.SessionFiles
import dev.voirilyn.voirilean.database.Sessions
import dev.voirilyn.voirilean.database.SqlDatabase
import dev.voirilyn.voirilean.jobs.CardGraphValidator
import dev.voirilyn.voirilean.jobs.ProjectDependencyService
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus

/**
 * 100% virtual overlay workspace manager backed by PostgreSQL (`project_manifests.manifest_json` + `session_files`)
 * and immutable blobs in `SourceStore.objectsDir`.
 *
 * Zero physical checkouts (`mainline/` or `workspaces/`) exist on the central server disk.
 */
class WorkspaceManager(
    private val sourceStore: SourceStore,
    private val projects: Projects,
    private val projectDependencyService: ProjectDependencyService,
    private val sessions: Sessions,
    private val sessionFiles: SessionFiles,
    private val cards: Cards,
) {
    suspend fun deleteWorkspace(sessionId: SessionId): Boolean =
        sessionFiles.deleteBySession(sessionId) > 0

    private suspend fun moduleRootOf(projectId: ProjectId): String =
        projects.findById(projectId)?.moduleRoot
            ?: LeanImportsGenerator.defaultModuleRootFromSlug(projectId.value)

    fun ownsPath(ownedPaths: List<String>, relPath: String): Boolean {
        return ownedPaths.any { pattern ->
            val p = pattern.trimEnd('/')
            val isDirPattern = pattern.endsWith("/") ||
                (!p.endsWith(".lean") && !p.endsWith(".tex") && !p.endsWith(".md"))
            relPath == pattern || (isDirPattern && relPath.startsWith("$p/"))
        }
    }

    fun isWritablePath(
        ownedPaths: List<String>,
        relPath: String,
        cardKind: CardKind = CardKind.PROOF,
        moduleRoot: String,
    ): Boolean {
        val specsPfx = LeanImportsGenerator.specsPrefix(moduleRoot)
        val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
        val umbrella = LeanImportsGenerator.umbrellaPath(moduleRoot)
        if (relPath in fileConfig.protectedPaths || relPath == umbrella) return false
        if (relPath.startsWith(".")) return false
        if (relPath.startsWith("docs/")) return false
        if (relPath.startsWith(fileConfig.scratchPrefix)) return true
        if (cardKind == CardKind.MAINTENANCE) {
            if (relPath.startsWith(implPfx) || relPath.startsWith(specsPfx) || relPath.startsWith("src/Targets/")) {
                if (!relPath.endsWith(".lean") || !LeanImportsGenerator.isSafeLeanModulePath(relPath)) {
                    return false
                }
            }
            return ownsPath(ownedPaths, relPath)
        }
        if (relPath.startsWith("src/Targets/")) return false
        if (relPath.startsWith(specsPfx) && cardKind != CardKind.SPEC) return false
        if (relPath == "OVERVIEW.md") return false
        if (relPath.startsWith(implPfx) || relPath.startsWith(specsPfx)) {
            if (!relPath.endsWith(".lean") || !LeanImportsGenerator.isSafeLeanModulePath(relPath)) {
                return false
            }
        }
        return ownsPath(ownedPaths, relPath)
    }

    /**
     * Computes the session's live virtual file tree:
     * current mainline revision manifest + (for MAINTENANCE cards) owned `src/Targets/<X>.lean` from DB
     * + `session_files` overlay + authoritative `card.targetCode` from DB.
     */
    suspend fun effectiveSessionFiles(
        session: SessionRecord,
        card: CardRecord,
        includeScratch: Boolean = true,
        persistTargetBlob: Boolean = false,
        computeTargetSha: Boolean = persistTargetBlob,
    ): MutableMap<String, FileEntry> {
        val merged = sourceStore.currentManifest(session.projectId).toMutableMap()
        if (card.kind == CardKind.MAINTENANCE) {
            for (tc in CardGraphValidator.ownedTargetCodes(card.ownedPaths)) {
                val tCard = cards.findByProjectAndCode(session.projectId, tc) ?: continue
                if (tCard.status.isVoided() || tCard.targetCode == null) continue
                val bytes = tCard.targetCode.toByteArray(Charsets.UTF_8)
                merged["src/Targets/$tc.lean"] = when {
                    persistTargetBlob -> sourceStore.putObjectBytes(bytes)
                    computeTargetSha -> FileEntry(sha256 = FileUtils.sha256Hex(bytes), size = bytes.size.toLong())
                    else -> FileEntry(sha256 = "", size = bytes.size.toLong())
                }
            }
        }
        val scratchPrefix = fileConfig.scratchPrefix
        for (row in sessionFiles.listBySession(session.id)) {
            if (!includeScratch && row.path.startsWith(scratchPrefix)) continue
            if (row.deleted || row.blobSha256 == null) {
                merged.remove(row.path)
            } else {
                merged[row.path] = FileEntry(sha256 = row.blobSha256, size = row.size)
            }
        }
        val targetPath = card.targetPath
        if (!targetPath.isNullOrBlank() && card.targetCode != null) {
            val bytes = card.targetCode.toByteArray(Charsets.UTF_8)
            merged[targetPath] = when {
                persistTargetBlob -> sourceStore.putObjectBytes(bytes)
                computeTargetSha -> FileEntry(sha256 = FileUtils.sha256Hex(bytes), size = bytes.size.toLong())
                else -> FileEntry(sha256 = "", size = bytes.size.toLong())
            }
        }
        return merged
    }

    private suspend fun resolveBaseFileEntry(
        projectId: ProjectId,
        card: CardRecord?,
        normPath: String,
        persistTargetBlob: Boolean = false,
    ): FileEntry? {
        if (normPath.startsWith(fileConfig.scratchPrefix)) return null
        if (card != null && card.kind == CardKind.MAINTENANCE &&
            normPath.startsWith("src/Targets/") && normPath.endsWith(".lean") &&
            ownsPath(card.ownedPaths, normPath)
        ) {
            val tc = normPath.removePrefix("src/Targets/").removeSuffix(".lean")
            if ('/' !in tc && tc.isNotEmpty()) {
                val tCard = cards.findByProjectAndCode(projectId, tc)
                if (tCard != null && !tCard.status.isVoided() && tCard.targetCode != null) {
                    val bytes = tCard.targetCode.toByteArray(Charsets.UTF_8)
                    return if (persistTargetBlob) {
                        sourceStore.putObjectBytes(bytes)
                    } else {
                        FileEntry(sha256 = FileUtils.sha256Hex(bytes), size = bytes.size.toLong())
                    }
                }
            }
        }
        return sourceStore.findMainlineFile(projectId, normPath)
    }

    /**
     * Fast single-path lookup inside a session's live virtual overlay without loading all overlay rows
     * or deserializing the entire project manifest.
     */
    private suspend fun resolveSessionFileEntry(
        session: SessionRecord,
        card: CardRecord?,
        normPath: String,
        mainEntry: FileEntry? = null,
        hasMainEntry: Boolean = false,
        persistTargetBlob: Boolean = false,
    ): FileEntry? {
        val overlayRow = sessionFiles.find(session.id, normPath)
        if (overlayRow != null) {
            return if (overlayRow.deleted || overlayRow.blobSha256 == null) {
                null
            } else {
                FileEntry(sha256 = overlayRow.blobSha256, size = overlayRow.size)
            }
        }
        return if (hasMainEntry) mainEntry else resolveBaseFileEntry(session.projectId, card, normPath, persistTargetBlob)
    }

    private suspend fun commitOverlayFileInTx(
        sessionId: SessionId,
        normPath: String,
        blob: FileEntry,
        mainEntry: FileEntry?,
    ): FileEntry = if (mainEntry != null && mainEntry.sha256 == blob.sha256) {
        sessionFiles.delete(sessionId, normPath)
        mainEntry
    } else {
        sessionFiles.upsert(sessionId, normPath, blob.sha256, blob.size)
        blob
    }

    private fun countLines(text: String): Int = text.count { it == '\n' } + 1

    /**
     * Returns overlay changes relative to live mainline (excluding `scratch/` and [excludePaths])
     * directly from `session_files` in O(overlay size) with zero filesystem scanning or SHA-256 rehashing.
     */
    suspend fun sessionOverlayChanges(
        session: SessionRecord,
        excludePaths: Set<String> = emptySet(),
        baseFiles: Map<String, FileEntry>? = null,
        card: CardRecord? = null,
    ): Map<String, FileEntry?> {
        val scratchPrefix = fileConfig.scratchPrefix
        val mainline = baseFiles ?: sourceStore.currentManifest(session.projectId)
        val out = linkedMapOf<String, FileEntry?>()
        for (row in sessionFiles.listBySession(session.id)) {
            if (row.path.startsWith(scratchPrefix) || row.path in excludePaths) continue
            val baseEntry = if (card != null && card.kind == CardKind.MAINTENANCE &&
                row.path.startsWith("src/Targets/") && row.path.endsWith(".lean") &&
                ownsPath(card.ownedPaths, row.path)
            ) {
                resolveBaseFileEntry(session.projectId, card, row.path, persistTargetBlob = false)
            } else {
                mainline[row.path]
            }
            if (row.deleted || row.blobSha256 == null) {
                if (baseEntry != null) out[row.path] = null
            } else {
                if (baseEntry?.sha256 != row.blobSha256) {
                    out[row.path] = FileEntry(row.blobSha256, row.size)
                }
            }
        }
        return out
    }

    suspend fun listChangedFiles(
        session: SessionRecord,
        excludePaths: Set<String> = emptySet(),
        card: CardRecord? = null,
    ): List<String> = sessionOverlayChanges(session, excludePaths, card = card).keys.sorted()

    suspend fun listFiles(
        session: SessionRecord,
        card: CardRecord,
        req: ListFilesRequest,
    ): ListFilesResponse {
        val modRoot = moduleRootOf(session.projectId)
        val files = effectiveSessionFiles(session, card)
        // Virtual read-only mount of pinned upstream dependencies under `.deps/<upstream-slug>/...`
        for ((depPath, depEntry) in projectDependencyService.buildVirtualDepFiles(session.projectId)) {
            files.putIfAbsent(depPath, depEntry)
        }
        return listFilesFromMap(
            files = files,
            rawDir = req.path,
            recursive = req.recursive,
            maxDepth = (req.maxDepth ?: if (req.recursive) 8 else 1).coerceIn(1, 8),
            isOwned = { path -> isWritablePath(card.ownedPaths, path, card.kind, modRoot) },
        )
    }

    suspend fun readFile(
        session: SessionRecord,
        card: CardRecord,
        req: ReadFileRequest,
    ): ReadFileResponse {
        val norm = FileUtils.normalizeRelativePath(req.path)
        val modRoot = moduleRootOf(session.projectId)
        val (text, entry) = if (norm.startsWith(".deps/")) {
            val resolved = projectDependencyService.resolveVirtualDepFile(session.projectId, norm)
                ?: finishCall(HttpStatus.NotFound.subStatus("上游依赖文件不存在: $norm"))
            if (resolved.size > fileConfig.maxReadBytes) {
                finishCall(HttpStatus.PayloadTooLarge.subStatus("文件大小超过读取限制 (${fileConfig.maxReadBytes} bytes)"))
            }
            val bytes = sourceStore.readObjectBytes(resolved.sha256)
            if (ProjectDocsService.isLikelyBinary(norm, bytes)) {
                finishCall(HttpStatus.BadRequest.subStatus("该文件 ($norm) 为二进制文件，无法以文本方式读取"))
            }
            bytes.toString(Charsets.UTF_8) to resolved
        } else if (norm == card.targetPath && card.targetCode != null) {
            val bytes = card.targetCode.toByteArray(Charsets.UTF_8)
            card.targetCode to FileEntry(sha256 = FileUtils.sha256Hex(bytes), size = bytes.size.toLong())
        } else {
            val resolved = resolveSessionFileEntry(session, card, norm, persistTargetBlob = true)
                ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
            if (resolved.size > fileConfig.maxReadBytes) {
                finishCall(HttpStatus.PayloadTooLarge.subStatus("文件大小超过读取限制 (${fileConfig.maxReadBytes} bytes)"))
            }
            val bytes = sourceStore.readObjectBytes(resolved.sha256)
            if (ProjectDocsService.isLikelyBinary(norm, bytes)) {
                finishCall(HttpStatus.BadRequest.subStatus("该文件 ($norm) 为二进制文件，无法以文本方式读取，请使用下载接口"))
            }
            bytes.toString(Charsets.UTF_8) to resolved
        }
        val slice = runCatching {
            FileUtils.sliceTextLines(text, req.startLine, req.endLine, maxLines = fileConfig.maxReadLines)
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "无效行号范围")) }
        return ReadFileResponse(
            path = norm,
            content = slice.content,
            startLine = slice.startLine,
            endLine = slice.endLine,
            totalLines = slice.totalLines,
            truncated = slice.truncated,
            size = entry.size,
            sha256 = entry.sha256,
            owned = isWritablePath(card.ownedPaths, norm, card.kind, modRoot),
        )
    }

    suspend fun writeFile(
        session: SessionRecord,
        card: CardRecord,
        req: WriteFileRequest,
    ): WriteFileResponse {
        val norm = FileUtils.normalizeRelativePath(req.path)
        val modRoot = moduleRootOf(session.projectId)
        if (!isWritablePath(card.ownedPaths, norm, card.kind, modRoot)) {
            finishCall(HttpStatus.PathNotOwned.subStatus("路径 '$norm' 不在当前任务允许修改范围内"))
        }
        val bytes = req.content.toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > fileConfig.maxWriteBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("写入内容超过限制 (${fileConfig.maxWriteBytes} bytes)"))
        }
        val preWrittenBlob = sourceStore.putObjectBytes(bytes)
        val (created, finalEntry) = SqlDatabase.tx {
            val freshSession = sessions.lockForUpdate(session.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSession.state.isEditable()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSession.state}) 禁止修改文件"))
            }
            val mainEntry = resolveBaseFileEntry(freshSession.projectId, card, norm, persistTargetBlob = false)
            val existing = resolveSessionFileEntry(freshSession, card, norm, mainEntry, hasMainEntry = true)
            if (existing == null) {
                val effectiveKeys = effectiveSessionFiles(freshSession, card, includeScratch = true, persistTargetBlob = false).keys
                var slash = norm.lastIndexOf('/')
                while (slash > 0) {
                    val ancestor = norm.substring(0, slash)
                    if (ancestor in effectiveKeys) {
                        finishCall(HttpStatus.Conflict.subStatus("父路径已是文件，无法写入子路径: $ancestor"))
                    }
                    slash = norm.lastIndexOf('/', slash - 1)
                }
                val prefix = "$norm/"
                if (effectiveKeys.any { it.startsWith(prefix) }) {
                    finishCall(HttpStatus.Conflict.subStatus("路径已是目录，无法作为文件写入: $norm"))
                }
            }
            if (req.expectedSha256 != null) {
                if (existing == null) {
                    finishCall(HttpStatus.PreconditionConflict.subStatus("文件不存在，与 expectedSha256 不匹配"))
                }
                if (existing.sha256 != req.expectedSha256) {
                    finishCall(HttpStatus.PreconditionConflict.subStatus("文件已被修改 (current=${existing.sha256})"))
                }
            }
            val entry = commitOverlayFileInTx(freshSession.id, norm, preWrittenBlob, mainEntry)
            (existing == null) to entry
        }
        return WriteFileResponse(
            path = norm,
            created = created,
            size = finalEntry.size,
            totalLines = countLines(req.content),
            sha256 = finalEntry.sha256,
        )
    }

    suspend fun deleteFile(
        session: SessionRecord,
        card: CardRecord,
        req: DeleteFileRequest,
    ): DeleteFileResponse {
        val norm = FileUtils.normalizeRelativePath(req.path)
        val modRoot = moduleRootOf(session.projectId)
        if (!isWritablePath(card.ownedPaths, norm, card.kind, modRoot)) {
            finishCall(HttpStatus.PathNotOwned.subStatus("路径 '$norm' 不在当前任务允许删除范围内"))
        }
        if (norm.startsWith("src/Targets/")) {
            finishCall(HttpStatus.BadRequest.subStatus("不能删除已有任务卡的目标文件 '$norm'，请直接编辑修复其内容"))
        }
        SqlDatabase.tx {
            val freshSession = sessions.lockForUpdate(session.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSession.state.isEditable()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSession.state}) 禁止删除文件"))
            }
            val mainEntry = resolveBaseFileEntry(freshSession.projectId, card, norm, persistTargetBlob = false)
            val existing = resolveSessionFileEntry(freshSession, card, norm, mainEntry, hasMainEntry = true)
                ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
            if (req.expectedSha256 != null && existing.sha256 != req.expectedSha256) {
                finishCall(HttpStatus.PreconditionConflict.subStatus("文件 SHA-256 不匹配，拒绝删除"))
            }
            if (mainEntry != null) {
                sessionFiles.upsert(freshSession.id, norm, blobSha256 = null, size = 0L)
            } else {
                sessionFiles.delete(freshSession.id, norm)
            }
        }
        return DeleteFileResponse(path = norm, deleted = true)
    }

    suspend fun replaceFile(
        session: SessionRecord,
        card: CardRecord,
        req: ReplaceFileRequest,
    ): ReplaceFileResponse {
        val norm = FileUtils.normalizeRelativePath(req.path)
        val modRoot = moduleRootOf(session.projectId)
        if (!isWritablePath(card.ownedPaths, norm, card.kind, modRoot)) {
            finishCall(HttpStatus.PathNotOwned.subStatus("路径 '$norm' 不在当前任务允许修改范围内"))
        }
        if (req.oldText.isEmpty()) {
            finishCall(HttpStatus.BadRequest.subStatus("oldText 不能为空"))
        }
        for (attempt in 0..1) {
            val preMainEntry = resolveBaseFileEntry(session.projectId, card, norm, persistTargetBlob = true)
            val preExisting = resolveSessionFileEntry(session, card, norm, preMainEntry, hasMainEntry = true, persistTargetBlob = true)
                ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
            if (req.expectedSha256 != null && preExisting.sha256 != req.expectedSha256) {
                finishCall(HttpStatus.PreconditionConflict.subStatus("文件 SHA-256 已变化"))
            }
            val original = sourceStore.readObjectBytes(preExisting.sha256).toString(Charsets.UTF_8)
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
            val preBlob = sourceStore.putObjectBytes(newBytes)

            val committed = SqlDatabase.tx {
                val freshSession = sessions.lockForUpdate(session.id)
                    ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
                if (!freshSession.state.isEditable()) {
                    finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSession.state}) 禁止替换文件"))
                }
                val mainEntry = resolveBaseFileEntry(freshSession.projectId, card, norm, persistTargetBlob = false)
                val existing = resolveSessionFileEntry(freshSession, card, norm, mainEntry, hasMainEntry = true)
                    ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
                if (req.expectedSha256 != null && existing.sha256 != req.expectedSha256) {
                    finishCall(HttpStatus.PreconditionConflict.subStatus("文件 SHA-256 已变化"))
                }
                if (existing.sha256 != preExisting.sha256) {
                    return@tx null
                }
                commitOverlayFileInTx(freshSession.id, norm, preBlob, mainEntry)
            }
            if (committed != null) {
                return ReplaceFileResponse(
                    path = norm,
                    replacements = count,
                    size = committed.size,
                    totalLines = countLines(updated),
                    sha256 = committed.sha256,
                )
            }
        }
        finishCall(HttpStatus.PreconditionConflict.subStatus("文件并发修改，请重试 replace"))
    }

    companion object {
        fun listFilesFromMap(
            files: Map<String, FileEntry>,
            rawDir: String,
            recursive: Boolean,
            maxDepth: Int,
            isOwned: (String) -> Boolean,
            maxEntries: Int = fileConfig.maxListEntries,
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
            val ownedDirs = hashSetOf<String>()
            val fileEntries = linkedMapOf<String, FileEntry>()
            for ((path, entry) in matched) {
                val rel = if (prefix.isEmpty()) path else path.removePrefix(prefix)
                val parts = rel.split('/')
                val effectiveMax = if (recursive) maxDepth else 1
                val fileOwned = isOwned(path)
                for (d in 1 until minOf(parts.size, effectiveMax + 1)) {
                    val dirRel = parts.subList(0, d).joinToString("/")
                    val fullDir = if (prefix.isEmpty()) dirRel else "$prefix$dirRel"
                    dirs.add(fullDir)
                    if (fileOwned) ownedDirs.add(fullDir)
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
                        owned = isOwned(d) || d in ownedDirs,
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

            val truncated = allEntries.size > maxEntries
            val limited = if (truncated) allEntries.take(maxEntries) else allEntries
            return ListFilesResponse(path = normDir, truncated = truncated, entries = limited)
        }
    }
}
