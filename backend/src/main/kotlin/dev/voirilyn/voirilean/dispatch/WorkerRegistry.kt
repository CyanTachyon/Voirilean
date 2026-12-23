package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import io.ktor.websocket.*
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

interface CentralToWorkerTransport {
    suspend fun send(frame: WorkerFrame): Boolean
    suspend fun close(reason: CloseReason) = Unit
}

class WorkerRegistry {
    companion object {
        fun isOnline(
            rec: WorkerNodeRecord,
            live: LiveWorker?,
            nowSec: Long = Clock.System.now().epochSeconds,
        ): Boolean = live != null && (
            rec.isBuiltinCentral || (nowSec - live.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds
        )

        fun canSeeNetInfo(rec: WorkerNodeRecord, viewer: AuthUser?): Boolean =
            viewer != null && (viewer.permission.isAdmin() || rec.ownerUserId == viewer.id)
    }

    private val logger = VoirileanLogger.getLogger<WorkerRegistry>()

    data class TrackedJob(
        val dispatchedAtMs: Long,
        val running: Boolean = false,
        val cancelling: Boolean = false,
    )

    class LiveWorker(
        @Volatile var record: WorkerNodeRecord,
        val transport: CentralToWorkerTransport,
        val readyEnvs: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val preparingEnvs: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val preparingMarkedAtMs: ConcurrentHashMap<String, Long> = ConcurrentHashMap(),
        val failedEnvs: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
        val envVersions: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
        @Volatile var lastHeartbeatAt: Instant,
        @Volatile var reportedBusySlotsCount: Int = 0,
        val trackedJobs: ConcurrentHashMap<String, TrackedJob> = ConcurrentHashMap(),
        val pendingResultDeadlines: ConcurrentHashMap<String, Long> = ConcurrentHashMap(),
        @Volatile var lastMetrics: WorkerFrame.TelemetryMetrics? = null,
        @Volatile var lastAssignedAtMs: Long = 0L,
    ) {
        val isBuiltinCentral: Boolean get() = record.isBuiltinCentral
        val configuredSlots: Int get() = record.configuredSlots
        val enabled: Boolean get() = record.enabled
        val allowDiagnostic: Boolean get() = record.allowDiagnostic
        val allowAcceptance: Boolean get() = record.allowAcceptance
        val preferRemoteForDiagnostic: Boolean get() = record.preferRemoteForDiagnostic

        val busySlotsCount: Int
            get() = maxOf(reportedBusySlotsCount, trackedJobs.values.count { it.running })
        val occupiedSlotsCount: Int
            get() = maxOf(reportedBusySlotsCount, trackedJobs.size)
        val freeSlotsCount: Int
            get() = (configuredSlots - occupiedSlotsCount).coerceAtLeast(0)
        val slotLoadRatio: Double
            get() = occupiedSlotsCount.toDouble() / configuredSlots.coerceAtLeast(1).toDouble()
        fun hasReadyEnv(envHash: String): Boolean = envHash in readyEnvs
        fun runtimeSnapshot(): RuntimeEnvSnapshot =
            RuntimeEnvSnapshot(readyEnvs.toList(), preparingEnvs.toList(), failedEnvs.toMap(), envVersions.toMap())
    }

    private val byId = ConcurrentHashMap<WorkerNodeId, LiveWorker>()
    private val cancelListeners = CopyOnWriteArrayList<(WorkerNodeId, String) -> Unit>()

    fun registerCancelListener(listener: (WorkerNodeId, String) -> Unit) {
        cancelListeners.add(listener)
    }

    private fun wsTransport(session: WebSocketSession): CentralToWorkerTransport = object : CentralToWorkerTransport {
        private val sendMutex = Mutex()
        override suspend fun send(frame: WorkerFrame): Boolean = runCatching {
            val payload = wsJson.encodeToString(WorkerFrame.serializer(), frame)
            sendMutex.withLock { session.send(Frame.Text(payload)) }
            true
        }.onFailure {
            logger.warning("Failed sending WS frame: ${it.message}")
        }.getOrDefault(false)

        override suspend fun close(reason: CloseReason) {
            val closedGracefully = withTimeoutOrNull(3_000L) {
                runCatching { session.close(reason) }.isSuccess
            } == true
            if (!closedGracefully) {
                runCatching { session.cancel() }
            }
        }
    }

    private fun localTransport(handler: suspend (WorkerFrame) -> Unit): CentralToWorkerTransport =
        object : CentralToWorkerTransport {
            override suspend fun send(frame: WorkerFrame): Boolean = runCatching {
                handler(frame)
                true
            }.onFailure {
                logger.warning("Failed dispatching frame to built-in central executor: ${it.message}")
            }.getOrDefault(false)
        }

    private fun applyRuntimeSnapshot(live: LiveWorker, snap: RuntimeEnvSnapshot, preserveRecentPreparing: Boolean = false): Boolean {
        val nowMs = System.currentTimeMillis()
        val nextReady = snap.readyEnvs.take(256).toSet()
        val rawFailed = snap.failedEnvs.entries.take(256).associate { it.key to it.value }
        val nextPrep = snap.preparingEnvs.take(256).toMutableSet()
        if (preserveRecentPreparing) {
            live.preparingMarkedAtMs.entries.removeIf { (envHash, markedAt) ->
                envHash in nextReady || (nowMs - markedAt) > 15_000L
            }
            nextPrep.addAll(live.preparingMarkedAtMs.keys)
        }
        val nextFailed = if (preserveRecentPreparing) {
            rawFailed.filterKeys { !live.preparingMarkedAtMs.containsKey(it) }
        } else {
            rawFailed
        }
        val nextVersions = snap.envVersions.entries.take(256).associate { it.key to it.value }

        val changed = live.readyEnvs != nextReady ||
            live.preparingEnvs != nextPrep ||
            live.failedEnvs != nextFailed ||
            nextVersions.any { (k, v) -> live.envVersions[k] != v }

        if (changed) {
            live.readyEnvs.addAll(nextReady)
            live.readyEnvs.retainAll(nextReady)
            live.preparingEnvs.addAll(nextPrep)
            live.preparingEnvs.retainAll(nextPrep)
            live.failedEnvs.putAll(nextFailed)
            live.failedEnvs.keys.retainAll(nextFailed.keys)
            live.envVersions.putAll(nextVersions)
        }
        return changed
    }

    suspend fun register(
        record: WorkerNodeRecord,
        session: WebSocketSession,
        env: RuntimeEnvSnapshot,
        runningJobIds: List<String>,
        pendingResultJobIds: List<String>,
    ): LiveWorker {
        val uniqueRunningIds = runningJobIds.toSet()
        val live = LiveWorker(
            record = record,
            transport = wsTransport(session),
            lastHeartbeatAt = Clock.System.now(),
            reportedBusySlotsCount = uniqueRunningIds.size,
        )
        val nowMs = System.currentTimeMillis()
        for (jid in uniqueRunningIds) {
            live.trackedJobs[jid] = TrackedJob(nowMs, running = true)
        }
        val graceDeadlineMs = nowMs + 30_000L
        for (jid in pendingResultJobIds) {
            if (!live.trackedJobs.containsKey(jid)) {
                live.pendingResultDeadlines[jid] = graceDeadlineMs
            }
        }
        applyRuntimeSnapshot(live, env)
        val previous = byId.put(record.id, live)
        if (previous != null && previous !== live) {
            previous.transport.close(CloseReason(4001, "Replaced by newer connection"))
        }
        logger.info("Worker connected: ${record.nodeName} (${record.id}), slots=${record.configuredSlots}, readyEnvs=${env.readyEnvs.size}, diag=${record.allowDiagnostic}, accept=${record.allowAcceptance}")
        return live
    }

    fun registerLocal(
        record: WorkerNodeRecord,
        localHandler: suspend (WorkerFrame) -> Unit,
        env: RuntimeEnvSnapshot,
    ): LiveWorker {
        val live = LiveWorker(
            record = record,
            transport = localTransport(localHandler),
            lastHeartbeatAt = Clock.System.now(),
        )
        applyRuntimeSnapshot(live, env)
        byId[record.id] = live
        logger.info("Built-in central executor registered: ${record.nodeName} (${record.id}), enabled=${record.enabled}, slots=${record.configuredSlots}, readyEnvs=${env.readyEnvs.size}, diag=${record.allowDiagnostic}, accept=${record.allowAcceptance}, preferRemote=${record.preferRemoteForDiagnostic}")
        return live
    }

    fun unregisterLocal(nodeId: WorkerNodeId) {
        val existing = byId[nodeId]
        if (existing != null && existing.isBuiltinCentral && byId.remove(nodeId, existing)) {
            logger.info("Built-in central executor unregistered: ${existing.record.nodeName} ($nodeId)")
        }
    }

    fun unregister(nodeId: WorkerNodeId, live: LiveWorker? = null): Boolean {
        val removed = if (live != null) byId.remove(nodeId, live) else byId.remove(nodeId) != null
        if (removed) {
            logger.info("Worker disconnected: ${live?.record?.nodeName ?: nodeId.value} ($nodeId)")
        }
        return removed
    }

    suspend fun disconnectByOwner(ownerUserId: UserId, reason: String): List<WorkerNodeId> {
        val targets = byId.values.filter { !it.isBuiltinCentral && it.record.ownerUserId == ownerUserId }
        val disconnected = mutableListOf<WorkerNodeId>()
        for (live in targets) {
            if (byId.remove(live.record.id, live)) {
                disconnected.add(live.record.id)
                logger.info("Disconnecting worker ${live.record.nodeName} (${live.record.id}) for owner ${ownerUserId.value}: $reason")
                live.transport.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, reason))
            }
        }
        return disconnected
    }

    fun getLive(nodeId: WorkerNodeId): LiveWorker? = byId[nodeId]

    fun listLive(): List<LiveWorker> = byId.values.toList()

    fun listOnlineEnabledWorkers(nowSec: Long = Clock.System.now().epochSeconds): List<LiveWorker> =
        byId.values.filter { it.enabled && isOnline(it.record, it, nowSec) }

    fun getJobNodeId(jobId: String): WorkerNodeId? =
        byId.values.firstOrNull { it.trackedJobs.containsKey(jobId) }?.record?.id

    fun findOnlineByOwnerAndName(ownerUserId: UserId, nodeName: String): LiveWorker? {
        val nowSec = Clock.System.now().epochSeconds
        return byId.values.firstOrNull { live ->
            !live.isBuiltinCentral &&
                live.record.ownerUserId == ownerUserId &&
                live.record.nodeName == nodeName &&
                isOnline(live.record, live, nowSec)
        }
    }

    fun hasOnlineReadyWorker(runtimeEnvHash: String, requireAcceptance: Boolean): Boolean =
        listOnlineEnabledWorkers().any { live ->
            live.hasReadyEnv(runtimeEnvHash) &&
                if (requireAcceptance) live.allowAcceptance else live.allowDiagnostic
        }

    /**
     * Updates in-memory live worker heartbeat state.
     * Returns `true` iff the reported runtime environment sets actually changed (so callers only persist to DB on diff).
     */
    fun updateHeartbeat(nodeId: WorkerNodeId, hb: WorkerFrame.WorkerHeartbeat): Boolean {
        val live = byId[nodeId] ?: return false
        val nowMs = System.currentTimeMillis()
        live.lastHeartbeatAt = Clock.System.now()
        val runningSet = hb.runningJobIds.toSet()
        live.reportedBusySlotsCount = runningSet.size
        for (jid in runningSet) {
            live.trackedJobs.compute(jid) { _, existing ->
                existing?.copy(running = true) ?: TrackedJob(nowMs, running = true)
            }
        }
        live.trackedJobs.entries.removeIf { (jid, tj) ->
            jid !in runningSet && (tj.cancelling || (nowMs - tj.dispatchedAtMs) > 30_000L)
        }
        live.pendingResultDeadlines.entries.removeIf { (_, deadlineMs) -> nowMs > deadlineMs }
        live.lastMetrics = hb.metrics
        return applyRuntimeSnapshot(live, hb.runtimeSnapshot(), preserveRecentPreparing = true)
    }

    fun markRuntimePreparing(nodeId: WorkerNodeId, envHash: String, leanToolchain: String) {
        val live = byId[nodeId] ?: return
        live.preparingEnvs.add(envHash)
        live.preparingMarkedAtMs[envHash] = System.currentTimeMillis()
        live.failedEnvs.remove(envHash)
        if (leanToolchain.isNotBlank()) live.envVersions[envHash] = leanToolchain
    }

    fun clearRuntimePreparing(nodeId: WorkerNodeId, envHash: String) {
        val live = byId[nodeId] ?: return
        live.preparingEnvs.remove(envHash)
        live.preparingMarkedAtMs.remove(envHash)
    }

    fun markRuntimeReady(nodeId: WorkerNodeId, envHash: String, leanToolchain: String) {
        val live = byId[nodeId] ?: return
        live.preparingEnvs.remove(envHash)
        live.preparingMarkedAtMs.remove(envHash)
        live.failedEnvs.remove(envHash)
        live.readyEnvs.add(envHash)
        if (leanToolchain.isNotBlank()) live.envVersions[envHash] = leanToolchain
    }

    fun markRuntimeFailed(nodeId: WorkerNodeId, envHash: String, leanToolchain: String, reason: String) {
        val live = byId[nodeId] ?: return
        live.preparingEnvs.remove(envHash)
        live.preparingMarkedAtMs.remove(envHash)
        live.failedEnvs[envHash] = reason
        if (leanToolchain.isNotBlank()) live.envVersions[envHash] = leanToolchain
    }

    fun markJobDispatched(nodeId: WorkerNodeId, jobId: String) {
        val live = byId[nodeId] ?: return
        val now = System.currentTimeMillis()
        live.trackedJobs.putIfAbsent(jobId, TrackedJob(now))
        live.lastAssignedAtMs = now
    }

    fun markJobAccepted(nodeId: WorkerNodeId, jobId: String) {
        val live = byId[nodeId] ?: return
        live.trackedJobs.compute(jobId) { _, existing ->
            TrackedJob(existing?.dispatchedAtMs ?: System.currentTimeMillis(), running = true)
        }
    }

    fun markJobFinished(nodeId: WorkerNodeId, jobId: String) {
        val live = byId[nodeId] ?: return
        live.trackedJobs.remove(jobId)
        live.pendingResultDeadlines.remove(jobId)
        live.reportedBusySlotsCount = minOf(live.reportedBusySlotsCount, live.trackedJobs.values.count { it.running })
    }

    suspend fun pushConfigUpdate(record: WorkerNodeRecord) {
        val live = byId[record.id] ?: return
        live.record = record
        sendFrame(
            record.id,
            WorkerFrame.CentralConfigUpdate(
                enabled = record.enabled,
                configuredSlots = record.configuredSlots,
                allowDiagnostic = record.allowDiagnostic,
                allowAcceptance = record.allowAcceptance,
            )
        )
    }

    suspend fun sendFrame(nodeId: WorkerNodeId, frame: WorkerFrame): Boolean {
        val live = byId[nodeId] ?: return false
        return live.transport.send(frame)
    }

    suspend fun cancelJob(nodeId: WorkerNodeId, jobId: String) {
        val live = byId[nodeId]
        if (live != null) {
            live.trackedJobs.computeIfPresent(jobId) { _, existing -> existing.copy(cancelling = true) }
        }
        for (listener in cancelListeners) {
            runCatching { listener(nodeId, jobId) }
        }
        val sent = sendFrame(nodeId, WorkerFrame.CentralJobCancel(jobId))
        if (!sent) {
            markJobFinished(nodeId, jobId)
        }
    }
}
