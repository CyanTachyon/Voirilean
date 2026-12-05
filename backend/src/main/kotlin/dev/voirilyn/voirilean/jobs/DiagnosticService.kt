package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import java.io.File
import java.io.RandomAccessFile

class DiagnosticService(
    private val projects: Projects,
    private val cards: Cards,
    private val diagnostics: Diagnostics,
    private val acceptances: Acceptances,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val cardSplitService: CardSplitService,
) {
    suspend fun submitDiagnostic(
        user: AuthUser,
        session: SessionRecord,
        req: CheckRequest,
    ): CheckResponse {
        if (!session.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许发起诊断"))
        }
        if (!sessionConfig.allowConcurrentJobsPerSession) {
            if (diagnostics.listActiveBySession(session.id).isNotEmpty()) {
                finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的诊断任务"))
            }
            if (acceptances.listActiveBySession(session.id).isNotEmpty()) {
                finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的正式验收"))
            }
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

        val fullFiles = workspaceManager.effectiveSessionFiles(session, card, includeScratch = false)
        val leanFiles = SourceStore.filterLeanBuildFiles(fullFiles).toMutableMap()
        if (kind == DiagnosticKind.LEAN && targetPath !in leanFiles) {
            finishCall(HttpStatus.NotFound.subStatus("目标文件不存在于工作区: $targetPath"))
        }
        LeanImportsGenerator.regenerateImports(leanFiles, jobConfig.allowedAxioms, sourceStore)
        val manifest = sourceStore.buildManifest(leanFiles)

        val diagId = DiagnosticId.random()
        val manifestRel = "jobs/diagnostics/${diagId.value}/manifest.json"
        val logRel = "jobs/diagnostics/${diagId.value}/output.log"
        sourceStore.writeJobManifest(manifestRel, manifest)
        File(dataDir, logRel).apply { parentFile?.mkdirs(); writeText("") }

        val fakeHash = diagId.value.replace("-", "").padEnd(64, '0').take(64)
        val rec = diagnostics.create(
            id = diagId,
            projectId = project.id,
            sessionId = session.id,
            cardId = session.cardId,
            userId = user.id,
            splitId = null,
            kind = kind,
            targetPath = targetPath,
            sourceTreeHash = fakeHash,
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
                sourceTreeHash = fakeHash,
                queuePosition = 0,
                createdAt = updated.createdAt,
            )
        }

        val queuePos = diagnostics.listQueued().indexOfFirst { it.id == diagId }.let { if (it < 0) 1 else it + 1 }
        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeLockSha256, requireAcceptance = false)) {
            "当前无匹配环境 (${project.leanToolchain}) 的在线 Worker，诊断任务已进入排队等待。"
        } else null

        return CheckResponse(
            diagnosticId = rec.id,
            projectId = project.id,
            sessionId = session.id,
            kind = kind,
            targetPath = targetPath,
            state = rec.state,
            sourceTreeHash = fakeHash,
            queuePosition = queuePos,
            warning = warning,
            createdAt = rec.createdAt,
        )
    }

    fun appendLog(logRelPath: String, chunk: String) {
        if (chunk.isEmpty()) return
        val file = File(dataDir, logRelPath)
        if (file.exists() && file.length() >= MAX_LOG_FILE_BYTES) return
        file.parentFile?.mkdirs()
        file.appendText(chunk)
    }

    fun readLogTail(logRelPath: String, maxChars: Int = 4096): String {
        val file = File(dataDir, logRelPath)
        if (!file.isFile) return ""
        val len = file.length()
        val toRead = minOf(len, maxChars.toLong()).toInt()
        if (toRead <= 0) return ""
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(len - toRead)
            val buf = ByteArray(toRead)
            raf.readFully(buf)
            return buf.toString(Charsets.UTF_8)
        }
    }

    fun readLogSlice(diag: DiagnosticRecord, offset: Long, limit: Int): JobLogSlice {
        val file = File(dataDir, diag.logPath)
        val total = if (file.isFile) file.length() else 0L
        val safeOff = offset.coerceIn(0L, total)
        val safeLim = limit.coerceIn(1, 262144)
        val toRead = minOf(safeLim.toLong(), total - safeOff).toInt()
        val content = if (toRead > 0 && file.isFile) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(safeOff)
                val buf = ByteArray(toRead)
                raf.readFully(buf)
                buf.toString(Charsets.UTF_8)
            }
        } else ""
        val nextOffset = safeOff + toRead
        val eof = diag.state.isTerminal() && nextOffset >= total
        return JobLogSlice(
            jobId = diag.id.value,
            state = diag.state.name,
            offset = safeOff,
            nextOffset = nextOffset,
            eof = eof,
            content = content,
        )
    }

    suspend fun listViewsForSession(sessionId: SessionId, limit: Int = 20): List<DiagnosticView> {
        val list = diagnostics.listBySession(sessionId, limit)
        val nodeIds = list.mapNotNull { it.workerNodeId }.distinct()
        val nodeNames = nodeIds.mapNotNull { workerNodes.findById(it) }.associate { it.id to it.nodeName }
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
                workerNodeName = d.workerNodeId?.let { nodeNames[it] },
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
        if (diag.workerNodeId != null && diag.workerNodeId != node.id) return
        val excerpt = readLogTail(diag.logPath)
        val stateUpper = result.state.uppercase()
        if (stateUpper == "RESOURCE_FAILED" && result.retryable && diag.attempt <= jobConfig.maxDiagnosticRetries) {
            diagnostics.requeue(diagId, result.reason)
            return
        }
        val finalState = when (stateUpper) {
            "PASSED" -> if (result.exitCode == 0) DiagnosticState.PASSED else DiagnosticState.FAILED
            "CANCELLED" -> DiagnosticState.CANCELLED
            "RESOURCE_FAILED" -> DiagnosticState.RESOURCE_FAILED
            else -> DiagnosticState.FAILED
        }
        var appliedState = finalState
        var appliedReason = result.reason
        if (diag.kind == DiagnosticKind.SPLIT_TYPECHECK) {
            runCatching {
                cardSplitService.handleSplitTypecheckResult(
                    diag = diag,
                    passed = finalState == DiagnosticState.PASSED,
                    failureReason = result.reason ?: excerpt.takeLast(500),
                )
            }.onFailure { err ->
                appliedState = DiagnosticState.FAILED
                appliedReason = err.message ?: "Post-typecheck split/terminal apply failed"
            }
        }
        diagnostics.markFinished(
            id = diagId,
            state = appliedState,
            exitCode = result.exitCode,
            failureReason = appliedReason,
            buildSeedUsed = result.buildSeedUsed,
            durationMs = result.durationMs,
            logExcerpt = excerpt,
        )
    }

    companion object {
        private const val MAX_LOG_FILE_BYTES = 32L * 1024 * 1024
    }
}
