package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Cards
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.SqlDatabase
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
    private val snapshotService: PanelSnapshotService,
) {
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

    fun normalizeDocsPath(raw: String): String {
        val cleaned = raw.trim().trimStart('/')
        if (cleaned.isEmpty() || cleaned == "docs") {
            finishCall(HttpStatus.BadRequest.subStatus("无效的 docs 文档路径: $raw"))
        }
        val norm = FileUtils.normalizeRelativePath(if (cleaned.startsWith("docs/")) cleaned else "docs/$cleaned")
        if (!norm.startsWith("docs/") || norm == "docs/") {
            finishCall(HttpStatus.BadRequest.subStatus("文档路径必须位于 docs/ 下: $norm"))
        }
        return norm
    }

    fun normalizeDocsDir(raw: String?): String {
        val cleaned = (raw ?: "").trim().trim('/')
        if (cleaned.isEmpty() || cleaned == "docs") return "docs"
        val norm = FileUtils.normalizeRelativePath(if (cleaned.startsWith("docs/")) cleaned else "docs/$cleaned")
        if (!norm.startsWith("docs/")) {
            finishCall(HttpStatus.BadRequest.subStatus("目录路径必须位于 docs/ 下: $norm"))
        }
        return norm
    }

    private fun ensureNoPathCollision(files: Map<String, FileEntry>, targetPath: String, ignorePrefix: String? = null) {
        if (targetPath in files && (ignorePrefix == null || !targetPath.startsWith(ignorePrefix))) {
            finishCall(HttpStatus.Conflict.subStatus("目标路径已存在冲突文件: $targetPath"))
        }
        if (files.keys.any { it.startsWith("$targetPath/") && (ignorePrefix == null || !it.startsWith(ignorePrefix)) }) {
            finishCall(HttpStatus.Conflict.subStatus("目标路径与已有目录冲突: $targetPath"))
        }
        var slash = targetPath.lastIndexOf('/')
        while (slash > 0) {
            val ancestor = targetPath.substring(0, slash)
            if (ancestor in files && (ignorePrefix == null || !ancestor.startsWith(ignorePrefix))) {
                finishCall(HttpStatus.Conflict.subStatus("父路径已是文件，无法作为目录使用: $ancestor"))
            }
            slash = targetPath.lastIndexOf('/', slash - 1)
        }
    }

    suspend fun listFilesInProject(
        projectId: ProjectId,
        relDir: String = "",
        recursive: Boolean = false,
    ): List<WorkspaceFileEntry> {
        val files = sourceStore.currentManifestOrNull(projectId) ?: return emptyList()
        return WorkspaceManager.listFilesFromMap(
            files = files,
            rawDir = relDir,
            recursive = recursive,
            maxDepth = if (recursive) 6 else 1,
            isOwned = { false },
        ).entries
    }

    suspend fun listAllProjectFilesWithTargets(projectId: ProjectId): List<WorkspaceFileEntry> {
        val files = sourceStore.currentManifestOrNull(projectId)?.toMutableMap() ?: return emptyList()
        for (card in cards.listByProject(projectId)) {
            if (card.status.isVoided()) continue
            val tp = card.targetPath?.trim()?.takeIf { it.isNotBlank() } ?: continue
            val code = card.targetCode ?: continue
            files[tp] = FileEntry(sha256 = "", size = code.toByteArray(Charsets.UTF_8).size.toLong())
        }
        return WorkspaceManager.listFilesFromMap(
            files = files,
            rawDir = "",
            recursive = true,
            maxDepth = 6,
            isOwned = { path -> path == "docs" || path.startsWith("docs/") },
            maxEntries = Int.MAX_VALUE,
        ).entries
    }

    private data class ResolvedBlob(val path: String, val sha256: String, val size: Long, val loadBytes: () -> ByteArray)

    private suspend fun resolveMainlineBlob(
        projectId: ProjectId,
        rawPath: String,
    ): ResolvedBlob? {
        val norm = FileUtils.normalizeRelativePath(rawPath)
        if (norm.startsWith("src/Targets/") && norm.endsWith(".lean")) {
            val code = norm.removePrefix("src/Targets/").removeSuffix(".lean")
            val card = cards.findByProjectAndCode(projectId, code)
            if (card != null && !card.status.isVoided() && card.targetCode != null) {
                val bytes = card.targetCode.toByteArray(Charsets.UTF_8)
                return ResolvedBlob(norm, FileUtils.sha256Hex(bytes), bytes.size.toLong()) { bytes }
            }
        }
        val entry = sourceStore.findMainlineFile(projectId, norm)
        if (entry != null) {
            return ResolvedBlob(norm, entry.sha256, entry.size) { sourceStore.readObjectBytes(entry.sha256) }
        }
        return null
    }

    suspend fun readProjectFile(
        projectId: ProjectId,
        rawPath: String,
        startLine: Int? = null,
        endLine: Int? = null,
    ): ProjectDocReadResponse {
        val resolved = resolveMainlineBlob(projectId, rawPath)
            ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: ${FileUtils.normalizeRelativePath(rawPath)}"))
        val norm = resolved.path
        val binaryHint = "该文件 ($norm) 为二进制文件，请使用下载接口 (GET /work/project/${projectId.value}/doc/download?path=$norm 或 scripts/vl.sh download --project ${projectId.value} $norm) 下载后查看"
        if (resolved.size > fileConfig.maxReadBytes) {
            val ext = norm.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }.lowercase()
            if (ext in BINARY_EXTENSIONS) finishCall(HttpStatus.BadRequest.subStatus(binaryHint))
            finishCall(HttpStatus.PayloadTooLarge.subStatus("文件大小超过文本读取限制，请使用下载接口"))
        }
        val bytes = resolved.loadBytes()
        if (isLikelyBinary(norm, bytes)) finishCall(HttpStatus.BadRequest.subStatus(binaryHint))
        val text = bytes.toString(Charsets.UTF_8)
        val slice = runCatching { FileUtils.sliceTextLines(text, startLine, endLine) }
            .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "无效行号范围")) }
        return ProjectDocReadResponse(
            projectId = projectId,
            path = norm,
            content = slice.content,
            startLine = slice.startLine,
            endLine = slice.endLine,
            totalLines = slice.totalLines,
            truncated = slice.truncated,
            sha256 = resolved.sha256,
            size = resolved.size,
        )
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
        line: Int?,
        ifNoneMatch: String? = null,
    ): Pair<String, ProjectDocument?>? {
        val resolved = resolveMainlineBlob(project.id, path) ?: return null
        val etag = "\"${resolved.sha256}\""
        if (ifNoneMatch == etag) return etag to null
        if (resolved.size > fileConfig.maxReadBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("文档大小超过在线预览限制，请使用下载接口"))
        }
        val bytes = resolved.loadBytes()
        if (isLikelyBinary(resolved.path, bytes)) {
            finishCall(HttpStatus.BadRequest.subStatus("二进制文件不支持文本预览，请使用下载或原始预览接口"))
        }
        val content = bytes.toString(Charsets.UTF_8)
        val kind = when {
            resolved.path.endsWith(".lean") -> "lean"
            resolved.path.endsWith(".tex") -> "tex"
            resolved.path.endsWith(".json") -> "json"
            else -> "markdown"
        }
        val totalLines = content.split('\n').size
        val doc = ProjectDocument(
            path = resolved.path,
            kind = kind,
            content = content,
            line = line?.coerceIn(1, totalLines.coerceAtLeast(1)),
            totalLines = totalLines,
            contentHash = resolved.sha256,
        )
        return etag to doc
    }

    suspend fun uploadTextDoc(
        projectId: ProjectId,
        rawPath: String,
        content: String,
    ): Pair<String, MainlineCommit> {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > fileConfig.maxDocUploadBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("文档大小超出上限"))
        }
        val docPath = normalizeDocsPath(rawPath)
        val preEntry = sourceStore.putObjectBytes(bytes)
        val rev = SqlDatabase.tx {
            val locked = projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val files = sourceStore.currentManifest(projectId)
            // Overwriting an existing file is allowed, but cannot collide with an existing directory or ancestor file.
            if (files.keys.any { it.startsWith("$docPath/") }) {
                finishCall(HttpStatus.Conflict.subStatus("目标路径与已有目录冲突: $docPath"))
            }
            var slash = docPath.lastIndexOf('/')
            while (slash > 0) {
                val ancestor = docPath.substring(0, slash)
                if (ancestor in files) {
                    finishCall(HttpStatus.Conflict.subStatus("父路径已是文件，无法作为目录使用: $ancestor"))
                }
                slash = docPath.lastIndexOf('/', slash - 1)
            }
            sourceStore.commitDirectFiles(
                projectId = projectId,
                updatedTextFiles = emptyMap(),
                copiedEntries = mapOf(docPath to preEntry),
                regenerateImports = false,
                lockedProject = locked,
                currentFiles = files,
            )
        }
        snapshotService.notifyChanged(projectId)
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
    ): Pair<List<String>, MainlineCommit> {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))

        var targetDir = defaultDir ?: "docs"
        var pendingPath: String? = null
        val collected = mutableListOf<PendingUploadFile>()
        var totalUploadedBytes = 0L
        val maxBatchBytes = fileConfig.maxDocUploadBytes * 2L

        multipart.forEachPart { part ->
            try {
                when (part) {
                    is PartData.FormItem -> {
                        when (part.name) {
                            "dir" -> targetDir = part.value
                            "path" -> pendingPath = part.value
                        }
                    }
                    is PartData.FileItem -> {
                        val bytes = part.provider().readRemaining(fileConfig.maxDocUploadBytes + 1L).readByteArray()
                        if (bytes.size.toLong() > fileConfig.maxDocUploadBytes) {
                            val label = pendingPath ?: part.originalFileName ?: "file"
                            finishCall(HttpStatus.PayloadTooLarge.subStatus("文件 $label 超出最大上传限制 (${fileConfig.maxDocUploadBytes} bytes)"))
                        }
                        totalUploadedBytes += bytes.size.toLong()
                        if (totalUploadedBytes > maxBatchBytes) {
                            finishCall(HttpStatus.PayloadTooLarge.subStatus("单次批量上传总大小超出限制 (${maxBatchBytes} bytes)"))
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

        if (collected.isEmpty()) {
            finishCall(HttpStatus.BadRequest.subStatus("未检测到上传文件"))
        }

        // Resolve destination paths AFTER all FormItems have been read, so trailing `dir`/`path` fields work reliably.
        val normDir = normalizeDocsDir(targetDir)
        val trailingPath = pendingPath?.takeIf { it.isNotBlank() }
        val uploaded = linkedMapOf<String, ByteArray>()
        collected.forEachIndexed { idx, item ->
            val effectiveExplicit = item.explicitPath ?: if (collected.size == 1) trailingPath else null
            val rawName = effectiveExplicit ?: item.originalFileName ?: "uploaded-${idx + 1}"
            val relName = rawName.replace('\\', '/').trimStart('/')
            val destPath = if (effectiveExplicit != null && (relName.startsWith("docs/") || relName.contains('/'))) {
                normalizeDocsPath(relName)
            } else {
                normalizeDocsPath("$normDir/$relName")
            }
            uploaded[destPath] = item.bytes
        }

        val preEntries = uploaded.mapValues { (_, bytes) -> sourceStore.putObjectBytes(bytes) }
        val rev = SqlDatabase.tx {
            val locked = projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val files = sourceStore.currentManifest(projectId)
            val batchPaths = preEntries.keys
            for (destPath in batchPaths) {
                if (files.keys.any { it.startsWith("$destPath/") } || batchPaths.any { it.startsWith("$destPath/") }) {
                    finishCall(HttpStatus.Conflict.subStatus("目标路径与已有目录冲突: $destPath"))
                }
                var slash = destPath.lastIndexOf('/')
                while (slash > 0) {
                    val ancestor = destPath.substring(0, slash)
                    if (ancestor in files || ancestor in batchPaths) {
                        finishCall(HttpStatus.Conflict.subStatus("父路径已是文件，无法作为目录使用: $ancestor"))
                    }
                    slash = destPath.lastIndexOf('/', slash - 1)
                }
            }
            sourceStore.commitDirectFiles(
                projectId = projectId,
                updatedTextFiles = emptyMap(),
                copiedEntries = preEntries,
                regenerateImports = false,
                lockedProject = locked,
                currentFiles = files,
            )
        }
        snapshotService.notifyChanged(projectId)
        return uploaded.keys.toList() to rev
    }

    suspend fun renameDocs(
        projectId: ProjectId,
        fromPath: String,
        toPath: String,
    ): Triple<String, String, MainlineCommit> {
        val fromNorm = normalizeDocsPath(fromPath).trimEnd('/')
        val toNorm = normalizeDocsPath(toPath).trimEnd('/')
        if (fromNorm == toNorm) finishCall(HttpStatus.BadRequest.subStatus("源路径与目标路径相同"))
        if (toNorm.startsWith("$fromNorm/")) finishCall(HttpStatus.BadRequest.subStatus("不能移动到自身子目录"))

        val rev = SqlDatabase.tx {
            val locked = projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val files = sourceStore.currentManifest(projectId)
            val copied = linkedMapOf<String, FileEntry>()
            val deleted = linkedSetOf<String>()

            val directEntry = files[fromNorm]
            if (directEntry != null) {
                ensureNoPathCollision(files, toNorm)
                copied[toNorm] = directEntry
                deleted += fromNorm
            } else {
                val prefix = "$fromNorm/"
                val matched = files.filterKeys { it.startsWith(prefix) }
                if (matched.isEmpty()) {
                    finishCall(HttpStatus.NotFound.subStatus("源文档或目录不存在: $fromNorm"))
                }
                if (toNorm in files) {
                    finishCall(HttpStatus.Conflict.subStatus("目标路径已存在同名文件: $toNorm"))
                }
                var slash = toNorm.lastIndexOf('/')
                while (slash > 0) {
                    val ancestor = toNorm.substring(0, slash)
                    if (ancestor in files && ancestor != fromNorm) {
                        finishCall(HttpStatus.Conflict.subStatus("父路径已是文件，无法作为目录使用: $ancestor"))
                    }
                    slash = toNorm.lastIndexOf('/', slash - 1)
                }
                for ((oldKey, entry) in matched) {
                    val newKey = toNorm + "/" + oldKey.removePrefix(prefix)
                    ensureNoPathCollision(files, newKey, ignorePrefix = prefix)
                    copied[newKey] = entry
                    deleted += oldKey
                }
            }

            sourceStore.commitDirectFiles(
                projectId = projectId,
                updatedTextFiles = emptyMap(),
                copiedEntries = copied,
                deletedPaths = deleted,
                regenerateImports = false,
                lockedProject = locked,
                currentFiles = files,
            )
        }
        snapshotService.notifyChanged(projectId)
        return Triple(fromNorm, toNorm, rev)
    }

    suspend fun deleteDocs(
        projectId: ProjectId,
        rawPath: String,
        recursive: Boolean,
    ): Pair<Int, MainlineCommit> {
        val norm = normalizeDocsPath(rawPath).trimEnd('/')
        if (norm == "docs/.keep") finishCall(HttpStatus.BadRequest.subStatus("不能删除 docs/.keep 根占位文件"))

        val (deletedCount, rev) = SqlDatabase.tx {
            val locked = projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val files = sourceStore.currentManifest(projectId)
            val toDelete = linkedSetOf<String>()
            if (norm in files) {
                toDelete += norm
            } else if (recursive) {
                val prefix = "$norm/"
                files.keys.filter { it.startsWith(prefix) }.forEach { toDelete += it }
            }
            if (toDelete.isEmpty()) {
                finishCall(HttpStatus.NotFound.subStatus("文档或目录不存在: $norm"))
            }
            val r = sourceStore.commitDirectFiles(
                projectId = projectId,
                updatedTextFiles = emptyMap(),
                deletedPaths = toDelete,
                regenerateImports = false,
                lockedProject = locked,
                currentFiles = files,
            )
            toDelete.size to r
        }
        snapshotService.notifyChanged(projectId)
        return deletedCount to rev
    }

    companion object {
        private val BINARY_EXTENSIONS = setOf(
            ".pdf", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".ico",
            ".zip", ".tar", ".gz", ".zst", ".7z", ".xz", ".bin", ".exe", ".so",
            ".dylib", ".olean", ".docx", ".pptx", ".xlsx",
        )
    }
}
