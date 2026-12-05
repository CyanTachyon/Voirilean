package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import java.io.File
import java.io.RandomAccessFile
import kotlin.time.Duration.Companion.seconds

class DiagnosticService(
    private val projects: Projects,
    private val sessions: Sessions,
    private val cards: Cards,
    private val diagnostics: Diagnostics,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val cardSplitService: CardSplitService,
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
        if (kind == DiagnosticKind.SPLIT_TYPECHECK) {
            finishCall(HttpStatus.BadRequest.subStatus("SPLIT_TYPECHECK 只能由 split 或 submit_terminal 接口触发"))
        }
        val targetPath = req.path?.let { FileUtils.normalizeRelativePath(it) }
        if (kind == DiagnosticKind.LEAN && (targetPath == null || !targetPath.endsWith(".lean"))) {
            finishCall(HttpStatus.BadRequest.subStatus("kind=LEAN 时必须指定 .lean 文件相对路径"))
        }

        val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val card = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
        val wsDir = workspaceManager.workspaceDir(session.id)
        if (!wsDir.isDirectory) finishCall(HttpStatus.NotFound.subStatus("会话工作区目录不存在"))

        val rawFiles = sourceStore.ingestDirectory(wsDir).files.toMutableMap()
        if (!card.targetPath.isNullOrBlank() && card.targetCode != null) {
            rawFiles[card.targetPath] = sourceStore.putObjectBytes(card.targetCode.toByteArray(Charsets.UTF_8))
        }
        if (kind == DiagnosticKind.LEAN && targetPath !in rawFiles) {
            finishCall(HttpStatus.NotFound.subStatus("目标文件不存在于工作区: $targetPath"))
        }
        LeanImportsGenerator.regenerateImports(rawFiles, jobConfig.allowedAxioms, sourceStore)
        val manifest = sourceStore.buildManifest(rawFiles)

        val diagId = DiagnosticId.random()
        val manifestRel = "jobs/diagnostics/${diagId.value}/manifest.json"
        val logRel = "jobs/diagnostics/${diagId.value}/output.log"
        sourceStore.writeJobManifest(manifestRel, manifest)
        File(dataDir, logRel).apply { parentFile?.mkdirs(); writeText("") }

        val rec = diagnostics.create(
            id = diagId,
            projectId = project.id,
            sessionId = session.id,
            cardId = session.cardId,
            userId = user.id,
            splitId = null,
            kind = kind,
            targetPath = targetPath,
            sourceTreeHash = manifest.treeHash,
            manifestPath = manifestRel,
            logPath = logRel,
        )

        if (kind == DiagnosticKind.SOURCE) {
            val scan = SourceChecks.scanManifest(
                manifest = manifest,
                sourceStore = sourceStore,
                forbiddenTokens = jobConfig.forbiddenTokens,
                exemptPaths = project.config.allowSorryPaths.toSet(),
            )
            val text = if (scan.passed) {
                "Source checks passed (${scan.checkedFiles} Lean files).\n"
            } else {
                scan.violations.joinToString("\n", postfix = "\n") { v ->
                    "${v.path}:${v.line}: forbidden '${v.token}': ${v.excerpt}"
                }
            }
            appendLog(logRel, text)
            diagnostics.markFinished(
                id = diagId,
                state = if (scan.passed) DiagnosticState.PASSED else DiagnosticState.FAILED,
                exitCode = if (scan.passed) 0 else 1,
                failureReason = scan.violations.firstOrNull()?.let { "${it.path}:${it.line}: forbidden '${it.token}'" },
                buildSeedUsed = false,
                durationMs = 1L,
                logExcerpt = text.takeLast(4096),
            )
            val updated = diagnostics.findById(diagId) ?: rec
            return CheckResponse(
                diagnosticId = updated.id,
                projectId = project.id,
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
        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeLockSha256, requireAcceptance = false)) {
            "当前无匹配 runtimeLock (${project.runtimeLockSha256.take(12)}) 的在线 Worker，诊断任务已进入排队等待。"
        } else null

        return CheckResponse(
            diagnosticId = rec.id,
            projectId = project.id,
            sessionId = session.id,
            kind = kind,
            targetPath = targetPath,
            state = rec.state,
            sourceTreeHash = manifest.treeHash,
            queuePosition = queuePos,
            warning = warning,
            createdAt = rec.createdAt,
        )
    }

    fun appendLog(logRelPath: String, chunk: String) {
        if (chunk.isEmpty()) return
        val logFile = FileUtils.resolveSafePath(dataDir, logRelPath)
        logFile.parentFile?.mkdirs()
        if (logFile.isFile && logFile.length() >= 32L * 1024 * 1024) return
        val capped = if (chunk.length > 262_144) chunk.take(262_144) else chunk
        logFile.appendText(capped, Charsets.UTF_8)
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
                projectId = d.projectId,
                splitId = d.splitId,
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

    suspend fun handleWorkerResult(diagId: DiagnosticId, node: WorkerNodeRecord, result: WorkerFrame.WorkerJobResult) {
        val diag = diagnostics.findById(diagId) ?: return
        if (diag.state.isTerminal()) return
        if (diag.workerNodeId != null && diag.workerNodeId != node.id) {
            logger.warning("Ignoring diagnostic result for ${diagId.value} from non-owner node ${node.nodeName} (${node.id})")
            return
        }
        val excerpt = readLogTail(diag.logPath)

        val finalState = when (result.state.uppercase()) {
            "PASSED" -> DiagnosticState.PASSED
            "CANCELLED" -> DiagnosticState.CANCELLED
            "STALE" -> DiagnosticState.STALE
            "RESOURCE_FAILED" -> DiagnosticState.RESOURCE_FAILED
            else -> DiagnosticState.FAILED
        }
        if (finalState == DiagnosticState.RESOURCE_FAILED && result.retryable && diag.attempt <= jobConfig.maxDiagnosticRetries) {
            diagnostics.requeue(diagId, result.reason)
            return
        }
        var effectiveState = finalState
        var effectiveReason = result.reason
        if (diag.kind == DiagnosticKind.SPLIT_TYPECHECK) {
            runCatching {
                cardSplitService.handleSplitTypecheckResult(diag, finalState == DiagnosticState.PASSED, result.reason)
            }.onFailure { err ->
                logger.severe("Failed post-processing SPLIT_TYPECHECK ${diag.id}", err)
                effectiveState = DiagnosticState.FAILED
                effectiveReason = "SPLIT_TYPECHECK post-processing failed: ${err.message}"
            }
        }
        diagnostics.markFinished(
            id = diagId,
            state = effectiveState,
            exitCode = result.exitCode,
            failureReason = effectiveReason,
            buildSeedUsed = result.buildSeedUsed,
            durationMs = result.durationMs,
            logExcerpt = excerpt,
        )
        val sess = sessions.findById(diag.sessionId)
        if (sess != null && sess.state.isActive()) {
            sessions.touchActivity(diag.sessionId, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
        }
        logger.info("Diagnostic ${diagId.value} (${diag.kind}) finished: $effectiveState")
    }
}
