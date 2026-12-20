package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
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
    private val workspaceManager: WorkspaceManager,
    private val cardSplitService: CardSplitService,
    private val jobService: JobService,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<SessionLifecycleService>()
    private var sweeperJob: Job? = null

    fun start(scope: CoroutineScope) {
        sweeperJob?.cancel()
        sweeperJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { sweepExpiredSessions() }.onFailure {
                    logger.warning("Session timeout sweeper tick failed", it)
                }
                delay(sessionConfig.sweepIntervalSeconds.coerceAtLeast(5).seconds)
            }
        }
    }

    fun stop() {
        sweeperJob?.cancel()
        sweeperJob = null
    }

    private suspend fun sweepExpiredSessions() {
        val now = Clock.System.now()
        val expired = sessions.findExpiredSessions(now)
        for (sess in expired) {
            val changedProject = SqlDatabase.tx {
                projects.lockForUpdate(sess.projectId) ?: return@tx null
                if (jobs.hasActiveBySession(sess.id)) return@tx null
                val fresh = sessions.lockForUpdate(sess.id) ?: return@tx null
                if (fresh.state != SessionState.ACTIVE) return@tx null
                if (fresh.expiresAt >= Clock.System.now()) return@tx null
                if (jobs.hasActiveBySession(fresh.id)) return@tx null

                logger.info("Session ${fresh.id} (card=${fresh.cardId}) timed out; clearing virtual overlay")
                workspaceManager.deleteWorkspace(fresh.id)
                sessions.updateState(
                    id = fresh.id,
                    state = SessionState.TIMED_OUT,
                    failureReason = "Inactivity timeout exceeded",
                )
                val card = cards.findById(fresh.cardId)
                if (card != null && card.status == CardStatus.ACTIVE) {
                    cards.updateStatus(card.id, CardStatus.READY)
                }
                projects.bumpStateVersion(fresh.projectId)
                fresh.projectId
            }
            if (changedProject != null) {
                snapshotService.notifyChanged(changedProject)
            }
        }
    }

    suspend fun createSession(user: AuthUser, projectId: ProjectId, cardKey: String): CreateSessionResponse {
        val created = SqlDatabase.tx {
            projects.lockGlobalClaim()
            if (sessions.countActiveByUser(user.id) >= sessionConfig.maxActiveSessionsPerUser) {
                finishCall(HttpStatus.SessionLimitReached.subStatus("已达到单用户活跃会话上限 (${sessionConfig.maxActiveSessionsPerUser})"))
            }
            if (sessions.countActiveGlobal() >= sessionConfig.maxActiveSessionsGlobal) {
                finishCall(HttpStatus.SessionLimitReached.subStatus("已达到全局活跃会话上限 (${sessionConfig.maxActiveSessionsGlobal})"))
            }

            val project = projects.lockForUpdate(projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: $projectId"))
            val card = cards.resolveCard(projectId, cardKey.trim())
                ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在: $cardKey"))

            val projectCardsList = cards.listByProject(projectId)
            val activeSessions = sessions.listActiveByProject(projectId)
            val check = CardGraphValidator.checkClaimable(
                project = project,
                card = card,
                allByCode = projectCardsList.associateBy { it.code },
                allById = projectCardsList.associateBy { it.id },
                activeSessions = activeSessions,
            )
            if (!check.claimable) {
                val status = if (check.blockKind == CardGraphValidator.ClaimBlockKind.CONFLICT) {
                    HttpStatus.DependencyOrPathConflict
                } else {
                    HttpStatus.CardUnavailable
                }
                finishCall(status.subStatus(check.reason ?: "任务不可领取"))
            }

            val sid = SessionId.random()
            val expiresAt = Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds
            val sess = sessions.createSession(
                id = sid,
                projectId = projectId,
                cardId = card.id,
                userId = user.id,
                expiresAt = expiresAt,
            )
            cards.updateStatus(card.id, CardStatus.ACTIVE)
            projects.bumpStateVersion(projectId)
            Triple(project, sess, card)
        }

        val (project, sess, card) = created
        snapshotService.notifyChanged(projectId)
        val feedbackViews = loadFeedbackViews(card.id)
        val depBriefs = projectDependencyService.listDirectDependencyBriefs(project.id)
        return CreateSessionResponse(
            sessionId = sess.id,
            projectId = project.id,
            moduleRoot = project.moduleRoot,
            dependencies = depBriefs,
            cardId = card.id,
            cardCode = card.code,
            cardTitle = card.title,
            cardKind = card.kind,
            userId = user.id,
            username = user.username,
            state = sess.state,
            runtimeEnvHash = project.runtimeEnvHash,
            leanToolchain = project.leanToolchain,
            ownedPaths = card.ownedPaths,
            targetPath = card.targetPath,
            targetCode = card.targetCode,
            notesPaths = card.notesPaths,
            feedbacks = feedbackViews,
            inactivityTimeoutSeconds = sessionConfig.inactivityTimeoutSeconds,
            expiresAt = sess.expiresAt,
            createdAt = sess.createdAt,
        )
    }

    suspend fun loadFeedbackViews(cardId: CardId): List<CardFeedbackView> {
        val list = cardFeedbacks.listByCard(cardId)
        val userMap = users.findByIds(list.mapNotNull { it.byUserId }.distinct())
        return list.map { it.toView(userMap) }
    }

    suspend fun requireOwnedSession(sessionId: SessionId, user: AuthUser, requireActive: Boolean): SessionRecord {
        val session = sessions.findById(sessionId) ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
        if (session.userId != user.id && !user.permission.isAdmin()) {
            finishCall(HttpStatus.NotOwner)
        }
        if (requireActive && !session.state.isActive()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("会话已结束 (${session.state})"))
        }
        return session
    }

    suspend fun touchSession(sessionId: SessionId): kotlinx.datetime.Instant {
        val expires = Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds
        sessions.touchActivity(sessionId, expires)
        return expires
    }

    suspend fun getSessionStatus(user: AuthUser, sessionId: SessionId, limit: Int): SessionStatusView {
        // Authorize ownership first, then fetch jobs, then refresh active session state so any
        // concurrent terminal job transition (e.g. REVIEW -> ACTIVE/COMPLETED) is consistent with jobViews.
        val initialSess = requireOwnedSession(sessionId, user, requireActive = false)
        val jobViews = jobService.listViewsForSession(sessionId, limit)
        val sess = if (initialSess.state.isActive()) sessions.findById(sessionId) ?: initialSess else initialSess
        val effectiveExpiresAt = if (sess.state.isActive()) {
            touchSession(sessionId)
        } else sess.expiresAt
        val card = cards.findById(sess.cardId)
        val project = projects.findById(sess.projectId)
        val depBriefs = projectDependencyService.listDirectDependencyBriefs(sess.projectId)
        val owner = users.findById(sess.userId)
        val changed = if (sess.state.isActive()) {
            workspaceManager.listChangedFiles(sess, card?.targetPath?.let(::setOf) ?: emptySet(), card)
        } else emptyList()
        val remaining = if (sess.state.isActive()) (effectiveExpiresAt - Clock.System.now()).inWholeSeconds.coerceAtLeast(0) else 0L
        val feedbacks = if (card != null) loadFeedbackViews(card.id) else emptyList()

        return SessionStatusView(
            sessionId = sess.id,
            projectId = sess.projectId,
            moduleRoot = project?.moduleRoot.orEmpty(),
            dependencies = depBriefs,
            cardId = sess.cardId,
            cardCode = card?.code ?: sess.cardId.cardCode(),
            cardTitle = card?.title ?: sess.cardId.value,
            cardKind = card?.kind ?: CardKind.PROOF,
            userId = sess.userId,
            username = owner?.username ?: "user#${sess.userId}",
            state = sess.state,
            ownedPaths = card?.ownedPaths ?: emptyList(),
            targetPath = card?.targetPath,
            notesPaths = card?.notesPaths ?: emptyList(),
            changedFiles = changed,
            feedbacks = feedbacks,
            expiresAt = effectiveExpiresAt,
            remainingSeconds = remaining,
            failureReason = sess.failureReason,
            createdAt = sess.createdAt,
            jobs = jobViews,
        )
    }

    suspend fun getPanelSessionDetail(
        sessionId: SessionId,
        includePrivateUserInfo: Boolean,
    ): PanelSessionDetailResponse {
        val sess = sessions.findById(sessionId)
            ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
        val card = cards.findById(sess.cardId)
        val owner = users.findById(sess.userId)
        val now = Clock.System.now()
        val jobViews = jobService.listViewsForSession(sessionId, limit = 200)
            .sortedBy { it.createdAt }
        val durationMs = if (sess.state.isActive()) {
            (now - sess.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
        } else {
            sess.endedAt?.let { (it - sess.createdAt).inWholeMilliseconds.coerceAtLeast(0L) }
        }
        val items = jobViews.map { j ->
            val mappedState = when (j.state) {
                JobState.QUEUED -> "queued"
                JobState.DISPATCHING -> "dispatching"
                JobState.RUNNING -> "running"
                JobState.PASSED -> if (j.kind.isFormalAcceptance()) "integrated" else "passed"
                JobState.FAILED -> "failed"
                JobState.RESOURCE_FAILED -> "resource_failed"
                JobState.CANCELLED -> "cancelled"
            }
            val waitMs = when {
                j.startedAt != null -> (j.startedAt - j.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
                !j.state.isTerminal() -> (now - j.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
                else -> null
            }
            val totalMs = when {
                j.finishedAt != null -> (j.finishedAt - j.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
                !j.state.isTerminal() -> (now - j.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
                else -> j.durationMs
            }
            PanelSessionJobItem(
                id = j.id.value,
                kind = j.kind,
                state = mappedState,
                phase = j.phase.name.lowercase(),
                targetPaths = j.targetPaths,
                workerNodeId = j.workerNodeId?.value,
                workerNodeName = j.workerNodeName,
                slotIndex = j.slotIndex,
                buildSeedUsed = j.buildSeedUsed,
                publishedRevisionSeq = j.publishedRevisionSeq,
                attempt = j.attempt,
                rebaseAttempt = j.rebaseAttempt,
                exitCode = j.exitCode,
                failureReason = j.failureReason,
                waitMs = waitMs,
                prepareMs = j.prepareMs,
                buildMs = j.buildMs,
                auditMs = j.auditMs,
                durationMs = j.durationMs,
                totalMs = totalMs,
                createdAt = j.createdAt.toString(),
                startedAt = j.startedAt?.toString(),
                finishedAt = j.finishedAt?.toString(),
            )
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
            email = if (includePrivateUserInfo) owner?.email else null,
            failureReason = sess.failureReason,
            createdAt = sess.createdAt.toString(),
            expiresAt = sess.expiresAt.toString(),
            endedAt = sess.endedAt?.toString(),
            durationMs = durationMs,
            jobs = items,
        )
    }

    suspend fun giveUp(
        user: AuthUser,
        sessionId: SessionId,
        req: GiveUpRequest,
    ): GiveUpResponse {
        val sess = requireOwnedSession(sessionId, user, requireActive = true)
        return abandonSession(sess, user, req, bypassEvidenceMinLength = false)
    }

    suspend fun forceCloseByAdmin(
        adminUser: AuthUser,
        sessionId: SessionId,
        reason: String?,
    ): GiveUpResponse {
        val sess = sessions.findById(sessionId) ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
        projectAdmins.requireProjectAdmin(adminUser, sess.projectId)
        if (!sess.state.isActive()) finishCall(HttpStatus.InvalidSessionState.subStatus("会话已处于终态"))
        return abandonSession(
            session = sess,
            actor = adminUser,
            req = GiveUpRequest(GiveUpReason.OTHER, reason ?: "Force closed by admin"),
            bypassEvidenceMinLength = true,
        )
    }

    private suspend fun abandonSession(
        session: SessionRecord,
        actor: AuthUser,
        req: GiveUpRequest,
        bypassEvidenceMinLength: Boolean,
    ): GiveUpResponse {
        val reasonText = (req.reason ?: "").trim().ifBlank { "Abandoned by user" }
        val evidenceText = (req.evidence ?: req.reason ?: "").trim()

        if (req.reasonType == GiveUpReason.INVALID_STATEMENT && !bypassEvidenceMinLength) {
            if (evidenceText.length < 20) {
                finishCall(
                    HttpStatus.BadRequest.subStatus("INVALID_STATEMENT 放弃必须提供至少 20 个字符的反例、类型矛盾或不可证依据 (evidence)")
                )
            }
        }

        val cancelEffects = mutableListOf<CancelJobEffect>()
        var cancelledJobs = 0
        var workspaceDeleted = false
        var rollbackOutcome = ThresholdRollbackOutcome()

        SqlDatabase.tx {
            val project = projects.lockForUpdate(session.projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val preSession = sessions.findById(session.id)
            if (preSession == null || !preSession.state.isActive()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("会话已结束 (${preSession?.state})，无法执行 giveup"))
            }

            cancelledJobs = cardSplitService.cancelSessionJobsInTx(session.id, reasonText, cancelEffects)
            val freshSession = sessions.lockForUpdate(session.id)
            if (freshSession == null || !freshSession.state.isActive()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("会话已结束 (${freshSession?.state})，无法执行 giveup"))
            }
            workspaceDeleted = workspaceManager.deleteWorkspace(session.id)

            sessions.updateState(
                id = session.id,
                state = SessionState.GIVEN_UP,
                failureReason = reasonText,
            )

            val card = cards.findById(session.cardId)!!
            if (card.status == CardStatus.ACTIVE) {
                cards.updateStatus(card.id, CardStatus.READY)
            }

            if (req.reasonType != GiveUpReason.OTHER || !req.reason.isNullOrBlank()) {
                val fbKind = if (req.reasonType == GiveUpReason.INVALID_STATEMENT) {
                    FeedbackKind.INVALID_STATEMENT
                } else {
                    FeedbackKind.GIVE_UP
                }
                val msg = buildString {
                    append(reasonText)
                    if (evidenceText.isNotBlank() && evidenceText != reasonText) {
                        append("\nEvidence: ").append(evidenceText)
                    }
                }
                cardFeedbacks.create(
                    cardId = card.id,
                    byUserId = actor.id,
                    kind = fbKind,
                    reason = req.reasonType.name,
                    message = msg,
                )
            }

            if (req.reasonType == GiveUpReason.INVALID_STATEMENT) {
                val streak = cardFeedbacks.countUnresolvedInvalidForCard(card.id, project.config.deduplicateInvalidBySameUser)

                if (streak >= project.config.invalidStatementThreshold) {
                    rollbackOutcome = cardSplitService.handleInvalidThresholdInTx(
                        project = project,
                        card = card,
                        actor = actor,
                        streak = streak,
                        cancelEffects = cancelEffects,
                    )
                }
            }
            projects.bumpStateVersion(project.id)
        }

        cardSplitService.dispatchCancelEffects(cancelEffects)
        snapshotService.notifyChanged(session.projectId)
        snapshotService.notifyJobsChanged()

        return GiveUpResponse(
            sessionId = session.id,
            projectId = session.projectId,
            cardId = session.cardId,
            state = SessionState.GIVEN_UP,
            reasonType = req.reasonType,
            workspaceDeleted = workspaceDeleted,
            cancelledJobs = cancelledJobs,
            rollbackTriggered = rollbackOutcome.rollbackTriggered,
            rolledBackSplitId = rollbackOutcome.rolledBackSplitId,
            revertedCardIds = rollbackOutcome.revertedCardIds,
            needsHumanReview = rollbackOutcome.needsHumanReview,
        )
    }
}
