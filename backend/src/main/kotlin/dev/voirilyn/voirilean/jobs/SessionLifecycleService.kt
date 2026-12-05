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
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.Locks
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    val sessionLocks = Locks<SessionId>()
    private val claimLimitMutex = Mutex()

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
            sessionLocks.withLock(sess.id) {
                val fresh = sessions.findById(sess.id) ?: return@withLock
                if (fresh.state !in setOf(SessionState.ACTIVE, SessionState.VALIDATION_FAILED, SessionState.CONFLICT)) return@withLock
                if (fresh.expiresAt >= Clock.System.now()) return@withLock
                // Exempt sessions with in-flight acceptances OR diagnostics (e.g. queued when 0 workers are online)
                if (acceptances.listActiveBySession(fresh.id).isNotEmpty()) return@withLock
                if (diagnostics.listActiveBySession(fresh.id).isNotEmpty()) return@withLock

                logger.info("Session ${fresh.id} (card=${fresh.cardId}) timed out; deleting workspace")
                cancelInFlightJobs(fresh.id, "Session timed out")
                workspaceManager.deleteWorkspace(fresh.id)
                sessions.updateState(
                    id = fresh.id,
                    state = SessionState.TIMED_OUT,
                    failureReason = "Inactivity timeout exceeded",
                    clearWorkspace = true,
                    finished = true,
                )
                sourceStore.integrationLock(fresh.projectId).withLock {
                    val card = cards.findById(fresh.cardId)
                    if (card != null && card.status == CardStatus.ACTIVE) {
                        cards.updateStatus(card.id, CardStatus.READY)
                    }
                }
                snapshotService.notifyChanged(fresh.projectId)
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
        val created = claimLimitMutex.withLock {
            if (sessions.countActiveByUser(user.id) >= sessionConfig.maxActiveSessionsPerUser) {
                finishCall(HttpStatus.SessionLimitReached.subStatus("已达到单用户活跃会话上限 (${sessionConfig.maxActiveSessionsPerUser})"))
            }
            if (sessions.countActiveGlobal() >= sessionConfig.maxActiveSessionsGlobal) {
                finishCall(HttpStatus.SessionLimitReached.subStatus("已达到全局活跃会话上限 (${sessionConfig.maxActiveSessionsGlobal})"))
            }

            sourceStore.integrationLock(projectId).withLock {
                val project = projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: $projectId"))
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

                val ptr = sourceStore.currentPointer(projectId)
                val sid = SessionId.random()
                val wsRel = workspaceManager.createWorkspace(projectId, sid, ptr.revisionId, card)
                val expiresAt = Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds
                val sess = try {
                    sessions.createSession(
                        id = sid,
                        projectId = projectId,
                        cardId = card.id,
                        userId = user.id,
                        baseRevisionId = ptr.revisionId,
                        workspacePath = wsRel,
                        expiresAt = expiresAt,
                    )
                } catch (e: Throwable) {
                    workspaceManager.deleteWorkspace(sid)
                    throw e
                }
                cards.updateStatus(card.id, CardStatus.ACTIVE)
                snapshotService.notifyChanged(projectId)
                Triple(project, Triple(sess, card, expiresAt), Unit)
            }
        }

        val project = created.first
        val (sess, card, expiresAt) = created.second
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
            expiresAt = expiresAt,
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

    suspend fun heartbeat(user: AuthUser, sessionId: SessionId): HeartbeatResponse = sessionLocks.withLock(sessionId) {
        val sess = requireOwnedSession(sessionId, user, requireActive = true)
        val (last, exp) = touchSession(sessionId)
        val remaining = (exp - last).inWholeSeconds.coerceAtLeast(0)
        HeartbeatResponse(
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
    ): GiveUpResponse = sessionLocks.withLock(sessionId) {
        val sess = requireOwnedSession(sessionId, user, requireActive = true)
        splitRollbackService.handleGiveUpAndMaybeRollback(sess, user, req, workerRegistry)
    }

    suspend fun forceCloseByAdmin(
        adminUser: AuthUser,
        sessionId: SessionId,
        reason: String?,
        workerRegistry: WorkerRegistry,
    ): GiveUpResponse = sessionLocks.withLock(sessionId) {
        val sess = sessions.findById(sessionId) ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
        if (!sess.state.isActive()) finishCall(HttpStatus.InvalidSessionState.subStatus("会话已处于终态"))
        splitRollbackService.handleGiveUpAndMaybeRollback(
            sess,
            adminUser,
            GiveUpRequest(GiveUpReason.OTHER, reason ?: "Force closed by admin"),
            workerRegistry,
            bypassEvidenceMinLength = true,
        )
    }

    suspend fun refresh(user: AuthUser, sessionId: SessionId): RefreshResponse = sessionLocks.withLock(sessionId) {
        val sess = requireOwnedSession(sessionId, user, requireActive = true)
        if (!sess.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("正在验收中，不能刷新工作区"))
        }
        if (diagnostics.listActiveBySession(sessionId).isNotEmpty() || acceptances.listActiveBySession(sessionId).isNotEmpty()) {
            finishCall(HttpStatus.JobInFlight.subStatus("请等待当前作业完成后再刷新"))
        }
        touchSession(sessionId)
        val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
        val baseManifest = sourceStore.revisionManifest(sess.projectId, sess.baseRevisionId)
        val ptr = sourceStore.currentPointer(sess.projectId)
        val mainlineManifest = sourceStore.revisionManifest(sess.projectId, ptr.revisionId)
        val wsDir = workspaceManager.workspaceDir(sessionId)
        val currentWs = sourceStore.ingestDirectory(wsDir)
        val changed = (baseManifest.files.keys + currentWs.files.keys)
            .filter { baseManifest.files[it]?.sha256 != currentWs.files[it]?.sha256 }

        val contested = changed.filter { path ->
            mainlineManifest.files[path]?.sha256 != baseManifest.files[path]?.sha256
        }
        if (contested.isNotEmpty()) {
            finishCall(
                HttpStatus.MergeConflict.subStatus("主线修改了当前会话已改动的文件: ${contested.joinToString(", ")}"),
                MergeConflictDetail(contested)
            )
        }

        val updated = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val changedSet = changed.toSet()

        for (path in (currentWs.files.keys - mainlineManifest.files.keys)) {
            if (path !in changedSet && path != card.targetPath && !workspaceManager.ownsPath(card.ownedPaths, path)) {
                FileUtils.resolveSafePath(wsDir, path).delete()
                removed.add(path)
            }
        }
        for ((path, entry) in mainlineManifest.files) {
            if (path in changedSet) continue
            val dst = FileUtils.resolveSafePath(wsDir, path)
            if (!dst.isFile || FileUtils.sha256File(dst) != entry.sha256) {
                dst.parentFile?.mkdirs()
                dst.writeBytes(sourceStore.readObjectBytes(entry.sha256))
                updated.add(path)
            }
        }
        workspaceManager.materializeCardTargetAndNote(wsDir, card)
        sessions.updateBaseRevision(sessionId, ptr.revisionId)
        RefreshResponse(
            sessionId = sessionId,
            baseRevisionId = ptr.revisionId,
            updatedFiles = updated.sorted(),
            removedFiles = removed.sorted(),
        )
    }
}
