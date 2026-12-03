package dev.voirilyn.voirilean.dispatch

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
        val session: WebSocketSession,
        val sendMutex: Mutex = Mutex(),
        @Volatile var configuredSlots: Int,
        @Volatile var enabled: Boolean,
        @Volatile var allowDiagnostic: Boolean,
        @Volatile var allowAcceptance: Boolean,
        @Volatile var runtimeMatched: Boolean,
        @Volatile var lastHeartbeatAt: Instant,
        @Volatile var busySlots: Set<Int> = emptySet(),
        @Volatile var runningJobIds: Set<String> = emptySet(),
        val inFlightJobs: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val jobToSlot: MutableMap<String, Int> = ConcurrentHashMap(),
        @Volatile var lastMetrics: WorkerFrame.TelemetryMetrics? = null,
    ) {
        val occupiedSlotsCount: Int get() = maxOf(busySlots.size, inFlightJobs.size)
        val freeSlotsCount: Int get() = (configuredSlots - occupiedSlotsCount).coerceAtLeast(0)
    }

    private val byId = ConcurrentHashMap<WorkerNodeId, LiveWorker>()

    suspend fun register(
        record: WorkerNodeRecord,
        session: WebSocketSession,
        runtimeMatched: Boolean,
        runningJobs: List<WorkerFrame.RunningJobBrief>,
    ): LiveWorker {
        val previous = byId[record.id]
        if (previous != null && previous.session !== session) {
            runCatching {
                previous.session.close(CloseReason(4001, "Replaced by newer connection"))
            }
        }
        val live = LiveWorker(
            record = record,
            session = session,
            configuredSlots = record.configuredSlots,
            enabled = record.enabled,
            allowDiagnostic = record.allowDiagnostic,
            allowAcceptance = record.allowAcceptance,
            runtimeMatched = runtimeMatched,
            lastHeartbeatAt = Clock.System.now(),
            busySlots = runningJobs.map { it.slotIndex }.toSet(),
            runningJobIds = runningJobs.map { it.jobId }.toSet(),
        )
        byId[record.id] = live
        logger.info("Worker connected: ${record.nodeName} (${record.id}), slots=${record.configuredSlots}, diag=${record.allowDiagnostic}, accept=${record.allowAcceptance}")
        return live
    }

    fun unregister(nodeId: WorkerNodeId, session: WebSocketSession) {
        val existing = byId[nodeId]
        if (existing != null && existing.session === session) {
            byId.remove(nodeId)
            logger.info("Worker disconnected: ${existing.record.nodeName} ($nodeId)")
        }
    }

    fun getLive(nodeId: WorkerNodeId): LiveWorker? = byId[nodeId]

    fun listLive(): List<LiveWorker> = byId.values.toList()

    fun updateHeartbeat(nodeId: WorkerNodeId, hb: WorkerFrame.WorkerHeartbeat) {
        val live = byId[nodeId] ?: return
        live.lastHeartbeatAt = Clock.System.now()
        live.busySlots = hb.busySlots.toSet()
        live.runningJobIds = hb.runningJobIds.toSet()
        live.lastMetrics = hb.metrics
    }

    fun markJobDispatched(nodeId: WorkerNodeId, jobId: String) {
        val live = byId[nodeId] ?: return
        live.inFlightJobs.add(jobId)
    }

    fun markJobAccepted(nodeId: WorkerNodeId, jobId: String, slotIndex: Int) {
        val live = byId[nodeId] ?: return
        live.inFlightJobs.add(jobId)
        live.jobToSlot[jobId] = slotIndex
        live.busySlots = live.busySlots + slotIndex
        live.runningJobIds = live.runningJobIds + jobId
    }

    fun markJobFinished(nodeId: WorkerNodeId, jobId: String) {
        val live = byId[nodeId] ?: return
        live.inFlightJobs.remove(jobId)
        val slot = live.jobToSlot.remove(jobId)
        if (slot != null) {
            live.busySlots = live.busySlots - slot
        }
        live.runningJobIds = live.runningJobIds - jobId
    }

    suspend fun pushConfigUpdate(record: WorkerNodeRecord) {
        val live = byId[record.id] ?: return
        live.configuredSlots = record.configuredSlots
        live.enabled = record.enabled
        live.allowDiagnostic = record.allowDiagnostic
        live.allowAcceptance = record.allowAcceptance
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
        return runCatching {
            val payload = wsJson.encodeToString(WorkerFrame.serializer(), frame)
            live.sendMutex.withLock {
                live.session.send(Frame.Text(payload))
            }
            true
        }.onFailure {
            logger.warning("Failed sending frame to worker $nodeId: ${it.message}")
        }.getOrDefault(false)
    }

    suspend fun sendBinary(nodeId: WorkerNodeId, bytes: ByteArray): Boolean {
        val live = byId[nodeId] ?: return false
        return runCatching {
            live.sendMutex.withLock {
                live.session.send(Frame.Binary(true, bytes))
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
