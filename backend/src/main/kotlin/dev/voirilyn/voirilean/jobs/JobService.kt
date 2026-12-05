package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Unified job submission and worker completion service for
 * LEAN, CHECK, ACCEPTANCE, SPLIT_TYPECHECK, and TERMINAL_TYPECHECK jobs.
 * Synchronous `SOURCE` checks run in-process without persisting a job row or log file.
 */
class JobService(
    private val projects: Projects,
    private val sessions: Sessions,
    private val cards: Cards,
    private val jobs: Jobs,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val jobLogStore: JobLogStore,
    private val cardSplitService: CardSplitService,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<JobService>()

    private fun buildLeanCandidateFiles(
        mainlineFiles: Map<String, FileEntry>,
        overlayChanges: Map<String, FileEntry?>,
        card: CardRecord,
    ): Map<String, FileEntry> {
        val leanFiles = SourceStore.filterLeanBuildFiles(mainlineFiles).toMutableMap()
        for ((path, entry) in overlayChanges) {
            if (!SourceStore.isLeanBuildPath(path)) continue
            if (entry == null) leanFiles.remove(path) else leanFiles[path] = entry
        }
        val targetPath = card.targetPath
        if (!targetPath.isNullOrBlank() && card.targetCode != null) {
            leanFiles[targetPath] = sourceStore.putObjectBytes(card.targetCode.toByteArray(Charsets.UTF_8))
        }
        LeanImportsGenerator.regenerateImports(leanFiles, jobConfig.allowedAxioms, sourceStore)
        return leanFiles.toSortedMap()
    }

    suspend fun submitCheck(
        user: AuthUser,
        session: SessionRecord,
        req: CheckRequest,
    ): CheckResponse {
        if (!session.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许发起诊断"))
        }
        val rawKind = (req.kind?.trim()?.uppercase() ?: if (req.path != null) "LEAN" else "CHECK")
        val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val card = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))

        // Synchronous in-process SOURCE lint (zero DB row, zero manifest/log file, zero disk writes!)
        if (rawKind == "SOURCE") {
            val fullFiles = workspaceManager.effectiveSessionFiles(session, card, includeScratch = false, persistTargetBlob = false)
            val leanFiles = SourceStore.filterLeanBuildFiles(fullFiles)
            val targetInline = card.targetPath?.let { tp -> card.targetCode?.let { mapOf(tp to it) } } ?: emptyMap()
            val scan = SourceChecks.scanManifest(
                files = leanFiles,
                sourceStore = sourceStore,
                forbiddenTokens = jobConfig.forbiddenTokens,
                exemptPaths = emptySet(),
                inlineTexts = targetInline,
            )
            val text = if (scan.passed) {
                "Source checks passed (${scan.checkedFiles} Lean files).\n"
            } else {
                scan.violations.joinToString("\n", postfix = "\n") { v ->
                    "${v.path}:${v.line}: forbidden '${v.token}': ${v.excerpt}"
                }
            }
            return CheckResponse(
                jobId = null,
                projectId = project.id,
                sessionId = session.id,
                kind = "SOURCE",
                targetPath = null,
                state = if (scan.passed) JobState.PASSED else JobState.FAILED,
                queuePosition = 0,
                logExcerpt = text,
                createdAt = Clock.System.now(),
            )
        }

        val kind = when (rawKind) {
            "LEAN" -> JobKind.LEAN
            "CHECK" -> JobKind.CHECK
            else -> finishCall(HttpStatus.BadRequest.subStatus("诊断 kind 仅支持 SOURCE / LEAN / CHECK: $rawKind"))
        }
        val targetPath = req.path?.let { FileUtils.normalizeRelativePath(it) }
        if (kind == JobKind.LEAN && (targetPath == null || !targetPath.endsWith(".lean"))) {
            finishCall(HttpStatus.BadRequest.subStatus("kind=LEAN 时必须指定 .lean 文件相对路径"))
        }

        val fullFiles = workspaceManager.effectiveSessionFiles(session, card, includeScratch = false, persistTargetBlob = true)
        val leanFiles = SourceStore.filterLeanBuildFiles(fullFiles).toMutableMap()
        if (kind == JobKind.LEAN && targetPath !in leanFiles) {
            finishCall(HttpStatus.NotFound.subStatus("目标文件不存在于工作区: $targetPath"))
        }
        if (kind == JobKind.CHECK) {
            LeanImportsGenerator.regenerateImports(leanFiles, jobConfig.allowedAxioms, sourceStore)
        }

        val jobId = JobId.random()
        val rec = SqlDatabase.tx {
            projects.lockForUpdate(project.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val freshSess = sessions.findById(session.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSess.state.isEditable()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSess.state}) 不允许发起诊断"))
            }
            if (!sessionConfig.allowConcurrentJobsPerSession && jobs.listActiveBySession(freshSess.id).isNotEmpty()) {
                finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的作业"))
            }
            jobs.create(
                id = jobId,
                projectId = project.id,
                sessionId = freshSess.id,
                cardId = freshSess.cardId,
                userId = user.id,
                kind = kind,
                targetPaths = targetPath?.let(::listOf) ?: emptyList(),
                manifestFiles = leanFiles,
            )
        }
        jobLogStore.ensureLogFile(jobId)
        snapshotService.notifyJobsChanged()

        val queuePos = jobs.listQueuedIdsByKind(acceptanceOnly = false).indexOfFirst { it == jobId }.let { if (it < 0) 1 else it + 1 }
        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeEnvHash, requireAcceptance = false)) {
            "当前无匹配环境 (${project.leanToolchain}) 的在线 Worker，诊断任务已进入排队等待。"
        } else null

        return CheckResponse(
            jobId = rec.id,
            projectId = project.id,
            sessionId = session.id,
            kind = kind.name,
            targetPath = targetPath,
            state = rec.state,
            queuePosition = queuePos,
            warning = warning,
            createdAt = rec.createdAt,
        )
    }

    private fun validateAndBuildAcceptanceCandidate(
        project: ProjectRecord,
        card: CardRecord,
        headRev: RevisionRecord,
        overlay: Map<String, FileEntry?>,
    ): Pair<List<String>, Map<String, FileEntry>> {
        val changed = overlay.keys.filter { !it.startsWith("src/Targets/") }.sorted()
        if (changed.isEmpty()) {
            finishCall(HttpStatus.BadRequest.subStatus("当前会话没有任何源码或文档变更"))
        }
        val outside = changed.filterNot { workspaceManager.ownsPath(card.ownedPaths, it) }
        if (outside.isNotEmpty()) {
            finishCall(HttpStatus.PathNotOwned.subStatus("存在越权修改的文件: ${outside.joinToString(", ")}"))
        }
        val effectiveFull = headRev.files.toMutableMap()
        for ((path, entry) in overlay) {
            if (entry == null) effectiveFull.remove(path) else effectiveFull[path] = entry
        }
        for (deliv in card.deliverables) {
            val p = deliv.trimEnd('/')
            if (effectiveFull.keys.none { it == p || it.startsWith("$p/") }) {
                finishCall(HttpStatus.BadRequest.subStatus("缺少必需交付物: $deliv"))
            }
        }
        if (project.config.requireCardNotes) {
            val notePath = "notes/${card.code}.tex"
            val noteEntry = effectiveFull[notePath]
                ?: finishCall(HttpStatus.BadRequest.subStatus("项目启用了 require_card_notes，缺少数学笔记 $notePath"))
            if (sourceStore.readObjectBytes(noteEntry.sha256).toString(Charsets.UTF_8).isBlank()) {
                finishCall(HttpStatus.BadRequest.subStatus("数学笔记 $notePath 不能为空"))
            }
        }
        val candidateFiles = buildLeanCandidateFiles(headRev.files, overlay, card)
        val scan = SourceChecks.scanManifest(
            files = candidateFiles,
            sourceStore = sourceStore,
            forbiddenTokens = jobConfig.forbiddenTokens,
            exemptPaths = emptySet(),
        )
        if (!scan.passed) {
            val first = scan.violations.first()
            val msg = "${first.path}:${first.line}: forbidden '${first.token}': ${first.excerpt}"
            finishCall(
                HttpStatus.BadRequest.subStatus("源码预检未通过: $msg"),
                mapOf("errors" to scan.violations.map { "${it.path}:${it.line}: ${it.token}" })
            )
        }
        return changed to candidateFiles
    }

    suspend fun submitAcceptance(
        user: AuthUser,
        session: SessionRecord,
        req: FinishRequest,
    ): FinishResponse {
        if (req.review.isBlank()) {
            finishCall(HttpStatus.BadRequest.subStatus("正式验收必须提供非空的数学与范围审查说明 review"))
        }

        // Optimistically run overlay, deliverables, notes, and lexical source scan BEFORE locking the project row.
        val preProject = projects.findById(session.projectId)
            ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val preCard = cards.findById(session.cardId)
            ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
        if (preCard.kind == CardKind.GENESIS) {
            finishCall(HttpStatus.BadRequest.subStatus("GENESIS 卡片必须通过 /submit_terminal 提交终极 Card，不能直接 finish"))
        }
        val preHeadRev = sourceStore.currentRevision(preProject.id)
        val preOverlay = workspaceManager.sessionOverlayChanges(session, LeanImportsGenerator.GENERATED_PATHS, preHeadRev.files)
        val (preChanged, preCandidateFiles) = validateAndBuildAcceptanceCandidate(preProject, preCard, preHeadRev, preOverlay)

        val jobId = JobId.random()

        val (project, prepared, changedFiles) = SqlDatabase.tx {
            val project = projects.lockForUpdate(session.projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val freshSess = sessions.findById(session.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSess.state.isEditable()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSess.state}) 不允许发起验收"))
            }
            if (jobs.listActiveBySession(freshSess.id).isNotEmpty()) {
                finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的作业"))
            }
            val card = cards.findById(freshSess.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            val projectCards = cards.listByProject(project.id).associateBy { it.code }
            val missingDeps = card.dependsOn.filter { dep ->
                projectCards[CardId(dep).cardCode()]?.status?.isTerminalComplete() != true
            }
            if (missingDeps.isNotEmpty()) {
                finishCall(HttpStatus.DependencyOrPathConflict.subStatus("依赖任务尚未完成: ${missingDeps.joinToString(", ")}"))
            }

            val headRev = sourceStore.currentRevision(project.id)
            val overlay = workspaceManager.sessionOverlayChanges(freshSess, LeanImportsGenerator.GENERATED_PATHS, headRev.files)
            val (changed, candidateFiles) = if (headRev.id == preHeadRev.id && overlay == preOverlay) {
                preChanged to preCandidateFiles
            } else {
                // Re-run full validation against the actually committed snapshot to close any TOCTOU window.
                validateAndBuildAcceptanceCandidate(project, card, headRev, overlay)
            }

            sessions.updateState(freshSess.id, SessionState.REVIEW, failureReason = null)
            val rec = jobs.create(
                id = jobId,
                projectId = project.id,
                sessionId = freshSess.id,
                cardId = freshSess.cardId,
                userId = user.id,
                kind = JobKind.ACCEPTANCE,
                targetPaths = card.targetPath?.let(::listOf) ?: emptyList(),
                targetMainlineRevisionSeq = headRev.seq,
                manifestFiles = candidateFiles,
                reviewText = req.review,
                rebaseAttempt = 0,
            )
            projects.bumpStateVersion(project.id)
            Triple(project, rec, changed)
        }

        jobLogStore.ensureLogFile(jobId)
        snapshotService.notifyChanged(project.id)
        snapshotService.notifyJobsChanged()
        val queuePos = jobs.listQueuedIdsByKind(acceptanceOnly = true).indexOfFirst { it == jobId }.let { if (it < 0) 1 else it + 1 }
        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeEnvHash, requireAcceptance = true)) {
            "当前无匹配环境 (${project.leanToolchain}) 且授权验收的在线 Worker，验收作业已排队等待。"
        } else null

        return FinishResponse(
            jobId = prepared.id,
            projectId = project.id,
            sessionId = session.id,
            state = prepared.state,
            targetMainlineRevisionSeq = prepared.targetMainlineRevisionSeq ?: project.headRevisionSeq,
            changedFiles = changedFiles,
            queuePosition = queuePos,
            warning = warning,
            createdAt = prepared.createdAt,
        )
    }

    suspend fun handleWorkerResult(jobId: JobId, node: WorkerNodeRecord, result: WorkerFrame.WorkerJobResult) {
        val job = jobs.findById(jobId) ?: return
        if (job.state.isTerminal()) return
        if (job.workerNodeId != null && job.workerNodeId != node.id) {
            logger.warning("Ignoring job result for ${jobId.value} from non-owner node ${node.nodeName} (${node.id})")
            return
        }
        if (result.attempt != job.attempt) {
            logger.warning("Ignoring stale job result for ${jobId.value}: expected attempt=${job.attempt}, got=${result.attempt}")
            return
        }
        val excerpt = jobLogStore.readLogTail(job.id)
        val stateUpper = result.state.uppercase()

        if (stateUpper == "RESOURCE_FAILED" && result.retryable && job.attempt <= jobConfig.maxDiagnosticRetries) {
            jobs.requeue(jobId, result.reason)
            snapshotService.notifyJobsChanged()
            return
        }

        if (job.kind == JobKind.ACCEPTANCE) {
            handleAcceptanceResult(job, node, result, excerpt, stateUpper)
            return
        }

        // Non-acceptance jobs: LEAN / CHECK / SPLIT_TYPECHECK / TERMINAL_TYPECHECK
        val finalState = when (stateUpper) {
            "PASSED" -> if (result.exitCode == 0 && (job.kind != JobKind.CHECK || (result.auditPassed && result.auditedDeclarations > 0))) {
                JobState.PASSED
            } else {
                JobState.FAILED
            }
            "CANCELLED" -> JobState.CANCELLED
            "RESOURCE_FAILED" -> JobState.RESOURCE_FAILED
            else -> JobState.FAILED
        }
        val notifyProject = SqlDatabase.tx {
            var appliedState = finalState
            var appliedReason = result.reason ?: if (finalState == JobState.FAILED && job.kind == JobKind.CHECK && !result.auditPassed) {
                "显式公理审计未通过"
            } else null
            var changedProject: ProjectId? = null
            if (job.kind.isTypecheck()) {
                val applyErr = cardSplitService.applyTypecheckResult(
                    job = job,
                    passed = finalState == JobState.PASSED,
                )
                if (applyErr != null) {
                    appliedState = JobState.FAILED
                    appliedReason = applyErr
                }
                if (appliedState == JobState.PASSED) {
                    changedProject = job.projectId
                }
            }
            jobs.markFinished(
                id = jobId,
                state = appliedState,
                exitCode = result.exitCode,
                failureReason = appliedReason,
                buildSeedUsed = result.buildSeedUsed,
                durationMs = result.durationMs,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
                logExcerpt = excerpt,
            )
            val liveSess = sessions.findById(job.sessionId)
            if (liveSess != null && liveSess.state.isActive()) {
                sessions.touchActivity(liveSess.id, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
            }
            changedProject
        }
        if (notifyProject != null) {
            snapshotService.notifyChanged(notifyProject)
        }
        snapshotService.notifyJobsChanged()
    }

    private suspend fun handleAcceptanceResult(
        job: JobRecord,
        node: WorkerNodeRecord,
        result: WorkerFrame.WorkerJobResult,
        excerpt: String,
        stateUpper: String,
    ) {
        val project = projects.findById(job.projectId)
        if (project == null) {
            failAcceptance(job, result.exitCode, "项目已不存在", excerpt, result)
            return
        }
        if (!node.allowAcceptance) {
            failAcceptance(job, null, "节点 ${node.nodeName} 未获得管理员验收授权", excerpt, result)
            return
        }
        if (result.runtimeEnvHash != project.runtimeEnvHash) {
            failAcceptance(job, result.exitCode, "节点工具链环境与项目 ${project.slug} 不一致", excerpt, result)
            return
        }
        if (stateUpper == "CANCELLED") {
            SqlDatabase.tx {
                jobs.markFinished(
                    id = job.id,
                    state = JobState.CANCELLED,
                    exitCode = result.exitCode,
                    failureReason = result.reason,
                    durationMs = result.durationMs,
                    prepareMs = result.prepareMs,
                    buildMs = result.buildMs,
                    auditMs = result.auditMs,
                    logExcerpt = excerpt,
                )
                revertAcceptanceSessionInTx(job.sessionId, job.projectId, SessionState.ACTIVE, result.reason, onlyIfReview = true, touchActivity = true)
            }
            snapshotService.notifyChanged(job.projectId)
            snapshotService.notifyJobsChanged()
            return
        }
        if (stateUpper != "PASSED" || result.exitCode != 0 || !result.auditPassed || result.auditedDeclarations <= 0) {
            val reason = result.reason ?: when {
                !result.auditPassed -> "显式公理审计未通过"
                result.auditedDeclarations <= 0 -> "公理审计未检测到任何有效项目声明"
                else -> "正式验收构建失败 (exitCode=${result.exitCode})"
            }
            failAcceptance(job, result.exitCode, reason, excerpt, result)
            return
        }

        val notifyProject = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(job.projectId) ?: return@tx null
            val freshSession = sessions.findById(job.sessionId)
            if (freshSession == null || !freshSession.state.isActive()) {
                jobs.markFinished(job.id, JobState.CANCELLED, result.exitCode, "会话已结束", logExcerpt = excerpt, durationMs = result.durationMs)
                return@tx job.projectId
            }

            val targetRevSeq = job.targetMainlineRevisionSeq ?: 0L
            val headRev = sourceStore.currentRevision(job.projectId)
            val card = cards.findById(job.cardId)!!
            val currentTargetPath = card.targetPath
            val targetCodeChanged = if (!currentTargetPath.isNullOrBlank() && card.targetCode != null) {
                val currentSha = FileUtils.sha256Hex(card.targetCode.toByteArray(Charsets.UTF_8))
                job.manifestFiles[currentTargetPath]?.sha256 != currentSha
            } else false

            // Rebase if Lean mainline advanced OR if admin edited this card's targetCode while acceptance was running.
            if (lockedProject.headLeanRevisionSeq > targetRevSeq || targetCodeChanged) {
                if (job.rebaseAttempt >= jobConfig.maxRebaseAttempts) {
                    val rebaseReason = if (targetCodeChanged) {
                        "验收期间卡片 targetCode 发生变更且超过最大自动重验次数，请重新提交 finish"
                    } else {
                        "验收期间主线 Lean 代码多次推进，超过最大自动重验次数，请重新提交 finish"
                    }
                    jobs.markFinished(
                        id = job.id,
                        state = JobState.FAILED,
                        exitCode = result.exitCode,
                        failureReason = rebaseReason,
                        durationMs = result.durationMs,
                        logExcerpt = excerpt,
                    )
                    sessions.updateState(job.sessionId, SessionState.ACTIVE, failureReason = rebaseReason)
                    sessions.touchActivity(job.sessionId, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
                    projects.bumpStateVersion(job.projectId)
                    return@tx job.projectId
                }
                val overlay = workspaceManager.sessionOverlayChanges(freshSession, LeanImportsGenerator.GENERATED_PATHS, headRev.files)
                val nextCandidate = buildLeanCandidateFiles(headRev.files, overlay, card)
                jobs.requeueForRebase(
                    id = job.id,
                    newTargetMainlineSeq = headRev.seq,
                    newManifestFiles = nextCandidate,
                )
                logger.info("Acceptance job ${job.id.value} rebased onto Lean mainline #${headRev.seq} (targetChanged=$targetCodeChanged, attempt ${job.rebaseAttempt + 1})")
                return@tx null
            }

            val overlay = workspaceManager.sessionOverlayChanges(freshSession, LeanImportsGenerator.GENERATED_PATHS, headRev.files)
            val rev = sourceStore.publishNewRevision(
                projectId = job.projectId,
                expectedLeanRevisionSeq = lockedProject.headLeanRevisionSeq,
                overlayChanges = overlay,
                card = card,
            )

            val now = Clock.System.now()
            val completionDurationMs = (now - freshSession.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
            workspaceManager.deleteWorkspace(job.sessionId)
            sessions.updateState(
                id = job.sessionId,
                state = SessionState.COMPLETED,
                finished = true,
            )
            cards.updateStatus(
                id = card.id,
                status = CardStatus.COMPLETED,
                reviewSummary = job.reviewText,
                completedByUserId = job.userId,
                completedAt = now,
                completionDurationMs = completionDurationMs,
            )
            cards.refreshBlockedToReady(job.projectId)

            if (card.kind == CardKind.TERMINAL) {
                projects.updateProject(job.projectId, status = ProjectStatus.COMPLETED)
                logger.info("TERMINAL card ${card.code} integrated; project ${job.projectId} marked COMPLETED!")
            }

            jobs.markFinished(
                id = job.id,
                state = JobState.PASSED,
                exitCode = 0,
                failureReason = null,
                publishedRevisionId = rev.id,
                buildSeedUsed = result.buildSeedUsed,
                durationMs = result.durationMs,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
                logExcerpt = excerpt,
            )
            logger.info("Integrated card ${card.code} (project=${job.projectId}, session=${job.sessionId}, rev=${rev.id}, decls=${result.auditedDeclarations})")
            job.projectId
        }
        if (notifyProject != null) {
            snapshotService.notifyChanged(notifyProject)
        }
        snapshotService.notifyJobsChanged()
    }

    /**
     * Reverts an acceptance job's session out of `REVIEW` (or active state) and bumps project stateVersion.
     * Returns true iff the session state was updated.
     */
    private suspend fun revertAcceptanceSessionInTx(
        sessionId: SessionId,
        projectId: ProjectId,
        nextState: SessionState,
        reason: String?,
        onlyIfReview: Boolean,
        touchActivity: Boolean,
    ): Boolean {
        val sess = sessions.findById(sessionId) ?: return false
        val matches = if (onlyIfReview) sess.state == SessionState.REVIEW else sess.state.isActive()
        if (!matches) return false
        sessions.updateState(sessionId, nextState, failureReason = reason)
        if (touchActivity) {
            sessions.touchActivity(sessionId, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
        }
        projects.bumpStateVersion(projectId)
        return true
    }

    /**
     * Marks a single job cancelled/failed inside a transaction, reverting REVIEW session or failing
     * pending typecheck split as needed. Used by admin cancel and worker disconnect cleanup.
     */
    suspend fun terminateActiveJobInTx(
        job: JobSummary,
        terminalState: JobState,
        exitCode: Int?,
        reason: String,
        revertSessionState: SessionState,
        touchOnRevert: Boolean,
    ): Pair<Boolean, Boolean> {
        val marked = jobs.markFinished(
            id = job.id,
            state = terminalState,
            exitCode = exitCode,
            failureReason = reason,
            buildSeedUsed = job.buildSeedUsed,
            logExcerpt = job.logExcerpt,
        )
        if (!marked) return false to false
        var projectChanged = false
        if (job.kind == JobKind.ACCEPTANCE) {
            projectChanged = revertAcceptanceSessionInTx(job.sessionId, job.projectId, revertSessionState, reason, onlyIfReview = true, touchActivity = touchOnRevert)
        } else if (touchOnRevert) {
            val liveSess = sessions.findById(job.sessionId)
            if (liveSess != null && liveSess.state.isActive()) {
                sessions.touchActivity(liveSess.id, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
            }
        }
        return true to projectChanged
    }

    suspend fun cancelJobByAdmin(
        id: JobId,
        reason: String,
        onWorkerCancel: suspend (WorkerNodeId, String, String) -> Unit = { wid, jid, r -> workerRegistry.sendCancel(wid, jid, r) },
    ): AdminCancelJobView {
        val initial = jobs.findSummaryById(id) ?: finishCall(HttpStatus.NotFound)
        if (initial.state.isTerminal()) finishCall(HttpStatus.Conflict.subStatus("作业已结束"))
        val (cancelledJob, projectNotified) = SqlDatabase.tx {
            projects.lockForUpdate(initial.projectId)
            val fresh = jobs.findSummaryById(id) ?: finishCall(HttpStatus.NotFound)
            if (fresh.state.isTerminal()) finishCall(HttpStatus.Conflict.subStatus("作业已结束"))
            val (marked, notified) = terminateActiveJobInTx(
                job = fresh,
                terminalState = JobState.CANCELLED,
                exitCode = 143,
                reason = reason,
                revertSessionState = SessionState.ACTIVE,
                touchOnRevert = true,
            )
            if (!marked) finishCall(HttpStatus.Conflict.subStatus("作业已结束"))
            fresh to notified
        }
        cancelledJob.workerNodeId?.let { onWorkerCancel(it, cancelledJob.id.value, reason) }
        if (projectNotified) snapshotService.notifyChanged(cancelledJob.projectId)
        snapshotService.notifyJobsChanged()
        return AdminCancelJobView(jobId = id.value, state = "CANCELLED")
    }

    private suspend fun failAcceptance(
        job: JobRecord,
        exitCode: Int?,
        reason: String,
        excerpt: String,
        result: WorkerFrame.WorkerJobResult,
    ) {
        SqlDatabase.tx {
            jobs.markFinished(
                id = job.id,
                state = JobState.FAILED,
                exitCode = exitCode,
                failureReason = reason,
                buildSeedUsed = result.buildSeedUsed,
                durationMs = result.durationMs,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
                logExcerpt = excerpt,
            )
            if (!revertAcceptanceSessionInTx(job.sessionId, job.projectId, SessionState.ACTIVE, reason, onlyIfReview = false, touchActivity = true)) {
                projects.bumpStateVersion(job.projectId)
            }
        }
        snapshotService.notifyChanged(job.projectId)
        snapshotService.notifyJobsChanged()
    }

    suspend fun listViewsForSession(sessionId: SessionId, limit: Int = 30): List<JobView> {
        val list = jobs.listSummariesBySession(sessionId, limit)
        val nodeIds = list.mapNotNull { it.workerNodeId }.distinct()
        val nodeNames = workerNodes.findByIds(nodeIds).mapValues { it.value.nodeName }
        return list.map { j ->
            JobView(
                id = j.id,
                projectId = j.projectId,
                kind = j.kind,
                targetPaths = j.targetPaths,
                state = j.state,
                phase = j.phase,
                workerNodeId = j.workerNodeId,
                workerNodeName = j.workerNodeId?.let { nodeNames[it] },
                slotIndex = j.slotIndex,
                targetMainlineRevisionSeq = j.targetMainlineRevisionSeq,
                publishedRevisionId = j.publishedRevisionId,
                buildSeedUsed = j.buildSeedUsed,
                attempt = j.attempt,
                rebaseAttempt = j.rebaseAttempt,
                exitCode = j.exitCode,
                failureReason = j.failureReason,
                durationMs = j.durationMs,
                prepareMs = j.prepareMs,
                buildMs = j.buildMs,
                auditMs = j.auditMs,
                logExcerpt = j.logExcerpt,
                createdAt = j.createdAt,
                startedAt = j.startedAt,
                finishedAt = j.finishedAt,
            )
        }
    }
}
