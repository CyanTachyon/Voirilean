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
    private val diagnostics: Diagnostics,
    private val acceptances: Acceptances,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val splitRollbackService: SplitRollbackService,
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
                if (acceptances.listActiveBySession(fresh.id).isNotEmpty()) return@tx null
                if (diagnostics.listActiveBySession(fresh.id).isNotEmpty()) return@tx null

                logger.info("Session ${fresh.id} (card=${fresh.cardId}) timed out; clearing virtual overlay")
                cancelInFlightJobs(fresh.id, "Session timed out")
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

    private suspend fun cancelInFlightJobs(sessionId: SessionId, reason: String): Int {
        var count = 0
        for (diag in diagnostics.listActiveBySession(sessionId)) {
            diagnostics.markFinished(
                id = diag.id,
                state = DiagnosticState.CANCELLED,
                exitCode = null,
                failureReason = reason,
                buildSeedUsed = diag.buildSeedUsed,
                durationMs = null,
                logExcerpt = diag.logExcerpt,
            )
            count++
        }
        for (acc in acceptances.listActiveBySession(sessionId)) {
            acceptances.markFinished(
                id = acc.id,
                state = AcceptanceState.CANCELLED,
                exitCode = null,
                failureReason = reason,
            )
            count++
        }
        return count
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
            if (project.status == ProjectStatus.ARCHIVED) {
                finishCall(HttpStatus.CardUnavailable.subStatus("项目已归档，禁止领取任务"))
            }
            val card = cards.resolveCard(projectId, cardKey.trim())
                ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在: $cardKey"))

            if (card.status.isTerminalComplete() || card.status.isVoided()) {
                finishCall(HttpStatus.CardUnavailable.subStatus("任务已完成、已归档或已回退 (${card.status})"))
            }
            if (card.status == CardStatus.PENDING_APPROVAL) {
                finishCall(HttpStatus.CardUnavailable.subStatus("TERMINAL 卡片尚未通过审批 (PENDING_APPROVAL)"))
            }
            if (card.status == CardStatus.NEEDS_HUMAN_REVIEW) {
                finishCall(HttpStatus.CardUnavailable.subStatus("卡片处于人工复核状态 (NEEDS_HUMAN_REVIEW)"))
            }
            if (sessions.findActiveByCard(card.id) != null || card.status == CardStatus.ACTIVE) {
                finishCall(HttpStatus.CardUnavailable.subStatus("任务已被其他会话领取"))
            }
            val projectCardsList = cards.listByProject(projectId)
            val projectCards = projectCardsList.associateBy { it.code }
            val projectCardsById = projectCardsList.associateBy { it.id }
            val unfinishedDeps = card.dependsOn.filter { dep ->
                val code = CardId(dep).cardCode()
                val dc = projectCards[code]
                dc == null || !dc.status.isTerminalComplete()
            }
            if (unfinishedDeps.isNotEmpty()) {
                finishCall(HttpStatus.DependencyOrPathConflict.subStatus("前置依赖尚未完成: ${unfinishedDeps.joinToString(", ")}"))
            }

            val activeSessions = sessions.listActiveByProject(projectId)
            val cardCodePaths = CardGraphValidator.ownedCodePaths(card.ownedPaths)
            for (other in activeSessions) {
                val otherCard = projectCardsById[other.cardId] ?: continue
                val otherCode = CardGraphValidator.ownedCodePaths(otherCard.ownedPaths)
                if (CardGraphValidator.pathsOverlap(cardCodePaths, otherCode)) {
                    finishCall(HttpStatus.DependencyOrPathConflict.subStatus("文件路径与同项目活跃会话 ${otherCard.code} 重叠"))
                }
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
            runtimeLockSha256 = project.runtimeLockSha256,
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
        workerRegistry: WorkerRegistry,
    ): GiveUpResponse {
        val sess = requireOwnedSession(sessionId, user, requireActive = true)
        return splitRollbackService.handleGiveUpAndMaybeRollback(sess, user, req, workerRegistry)
    }

    suspend fun forceCloseByAdmin(
        adminUser: AuthUser,
        sessionId: SessionId,
        reason: String?,
        workerRegistry: WorkerRegistry,
    ): GiveUpResponse {
        val sess = sessions.findById(sessionId) ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
        if (!sess.state.isActive()) finishCall(HttpStatus.InvalidSessionState.subStatus("会话已处于终态"))
        return splitRollbackService.handleGiveUpAndMaybeRollback(
            sess,
            adminUser,
            GiveUpRequest(GiveUpReason.OTHER, reason ?: "Force closed by admin"),
            workerRegistry,
            bypassEvidenceMinLength = true,
        )
    }

    /**
     * Lightweight virtual workspace refresh: updates `sessions.base_revision_id` to the latest mainline revision
     * with zero disk copying and returns which mainline files changed outside this session's overlay.
     */
    suspend fun refresh(user: AuthUser, sessionId: SessionId): RefreshResponse {
        val sess = requireOwnedSession(sessionId, user, requireActive = true)
        if (!sess.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("正在验收中，不能刷新工作区"))
        }
        if (diagnostics.listActiveBySession(sessionId).isNotEmpty() || acceptances.listActiveBySession(sessionId).isNotEmpty()) {
            finishCall(HttpStatus.JobInFlight.subStatus("请等待当前作业完成后再刷新"))
        }
        touchSession(sessionId)
        val oldBase = sourceStore.revisionManifest(sess.baseRevisionId).files
        val headRev = sourceStore.currentRevision(sess.projectId)
        val newMainline = headRev.files
        val overlayKeys = workspaceManager.sessionOverlayChanges(sess).keys

        val updated = newMainline.entries
            .filter { (path, entry) -> path !in overlayKeys && oldBase[path]?.sha256 != entry.sha256 }
            .map { it.key }
            .sorted()
        val removed = (oldBase.keys - newMainline.keys)
            .filter { it !in overlayKeys }
            .sorted()

        sessions.updateBaseRevision(sessionId, headRev.id)
        return RefreshResponse(
            sessionId = sessionId,
            baseRevisionId = headRev.id,
            updatedFiles = updated,
            removedFiles = removed,
        )
    }
}
