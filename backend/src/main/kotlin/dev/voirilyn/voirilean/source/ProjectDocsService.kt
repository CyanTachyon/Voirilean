package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Cards
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.SqlDatabase
import dev.voirilyn.voirilean.jobs.ProjectDependencyService
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import io.ktor.http.content.*
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray

/**
 * Mainline project file/document browsing, raw/text reading (including virtual `src/Targets/<CODE>.lean`
 * projection from DB), and `docs/` CRUD service.
 */
class ProjectDocsService(
    private val sourceStore: SourceStore,
    private val projects: Projects,
    private val cards: Cards,
    private val projectDependencyService: ProjectDependencyService,
    private val snapshotService: PanelSnapshotService,
    private val gitMirrorService: GitMirrorService,
) {
    private suspend fun loadProjectFilesWithDeps(projectId: ProjectId): MutableMap<String, FileEntry>? {
        val files = sourceStore.currentManifestOrNull(projectId)?.toMutableMap() ?: return null
        for ((depPath, depEntry) in projectDependencyService.buildVirtualDepFiles(projectId)) {
            files.putIfAbsent(depPath, depEntry)
        }
        return files
    }

    suspend fun listFilesInProject(
        projectId: ProjectId,
        relDir: String = "",
        recursive: Boolean = false,
    ): List<WorkspaceFileEntry> {
        val files = loadProjectFilesWithDeps(projectId) ?: return emptyList()
        return WorkspaceManager.listFilesFromMap(
            files = files,
            rawDir = relDir,
            recursive = recursive,
            maxDepth = if (recursive) Int.MAX_VALUE else 1,
            isOwned = { path -> path == AGENT_SHARED_DOCS_ROOT || path.startsWith("$AGENT_SHARED_DOCS_ROOT/") },
        ).entries
    }

    suspend fun listAllProjectFilesWithTargets(
        projectId: ProjectId,
        editableDocs: Boolean = true,
    ): List<WorkspaceFileEntry> {
        val files = loadProjectFilesWithDeps(projectId) ?: return emptyList()
        for ((tp, size) in cards.listTargetSizesByProject(projectId)) {
            files[tp] = FileEntry(sha256 = "", size = size)
        }
        return WorkspaceManager.listFilesFromMap(
            files = files,
            rawDir = "",
            recursive = true,
            maxDepth = Int.MAX_VALUE,
            isOwned = { path -> editableDocs && (path == "docs" || path.startsWith("docs/")) },
            maxEntries = Int.MAX_VALUE,
        ).entries
    }

    private data class ResolvedBlob(val path: String, val sha256: String, val size: Long, val loadBytes: () -> ByteArray)

    private suspend fun resolveMainlineBlob(
        projectId: ProjectId,
        rawPath: String,
    ): ResolvedBlob? {
        val norm = FileUtils.normalizeRelativePath(rawPath)
        if (norm.startsWith(".deps/")) {
            val entry = projectDependencyService.resolveVirtualDepFile(projectId, norm) ?: return null
            return ResolvedBlob(norm, entry.sha256, entry.size) { sourceStore.readObjectBytes(entry.sha256) }
        }
        if (norm.startsWith("src/Targets/") && norm.endsWith(".lean")) {
            val code = norm.removePrefix("src/Targets/").removeSuffix(".lean")
            val card = cards.findByProjectAndCode(projectId, code)
            if (card != null && card.targetCode != null) {
                val bytes = card.targetCode.toByteArray(Charsets.UTF_8)
                return ResolvedBlob(norm, FileUtils.sha256Hex(bytes), bytes.size.toLong()) { bytes }
            }
        }
        val entry = sourceStore.findMainlineFile(projectId, norm) ?: return null
        return ResolvedBlob(norm, entry.sha256, entry.size) { sourceStore.readObjectBytes(entry.sha256) }
    }

    suspend fun readProjectFile(
        projectId: ProjectId,
        rawPath: String,
        startLine: Int? = null,
        endLine: Int? = null,
    ): ReadFileResponse {
        val resolved = resolveMainlineBlob(projectId, rawPath)
            ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: ${FileUtils.normalizeRelativePath(rawPath)}"))
        val norm = resolved.path
        val binaryHint = "该文件 ($norm) 为二进制文件，请使用下载接口 (GET /work/project/${projectId.value}/doc/download?path=$norm 或 bash scripts/vl.sh download --project ${projectId.value} $norm) 下载后查看"
        val text = readUtf8TextOrReject(
            path = norm,
            size = resolved.size,
            maxBytes = fileConfig.maxReadBytes,
            loadBytes = resolved.loadBytes,
            tooLargeMsg = "文件大小超过文本读取限制，请使用下载接口",
            binaryMsg = binaryHint,
            checkBinaryExtBeforeSize = true,
        )
        return sliceToReadFileResponse(projectId, norm, text, resolved.size, resolved.sha256, startLine, endLine)
    }

    data class BinaryFileMeta(val path: String, val size: Long, val sha256: String)

    suspend fun readProjectFileOrBinary(
        projectId: ProjectId,
        rawPath: String,
        startLine: Int? = null,
        endLine: Int? = null,
    ): Pair<ReadFileResponse?, BinaryFileMeta?> {
        val resolved = resolveMainlineBlob(projectId, rawPath)
            ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: ${FileUtils.normalizeRelativePath(rawPath)}"))
        val norm = resolved.path
        val bytes = if (resolved.size <= fileConfig.maxReadBytes && !hasBinaryExtension(norm)) resolved.loadBytes() else null
        if (bytes == null || isLikelyBinary(norm, bytes)) {
            if (resolved.size > fileConfig.maxDocUploadBytes) finishCall(HttpStatus.PayloadTooLarge.subStatus("文件大小超过下载上限 (${fileConfig.maxDocUploadBytes} bytes)"))
            return null to BinaryFileMeta(norm, resolved.size, resolved.sha256)
        }
        return sliceToReadFileResponse(projectId, norm, bytes.toString(Charsets.UTF_8), resolved.size, resolved.sha256, startLine, endLine) to null
    }

    suspend fun readProjectFileRaw(
        projectId: ProjectId,
        rawPath: String,
    ): Pair<String, ByteArray> {
        val resolved = resolveMainlineBlob(projectId, rawPath)
            ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: ${FileUtils.normalizeRelativePath(rawPath)}"))
        if (resolved.size > fileConfig.maxDocUploadBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("文件大小超过下载上限 (${fileConfig.maxDocUploadBytes} bytes)"))
        }
        return resolved.path to resolved.loadBytes()
    }

    suspend fun readDocument(
        project: ProjectRecord,
        path: String,
        ifNoneMatch: String? = null,
    ): Pair<String, ProjectDocument?>? {
        val resolved = resolveMainlineBlob(project.id, path) ?: return null
        val etag = "\"${resolved.sha256}\""
        if (ifNoneMatch == etag) return etag to null
        val content = readUtf8TextOrReject(
            path = resolved.path,
            size = resolved.size,
            maxBytes = fileConfig.maxReadBytes,
            loadBytes = resolved.loadBytes,
            tooLargeMsg = "文档大小超过在线预览限制，请使用下载接口",
            binaryMsg = "二进制文件不支持文本预览，请使用下载或原始预览接口",
        )
        val kind = when {
            resolved.path.endsWith(".lean") -> "lean"
            resolved.path.endsWith(".tex") -> "tex"
            resolved.path.endsWith(".json") -> "json"
            else -> "markdown"
        }
        return etag to ProjectDocument(path = resolved.path, kind = kind, content = content)
    }

    private suspend fun <R> commitDocsMutation(
        projectId: ProjectId,
        requiredRoot: String,
        gitMessage: String,
        actor: AuthUser?,
        buildChanges: (files: Map<String, FileEntry>) -> Triple<Map<String, FileEntry>, Set<String>, R>,
    ): Pair<R, MainlineCommit> {
        val result = SqlDatabase.tx {
            val locked = projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            if (requiredRoot == AGENT_SHARED_DOCS_ROOT && locked.status == ProjectStatus.ARCHIVED) {
                finishCall(HttpStatus.Conflict.subStatus("项目已归档，禁止修改 docs/shared/ 共享文档"))
            }
            val files = sourceStore.currentManifest(projectId)
            val (copied, deleted, extra) = buildChanges(files)
            val rev = sourceStore.commitDirectFiles(
                projectId = projectId,
                updatedTextFiles = emptyMap(),
                copiedEntries = copied,
                deletedPaths = deleted,
                regenerateImports = false,
                lockedProject = locked,
                currentFiles = files,
            )
            extra to rev
        }
        snapshotService.notifyChanged(projectId)
        gitMirrorService.syncAfterMainlineChange(projectId, gitMessage, actor = actor)
        return result
    }

    suspend fun uploadTextDoc(
        projectId: ProjectId,
        rawPath: String,
        content: String,
        requiredRoot: String = DOCS_ROOT,
        actor: AuthUser? = null,
    ): Pair<String, MainlineCommit> {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > fileConfig.maxDocUploadBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("文档大小超出上限"))
        }
        val docPath = if (requiredRoot == DOCS_ROOT && rawPath.trim() == "OVERVIEW.md") "OVERVIEW.md"
        else normalizeDocsPath(rawPath, requiredRoot)
        ensureMutableDocsTarget(docPath, "覆写")
        val preEntry = sourceStore.putObjectBytes(bytes)
        val (_, rev) = commitDocsMutation(projectId, requiredRoot, "docs: update $docPath", actor) { files ->
            ensureNoTreePathCollision(files.keys, docPath, allowOverwriteFile = true)
            Triple(mapOf(docPath to preEntry), emptySet(), Unit)
        }
        return docPath to rev
    }

    private data class PendingUploadFile(
        val explicitPath: String?,
        val originalFileName: String?,
        val bytes: ByteArray,
    )

    suspend fun uploadMultipartDocs(
        projectId: ProjectId,
        defaultDir: String?,
        multipart: MultiPartData,
        requiredRoot: String = DOCS_ROOT,
        actor: AuthUser? = null,
    ): Pair<List<String>, MainlineCommit> {
        val project = projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        if (requiredRoot == AGENT_SHARED_DOCS_ROOT && project.status == ProjectStatus.ARCHIVED) {
            finishCall(HttpStatus.Conflict.subStatus("项目已归档，禁止修改 docs/shared/ 共享文档"))
        }

        var targetDir = defaultDir?.takeIf { it.isNotBlank() } ?: requiredRoot
        var pendingPath: String? = null
        val collected = mutableListOf<PendingUploadFile>()
        var totalUploadedBytes = 0L
        val maxBatchBytes = fileConfig.maxDocUploadBytes * 2L

        multipart.forEachPart { part ->
            try {
                when (part) {
                    is PartData.FormItem -> when (part.name) {
                        "dir" -> if (part.value.isNotBlank()) targetDir = part.value
                        "path" -> pendingPath = part.value
                    }
                    is PartData.FileItem -> {
                        val bytes = part.provider().readRemaining(fileConfig.maxDocUploadBytes + 1L).readByteArray()
                        if (bytes.size.toLong() > fileConfig.maxDocUploadBytes) {
                            val label = pendingPath ?: part.originalFileName ?: "file"
                            finishCall(HttpStatus.PayloadTooLarge.subStatus("文件 $label 超出最大上传限制 (${fileConfig.maxDocUploadBytes} bytes)"))
                        }
                        totalUploadedBytes += bytes.size.toLong()
                        if (totalUploadedBytes > maxBatchBytes) {
                            finishCall(HttpStatus.PayloadTooLarge.subStatus("单次批量上传总大小超出限制 ($maxBatchBytes bytes)"))
                        }
                        collected.add(
                            PendingUploadFile(
                                explicitPath = pendingPath?.takeIf { it.isNotBlank() },
                                originalFileName = part.originalFileName?.takeIf { it.isNotBlank() },
                                bytes = bytes,
                            )
                        )
                        pendingPath = null
                    }
                    else -> Unit
                }
            } finally {
                part.dispose()
            }
        }

        if (collected.isEmpty()) finishCall(HttpStatus.BadRequest.subStatus("未检测到上传文件"))

        // Resolve destination paths AFTER all FormItems have been read, so trailing `dir`/`path` fields work reliably.
        val normDir = normalizeDocsDir(targetDir, requiredRoot)
        val trailingPath = pendingPath?.takeIf { it.isNotBlank() }
        val uploaded = linkedMapOf<String, ByteArray>()
        collected.forEachIndexed { idx, item ->
            val effectiveExplicit = item.explicitPath ?: if (collected.size == 1) trailingPath else null
            val rawName = effectiveExplicit ?: item.originalFileName ?: "uploaded-${idx + 1}"
            val relName = rawName.replace('\\', '/').trimStart('/')
            val destPath = if (effectiveExplicit != null && (relName.startsWith("$DOCS_ROOT/") || relName.contains('/'))) {
                normalizeDocsPath(relName, requiredRoot)
            } else {
                normalizeDocsPath("$normDir/$relName", requiredRoot)
            }
            ensureMutableDocsTarget(destPath, "覆写")
            uploaded[destPath] = item.bytes
        }

        val preEntries = uploaded.mapValues { (_, bytes) -> sourceStore.putObjectBytes(bytes) }
        val (_, rev) = commitDocsMutation(projectId, requiredRoot, "docs: upload ${uploaded.size} file(s)", actor) { files ->
            val allPaths = files.keys + preEntries.keys
            for (destPath in preEntries.keys) ensureNoTreePathCollision(allPaths, destPath, allowOverwriteFile = true)
            Triple(preEntries, emptySet(), Unit)
        }
        return uploaded.keys.toList() to rev
    }

    suspend fun renameDocs(
        projectId: ProjectId,
        fromPath: String,
        toPath: String,
        requiredRoot: String = DOCS_ROOT,
        actor: AuthUser? = null,
    ): Triple<String, String, MainlineCommit> {
        val fromNorm = normalizeDocsPath(fromPath, requiredRoot).trimEnd('/')
        val toNorm = normalizeDocsPath(toPath, requiredRoot).trimEnd('/')
        ensureMutableDocsTarget(fromNorm, "重命名")
        ensureMutableDocsTarget(toNorm, "覆盖")
        if (fromNorm == toNorm) finishCall(HttpStatus.BadRequest.subStatus("源路径与目标路径相同"))
        if (toNorm.startsWith("$fromNorm/")) finishCall(HttpStatus.BadRequest.subStatus("不能移动到自身子目录"))

        val (_, rev) = commitDocsMutation(projectId, requiredRoot, "docs: rename $fromNorm -> $toNorm", actor) { files ->
            val copied = linkedMapOf<String, FileEntry>()
            val deleted = linkedSetOf<String>()
            val directEntry = files[fromNorm]
            if (directEntry != null) {
                ensureNoTreePathCollision(files.keys, toNorm, ignorePath = { it == fromNorm })
                copied[toNorm] = directEntry
                deleted += fromNorm
            } else {
                val prefix = "$fromNorm/"
                val matched = files.filterKeys { it.startsWith(prefix) }
                if (matched.isEmpty()) finishCall(HttpStatus.NotFound.subStatus("源文档或目录不存在: $fromNorm"))
                for ((oldKey, entry) in matched) {
                    val newKey = "$toNorm/${oldKey.removePrefix(prefix)}"
                    ensureNoTreePathCollision(files.keys, newKey, ignorePath = { it.startsWith(prefix) })
                    copied[newKey] = entry
                    deleted += oldKey
                }
            }
            Triple(copied, deleted, Unit)
        }
        return Triple(fromNorm, toNorm, rev)
    }

    suspend fun deleteDocs(
        projectId: ProjectId,
        rawPath: String,
        recursive: Boolean,
        requiredRoot: String = DOCS_ROOT,
        actor: AuthUser? = null,
    ): Pair<Int, MainlineCommit> {
        val norm = normalizeDocsPath(rawPath, requiredRoot).trimEnd('/')
        ensureMutableDocsTarget(norm, "删除")
        return commitDocsMutation(projectId, requiredRoot, "docs: delete $norm", actor) { files ->
            val toDelete = linkedSetOf<String>()
            if (norm in files) toDelete += norm
            else if (recursive) files.keys.filterTo(toDelete) { it.startsWith("$norm/") }
            if (toDelete.isEmpty()) finishCall(HttpStatus.NotFound.subStatus("文档或目录不存在: $norm"))
            Triple(emptyMap(), toDelete, toDelete.size)
        }
    }

    companion object {
        const val DOCS_ROOT = "docs"
        const val AGENT_SHARED_DOCS_ROOT = "docs/shared"
        const val DOCS_KEEP_FILE = "docs/.keep"
        const val AGENT_SHARED_DOCS_KEEP_FILE = "docs/shared/.keep"

        private fun normalizeUnderRoot(raw: String?, requiredRoot: String, allowRoot: Boolean): String {
            val cleaned = (raw ?: "").replace('\\', '/').trim().trim('/')
            val isShared = requiredRoot == AGENT_SHARED_DOCS_ROOT
            if (cleaned.isEmpty() || cleaned == ".") {
                if (allowRoot) return requiredRoot
                finishCall(HttpStatus.BadRequest.subStatus("无效的文档路径: $raw"))
            }
            if (cleaned == requiredRoot) {
                if (allowRoot) return requiredRoot
                finishCall(HttpStatus.BadRequest.subStatus("无效的文档路径: $raw"))
            }
            if (cleaned == DOCS_ROOT) {
                if (isShared) finishCall(HttpStatus.Forbidden.subStatus("仅允许操作 $AGENT_SHARED_DOCS_ROOT/ 目录: $raw"))
                finishCall(HttpStatus.BadRequest.subStatus("无效的文档路径: $raw"))
            }
            val candidate = if (cleaned.startsWith("$DOCS_ROOT/")) cleaned else "$requiredRoot/$cleaned"
            val norm = FileUtils.normalizeRelativePath(candidate)
            val valid = (allowRoot && norm == requiredRoot) || norm.startsWith("$requiredRoot/")
            if (!valid) {
                val msg = if (isShared) "仅允许编辑 $AGENT_SHARED_DOCS_ROOT/ 目录下的共享文档: $norm"
                else "路径必须位于 $requiredRoot/ 下: $norm"
                finishCall((if (isShared) HttpStatus.Forbidden else HttpStatus.BadRequest).subStatus(msg))
            }
            return norm
        }

        fun normalizeDocsPath(raw: String, requiredRoot: String = DOCS_ROOT): String =
            normalizeUnderRoot(raw, requiredRoot, allowRoot = false)

        fun normalizeDocsDir(raw: String?, requiredRoot: String = DOCS_ROOT): String =
            normalizeUnderRoot(raw, requiredRoot, allowRoot = true)

        fun ensureMutableDocsTarget(norm: String, action: String) {
            if (norm == DOCS_KEEP_FILE || norm == AGENT_SHARED_DOCS_KEEP_FILE) {
                finishCall(HttpStatus.BadRequest.subStatus("不能${action}根占位文件: $norm"))
            }
            if (norm == AGENT_SHARED_DOCS_ROOT) {
                finishCall(HttpStatus.BadRequest.subStatus("不能${action} Agent 共享根目录 $AGENT_SHARED_DOCS_ROOT"))
            }
        }

        private val BINARY_EXTENSIONS = setOf(
            ".pdf", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".ico",
            ".zip", ".tar", ".gz", ".zst", ".7z", ".xz", ".bin", ".exe", ".so",
            ".dylib", ".olean", ".docx", ".pptx", ".xlsx",
        )

        fun hasBinaryExtension(path: String): Boolean {
            val dot = path.lastIndexOf('.')
            return dot >= 0 && path.substring(dot).lowercase() in BINARY_EXTENSIONS
        }

        fun ensureNoTreePathCollision(
            existingPaths: Set<String>,
            targetPath: String,
            allowOverwriteFile: Boolean = false,
            ignorePath: ((String) -> Boolean)? = null,
        ) {
            fun active(p: String) = ignorePath == null || !ignorePath(p)
            if (!allowOverwriteFile && targetPath in existingPaths && active(targetPath)) {
                finishCall(HttpStatus.Conflict.subStatus("目标路径已存在冲突文件: $targetPath"))
            }
            val dirPrefix = "$targetPath/"
            if (existingPaths.any { it.startsWith(dirPrefix) && active(it) }) {
                finishCall(HttpStatus.Conflict.subStatus("目标路径与已有目录冲突: $targetPath"))
            }
            var slash = targetPath.lastIndexOf('/')
            while (slash > 0) {
                val ancestor = targetPath.substring(0, slash)
                if (ancestor in existingPaths && active(ancestor)) {
                    finishCall(HttpStatus.Conflict.subStatus("父路径已是文件，无法作为目录使用: $ancestor"))
                }
                slash = targetPath.lastIndexOf('/', slash - 1)
            }
        }

        fun sliceToReadFileResponse(
            projectId: ProjectId? = null,
            path: String,
            text: String,
            size: Long,
            sha256: String,
            startLine: Int? = null,
            endLine: Int? = null,
            maxLines: Int = fileConfig.maxReadLines,
            owned: Boolean = false,
        ): ReadFileResponse {
            val slice = runCatching { FileUtils.sliceTextLines(text, startLine, endLine, maxLines = maxLines) }
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "无效行号范围")) }
            return ReadFileResponse(
                projectId = projectId,
                path = path,
                content = slice.content,
                startLine = slice.startLine,
                endLine = slice.endLine,
                totalLines = slice.totalLines,
                truncated = slice.truncated,
                size = size,
                sha256 = sha256,
                owned = owned,
            )
        }

        fun readUtf8TextOrReject(
            path: String,
            size: Long,
            maxBytes: Long,
            loadBytes: () -> ByteArray,
            tooLargeMsg: String,
            binaryMsg: String,
            checkBinaryExtBeforeSize: Boolean = false,
        ): String {
            if (size > maxBytes) {
                if (checkBinaryExtBeforeSize && hasBinaryExtension(path)) {
                    finishCall(HttpStatus.BadRequest.subStatus(binaryMsg))
                }
                finishCall(HttpStatus.PayloadTooLarge.subStatus(tooLargeMsg))
            }
            val bytes = loadBytes()
            if (isLikelyBinary(path, bytes)) finishCall(HttpStatus.BadRequest.subStatus(binaryMsg))
            return bytes.toString(Charsets.UTF_8)
        }

        fun isLikelyBinary(path: String, bytes: ByteArray): Boolean =
            hasBinaryExtension(path) || (0 until minOf(bytes.size, 4096)).any { bytes[it].toInt() == 0 }
    }
}
