package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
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
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import java.io.File
import java.io.RandomAccessFile
import kotlin.time.Duration.Companion.seconds

class AcceptanceService(
    private val projects: Projects,
    private val sessions: Sessions,
    private val cards: Cards,
    private val acceptances: Acceptances,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<AcceptanceService>()

    /**
     * Builds the Lean-only candidate manifest by overlaying the session's owned changes onto the latest
     * mainline Lean tree, injecting authoritative `card.targetCode` from DB, and regenerating `Main`/`Test`/`AxiomAudit`.
     * `docs/`, `OVERVIEW.md`, and `notes/` are strictly excluded from the worker build manifest.
     */
    private fun buildLeanCandidateManifest(
        mainlineFiles: Map<String, FileEntry>,
        overlayChanges: Map<String, FileEntry?>,
        card: CardRecord,
    ): TreeManifest {
        val leanFiles = SourceStore.filterLeanBuildFiles(mainlineFiles).toMutableMap()
        for ((path, entry) in overlayChanges) {
            if (!SourceStore.isLeanBuildPath(path)) continue
            if (entry == null) leanFiles.remove(path) else leanFiles[path] = entry
        }
        if (!card.targetPath.isNullOrBlank() && card.targetCode != null) {
            leanFiles[card.targetPath] = sourceStore.putObjectBytes(card.targetCode.toByteArray(Charsets.UTF_8))
        }
        LeanImportsGenerator.regenerateImports(leanFiles, jobConfig.allowedAxioms, sourceStore)
        return sourceStore.buildManifest(leanFiles)
    }

    suspend fun submitAcceptance(
        user: AuthUser,
        session: SessionRecord,
        req: FinishRequest,
    ): FinishResponse {
        if (!session.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许发起验收"))
        }
        if (acceptances.listActiveBySession(session.id).isNotEmpty()) {
            finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的正式验收"))
        }
        if (req.review.isBlank()) {
            finishCall(HttpStatus.BadRequest.subStatus("正式验收必须提供非空的数学与范围审查说明 review"))
        }

        val accId = AcceptanceId.random()
        val (project, prepared) = SqlDatabase.tx {
            val project = projects.lockForUpdate(session.projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val freshSess = sessions.findById(session.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSess.state.isEditable()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSess.state}) 不允许发起验收"))
            }
            if (acceptances.listActiveBySession(freshSess.id).isNotEmpty()) {
                finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的正式验收"))
            }
            val card = cards.findById(freshSess.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            if (card.kind == CardKind.GENESIS) {
                finishCall(HttpStatus.BadRequest.subStatus("GENESIS 卡片必须通过 /submit_terminal 提交终极 Card，不能直接 finish"))
            }
            val projectCards = cards.listByProject(project.id).associateBy { it.code }
            val missingDeps = card.dependsOn.filter { dep ->
                val code = CardId(dep).cardCode()
                projectCards[code]?.status?.isTerminalComplete() != true
            }
            if (missingDeps.isNotEmpty()) {
                finishCall(HttpStatus.DependencyOrPathConflict.subStatus("依赖任务尚未完成: ${missingDeps.joinToString(", ")}"))
            }

            val overlay = workspaceManager.sessionOverlayChanges(freshSess, LeanImportsGenerator.GENERATED_PATHS)
            val changed = overlay.keys.filter { !it.startsWith("src/Targets/") }.sorted()
            if (changed.isEmpty()) {
                finishCall(HttpStatus.BadRequest.subStatus("当前会话没有任何源码或文档变更"))
            }
            val outside = changed.filterNot { workspaceManager.ownsPath(card.ownedPaths, it) }
            if (outside.isNotEmpty()) {
                finishCall(HttpStatus.PathNotOwned.subStatus("存在越权修改的文件: ${outside.joinToString(", ")}"))
            }

            val headRev = sourceStore.currentRevision(project.id)
            val effectiveFull = headRev.files.toMutableMap()
            for ((path, entry) in overlay) {
                if (entry == null) effectiveFull.remove(path) else effectiveFull[path] = entry
            }

            for (deliv in card.deliverables) {
                val p = deliv.trimEnd('/')
                val exists = effectiveFull.keys.any { it == p || it.startsWith("$p/") }
                if (!exists) {
                    finishCall(HttpStatus.BadRequest.subStatus("缺少必需交付物: $deliv"))
                }
            }

            if (project.config.requireCardNotes) {
                val notePath = "notes/${card.code}.tex"
                val noteEntry = effectiveFull[notePath]
                    ?: finishCall(HttpStatus.BadRequest.subStatus("项目启用了 require_card_notes，缺少数学笔记 $notePath"))
                val noteText = sourceStore.readObjectBytes(noteEntry.sha256).toString(Charsets.UTF_8)
                if (noteText.isBlank()) {
                    finishCall(HttpStatus.BadRequest.subStatus("数学笔记 $notePath 不能为空"))
                }
            }

            val candidateManifest = buildLeanCandidateManifest(headRev.files, overlay, card)
            val scan = SourceChecks.scanManifest(
                manifest = candidateManifest,
                sourceStore = sourceStore,
                forbiddenTokens = jobConfig.forbiddenTokens,
                exemptPaths = project.config.allowSorryPaths.toSet(),
            )
            if (!scan.passed) {
                val first = scan.violations.first()
                val msg = "${first.path}:${first.line}: forbidden '${first.token}': ${first.excerpt}"
                finishCall(
                    HttpStatus.BadRequest.subStatus("源码预检未通过: $msg"),
                    mapOf("errors" to scan.violations.map { "${it.path}:${it.line}: ${it.token}" })
                )
            }

            val manifestRel = "jobs/acceptances/${accId.value}/manifest.json"
            val logRel = "jobs/acceptances/${accId.value}/output.log"
            sourceStore.writeJobManifest(manifestRel, candidateManifest)
            File(dataDir, logRel).apply { parentFile?.mkdirs(); writeText("") }

            sessions.updateState(freshSess.id, SessionState.REVIEW, failureReason = null)
            val rec = acceptances.create(
                id = accId,
                projectId = project.id,
                sessionId = freshSess.id,
                cardId = freshSess.cardId,
                userId = user.id,
                baseRevisionId = freshSess.baseRevisionId,
                targetMainlineRevisionId = headRev.id,
                candidateTreeHash = accId.value.replace("-", "").padEnd(64, '0').take(64),
                manifestPath = manifestRel,
                reviewText = req.review,
                changedFiles = changed,
                logPath = logRel,
                rebaseAttempt = 1,
            )
            projects.bumpStateVersion(project.id)
            project to rec
        }

        snapshotService.notifyChanged(project.id)
        val queuePos = acceptances.listQueued().indexOfFirst { it.id == accId }.let { if (it < 0) 1 else it + 1 }
        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeLockSha256, requireAcceptance = true)) {
            "当前无匹配环境 (${project.leanToolchain}) 且授权验收的在线 Worker，验收作业已排队等待。"
        } else null

        return FinishResponse(
            acceptanceId = prepared.id,
            projectId = project.id,
            sessionId = session.id,
            state = prepared.state,
            baseRevisionId = prepared.baseRevisionId,
            targetMainlineRevisionId = prepared.targetMainlineRevisionId,
            candidateTreeHash = prepared.candidateTreeHash,
            changedFiles = prepared.changedFiles,
            queuePosition = queuePos,
            warning = warning,
            createdAt = prepared.createdAt,
        )
    }

    suspend fun handleWorkerResult(accId: AcceptanceId, node: WorkerNodeRecord, result: WorkerFrame.WorkerJobResult) {
        val acc = acceptances.findById(accId) ?: return
        if (acc.state.isTerminal()) return
        if (acc.workerNodeId != null && acc.workerNodeId != node.id) {
            logger.warning("Ignoring acceptance result for ${accId.value} from non-owner node ${node.nodeName} (${node.id})")
            return
        }
        val excerpt = readLogTail(acc.logPath)

        val project = projects.findById(acc.projectId)
        if (project == null) {
            failAcceptance(acc, result.exitCode, "项目已不存在", excerpt, result.durationMs, result.prepareMs, result.buildMs, result.auditMs)
            return
        }

        if (!node.allowAcceptance) {
            failAcceptance(acc, null, "节点 ${node.nodeName} 未获得管理员验收授权", excerpt, result.durationMs, result.prepareMs, result.buildMs, result.auditMs)
            return
        }
        if (result.runtimeLockSha256 != project.runtimeLockSha256) {
            failAcceptance(acc, result.exitCode, "节点工具链环境与项目 ${project.slug} 不一致", excerpt, result.durationMs, result.prepareMs, result.buildMs, result.auditMs)
            return
        }

        val stateUpper = result.state.uppercase()
        if (stateUpper == "RESOURCE_FAILED" && result.retryable && acc.attempt <= jobConfig.maxDiagnosticRetries) {
            acceptances.requeueResourceFailure(accId, result.reason)
            return
        }
        if (stateUpper == "CANCELLED") {
            SqlDatabase.tx {
                acceptances.markFinished(
                    accId, AcceptanceState.CANCELLED, result.exitCode, result.reason,
                    logExcerpt = excerpt, durationMs = result.durationMs,
                    prepareMs = result.prepareMs, buildMs = result.buildMs, auditMs = result.auditMs,
                )
                val sess = sessions.findById(acc.sessionId)
                if (sess != null && sess.state == SessionState.REVIEW) {
                    sessions.updateState(acc.sessionId, SessionState.ACTIVE, failureReason = result.reason)
                    sessions.touchActivity(acc.sessionId, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
                    projects.bumpStateVersion(acc.projectId)
                }
            }
            snapshotService.notifyChanged(acc.projectId)
            return
        }
        if (stateUpper != "PASSED" || result.exitCode != 0 || !result.auditPassed || result.auditedDeclarations <= 0) {
            val reason = result.reason ?: when {
                !result.auditPassed -> "显式公理审计未通过"
                result.auditedDeclarations <= 0 -> "公理审计未检测到任何有效项目声明"
                else -> "正式验收构建失败 (exitCode=${result.exitCode})"
            }
            failAcceptance(acc, result.exitCode, reason, excerpt, result.durationMs, result.prepareMs, result.buildMs, result.auditMs)
            return
        }

        val notifyProject = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(acc.projectId) ?: return@tx null
            val freshSession = sessions.findById(acc.sessionId)
            if (freshSession == null || !freshSession.state.isActive()) {
                acceptances.markFinished(accId, AcceptanceState.CANCELLED, result.exitCode, "会话已结束", logExcerpt = excerpt, durationMs = result.durationMs)
                return@tx acc.projectId
            }

            val targetRev = sourceStore.revisionManifest(acc.targetMainlineRevisionId).let {
                // Determine target mainline seq; only Lean revisions invalidate the worker proof!
                sourceStore.currentRevision(acc.projectId) to (revisionsSeqOf(acc.targetMainlineRevisionId) ?: 0L)
            }
            val headRev = targetRev.first
            val targetRevSeq = targetRev.second

            if (lockedProject.headLeanRevisionSeq > targetRevSeq) {
                if (acc.rebaseAttempt >= jobConfig.maxRebaseAttempts) {
                    acceptances.markFinished(
                        id = accId,
                        state = AcceptanceState.FAILED,
                        exitCode = result.exitCode,
                        failureReason = "验收期间主线 Lean 代码多次推进，超过最大自动重验次数，请重新提交 finish",
                        durationMs = result.durationMs,
                        logExcerpt = excerpt,
                    )
                    sessions.updateState(acc.sessionId, SessionState.VALIDATION_FAILED, failureReason = "主线已更新，请重新 check/finish")
                    projects.bumpStateVersion(acc.projectId)
                    return@tx acc.projectId
                }
                val card = cards.findById(acc.cardId)!!
                val overlay = workspaceManager.sessionOverlayChanges(freshSession, LeanImportsGenerator.GENERATED_PATHS)
                val nextCandidate = buildLeanCandidateManifest(headRev.files, overlay, card)
                val newManifestRel = "jobs/acceptances/${acc.id.value}/manifest.json"
                sourceStore.writeJobManifest(newManifestRel, nextCandidate)
                acceptances.requeueForRebase(
                    id = accId,
                    newTargetMainline = headRev.id,
                    newCandidateTreeHash = "${accId.value.replace("-", "")}${acc.rebaseAttempt + 1}".padEnd(64, '0').take(64),
                    newManifestPath = newManifestRel,
                    newRebaseAttempt = acc.rebaseAttempt + 1,
                )
                logger.info("Acceptance ${accId.value} rebased onto Lean mainline #${headRev.seq} (attempt ${acc.rebaseAttempt + 1})")
                return@tx null
            }

            val card = cards.findById(acc.cardId)!!
            val overlay = workspaceManager.sessionOverlayChanges(freshSession, LeanImportsGenerator.GENERATED_PATHS)
            val rev = sourceStore.publishNewRevision(
                projectId = acc.projectId,
                expectedLeanRevisionSeq = lockedProject.headLeanRevisionSeq,
                overlayChanges = overlay,
                card = card,
                sessionId = acc.sessionId,
                acceptanceId = acc.id,
                authorUserId = acc.userId,
                changedPaths = acc.changedFiles,
                summary = "Integrate ${card.code}: ${card.title}",
            )

            workspaceManager.deleteWorkspace(acc.sessionId)
            sessions.updateState(
                id = acc.sessionId,
                state = SessionState.COMPLETED,
                publishedRevisionId = rev.id,
                finished = true,
            )
            val nextCardStatus = if (card.kind == CardKind.DESIGN) CardStatus.DESIGN else CardStatus.COMPLETED
            cards.updateStatus(
                id = card.id,
                status = nextCardStatus,
                reviewSummary = acc.reviewText,
                resultRevisionId = rev.id,
            )
            cards.refreshBlockedToReady(acc.projectId)

            if (card.kind == CardKind.TERMINAL) {
                projects.updateProject(acc.projectId, status = ProjectStatus.COMPLETED)
                logger.info("TERMINAL card ${card.code} integrated; project ${acc.projectId} marked COMPLETED!")
            }

            acceptances.markFinished(
                id = accId,
                state = AcceptanceState.PASSED,
                exitCode = 0,
                failureReason = null,
                publishedRevisionId = rev.id,
                auditPassed = true,
                auditedDeclarations = result.auditedDeclarations,
                logExcerpt = excerpt,
                durationMs = result.durationMs,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
            )
            logger.info("Integrated card ${card.code} (project=${acc.projectId}, session=${acc.sessionId}, rev=${rev.id}, decls=${result.auditedDeclarations})")
            acc.projectId
        }
        if (notifyProject != null) {
            snapshotService.notifyChanged(notifyProject)
        }
    }

    private suspend fun revisionsSeqOf(revId: RevisionId): Long? {
        val revisions = org.koin.java.KoinJavaComponent.getKoin().get<Revisions>()
        return revisions.findById(revId)?.seq
    }

    private suspend fun failAcceptance(
        acc: AcceptanceRecord,
        exitCode: Int?,
        reason: String,
        excerpt: String,
        durationMs: Long?,
        prepareMs: Long? = null,
        buildMs: Long? = null,
        auditMs: Long? = null,
    ) {
        SqlDatabase.tx {
            acceptances.markFinished(
                id = acc.id,
                state = AcceptanceState.FAILED,
                exitCode = exitCode,
                failureReason = reason,
                auditPassed = false,
                auditedDeclarations = 0,
                logExcerpt = excerpt,
                durationMs = durationMs,
                prepareMs = prepareMs,
                buildMs = buildMs,
                auditMs = auditMs,
            )
            val sess = sessions.findById(acc.sessionId)
            if (sess != null && sess.state.isActive()) {
                sessions.updateState(acc.sessionId, SessionState.VALIDATION_FAILED, failureReason = reason)
                sessions.touchActivity(acc.sessionId, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
            }
            projects.bumpStateVersion(acc.projectId)
        }
        snapshotService.notifyChanged(acc.projectId)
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

    fun readLogSlice(acc: AcceptanceRecord, offset: Long, limit: Int): JobLogSlice {
        val file = File(dataDir, acc.logPath)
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
        val eof = acc.state.isTerminal() && nextOffset >= total
        return JobLogSlice(
            jobId = acc.id.value,
            state = acc.state.name,
            offset = safeOff,
            nextOffset = nextOffset,
            eof = eof,
            content = content,
        )
    }

    suspend fun listViewsForSession(sessionId: SessionId, limit: Int = 20): List<AcceptanceView> {
        val list = acceptances.listBySession(sessionId, limit)
        val nodeIds = list.mapNotNull { it.workerNodeId }.distinct()
        val nodeNames = nodeIds.mapNotNull { workerNodes.findById(it) }.associate { it.id to it.nodeName }
        return list.map { a ->
            AcceptanceView(
                id = a.id,
                projectId = a.projectId,
                state = a.state,
                phase = a.phase,
                workerNodeId = a.workerNodeId,
                workerNodeName = a.workerNodeId?.let { nodeNames[it] },
                slotIndex = a.slotIndex,
                baseRevisionId = a.baseRevisionId,
                targetMainlineRevisionId = a.targetMainlineRevisionId,
                publishedRevisionId = a.publishedRevisionId,
                candidateTreeHash = a.candidateTreeHash,
                changedFiles = a.changedFiles,
                conflictFiles = a.conflictFiles,
                attempt = a.attempt,
                rebaseAttempt = a.rebaseAttempt,
                exitCode = a.exitCode,
                failureReason = a.failureReason,
                auditPassed = a.auditPassed,
                auditedDeclarations = a.auditedDeclarations,
                durationMs = a.durationMs,
                logExcerpt = a.logExcerpt,
                createdAt = a.createdAt,
                startedAt = a.startedAt,
                finishedAt = a.finishedAt,
            )
        }
    }

    companion object {
        private const val MAX_LOG_FILE_BYTES = 32L * 1024 * 1024
    }
}
