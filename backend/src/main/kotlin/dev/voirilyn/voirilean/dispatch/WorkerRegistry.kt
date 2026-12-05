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
        val readyLocks: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val preparingLocks: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val failedLocks: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
        val lockVersions: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
        @Volatile var lastHeartbeatAt: Instant,
        @Volatile var busySlots: Set<Int> = emptySet(),
        @Volatile var runningJobIds: Set<String> = emptySet(),
        val inFlightJobs: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val jobToSlot: MutableMap<String, Int> = ConcurrentHashMap(),
        val stateLock: Any = Any(),
        @Volatile var lastMetrics: WorkerFrame.TelemetryMetrics? = null,
    ) {
        val occupiedSlotsCount: Int get() = synchronized(stateLock) { maxOf(busySlots.size, inFlightJobs.size) }
        val freeSlotsCount: Int get() = (configuredSlots - occupiedSlotsCount).coerceAtLeast(0)
        fun hasReadyLock(lockSha: String): Boolean = lockSha in readyLocks
    }

    private val byId = ConcurrentHashMap<WorkerNodeId, LiveWorker>()

    suspend fun register(
        record: WorkerNodeRecord,
        session: WebSocketSession,
        readyLocks: List<String>,
        preparingLocks: List<String>,
        failedLocks: Map<String, String>,
        lockVersions: Map<String, String>,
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
        for (rj in runningJobs) {
            live.inFlightJobs.add(rj.jobId)
            live.jobToSlot[rj.jobId] = rj.slotIndex
        }
        live.readyLocks.addAll(readyLocks.take(256))
        live.preparingLocks.addAll(preparingLocks.take(256))
        live.failedLocks.putAll(failedLocks.entries.take(256).associate { it.key to it.value })
        live.lockVersions.putAll(lockVersions.entries.take(256).associate { it.key to it.value })
        val previous = byId.put(record.id, live)
        if (previous != null && previous.session != null && previous.session !== session) {
            runCatching {
                previous.session.close(CloseReason(4001, "Replaced by newer connection"))
            }
        }
        logger.info("Worker connected: ${record.nodeName} (${record.id}), slots=${record.configuredSlots}, readyLocks=${readyLocks.size}, diag=${record.allowDiagnostic}, accept=${record.allowAcceptance}")
        return live
    }

    fun registerLocal(
        record: WorkerNodeRecord,
        localHandler: suspend (WorkerFrame) -> Unit,
        readyLocks: List<String>,
        preparingLocks: List<String>,
        failedLocks: Map<String, String>,
        lockVersions: Map<String, String>,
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
        live.readyLocks.addAll(readyLocks)
        live.preparingLocks.addAll(preparingLocks)
        live.failedLocks.putAll(failedLocks)
        live.lockVersions.putAll(lockVersions)
        byId[record.id] = live
        logger.info("Built-in central executor registered: ${record.nodeName} (${record.id}), enabled=${record.enabled}, slots=${record.configuredSlots}, readyLocks=${readyLocks.size}, diag=${record.allowDiagnostic}, accept=${record.allowAcceptance}, preferRemote=${record.preferRemoteForDiagnostic}")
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

    fun getLive(nodeId: WorkerNodeId): LiveWorker? = byId[nodeId]

    fun listLive(): List<LiveWorker> = byId.values.toList()

    fun hasOnlineReadyWorker(runtimeLockSha256: String, requireAcceptance: Boolean): Boolean {
        val nowSec = Clock.System.now().epochSeconds
        return byId.values.any { live ->
            live.enabled &&
                (nowSec - live.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds &&
                live.hasReadyLock(runtimeLockSha256) &&
                if (requireAcceptance) live.allowAcceptance else live.allowDiagnostic
        }
    }

    fun updateHeartbeat(nodeId: WorkerNodeId, hb: WorkerFrame.WorkerHeartbeat) {
        val live = byId[nodeId] ?: return
        live.lastHeartbeatAt = Clock.System.now()
        synchronized(live.stateLock) {
            live.busySlots = hb.busySlots.toSet()
            live.runningJobIds = hb.runningJobIds.toSet()
        }
        live.lastMetrics = hb.metrics
        val nextReady = hb.readyLocks.take(256).toSet()
        live.readyLocks.addAll(nextReady)
        live.readyLocks.retainAll(nextReady)
        val nextPrep = hb.preparingLocks.take(256).toSet()
        live.preparingLocks.addAll(nextPrep)
        live.preparingLocks.retainAll(nextPrep)
        val nextFailed = hb.failedLocks.entries.take(256).associate { it.key to it.value }
        live.failedLocks.putAll(nextFailed)
        live.failedLocks.keys.retainAll(nextFailed.keys)
        live.lockVersions.putAll(hb.lockVersions.entries.take(256).associate { it.key to it.value })
    }

    fun markRuntimePreparing(nodeId: WorkerNodeId, lockSha: String, leanToolchain: String) {
        val live = byId[nodeId] ?: return
        live.preparingLocks.add(lockSha)
        live.failedLocks.remove(lockSha)
        if (leanToolchain.isNotBlank()) live.lockVersions[lockSha] = leanToolchain
    }

    fun markRuntimeReady(nodeId: WorkerNodeId, lockSha: String, leanToolchain: String) {
        val live = byId[nodeId] ?: return
        live.preparingLocks.remove(lockSha)
        live.failedLocks.remove(lockSha)
        live.readyLocks.add(lockSha)
        if (leanToolchain.isNotBlank()) live.lockVersions[lockSha] = leanToolchain
    }

    fun markRuntimeFailed(nodeId: WorkerNodeId, lockSha: String, leanToolchain: String, reason: String) {
        val live = byId[nodeId] ?: return
        live.preparingLocks.remove(lockSha)
        live.failedLocks[lockSha] = reason
        if (leanToolchain.isNotBlank()) live.lockVersions[lockSha] = leanToolchain
    }

    fun markJobDispatched(nodeId: WorkerNodeId, jobId: String) {
        val live = byId[nodeId] ?: return
        synchronized(live.stateLock) {
            live.inFlightJobs.add(jobId)
        }
    }

    fun markJobAccepted(nodeId: WorkerNodeId, jobId: String, slotIndex: Int) {
        val live = byId[nodeId] ?: return
        synchronized(live.stateLock) {
            live.inFlightJobs.add(jobId)
            live.jobToSlot[jobId] = slotIndex
            live.busySlots = live.busySlots + slotIndex
            live.runningJobIds = live.runningJobIds + jobId
        }
    }

    fun markJobFinished(nodeId: WorkerNodeId, jobId: String) {
        val live = byId[nodeId] ?: return
        synchronized(live.stateLock) {
            live.inFlightJobs.remove(jobId)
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
