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

    suspend fun listFilesInProject(
        projectId: ProjectId,
        relDir: String = "",
        recursive: Boolean = false,
    ): List<WorkspaceFileEntry> {
        if (!sourceStore.hasProjectMainline(projectId)) return emptyList()
        val files = sourceStore.currentManifest(projectId)
        return WorkspaceManager.listFilesFromMap(
            files = files,
            rawDir = relDir,
            recursive = recursive,
            maxDepth = if (recursive) 6 else 1,
            isOwned = { false },
        ).entries
    }

    suspend fun listAllProjectFilesWithTargets(projectId: ProjectId): List<WorkspaceFileEntry> {
        val projectCards = cards.listByProject(projectId)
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

    suspend fun readProjectFile(
        projectId: ProjectId,
        rawPath: String,
        startLine: Int? = null,
        endLine: Int? = null,
    ): ProjectDocReadResponse {
        val norm = FileUtils.normalizeRelativePath(rawPath)
        val entry = sourceStore.currentManifest(projectId)[norm]
            ?: finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
        if (entry.size > fileConfig.maxReadBytes) {
            val dot = norm.lastIndexOf('.')
            val ext = if (dot >= 0) norm.substring(dot).lowercase() else ""
            if (ext in BINARY_EXTENSIONS) {
                finishCall(
                    HttpStatus.BadRequest.subStatus(
                        "该文件 ($norm) 为二进制文件，请使用下载接口 (GET /work/project/${projectId.value}/doc/download?path=$norm 或 scripts/vl.sh download --project ${projectId.value} $norm) 下载后查看"
                    )
                )
            }
            finishCall(HttpStatus.PayloadTooLarge.subStatus("文件大小超过文本读取限制，请使用下载接口"))
        }
        val bytes = sourceStore.readObjectBytes(entry.sha256)
        if (isLikelyBinary(norm, bytes)) {
            finishCall(
                HttpStatus.BadRequest.subStatus(
                    "该文件 ($norm) 为二进制文件，请使用下载接口 (GET /work/project/${projectId.value}/doc/download?path=$norm 或 scripts/vl.sh download --project ${projectId.value} $norm) 下载后查看"
                )
            )
        }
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
            sha256 = entry.sha256,
            size = entry.size,
        )
    }

    suspend fun readProjectFileRaw(
        projectId: ProjectId,
        rawPath: String,
        includeVirtualTargets: Boolean = true,
    ): Pair<String, ByteArray> {
        val norm = FileUtils.normalizeRelativePath(rawPath)
        val entry = sourceStore.currentManifest(projectId)[norm]
        if (entry != null) {
            if (entry.size > fileConfig.maxDocUploadBytes) {
                finishCall(HttpStatus.PayloadTooLarge.subStatus("文件大小超过下载上限 (${fileConfig.maxDocUploadBytes} bytes)"))
            }
            return norm to sourceStore.readObjectBytes(entry.sha256)
        }
        if (includeVirtualTargets && norm.startsWith("src/Targets/") && norm.endsWith(".lean")) {
            val code = norm.removePrefix("src/Targets/").removeSuffix(".lean")
            val targetCode = cards.findByProjectAndCode(projectId, code)?.targetCode
            if (targetCode != null) {
                return norm to targetCode.toByteArray(Charsets.UTF_8)
            }
        }
        finishCall(HttpStatus.NotFound.subStatus("文件不存在: $norm"))
    }

    suspend fun readDocument(project: ProjectRecord, path: String, line: Int?): ProjectDocument? {
        val norm = FileUtils.normalizeRelativePath(path)
        val entry = sourceStore.currentManifest(project.id)[norm]
        val contentAndHash: Pair<String, String>? = if (entry != null) {
            if (entry.size > fileConfig.maxReadBytes) {
                finishCall(HttpStatus.PayloadTooLarge.subStatus("文档大小超过在线预览限制，请使用下载接口"))
            }
            val bytes = sourceStore.readObjectBytes(entry.sha256)
            if (isLikelyBinary(norm, bytes)) {
                finishCall(HttpStatus.BadRequest.subStatus("二进制文件不支持文本预览，请使用下载或原始预览接口"))
            }
            bytes.toString(Charsets.UTF_8) to entry.sha256
        } else if (norm.startsWith("src/Targets/") && norm.endsWith(".lean")) {
            val code = norm.removePrefix("src/Targets/").removeSuffix(".lean")
            val card = cards.findByProjectAndCode(project.id, code)
            card?.targetCode?.let { it to FileUtils.sha256Hex(it) }
        } else {
            null
        }
        val (content, hash) = contentAndHash ?: return null
        val kind = when {
            norm.endsWith(".lean") -> "lean"
            norm.endsWith(".tex") -> "tex"
            norm.endsWith(".json") -> "json"
            else -> "markdown"
        }
        val totalLines = content.split('\n').size
        return ProjectDocument(
            path = norm,
            kind = kind,
            content = content,
            line = (line ?: 1).coerceIn(1, totalLines.coerceAtLeast(1)),
            totalLines = totalLines,
            contentHash = hash,
        )
    }

    suspend fun uploadTextDoc(
        projectId: ProjectId,
        rawPath: String,
        content: String,
        actorId: UserId,
    ): Pair<String, RevisionRecord> {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        if (content.toByteArray(Charsets.UTF_8).size.toLong() > fileConfig.maxDocUploadBytes) {
            finishCall(HttpStatus.PayloadTooLarge.subStatus("文档大小超出上限"))
        }
        val docPath = normalizeDocsPath(rawPath)
        val rev = sourceStore.commitDirectFiles(
            projectId = projectId,
            updatedTextFiles = mapOf(docPath to content),
            regenerateImports = false,
            authorUserId = actorId,
            summary = "Upload reference doc $docPath",
        )
        snapshotService.notifyChanged(projectId)
        return docPath to rev
    }

    suspend fun uploadBatchTextDocs(
        projectId: ProjectId,
        files: Map<String, String>,
        actorId: UserId,
    ): Pair<List<String>, RevisionRecord> {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        if (files.isEmpty()) finishCall(HttpStatus.BadRequest.subStatus("files 不能为空"))
        val textMap = linkedMapOf<String, String>()
        for ((rawPath, text) in files) {
            if (text.toByteArray(Charsets.UTF_8).size.toLong() > fileConfig.maxDocUploadBytes) {
                finishCall(HttpStatus.PayloadTooLarge.subStatus("文件 $rawPath 超出上传大小上限"))
            }
            textMap[normalizeDocsPath(rawPath)] = text
        }
        val rev = sourceStore.commitDirectFiles(
            projectId = projectId,
            updatedTextFiles = textMap,
            regenerateImports = false,
            authorUserId = actorId,
            summary = "Batch upload ${textMap.size} docs files",
        )
        snapshotService.notifyChanged(projectId)
        return textMap.keys.toList() to rev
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
        actorId: UserId,
    ): Pair<List<String>, RevisionRecord> {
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

        val rev = sourceStore.commitDirectFiles(
            projectId = projectId,
            updatedTextFiles = emptyMap(),
            updatedBinaryFiles = uploaded,
            regenerateImports = false,
            authorUserId = actorId,
            summary = "Upload ${uploaded.size} docs file(s)",
        )
        snapshotService.notifyChanged(projectId)
        return uploaded.keys.toList() to rev
    }

    suspend fun renameDocs(
        projectId: ProjectId,
        fromPath: String,
        toPath: String,
        actorId: UserId,
    ): Triple<String, String, RevisionRecord> {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val fromNorm = normalizeDocsPath(fromPath).trimEnd('/')
        val toNorm = normalizeDocsPath(toPath).trimEnd('/')
        if (fromNorm == toNorm) finishCall(HttpStatus.BadRequest.subStatus("源路径与目标路径相同"))
        if (toNorm.startsWith("$fromNorm/")) finishCall(HttpStatus.BadRequest.subStatus("不能移动到自身子目录"))

        val rev = SqlDatabase.tx {
            projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val files = sourceStore.currentManifest(projectId)
            val copied = linkedMapOf<String, FileEntry>()
            val deleted = linkedSetOf<String>()

            val directEntry = files[fromNorm]
            if (directEntry != null) {
                if (toNorm in files || files.keys.any { it.startsWith("$toNorm/") }) {
                    finishCall(HttpStatus.Conflict.subStatus("目标路径已存在: $toNorm"))
                }
                copied[toNorm] = directEntry
                deleted += fromNorm
            } else {
                val prefix = "$fromNorm/"
                val matched = files.filterKeys { it.startsWith(prefix) }
                if (matched.isEmpty()) {
                    finishCall(HttpStatus.NotFound.subStatus("源文档或目录不存在: $fromNorm"))
                }
                for ((oldKey, entry) in matched) {
                    val newKey = toNorm + "/" + oldKey.removePrefix(prefix)
                    if (newKey in files && !newKey.startsWith(prefix)) {
                        finishCall(HttpStatus.Conflict.subStatus("目标路径已存在冲突文件: $newKey"))
                    }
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
                authorUserId = actorId,
                summary = "Rename/move $fromNorm -> $toNorm",
            )
        }
        snapshotService.notifyChanged(projectId)
        return Triple(fromNorm, toNorm, rev)
    }

    suspend fun deleteDocs(
        projectId: ProjectId,
        rawPath: String,
        recursive: Boolean,
        actorId: UserId,
    ): Pair<Int, RevisionRecord> {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val norm = normalizeDocsPath(rawPath).trimEnd('/')
        if (norm == "docs/.keep") finishCall(HttpStatus.BadRequest.subStatus("不能删除 docs/.keep 根占位文件"))

        val (deletedCount, rev) = SqlDatabase.tx {
            projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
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
                authorUserId = actorId,
                summary = "Delete docs (${toDelete.size} file(s)) under $norm",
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
