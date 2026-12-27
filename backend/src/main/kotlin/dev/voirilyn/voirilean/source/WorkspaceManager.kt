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

    suspend fun seedOverlayEntries(sessionId: SessionId, entries: Map<String, FileEntry>) {
        for ((path, entry) in entries) {
            sessionFiles.upsert(sessionId, path, entry.sha256, entry.size)
        }
    }

    private suspend fun moduleRootOf(projectId: ProjectId): String =
        projects.findById(projectId)?.moduleRoot
            ?: LeanImportsGenerator.defaultModuleRootFromSlug(projectId.value)

    fun ownsPath(ownedPaths: List<String>, relPath: String): Boolean =
        CardGraphValidator.ownsPath(ownedPaths, relPath)

    fun isWritablePath(
        ownedPaths: List<String>,
        relPath: String,
        cardKind: CardKind = CardKind.PROOF,
        moduleRoot: String,
    ): Boolean {
        val specsPfx = LeanImportsGenerator.specsPrefix(moduleRoot)
        val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
        if (relPath in fileConfig.protectedPaths || relPath == LeanImportsGenerator.umbrellaPath(moduleRoot)) return false
        if (relPath.startsWith(".") || relPath.startsWith("docs/")) return false
        if (relPath.startsWith(fileConfig.scratchPrefix)) return true
        val isTargetPath = relPath.startsWith("src/Targets/")
        if (cardKind != CardKind.MAINTENANCE) {
            if (isTargetPath || relPath == "OVERVIEW.md") return false
            if (relPath.startsWith(specsPfx) && cardKind != CardKind.SPEC) return false
        }
        if (relPath.startsWith(implPfx) || relPath.startsWith(specsPfx) || isTargetPath) {
            if (!relPath.endsWith(".lean") || !LeanImportsGenerator.isSafeLeanModulePath(relPath)) return false
        }
        return ownsPath(ownedPaths, relPath)
    }

    private fun isOwnedMaintenanceTarget(card: CardRecord?, normPath: String): Boolean =
        card != null && card.kind == CardKind.MAINTENANCE &&
            normPath.startsWith("src/Targets/") && normPath.endsWith(".lean") &&
            ownsPath(card.ownedPaths, normPath)

    private fun targetFileEntry(
        targetCode: String,
        persistBlob: Boolean,
        computeSha: Boolean = persistBlob,
    ): FileEntry {
        val bytes = targetCode.toByteArray(Charsets.UTF_8)
        return when {
            persistBlob -> sourceStore.putObjectBytes(bytes)
            computeSha -> FileEntry(sha256 = FileUtils.sha256Hex(bytes), size = bytes.size.toLong())
            else -> FileEntry(sha256 = "", size = bytes.size.toLong())
        }
    }

    private suspend fun requireWritableNormPath(
        session: SessionRecord,
        card: CardRecord,
        rawPath: String,
        action: String,
    ): String {
        val norm = FileUtils.normalizeRelativePath(rawPath)
        if (!isWritablePath(card.ownedPaths, norm, card.kind, moduleRootOf(session.projectId))) {
            finishCall(HttpStatus.PathNotOwned.subStatus("路径 '$norm' 不在当前任务允许${action}范围内"))
        }
        return norm
    }

    private suspend fun <R> withLockedEditableSession(
        sessionId: SessionId,
        action: String,
        block: suspend (SessionRecord) -> R,
    ): R = SqlDatabase.tx {
        val freshSession = sessions.lockForUpdate(sessionId)
            ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
        if (!freshSession.state.isActive()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSession.state}) 禁止${action}文件"))
        }
        block(freshSession)
    }

    private fun verifyExpectedSha256(expectedSha256: String?, existing: FileEntry?) {
        if (expectedSha256 == null) return
        if (existing == null) finishCall(HttpStatus.PreconditionConflict.subStatus("文件不存在，与 expectedSha256 不匹配"))
        if (existing.sha256 != expectedSha256) {
            finishCall(HttpStatus.PreconditionConflict.subStatus("文件已被修改 (current=${existing.sha256})"))
        }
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
                if (!tCard.status.isVoided() && tCard.targetCode != null) {
                    merged["src/Targets/$tc.lean"] = targetFileEntry(tCard.targetCode, persistTargetBlob, computeTargetSha)
                }
            }
        }
        val scratchPrefix = fileConfig.scratchPrefix
        for (row in sessionFiles.listBySession(session.id)) {
            if (!includeScratch && row.path.startsWith(scratchPrefix)) continue
            if (row.deleted || row.blobSha256 == null) merged.remove(row.path)
            else merged[row.path] = FileEntry(sha256 = row.blobSha256, size = row.size)
        }
        val targetPath = card.targetPath
        if (!targetPath.isNullOrBlank() && card.targetCode != null) {
            merged[targetPath] = targetFileEntry(card.targetCode, persistTargetBlob, computeTargetSha)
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
        if (isOwnedMaintenanceTarget(card, normPath)) {
            val tc = normPath.removePrefix("src/Targets/").removeSuffix(".lean")
            if ('/' !in tc && tc.isNotEmpty()) {
                val tCard = cards.findByProjectAndCode(projectId, tc)
                if (tCard != null && !tCard.status.isVoided() && tCard.targetCode != null) {
                    return targetFileEntry(tCard.targetCode, persistBlob = persistTargetBlob, computeSha = true)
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
            return if (overlayRow.deleted || overlayRow.blobSha256 == null) null
            else FileEntry(sha256 = overlayRow.blobSha256, size = overlayRow.size)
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
            val baseEntry = if (isOwnedMaintenanceTarget(card, row.path)) {
                resolveBaseFileEntry(session.projectId, card, row.path, persistTargetBlob = false)
            } else {
                mainline[row.path]
            }
            if (row.deleted || row.blobSha256 == null) {
                if (baseEntry != null) out[row.path] = null
            } else if (baseEntry?.sha256 != row.blobSha256) {
                out[row.path] = FileEntry(row.blobSha256, row.size)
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
        val (text, entry) = if (norm == card.targetPath && card.targetCode != null) {
            card.targetCode to targetFileEntry(card.targetCode, persistBlob = false, computeSha = true)
        } else {
            val isDep = norm.startsWith(".deps/")
            val resolved = if (isDep) {
                projectDependencyService.resolveVirtualDepFile(session.projectId, norm)
                    ?: finishCall(HttpStatus.NotFound.subStatus("上游依赖文件不存在: $norm"))
            } else {
                resolveSessionFileEntry(session, card, norm, persistTargetBlob = true)
                    ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
            }
            val content = ProjectDocsService.readUtf8TextOrReject(
                path = norm,
                size = resolved.size,
                maxBytes = fileConfig.maxReadBytes,
                loadBytes = { sourceStore.readObjectBytes(resolved.sha256) },
                tooLargeMsg = "文件大小超过读取限制 (${fileConfig.maxReadBytes} bytes)",
                binaryMsg = "该文件 ($norm) 为二进制文件，无法以文本方式读取" + if (isDep) "" else "，请使用下载接口",
            )
            content to resolved
        }
        return ProjectDocsService.sliceToReadFileResponse(
            path = norm,
            text = text,
            size = entry.size,
            sha256 = entry.sha256,
            startLine = req.startLine,
            endLine = req.endLine,
            maxLines = fileConfig.maxReadLines,
            owned = isWritablePath(card.ownedPaths, norm, card.kind, modRoot),
        )
    }

    suspend fun writeFile(
        session: SessionRecord,
        card: CardRecord,
        req: WriteFileRequest,
    ): WriteFileResponse {
        val norm = requireWritableNormPath(session, card, req.path, "修改")
        val bytes = req.content.toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > fileConfig.maxWriteBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("写入内容超过限制 (${fileConfig.maxWriteBytes} bytes)"))
        }
        val preWrittenBlob = sourceStore.putObjectBytes(bytes)
        val (created, finalEntry) = withLockedEditableSession(session.id, "修改") { freshSession ->
            val mainEntry = resolveBaseFileEntry(freshSession.projectId, card, norm, persistTargetBlob = false)
            val existing = resolveSessionFileEntry(freshSession, card, norm, mainEntry, hasMainEntry = true)
            if (existing == null) {
                val effectiveKeys = effectiveSessionFiles(freshSession, card, includeScratch = true, persistTargetBlob = false).keys
                ProjectDocsService.ensureNoTreePathCollision(effectiveKeys, norm, allowOverwriteFile = true)
            }
            verifyExpectedSha256(req.expectedSha256, existing)
            (existing == null) to commitOverlayFileInTx(freshSession.id, norm, preWrittenBlob, mainEntry)
        }
        return WriteFileResponse(
            path = norm,
            created = created,
            size = finalEntry.size,
            totalLines = FileUtils.countLines(req.content),
            sha256 = finalEntry.sha256,
        )
    }

    suspend fun deleteFile(
        session: SessionRecord,
        card: CardRecord,
        req: DeleteFileRequest,
    ): DeleteFileResponse {
        val norm = requireWritableNormPath(session, card, req.path, "删除")
        if (norm.startsWith("src/Targets/")) {
            finishCall(HttpStatus.BadRequest.subStatus("不能删除已有任务卡的目标文件 '$norm'，请直接编辑修复其内容"))
        }
        withLockedEditableSession(session.id, "删除") { freshSession ->
            val mainEntry = resolveBaseFileEntry(freshSession.projectId, card, norm, persistTargetBlob = false)
            val existing = resolveSessionFileEntry(freshSession, card, norm, mainEntry, hasMainEntry = true)
                ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
            verifyExpectedSha256(req.expectedSha256, existing)
            if (mainEntry != null) sessionFiles.upsert(freshSession.id, norm, blobSha256 = null, size = 0L)
            else sessionFiles.delete(freshSession.id, norm)
        }
        return DeleteFileResponse(path = norm, deleted = true)
    }

    suspend fun replaceFile(
        session: SessionRecord,
        card: CardRecord,
        req: ReplaceFileRequest,
    ): ReplaceFileResponse {
        val norm = requireWritableNormPath(session, card, req.path, "修改")
        if (req.oldText.isEmpty()) finishCall(HttpStatus.BadRequest.subStatus("oldText 不能为空"))
        for (attempt in 0..1) {
            val preExisting = resolveSessionFileEntry(session, card, norm, persistTargetBlob = true)
                ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
            verifyExpectedSha256(req.expectedSha256, preExisting)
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
                        mapOf("actualOccurrences" to count, "expectedOccurrences" to req.expectedOccurrences),
                    )
                }
            } else if (count == 0) {
                finishCall(HttpStatus.PreconditionConflict.subStatus("未找到待替换文本"), mapOf("actualOccurrences" to 0))
            }

            val updated = original.replace(req.oldText, req.newText)
            val newBytes = updated.toByteArray(Charsets.UTF_8)
            if (newBytes.size.toLong() > fileConfig.maxWriteBytes) {
                finishCall(HttpStatus.PayloadTooLarge.subStatus("替换后文件超过写入大小限制"))
            }
            val preBlob = sourceStore.putObjectBytes(newBytes)

            val committed = withLockedEditableSession(session.id, "替换") { freshSession ->
                val mainEntry = resolveBaseFileEntry(freshSession.projectId, card, norm, persistTargetBlob = false)
                val existing = resolveSessionFileEntry(freshSession, card, norm, mainEntry, hasMainEntry = true)
                    ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
                verifyExpectedSha256(req.expectedSha256, existing)
                if (existing.sha256 != preExisting.sha256) return@withLockedEditableSession null
                commitOverlayFileInTx(freshSession.id, norm, preBlob, mainEntry)
            }
            if (committed != null) {
                return ReplaceFileResponse(
                    path = norm,
                    replacements = count,
                    size = committed.size,
                    totalLines = FileUtils.countLines(updated),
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
                (prefix.isEmpty() || path.startsWith(prefix)) && !path.startsWith(".git/") && !path.startsWith(".lake/")
            }
            if (normDir.isNotEmpty() && matched.isEmpty()) finishCall(HttpStatus.NotFound.subStatus("目录不存在: $normDir"))

            val dirs = linkedSetOf<String>()
            val ownedDirs = hashSetOf<String>()
            val fileEntries = linkedMapOf<String, FileEntry>()
            val effectiveMax = if (recursive) maxDepth else 1
            for ((path, entry) in matched) {
                val rel = if (prefix.isEmpty()) path else path.removePrefix(prefix)
                val parts = rel.split('/')
                val fileOwned = isOwned(path)
                for (d in 1 until minOf(parts.size, effectiveMax + 1)) {
                    val fullDir = prefix + parts.subList(0, d).joinToString("/")
                    dirs.add(fullDir)
                    if (fileOwned) ownedDirs.add(fullDir)
                }
                if (parts.size <= effectiveMax) fileEntries[path] = entry
            }

            val allEntries = buildList {
                for (d in dirs) {
                    add(WorkspaceFileEntry(d, d.substringAfterLast('/'), WorkspaceEntryType.DIRECTORY, 0L, isOwned(d) || d in ownedDirs))
                }
                for ((p, entry) in fileEntries) {
                    add(WorkspaceFileEntry(p, p.substringAfterLast('/'), WorkspaceEntryType.FILE, entry.size, isOwned(p)))
                }
            }.sortedWith(compareBy({ it.type != WorkspaceEntryType.DIRECTORY }, { it.path }))

            val truncated = allEntries.size > maxEntries
            return ListFilesResponse(path = normDir, truncated = truncated, entries = if (truncated) allEntries.take(maxEntries) else allEntries)
        }
    }
}
