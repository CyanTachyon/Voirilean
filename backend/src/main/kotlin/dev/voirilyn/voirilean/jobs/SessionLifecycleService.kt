package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.GitMirrorService
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.seconds

class SessionLifecycleService(
    private val projects: Projects,
    private val projectAdmins: ProjectAdmins,
    private val projectDependencyService: ProjectDependencyService,
    private val cards: Cards,
    private val cardFeedbacks: CardFeedbacks,
    private val users: Users,
    private val sessions: Sessions,
    private val jobs: Jobs,
    private val workerNodes: WorkerNodes,
    private val workspaceManager: WorkspaceManager,
    private val cardSplitService: CardSplitService,
    private val jobService: JobService,
    private val progressTracker: JobAttemptProgressTracker,
    private val snapshotService: PanelSnapshotService,
    private val gitMirrorService: GitMirrorService,
) {
    private val logger = VoirileanLogger.getLogger<SessionLifecycleService>()
    private var sweeperJob: Job? = null

    companion object {
        fun sessionDurationMs(s: SessionRecord, now: Instant): Long? =
            if (s.state.isActive()) (now - s.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
            else s.endedAt?.let { (it - s.createdAt).inWholeMilliseconds.coerceAtLeast(0L) }
    }

    fun start(scope: CoroutineScope) {
        sweeperJob?.cancel()
        sweeperJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { sweepExpiredSessions() }.onFailure { logger.warning("Session timeout sweeper tick failed", it) }
                delay(sessionConfig.sweepIntervalSeconds.coerceAtLeast(5).seconds)
            }
        }
    }

    fun stop() {
        sweeperJob?.cancel()
        sweeperJob = null
    }

    suspend fun buildAgentWhoAmI(
        user: AuthUser,
        includeAllProjects: Boolean = false,
        includeSessions: Boolean = false,
    ): AgentWhoAmIResponse {
        val selected = projects.listAll().let { all -> if (includeAllProjects) all else all.filter { it.status == ProjectStatus.ACTIVE } }
        val cardCounts = if (selected.isNotEmpty()) cards.countSummaryByProject(null) else emptyMap()
        val active = sessions.listActiveByUser(user.id)
        return AgentWhoAmIResponse(
            username = user.username,
            displayName = user.displayName,
            permission = user.permission,
            canCreateProject = user.permission.isAdmin() || user.canCreateProject,
            activeSessionsCount = active.size,
            activeSessions = if (includeSessions) {
                val defaultExp = Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds
                active.map { AgentActiveSessionBrief(it.id, it.projectId, it.cardId, it.cardId.cardCode(), it.state, sessions.expiresAtOf(it.id, defaultExp)) }
            } else null,
            projects = selected.map { p ->
                val (total, done) = cardCounts[p.id] ?: (0 to 0)
                AgentProjectBrief(p.id, p.moduleRoot, p.title, p.status, done, total)
            },
            adminProjectIds = projectAdmins.listProjectIdsByUser(user.id),
        )
    }

    private suspend fun sweepExpiredSessions() {
        val timeout = sessionConfig.inactivityTimeoutSeconds.seconds
        for (sess in sessions.findExpiredSessions(Clock.System.now(), timeout)) {
            val dominoJobIds = mutableListOf<JobId>()
            val changedProject = SqlDatabase.tx {
                dominoJobIds.clear()
                val lockedProject = projects.lockForUpdate(sess.projectId) ?: return@tx null
                val fresh = sessions.lockForUpdate(sess.id) ?: return@tx null
                val now = Clock.System.now()
                if (fresh.state != SessionState.ACTIVE || sessions.expiresAtOf(fresh.id, now + timeout) >= now || jobs.hasActiveBySession(fresh.id)) {
                    return@tx null
                }
                logger.info("Session ${fresh.id} (card=${fresh.cardId}) timed out; clearing virtual overlay")
                cardSplitService.closeSessionInTx(fresh.id, SessionState.ABORTED, "Inactivity timeout exceeded", releaseCardId = fresh.cardId)
                projects.bumpStateVersion(fresh.projectId)
                jobService.tryTriggerPendingDominoesInTx(lockedProject, dominoJobIds)
                fresh.projectId
            }
            if (changedProject != null) {
                snapshotService.notifyChanged(changedProject)
                jobService.finalizeDominoJobs(changedProject, dominoJobIds)
            }
        }
    }

    private suspend fun buildSessionView(
        sess: SessionRecord,
        project: ProjectRecord?,
        card: CardRecord?,
        username: String,
        expiresAt: Instant? = null,
        includeTargetCode: Boolean = false,
        inactivityTimeoutSeconds: Long? = null,
        changedFiles: List<String> = emptyList(),
        remainingSeconds: Long? = null,
        jobViews: List<JobView> = emptyList(),
    ): SessionView {
        val depBriefs = projectDependencyService.listDirectDependencyBriefs(sess.projectId)
        val feedbacks = if (card != null) loadFeedbackViews(card.id) else emptyList()
        return SessionView(
            sessionId = sess.id,
            projectId = sess.projectId,
            moduleRoot = project?.moduleRoot.orEmpty(),
            dependencies = depBriefs,
            cardId = sess.cardId,
            cardCode = card?.code ?: sess.cardId.cardCode(),
            cardTitle = card?.title ?: sess.cardId.value,
            cardKind = card?.kind ?: CardKind.PROOF,
            userId = sess.userId,
            username = username,
            state = sess.state,
            runtimeEnvHash = project?.runtimeEnvHash,
            leanToolchain = project?.leanToolchain,
            ownedPaths = card?.ownedPaths ?: emptyList(),
            targetPath = card?.targetPath,
            targetCode = if (includeTargetCode) card?.targetCode else null,
            notesPaths = card?.notesPaths ?: emptyList(),
            changedFiles = changedFiles,
            feedbacks = feedbacks,
            inactivityTimeoutSeconds = inactivityTimeoutSeconds,
            expiresAt = expiresAt,
            remainingSeconds = remainingSeconds,
            failureReason = sess.failureReason,
            createdAt = sess.createdAt,
            jobs = jobViews,
        )
    }

    suspend fun createSession(user: AuthUser, projectId: ProjectId, cardKey: String): SessionView {
        val expiresAt = Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds
        val (project, sess, card) = SqlDatabase.tx {
            advisoryXactLock(AdvisoryLockKey.GLOBAL_CLAIM)
            if (sessions.countActiveByUser(user.id) >= sessionConfig.maxActiveSessionsPerUser) {
                finishCall(HttpStatus.SessionLimitReached.subStatus("已达到单用户活跃会话上限 (${sessionConfig.maxActiveSessionsPerUser})"))
            }
            if (sessions.countActiveGlobal() >= sessionConfig.maxActiveSessionsGlobal) {
                finishCall(HttpStatus.SessionLimitReached.subStatus("已达到全局活跃会话上限 (${sessionConfig.maxActiveSessionsGlobal})"))
            }
            val project = projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: $projectId"))
            val card = cards.resolveCard(projectId, cardKey.trim()) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在: $cardKey"))
            val projectCardsList = cards.listByProject(projectId, includeText = false)
            val check = CardGraphValidator.checkClaimable(
                project = project, card = card,
                allByCode = projectCardsList.associateBy { it.code },
                allById = projectCardsList.associateBy { it.id },
                activeSessions = sessions.listActiveByProject(projectId),
            )
            if (!check.claimable) {
                val status = if (check.blockKind == CardGraphValidator.ClaimBlockKind.CONFLICT) HttpStatus.DependencyOrPathConflict else HttpStatus.CardUnavailable
                finishCall(status.subStatus(check.reason ?: "任务不可领取"))
            }
            val sess = sessions.createSession(SessionId.random(), projectId, card.id, user.id, expiresAt)
            cards.updateStatus(card.id, CardStatus.ACTIVE)
            projects.bumpStateVersion(projectId)
            Triple(project, sess, card)
        }
        snapshotService.notifyChanged(projectId)
        return buildSessionView(
            sess = sess, project = project, card = card, username = user.username,
            expiresAt = expiresAt, includeTargetCode = true,
            inactivityTimeoutSeconds = sessionConfig.inactivityTimeoutSeconds,
        )
    }

    suspend fun loadFeedbackViews(cardId: CardId): List<CardFeedbackView> {
        val list = cardFeedbacks.listByCard(cardId)
        val userMap = users.findByIds(list.mapNotNull { it.byUserId }.distinct())
        return list.map { it.toView(userMap) }
    }

    suspend fun requireOwnedSession(sessionId: SessionId, user: AuthUser, requireActive: Boolean): SessionRecord {
        val session = sessions.findById(sessionId) ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
        if (session.userId != user.id && !user.permission.isAdmin()) finishCall(HttpStatus.NotOwner)
        if (requireActive && !session.state.isActive()) finishCall(HttpStatus.InvalidSessionState.subStatus("会话已结束 (${session.state})"))
        return session
    }

    fun touchSession(sessionId: SessionId): Instant {
        val expires = Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds
        sessions.touchActivity(sessionId, expires)
        return expires
    }

    suspend fun getSessionStatus(user: AuthUser, sessionId: SessionId, limit: Int): SessionView {
        val initialSess = requireOwnedSession(sessionId, user, requireActive = false)
        val jobViews = jobService.listViewsForSession(sessionId, limit)
        val sess = if (initialSess.state.isActive()) sessions.findById(sessionId) ?: initialSess else initialSess
        val effectiveExpiresAt = if (sess.state.isActive()) touchSession(sessionId) else null
        val card = cards.findById(sess.cardId)
        val project = projects.findById(sess.projectId)
        val owner = users.findById(sess.userId)
        val changed = if (sess.state.isActive()) {
            workspaceManager.listChangedFiles(sess, card?.targetPath?.let(::setOf) ?: emptySet(), card)
        } else emptyList()
        val remaining = effectiveExpiresAt?.let { (it - Clock.System.now()).inWholeSeconds.coerceAtLeast(0) } ?: 0L
        return buildSessionView(
            sess = sess, project = project, card = card,
            username = owner?.username ?: "user#${sess.userId}",
            expiresAt = effectiveExpiresAt, changedFiles = changed,
            remainingSeconds = remaining, jobViews = jobViews,
        )
    }

    suspend fun getPanelSessionDetail(sessionId: SessionId): PanelSessionDetailResponse {
        val sess = sessions.findById(sessionId) ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
        val card = cards.findById(sess.cardId)
        val owner = users.findById(sess.userId)
        val summaries = jobs.listSummariesBySession(sessionId, limit = 200)
            .sortedWith(compareByDescending<JobSummary> { it.createdAt }.thenByDescending { it.id.value })
        val nodeMap = workerNodes.findByIds(summaries.mapNotNull { it.workerNodeId }.distinct())
        val userMap = owner?.let { mapOf(it.id to it) }.orEmpty()
        val cardMap = card?.let { mapOf(it.id to CardBrief(it.code, it.title)) }.orEmpty()
        val jobRows = summaries.map {
            OperationsQueryService.toOpsJobRow(it, nodeMap, userMap, cardMap, phase = progressTracker.resolvePhase(it.id.value, it.state))
        }
        return PanelSessionDetailResponse(
            id = sess.id.value,
            projectId = sess.projectId.value,
            cardCode = card?.code ?: sess.cardId.cardCode(),
            cardTitle = card?.title ?: sess.cardId.cardCode(),
            cardKind = card?.kind ?: CardKind.PROOF,
            state = sess.state.name.lowercase(),
            username = owner?.username,
            displayName = owner?.displayName ?: owner?.username,
            failureReason = sess.failureReason,
            createdAt = sess.createdAt.toString(),
            endedAt = sess.endedAt?.toString(),
            durationMs = sessionDurationMs(sess, Clock.System.now()),
            jobs = jobRows,
        )
    }

    suspend fun giveUp(user: AuthUser, sessionId: SessionId, req: GiveUpRequest): GiveUpResponse =
        abandonSession(requireOwnedSession(sessionId, user, requireActive = true), user, req)

    suspend fun forceCloseByAdmin(adminUser: AuthUser, sessionId: SessionId, reason: String?): GiveUpResponse {
        val sess = sessions.findById(sessionId) ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
        projectAdmins.requireProjectAdmin(adminUser, sess.projectId)
        if (!sess.state.isActive()) finishCall(HttpStatus.InvalidSessionState.subStatus("会话已处于终态"))
        return abandonSession(sess, adminUser, GiveUpRequest(GiveUpReason.OTHER, reason ?: "Force closed by admin"))
    }

    private suspend fun abandonSession(session: SessionRecord, actor: AuthUser, req: GiveUpRequest): GiveUpResponse {
        val reasonText = (req.reason ?: "").trim().ifBlank { "Abandoned by user" }
        val evidenceText = (req.evidence ?: req.reason ?: "").trim()
        if ((req.reasonType == GiveUpReason.INVALID_STATEMENT || req.reasonType == GiveUpReason.TOO_HARD) && evidenceText.length < 20) {
            finishCall(HttpStatus.BadRequest.subStatus("${req.reasonType.name} 放弃必须提供至少 20 个字符的具体依据（反例/类型矛盾或卡点/尝试路线，evidence）"))
        }

        val cancelEffects = mutableListOf<CancelJobEffect>()
        var cancelledJobs = 0
        var workspaceDeleted = false
        var rollbackOutcome = ThresholdRollbackOutcome()
        val dominoJobIds = mutableListOf<JobId>()

        SqlDatabase.tx {
            dominoJobIds.clear()
            val project = projects.lockForUpdate(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            cancelledJobs = cardSplitService.cancelSessionJobsInTx(session.id, reasonText, cancelEffects)
            val freshSession = sessions.lockForUpdate(session.id)
            if (freshSession == null || !freshSession.state.isActive()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("会话已结束 (${freshSession?.state})，无法执行 giveup"))
            }
            workspaceDeleted = cardSplitService.closeSessionInTx(session.id, SessionState.ABORTED, reasonText, releaseCardId = session.cardId)
            val card = cards.findById(session.cardId)!!

            if (req.reasonType != GiveUpReason.OTHER || !req.reason.isNullOrBlank()) {
                val fbKind = if (req.reasonType == GiveUpReason.INVALID_STATEMENT) FeedbackKind.INVALID_STATEMENT else FeedbackKind.GIVE_UP
                val msg = if (evidenceText.isNotBlank() && evidenceText != reasonText) "$reasonText\nEvidence: $evidenceText" else reasonText
                cardFeedbacks.create(card.id, actor.id, fbKind, req.reasonType.name, msg, sessionId = session.id)
            }
            if (req.reasonType == GiveUpReason.INVALID_STATEMENT) {
                val streak = cardFeedbacks.countUnresolvedForCard(card.id, project.config.deduplicateInvalidBySameUser)
                if (streak >= project.config.invalidStatementThreshold) {
                    rollbackOutcome = cardSplitService.handleInvalidThresholdInTx(project, card, actor.id, streak, cancelEffects)
                }
            } else if (req.reasonType == GiveUpReason.TOO_HARD && project.config.tooHardThreshold > 0) {
                val streak = cardFeedbacks.countUnresolvedForCard(
                    card.id, deduplicateByUser = false, kind = FeedbackKind.GIVE_UP, reason = GiveUpReason.TOO_HARD.name,
                )
                if (streak >= project.config.tooHardThreshold) {
                    rollbackOutcome = cardSplitService.handleInvalidThresholdInTx(project, card, actor.id, streak, cancelEffects, tooHard = true)
                }
            }
            projects.bumpStateVersion(project.id)
            jobService.tryTriggerPendingDominoesInTx(project, dominoJobIds)
        }

        cardSplitService.dispatchCancelEffects(cancelEffects)
        snapshotService.notifyChanged(session.projectId)
        if (rollbackOutcome.rollbackTriggered) {
            val subject = if (req.reasonType == GiveUpReason.TOO_HARD) "revert: cancel stuck card on TOO_HARD threshold" else "revert: rollback on invalid statement threshold"
            gitMirrorService.syncAfterMainlineChange(session.projectId, subject, actor = actor)
        }
        snapshotService.notifyJobsChanged()
        jobService.finalizeDominoJobs(session.projectId, dominoJobIds)

        return GiveUpResponse(
            sessionId = session.id, projectId = session.projectId, cardId = session.cardId,
            state = SessionState.ABORTED, reasonType = req.reasonType,
            workspaceDeleted = workspaceDeleted, cancelledJobs = cancelledJobs,
            rollbackTriggered = rollbackOutcome.rollbackTriggered,
            rolledBackSplitId = rollbackOutcome.rolledBackSplitId,
            revertedCardIds = rollbackOutcome.revertedCardIds,
            needsHumanReview = rollbackOutcome.needsHumanReview,
        )
    }
}
