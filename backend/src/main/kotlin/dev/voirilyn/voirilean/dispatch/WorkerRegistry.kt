package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import io.ktor.websocket.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import java.util.concurrent.ConcurrentHashMap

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

    data class LiveWorker(
        val record: WorkerNodeRecord,
        val session: WebSocketSession? = null,
        val localHandler: (suspend (WorkerFrame) -> Unit)? = null,
        val isBuiltinCentral: Boolean = record.isBuiltinCentral,
        val sendMutex: Mutex = Mutex(),
        @Volatile var configuredSlots: Int,
        @Volatile var enabled: Boolean,
        @Volatile var allowDiagnostic: Boolean,
        @Volatile var allowAcceptance: Boolean,
        @Volatile var preferRemoteForDiagnostic: Boolean = record.preferRemoteForDiagnostic,
        val readyEnvs: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val preparingEnvs: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val failedEnvs: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
        val envVersions: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
        @Volatile var lastHeartbeatAt: Instant,
        @Volatile var busySlots: Set<Int> = emptySet(),
        @Volatile var runningJobIds: Set<String> = emptySet(),
        val inFlightJobs: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val inFlightSince: ConcurrentHashMap<String, Long> = ConcurrentHashMap(),
        val jobToSlot: MutableMap<String, Int> = ConcurrentHashMap(),
        val stateLock: Any = Any(),
        @Volatile var lastMetrics: WorkerFrame.TelemetryMetrics? = null,
    ) {
        val occupiedSlotsCount: Int get() = synchronized(stateLock) { maxOf(busySlots.size, inFlightJobs.size) }
        val freeSlotsCount: Int get() = (configuredSlots - occupiedSlotsCount).coerceAtLeast(0)
        fun hasReadyEnv(envHash: String): Boolean = envHash in readyEnvs
    }

    private val byId = ConcurrentHashMap<WorkerNodeId, LiveWorker>()

    suspend fun register(
        record: WorkerNodeRecord,
        session: WebSocketSession,
        readyEnvs: List<String>,
        preparingEnvs: List<String>,
        failedEnvs: Map<String, String>,
        envVersions: Map<String, String>,
        runningJobs: List<WorkerFrame.RunningJobBrief>,
    ): LiveWorker {
        val live = LiveWorker(
            record = record,
            session = session,
            localHandler = null,
            isBuiltinCentral = record.isBuiltinCentral,
            configuredSlots = record.configuredSlots,
            enabled = record.enabled,
            allowDiagnostic = record.allowDiagnostic,
            allowAcceptance = record.allowAcceptance,
            preferRemoteForDiagnostic = record.preferRemoteForDiagnostic,
            lastHeartbeatAt = Clock.System.now(),
            busySlots = runningJobs.map { it.slotIndex }.toSet(),
            runningJobIds = runningJobs.map { it.jobId }.toSet(),
        )
        val nowMs = System.currentTimeMillis()
        for (rj in runningJobs) {
            live.inFlightJobs.add(rj.jobId)
            live.inFlightSince[rj.jobId] = nowMs
            live.jobToSlot[rj.jobId] = rj.slotIndex
        }
        live.readyEnvs.addAll(readyEnvs.take(256))
        live.preparingEnvs.addAll(preparingEnvs.take(256))
        live.failedEnvs.putAll(failedEnvs.entries.take(256).associate { it.key to it.value })
        live.envVersions.putAll(envVersions.entries.take(256).associate { it.key to it.value })
        val previous = byId.put(record.id, live)
        if (previous != null && previous.session != null && previous.session !== session) {
            runCatching {
                previous.session.close(CloseReason(4001, "Replaced by newer connection"))
            }
        }
        logger.info("Worker connected: ${record.nodeName} (${record.id}), slots=${record.configuredSlots}, readyEnvs=${readyEnvs.size}, diag=${record.allowDiagnostic}, accept=${record.allowAcceptance}")
        return live
    }

    fun registerLocal(
        record: WorkerNodeRecord,
        localHandler: suspend (WorkerFrame) -> Unit,
        readyEnvs: List<String>,
        preparingEnvs: List<String>,
        failedEnvs: Map<String, String>,
        envVersions: Map<String, String>,
    ): LiveWorker {
        val live = LiveWorker(
            record = record,
            session = null,
            localHandler = localHandler,
            isBuiltinCentral = true,
            configuredSlots = record.configuredSlots,
            enabled = record.enabled,
            allowDiagnostic = record.allowDiagnostic,
            allowAcceptance = record.allowAcceptance,
            preferRemoteForDiagnostic = record.preferRemoteForDiagnostic,
            lastHeartbeatAt = Clock.System.now(),
        )
        live.readyEnvs.addAll(readyEnvs)
        live.preparingEnvs.addAll(preparingEnvs)
        live.failedEnvs.putAll(failedEnvs)
        live.envVersions.putAll(envVersions)
        byId[record.id] = live
        logger.info("Built-in central executor registered: ${record.nodeName} (${record.id}), enabled=${record.enabled}, slots=${record.configuredSlots}, readyEnvs=${readyEnvs.size}, diag=${record.allowDiagnostic}, accept=${record.allowAcceptance}, preferRemote=${record.preferRemoteForDiagnostic}")
        return live
    }

    fun unregisterLocal(nodeId: WorkerNodeId) {
        val existing = byId[nodeId]
        if (existing != null && existing.localHandler != null) {
            byId.remove(nodeId)
            logger.info("Built-in central executor unregistered: ${existing.record.nodeName} ($nodeId)")
        }
    }

    fun unregister(nodeId: WorkerNodeId, session: WebSocketSession?) {
        val existing = byId[nodeId]
        if (existing != null && session != null && existing.session === session) {
            byId.remove(nodeId)
            logger.info("Worker disconnected: ${existing.record.nodeName} ($nodeId)")
        }
    }

    suspend fun disconnectByOwner(ownerUserId: UserId, reason: String): List<WorkerNodeId> {
        val targets = byId.values.filter { !it.isBuiltinCentral && it.record.ownerUserId == ownerUserId }
        val disconnected = mutableListOf<WorkerNodeId>()
        for (live in targets) {
            if (byId.remove(live.record.id, live)) {
                disconnected.add(live.record.id)
                logger.info("Disconnecting worker ${live.record.nodeName} (${live.record.id}) for owner ${ownerUserId.value}: $reason")
                runCatching {
                    live.session?.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, reason))
                }
            }
        }
        return disconnected
    }

    fun getLive(nodeId: WorkerNodeId): LiveWorker? = byId[nodeId]

    fun listLive(): List<LiveWorker> = byId.values.toList()

    fun hasOnlineReadyWorker(runtimeEnvHash: String, requireAcceptance: Boolean): Boolean {
        val nowSec = Clock.System.now().epochSeconds
        return byId.values.any { live ->
            live.enabled &&
                (nowSec - live.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds &&
                live.hasReadyEnv(runtimeEnvHash) &&
                if (requireAcceptance) live.allowAcceptance else live.allowDiagnostic
        }
    }

    /**
     * Updates in-memory live worker heartbeat state.
     * Returns `true` iff the reported runtime environment sets actually changed (so callers only persist to DB on diff).
     */
    fun updateHeartbeat(nodeId: WorkerNodeId, hb: WorkerFrame.WorkerHeartbeat): Boolean {
        val live = byId[nodeId] ?: return false
        val nowMs = System.currentTimeMillis()
        live.lastHeartbeatAt = Clock.System.now()
        synchronized(live.stateLock) {
            live.busySlots = hb.busySlots.toSet()
            live.runningJobIds = hb.runningJobIds.toSet()
            val staleInFlight = live.inFlightJobs.filter { jid ->
                jid !in live.runningJobIds && (nowMs - (live.inFlightSince[jid] ?: 0L)) > 30_000L
            }
            for (jid in staleInFlight) {
                live.inFlightJobs.remove(jid)
                live.inFlightSince.remove(jid)
                live.jobToSlot.remove(jid)
            }
        }
        live.lastMetrics = hb.metrics
        val nextReady = hb.readyEnvs.take(256).toSet()
        val nextPrep = hb.preparingEnvs.take(256).toSet()
        val nextFailed = hb.failedEnvs.entries.take(256).associate { it.key to it.value }
        val nextVersions = hb.envVersions.entries.take(256).associate { it.key to it.value }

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

    fun markRuntimePreparing(nodeId: WorkerNodeId, envHash: String, leanToolchain: String) {
        val live = byId[nodeId] ?: return
        live.preparingEnvs.add(envHash)
        live.failedEnvs.remove(envHash)
        if (leanToolchain.isNotBlank()) live.envVersions[envHash] = leanToolchain
    }

    fun markRuntimeReady(nodeId: WorkerNodeId, envHash: String, leanToolchain: String) {
        val live = byId[nodeId] ?: return
        live.preparingEnvs.remove(envHash)
        live.failedEnvs.remove(envHash)
        live.readyEnvs.add(envHash)
        if (leanToolchain.isNotBlank()) live.envVersions[envHash] = leanToolchain
    }

    fun markRuntimeFailed(nodeId: WorkerNodeId, envHash: String, leanToolchain: String, reason: String) {
        val live = byId[nodeId] ?: return
        live.preparingEnvs.remove(envHash)
        live.failedEnvs[envHash] = reason
        if (leanToolchain.isNotBlank()) live.envVersions[envHash] = leanToolchain
    }

    fun markJobDispatched(nodeId: WorkerNodeId, jobId: String) {
        val live = byId[nodeId] ?: return
        synchronized(live.stateLock) {
            live.inFlightJobs.add(jobId)
            live.inFlightSince.putIfAbsent(jobId, System.currentTimeMillis())
        }
    }

    fun markJobAccepted(nodeId: WorkerNodeId, jobId: String, slotIndex: Int) {
        val live = byId[nodeId] ?: return
        synchronized(live.stateLock) {
            live.inFlightJobs.add(jobId)
            live.inFlightSince.putIfAbsent(jobId, System.currentTimeMillis())
            live.jobToSlot[jobId] = slotIndex
            live.busySlots = live.busySlots + slotIndex
            live.runningJobIds = live.runningJobIds + jobId
        }
    }

    fun markJobFinished(nodeId: WorkerNodeId, jobId: String) {
        val live = byId[nodeId] ?: return
        synchronized(live.stateLock) {
            live.inFlightJobs.remove(jobId)
            live.inFlightSince.remove(jobId)
            val slot = live.jobToSlot.remove(jobId)
            if (slot != null) {
                live.busySlots = live.busySlots - slot
            }
            live.runningJobIds = live.runningJobIds - jobId
        }
    }

    suspend fun pushConfigUpdate(record: WorkerNodeRecord) {
        val live = byId[record.id] ?: return
        live.configuredSlots = record.configuredSlots
        live.enabled = record.enabled
        live.allowDiagnostic = record.allowDiagnostic
        live.allowAcceptance = record.allowAcceptance
        live.preferRemoteForDiagnostic = record.preferRemoteForDiagnostic
        sendFrame(
            record.id,
            WorkerFrame.CentralConfigUpdate(
                ts = Clock.System.now(),
                enabled = record.enabled,
                configuredSlots = record.configuredSlots,
                allowDiagnostic = record.allowDiagnostic,
                allowAcceptance = record.allowAcceptance,
            )
        )
    }

    suspend fun sendFrame(nodeId: WorkerNodeId, frame: WorkerFrame): Boolean {
        val live = byId[nodeId] ?: return false
        live.localHandler?.let { handler ->
            return runCatching {
                handler(frame)
                true
            }.onFailure {
                logger.warning("Failed dispatching frame to built-in central executor $nodeId: ${it.message}")
            }.getOrDefault(false)
        }
        val sess = live.session ?: return false
        return runCatching {
            val payload = wsJson.encodeToString(WorkerFrame.serializer(), frame)
            live.sendMutex.withLock {
                sess.send(Frame.Text(payload))
            }
            true
        }.onFailure {
            logger.warning("Failed sending frame to worker $nodeId: ${it.message}")
        }.getOrDefault(false)
    }

    suspend fun sendBinary(nodeId: WorkerNodeId, bytes: ByteArray): Boolean {
        val live = byId[nodeId] ?: return false
        if (live.localHandler != null) return true
        val sess = live.session ?: return false
        return runCatching {
            live.sendMutex.withLock {
                sess.send(Frame.Binary(true, bytes))
            }
            true
        }.onFailure {
            logger.warning("Failed sending binary chunk to worker $nodeId: ${it.message}")
        }.getOrDefault(false)
    }

    suspend fun sendCancel(nodeId: WorkerNodeId, jobId: String, reason: String) {
        sendFrame(
            nodeId,
            WorkerFrame.CentralJobCancel(
                ts = Clock.System.now(),
                jobId = jobId,
                reason = reason,
            )
        )
    }
}
