package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
import kotlin.time.Duration.Companion.seconds

class SessionLifecycleService(
    private val projects: Projects,
    private val cards: Cards,
    private val cardFeedbacks: CardFeedbacks,
    private val users: Users,
    private val sessions: Sessions,
    private val jobs: Jobs,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val workerRegistry: WorkerRegistry,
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
                val fresh = sessions.findById(sess.id) ?: return@tx null
                if (fresh.state !in setOf(SessionState.ACTIVE, SessionState.VALIDATION_FAILED)) return@tx null
                if (fresh.expiresAt >= Clock.System.now()) return@tx null
                if (jobs.listActiveBySession(fresh.id).isNotEmpty()) return@tx null

                logger.info("Session ${fresh.id} (card=${fresh.cardId}) timed out; clearing virtual overlay")
                workspaceManager.deleteWorkspace(fresh.id)
                sessions.updateState(
                    id = fresh.id,
                    state = SessionState.TIMED_OUT,
                    failureReason = "Inactivity timeout exceeded",
                    finished = true,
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
                requireReadyStatus = false,
            )
            if (!check.claimable) {
                val status = if (check.blockKind == CardGraphValidator.ClaimBlockKind.CONFLICT) {
                    HttpStatus.DependencyOrPathConflict
                } else {
                    HttpStatus.CardUnavailable
                }
                finishCall(status.subStatus(check.reason ?: "任务不可领取"))
            }

            val headRev = sourceStore.currentRevision(projectId)
            val sid = SessionId.random()
            val expiresAt = Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds
            val sess = sessions.createSession(
                id = sid,
                projectId = projectId,
                cardId = card.id,
                userId = user.id,
                baseRevisionId = headRev.id,
                expiresAt = expiresAt,
            )
            cards.updateStatus(card.id, CardStatus.ACTIVE)
            projects.bumpStateVersion(projectId)
            Triple(project, sess, card)
        }

        val (project, sess, card) = created
        snapshotService.notifyChanged(projectId)
        val feedbackViews = loadFeedbackViews(card.id)
        return CreateSessionResponse(
            sessionId = sess.id,
            projectId = project.id,
            cardId = card.id,
            cardCode = card.code,
            cardTitle = card.title,
            cardKind = card.kind,
            userId = user.id,
            username = user.username,
            state = sess.state,
            baseRevisionId = sess.baseRevisionId,
            runtimeEnvHash = project.runtimeEnvHash,
            leanToolchain = project.leanToolchain,
            ownedPaths = card.ownedPaths,
            targetPath = card.targetPath,
            targetCode = card.targetCode,
            notesPaths = card.notesPaths,
            deliverables = card.deliverables,
            feedbacks = feedbackViews,
            inactivityTimeoutSeconds = sessionConfig.inactivityTimeoutSeconds,
            lastActivityAt = sess.lastActivityAt,
            expiresAt = sess.expiresAt,
            createdAt = sess.createdAt,
        )
    }

    suspend fun loadFeedbackViews(cardId: CardId): List<CardFeedbackView> {
        val list = cardFeedbacks.listByCard(cardId)
        val userMap = users.findByIds(list.mapNotNull { it.byUserId }.distinct())
        return list.map { fb ->
            CardFeedbackView(
                id = fb.id,
                kind = fb.kind,
                reason = fb.reason,
                message = fb.message,
                byUsername = fb.byUserId?.let { userMap[it]?.username },
                resolvedByRollback = fb.resolvedByRollback,
                createdAt = fb.createdAt,
            )
        }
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

    suspend fun touchSession(sessionId: SessionId): Pair<kotlinx.datetime.Instant, kotlinx.datetime.Instant> {
        val now = Clock.System.now()
        val expires = now + sessionConfig.inactivityTimeoutSeconds.seconds
        val touched = sessions.touchActivity(sessionId, expires)
        return touched to expires
    }

    suspend fun getSessionStatus(user: AuthUser, sessionId: SessionId, limit: Int): SessionStatusView {
        val initialSess = requireOwnedSession(sessionId, user, requireActive = false)
        if (initialSess.state.isActive()) {
            touchSession(sessionId)
        }
        // Fetch jobs BEFORE re-reading session so any terminal job transition committed atomically
        // with a session state update (e.g. REVIEW -> VALIDATION_FAILED/COMPLETED) is reflected in sess.
        val jobViews = jobService.listViewsForSession(sessionId, limit)
        val sess = sessions.findById(sessionId) ?: initialSess
        val card = cards.findById(sess.cardId)
        val owner = users.findById(sess.userId)
        val latestMainline = sourceStore.currentRevision(sess.projectId).id
        val changed = if (sess.state.isActive()) {
            workspaceManager.listChangedFiles(sess, card?.targetPath?.let(::setOf) ?: emptySet())
        } else emptyList()
        val remaining = if (sess.state.isActive()) (sess.expiresAt - Clock.System.now()).inWholeSeconds.coerceAtLeast(0) else 0L
        val feedbacks = if (card != null) loadFeedbackViews(card.id) else emptyList()

        return SessionStatusView(
            sessionId = sess.id,
            projectId = sess.projectId,
            cardId = sess.cardId,
            cardCode = card?.code ?: sess.cardId.cardCode(),
            cardTitle = card?.title ?: sess.cardId.value,
            cardKind = card?.kind ?: CardKind.PROOF,
            userId = sess.userId,
            username = owner?.username ?: "user#${sess.userId}",
            state = sess.state,
            baseRevisionId = sess.baseRevisionId,
            latestMainlineRevisionId = latestMainline,
            publishedRevisionId = sess.publishedRevisionId,
            ownedPaths = card?.ownedPaths ?: emptyList(),
            targetPath = card?.targetPath,
            notesPaths = card?.notesPaths ?: emptyList(),
            changedFiles = changed,
            feedbacks = feedbacks,
            lastActivityAt = sess.lastActivityAt,
            expiresAt = sess.expiresAt,
            remainingSeconds = remaining,
            failureReason = sess.failureReason,
            createdAt = sess.createdAt,
            finishedAt = sess.finishedAt,
            jobs = jobViews,
        )
    }

    suspend fun heartbeat(user: AuthUser, sessionId: SessionId): HeartbeatResponse {
        val sess = requireOwnedSession(sessionId, user, requireActive = true)
        val (last, exp) = touchSession(sessionId)
        val remaining = (exp - last).inWholeSeconds.coerceAtLeast(0)
        return HeartbeatResponse(
            sessionId = sess.id,
            state = sess.state,
            serverTime = last,
            lastActivityAt = last,
            expiresAt = exp,
            remainingSeconds = remaining,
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
        lateinit var updatedSession: SessionRecord

        SqlDatabase.tx {
            val project = projects.lockForUpdate(session.projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val freshSession = sessions.findById(session.id)
            if (freshSession == null || !freshSession.state.isActive()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("会话已结束 (${freshSession?.state})，无法执行 giveup"))
            }

            cancelledJobs = cardSplitService.cancelSessionJobsInTx(session.id, reasonText, cancelEffects)
            workspaceDeleted = workspaceManager.deleteWorkspace(session.id)

            updatedSession = sessions.updateState(
                id = session.id,
                state = SessionState.GIVEN_UP,
                failureReason = reasonText,
                finished = true,
            )!!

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
                    projectId = project.id,
                    cardId = card.id,
                    byUserId = actor.id,
                    splitId = card.createdBySplitId,
                    kind = fbKind,
                    reason = req.reasonType.name,
                    message = msg,
                )
            }

            if (req.reasonType == GiveUpReason.INVALID_STATEMENT) {
                val unresolved = cardFeedbacks.listUnresolvedInvalidForCard(card.id)
                val streak = if (project.config.deduplicateInvalidBySameUser) {
                    unresolved.mapNotNull { it.byUserId }.distinct().size
                } else {
                    unresolved.size
                }
                cards.updateInvalidStreak(card.id, streak)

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

        for (eff in cancelEffects) {
            runCatching { workerRegistry.sendCancel(eff.workerId, eff.jobId, eff.reason) }
        }
        snapshotService.notifyChanged(session.projectId)
        snapshotService.notifyJobsChanged()

        return GiveUpResponse(
            sessionId = session.id,
            projectId = session.projectId,
            cardId = session.cardId,
            state = updatedSession.state,
            reasonType = req.reasonType,
            workspaceDeleted = workspaceDeleted,
            cancelledJobs = cancelledJobs,
            rollbackTriggered = rollbackOutcome.rollbackTriggered,
            rolledBackSplitId = rollbackOutcome.rolledBackSplitId,
            revertedCardIds = rollbackOutcome.revertedCardIds,
            needsHumanReview = rollbackOutcome.needsHumanReview,
            finishedAt = updatedSession.finishedAt ?: Clock.System.now(),
        )
    }

    /**
     * Lightweight virtual workspace refresh: updates `sessions.base_revision_id` to the latest mainline revision
     * with zero disk copying and returns which mainline files changed outside this session's overlay.
     */
    suspend fun refresh(user: AuthUser, sessionId: SessionId): RefreshResponse {
        val sess = requireOwnedSession(sessionId, user, requireActive = true)
        return SqlDatabase.tx {
            projects.lockForUpdate(sess.projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val fresh = sessions.findById(sessionId)
                ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!fresh.state.isEditable()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("正在验收中，不能刷新工作区"))
            }
            if (jobs.listActiveBySession(sessionId).isNotEmpty()) {
                finishCall(HttpStatus.JobInFlight.subStatus("请等待当前作业完成后再刷新"))
            }
            touchSession(sessionId)
            val oldBase = sourceStore.revisionManifest(fresh.baseRevisionId)
            val headRev = sourceStore.currentRevision(fresh.projectId)
            val newMainline = headRev.files
            val overlayKeys = workspaceManager.pruneUnchangedOverlay(fresh, oldBase)

            val updated = newMainline.entries
                .filter { (path, entry) -> path !in overlayKeys && oldBase[path]?.sha256 != entry.sha256 }
                .map { it.key }
                .sorted()
            val removed = (oldBase.keys - newMainline.keys)
                .filter { it !in overlayKeys }
                .sorted()

            sessions.updateBaseRevision(sessionId, headRev.id)
            RefreshResponse(
                sessionId = sessionId,
                baseRevisionId = headRev.id,
                updatedFiles = updated,
                removedFiles = removed,
            )
        }
    }
}
