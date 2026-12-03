package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.database.Cards
import dev.voirilyn.voirilean.database.Diagnostics
import dev.voirilyn.voirilean.database.Sessions
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import java.io.File
import java.io.RandomAccessFile

class DiagnosticService(
    private val sessions: Sessions,
    private val cards: Cards,
    private val diagnostics: Diagnostics,
    private val workerNodes: WorkerNodes,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val importsGenerator: LeanImportsGenerator,
) {
    private val logger = VoirileanLogger.getLogger<DiagnosticService>()

    suspend fun submitDiagnostic(
        user: AuthUser,
        session: SessionRecord,
        req: CheckRequest,
    ): CheckResponse {
        if (!session.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许发起诊断"))
        }
        if (!sessionConfig.allowConcurrentJobsPerSession && diagnostics.listActiveBySession(session.id).isNotEmpty()) {
            finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有未完成的诊断作业"))
        }
        val kind = req.kind ?: if (req.path != null) DiagnosticKind.LEAN else DiagnosticKind.CHECK
        val targetPath = req.path?.let { FileUtils.normalizeRelativePath(it) }
        if (kind == DiagnosticKind.LEAN) {
            if (targetPath == null || !targetPath.endsWith(".lean")) {
                finishCall(HttpStatus.BadRequest.subStatus("kind=LEAN 时必须指定 .lean 文件相对路径"))
            }
        }

        val wsDir = workspaceManager.workspaceDir(session.id)
        if (!wsDir.isDirectory) finishCall(HttpStatus.NotFound.subStatus("会话工作区目录不存在"))

        val rawManifest = sourceStore.ingestDirectory(wsDir)
        if (kind == DiagnosticKind.LEAN && targetPath !in rawManifest.files) {
            finishCall(HttpStatus.NotFound.subStatus("目标文件不存在于工作区: $targetPath"))
        }
        val manifest = importsGenerator.applyToManifest(rawManifest, sourceStore)

        val diagId = DiagnosticId.random()
        val manifestRel = "jobs/diagnostics/${diagId.value}/manifest.json"
        val logRel = "jobs/diagnostics/${diagId.value}/output.log"
        sourceStore.writeJobManifest(manifestRel, manifest)
        File(dataDir, logRel).apply { parentFile?.mkdirs(); writeText("") }

        val rec = diagnostics.create(
            id = diagId,
            sessionId = session.id,
            cardId = session.cardId,
            userId = user.id,
            kind = kind,
            targetPath = targetPath,
            sourceTreeHash = manifest.treeHash,
            manifestPath = manifestRel,
            logPath = logRel,
        )

        if (kind == DiagnosticKind.SOURCE) {
            val errors = SourceChecks.checkManifest(manifest, sourceStore)
            val ok = errors.isEmpty()
            val text = if (ok) "Source checks passed (${manifest.files.size} files).\n"
            else errors.joinToString("\n", postfix = "\n")
            appendLog(logRel, text)
            diagnostics.markFinished(
                id = diagId,
                state = if (ok) DiagnosticState.PASSED else DiagnosticState.FAILED,
                exitCode = if (ok) 0 else 1,
                failureReason = if (ok) null else errors.firstOrNull(),
                buildSeedUsed = false,
                durationMs = 1L,
                logExcerpt = text.takeLast(4096),
            )
            val updated = diagnostics.findById(diagId) ?: rec
            return CheckResponse(
                diagnosticId = updated.id,
                sessionId = session.id,
                kind = kind,
                targetPath = targetPath,
                state = updated.state,
                sourceTreeHash = manifest.treeHash,
                queuePosition = 0,
                createdAt = updated.createdAt,
            )
        }

        val queuePos = diagnostics.listQueued().indexOfFirst { it.id == diagId }.let { if (it < 0) 1 else it + 1 }
        return CheckResponse(
            diagnosticId = rec.id,
            sessionId = session.id,
            kind = kind,
            targetPath = targetPath,
            state = rec.state,
            sourceTreeHash = manifest.treeHash,
            queuePosition = queuePos,
            createdAt = rec.createdAt,
        )
    }

    fun appendLog(logRelPath: String, chunk: String) {
        if (chunk.isEmpty()) return
        val logFile = FileUtils.resolveSafePath(dataDir, logRelPath)
        logFile.parentFile?.mkdirs()
        logFile.appendText(chunk, Charsets.UTF_8)
    }

    fun readLogTail(logRelPath: String, maxBytes: Int = 4096): String {
        val logFile = File(dataDir, logRelPath)
        if (!logFile.isFile) return ""
        val len = logFile.length()
        if (len <= 0L) return ""
        val start = (len - maxBytes).coerceAtLeast(0L)
        RandomAccessFile(logFile, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray((len - start).toInt())
            raf.readFully(buf)
            return buf.toString(Charsets.UTF_8)
        }
    }

    suspend fun readLogSlice(diag: DiagnosticRecord, offset: Long, limit: Int): JobLogSlice {
        val logFile = File(dataDir, diag.logPath)
        val safeOffset = offset.coerceAtLeast(0L)
        val safeLimit = limit.coerceIn(1, 262144)
        if (!logFile.isFile) {
            return JobLogSlice(diag.id.value, diag.state.name, safeOffset, safeOffset, diag.state.isTerminal(), "")
        }
        val len = logFile.length()
        if (safeOffset >= len) {
            return JobLogSlice(diag.id.value, diag.state.name, safeOffset, len, diag.state.isTerminal(), "")
        }
        val toRead = (len - safeOffset).coerceAtMost(safeLimit.toLong()).toInt()
        val buf = ByteArray(toRead)
        RandomAccessFile(logFile, "r").use { raf ->
            raf.seek(safeOffset)
            raf.readFully(buf)
        }
        val next = safeOffset + toRead
        return JobLogSlice(
            jobId = diag.id.value,
            state = diag.state.name,
            offset = safeOffset,
            nextOffset = next,
            eof = next >= len && diag.state.isTerminal(),
            content = buf.toString(Charsets.UTF_8),
        )
    }

    suspend fun listViewsForSession(sessionId: SessionId, limit: Int): List<DiagnosticView> {
        val list = diagnostics.listBySession(sessionId, limit)
        val nodes = workerNodes.listAll().associateBy { it.id }
        return list.map { d ->
            DiagnosticView(
                id = d.id,
                kind = d.kind,
                targetPath = d.targetPath,
                state = d.state,
                phase = d.phase,
                workerNodeId = d.workerNodeId,
                workerNodeName = d.workerNodeId?.let { nodes[it]?.nodeName },
                slotIndex = d.slotIndex,
                sourceTreeHash = d.sourceTreeHash,
                attempt = d.attempt,
                exitCode = d.exitCode,
                failureReason = d.failureReason,
                buildSeedUsed = d.buildSeedUsed,
                durationMs = d.durationMs,
                logExcerpt = d.logExcerpt,
                createdAt = d.createdAt,
                startedAt = d.startedAt,
                finishedAt = d.finishedAt,
            )
        }
    }

    suspend fun handleWorkerResult(diagId: DiagnosticId, result: WorkerFrame.WorkerJobResult) {
        val diag = diagnostics.findById(diagId) ?: return
        if (diag.state.isTerminal()) return
        val excerpt = readLogTail(diag.logPath)

        val finalState = when (result.state.uppercase()) {
            "PASSED" -> DiagnosticState.PASSED
            "CANCELLED" -> DiagnosticState.CANCELLED
            "STALE" -> DiagnosticState.STALE
            "RESOURCE_FAILED" -> DiagnosticState.RESOURCE_FAILED
            else -> DiagnosticState.FAILED
        }
        if (finalState == DiagnosticState.RESOURCE_FAILED && result.retryable && diag.attempt <= 2) {
            diagnostics.requeue(diagId, result.reason)
            return
        }
        diagnostics.markFinished(
            id = diagId,
            state = finalState,
            exitCode = result.exitCode,
            failureReason = result.reason,
            buildSeedUsed = result.buildSeedUsed,
            durationMs = result.durationMs,
            logExcerpt = excerpt,
        )
        logger.info("Diagnostic ${diagId.value} finished: $finalState")
    }
}
