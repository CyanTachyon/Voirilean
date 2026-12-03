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
import dev.voirilyn.voirilean.utils.Locks
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
import kotlin.time.Duration.Companion.seconds

class SessionLifecycleService(
    private val cards: Cards,
    private val sessions: Sessions,
    private val diagnostics: Diagnostics,
    private val acceptances: Acceptances,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<SessionLifecycleService>()
    val sessionLocks = Locks<SessionId>()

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
                if (acceptances.listActiveBySession(fresh.id).isNotEmpty()) return@withLock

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
                sourceStore.integrationLock.withLock {
                    val card = cards.findById(fresh.cardId)
                    if (card != null && card.status == CardStatus.ACTIVE) {
                        cards.updateStatus(card.id, CardStatus.READY)
                    }
                }
                snapshotService.notifyChanged()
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

    suspend fun createSession(user: AuthUser, cardId: CardId): CreateSessionResponse {
        if (sessions.countActiveByUser(user.id) >= sessionConfig.maxActiveSessionsPerUser) {
            finishCall(HttpStatus.SessionLimitReached.subStatus("已达到单用户活跃会话上限 (${sessionConfig.maxActiveSessionsPerUser})"))
        }
        if (sessions.countActiveGlobal() >= sessionConfig.maxActiveSessionsGlobal) {
            finishCall(HttpStatus.SessionLimitReached.subStatus("已达到全局活跃会话上限 (${sessionConfig.maxActiveSessionsGlobal})"))
        }

        val created = sourceStore.integrationLock.withLock {
            val card = cards.findById(cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在: $cardId"))
            if (card.status.isTerminalComplete() || card.status == CardStatus.ARCHIVED) {
                finishCall(HttpStatus.CardUnavailable.subStatus("任务已完成或已归档"))
            }
            if (sessions.findActiveByCard(cardId) != null || card.status == CardStatus.ACTIVE) {
                finishCall(HttpStatus.CardUnavailable.subStatus("任务已被其他会话领取"))
            }
            val allCards = cards.listAll().associateBy { it.id.value }
            val unfinishedDeps = card.dependsOn.filter { depId ->
                val dep = allCards[depId]
                dep == null || !dep.status.isTerminalComplete()
            }
            if (unfinishedDeps.isNotEmpty()) {
                finishCall(HttpStatus.DependencyOrPathConflict.subStatus("前置依赖尚未完成: ${unfinishedDeps.joinToString(", ")}"))
            }

            val activeSessions = sessions.listActive()
            for (other in activeSessions) {
                val otherCard = allCards[other.cardId.value] ?: continue
                if (pathsOverlap(card.ownedPaths, otherCard.ownedPaths)) {
                    finishCall(HttpStatus.DependencyOrPathConflict.subStatus("文件路径与活跃会话 ${other.cardId} 重叠"))
                }
            }

            val ptr = sourceStore.currentPointer()
            val sid = SessionId.random()
            val wsRel = workspaceManager.createWorkspace(sid, ptr.revisionId)
            val expiresAt = Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds
            val sess = try {
                sessions.createSession(
                    id = sid,
                    cardId = cardId,
                    userId = user.id,
                    baseRevisionId = ptr.revisionId,
                    workspacePath = wsRel,
                    expiresAt = expiresAt,
                )
            } catch (e: Throwable) {
                workspaceManager.deleteWorkspace(sid)
                throw e
            }
            cards.updateStatus(cardId, CardStatus.ACTIVE)
            snapshotService.notifyChanged()
            Triple(sess, card, expiresAt)
        }

        val (sess, card, expiresAt) = created
        return CreateSessionResponse(
            sessionId = sess.id,
            cardId = card.id,
            cardTitle = card.title,
            userId = user.id,
            username = user.username,
            state = sess.state,
            baseRevisionId = sess.baseRevisionId,
            ownedPaths = card.ownedPaths,
            deliverables = card.deliverables,
            inactivityTimeoutSeconds = sessionConfig.inactivityTimeoutSeconds,
            lastActivityAt = sess.lastActivityAt,
            expiresAt = expiresAt,
            createdAt = sess.createdAt,
        )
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
        reason: String?,
        workerRegistry: WorkerRegistry,
    ): GiveUpResponse = sessionLocks.withLock(sessionId) {
        val sess = requireOwnedSession(sessionId, user, requireActive = true)
        for (d in diagnostics.listActiveBySession(sessionId)) {
            d.workerNodeId?.let { workerRegistry.sendCancel(it, d.id.value, reason ?: "Session given up") }
        }
        for (a in acceptances.listActiveBySession(sessionId)) {
            a.workerNodeId?.let { workerRegistry.sendCancel(it, a.id.value, reason ?: "Session given up") }
        }
        val cancelled = cancelInFlightJobs(sessionId, reason ?: "Session given up")
        val deleted = workspaceManager.deleteWorkspace(sessionId)
        val updated = sessions.updateState(
            id = sessionId,
            state = SessionState.GIVEN_UP,
            failureReason = reason ?: "Abandoned by user",
            clearWorkspace = true,
            finished = true,
        )!!
        sourceStore.integrationLock.withLock {
            val card = cards.findById(sess.cardId)
            if (card != null && card.status == CardStatus.ACTIVE) {
                cards.updateStatus(card.id, CardStatus.READY)
            }
        }
        snapshotService.notifyChanged()
        GiveUpResponse(
            sessionId = sess.id,
            cardId = sess.cardId,
            state = updated.state,
            workspaceDeleted = deleted,
            cancelledJobs = cancelled,
            finishedAt = updated.finishedAt ?: Clock.System.now(),
        )
    }

    suspend fun forceCloseByAdmin(
        sessionId: SessionId,
        reason: String?,
        workerRegistry: WorkerRegistry,
    ): GiveUpResponse = sessionLocks.withLock(sessionId) {
        val sess = sessions.findById(sessionId) ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
        if (!sess.state.isActive()) finishCall(HttpStatus.InvalidSessionState.subStatus("会话已处于终态"))
        for (d in diagnostics.listActiveBySession(sessionId)) {
            d.workerNodeId?.let { workerRegistry.sendCancel(it, d.id.value, reason ?: "Force closed by admin") }
        }
        for (a in acceptances.listActiveBySession(sessionId)) {
            a.workerNodeId?.let { workerRegistry.sendCancel(it, a.id.value, reason ?: "Force closed by admin") }
        }
        val cancelled = cancelInFlightJobs(sessionId, reason ?: "Force closed by admin")
        val deleted = workspaceManager.deleteWorkspace(sessionId)
        val updated = sessions.updateState(
            id = sessionId,
            state = SessionState.GIVEN_UP,
            failureReason = reason ?: "Force closed by admin",
            clearWorkspace = true,
            finished = true,
        )!!
        sourceStore.integrationLock.withLock {
            val card = cards.findById(sess.cardId)
            if (card != null && card.status == CardStatus.ACTIVE) {
                cards.updateStatus(card.id, CardStatus.READY)
            }
        }
        snapshotService.notifyChanged()
        GiveUpResponse(
            sessionId = sess.id,
            cardId = sess.cardId,
            state = updated.state,
            workspaceDeleted = deleted,
            cancelledJobs = cancelled,
            finishedAt = updated.finishedAt ?: Clock.System.now(),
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
        val baseManifest = sourceStore.revisionManifest(sess.baseRevisionId)
        val ptr = sourceStore.currentPointer()
        val mainlineManifest = sourceStore.revisionManifest(ptr.revisionId)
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
            if (path !in changedSet && !workspaceManager.ownsPath(card.ownedPaths, path)) {
                dev.voirilyn.voirilean.utils.FileUtils.resolveSafePath(wsDir, path).delete()
                removed.add(path)
            }
        }
        for ((path, entry) in mainlineManifest.files) {
            if (path in changedSet) continue
            val dst = dev.voirilyn.voirilean.utils.FileUtils.resolveSafePath(wsDir, path)
            if (!dst.isFile || dev.voirilyn.voirilean.utils.FileUtils.sha256File(dst) != entry.sha256) {
                dst.parentFile?.mkdirs()
                dst.writeBytes(sourceStore.readObjectBytes(entry.sha256))
                updated.add(path)
            }
        }
        sessions.updateBaseRevision(sessionId, ptr.revisionId)
        RefreshResponse(
            sessionId = sessionId,
            baseRevisionId = ptr.revisionId,
            updatedFiles = updated.sorted(),
            removedFiles = removed.sorted(),
        )
    }

    fun pathsOverlap(a: List<String>, b: List<String>): Boolean {
        for (pa in a) {
            for (pb in b) {
                val na = pa.trimEnd('/')
                val nb = pb.trimEnd('/')
                if (na == nb || pa.endsWith("/") && nb.startsWith(pa) || pb.endsWith("/") && na.startsWith(pb)) {
                    return true
                }
            }
        }
        return false
    }
}
