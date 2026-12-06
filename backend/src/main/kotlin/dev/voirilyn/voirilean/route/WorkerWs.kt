package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.JobId
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.database.Jobs
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.TelemetryStore
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.http.*
import io.ktor.server.plugins.origin
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*

private val nodeNameRegex = Regex("^[A-Za-z0-9_.-]{1,64}$")

fun Route.workerWsRoutes() {
    val logger = VoirileanLogger.getLogger("WorkerWs")
    val users = getKoin().get<Users>()
    val jobs = getKoin().get<Jobs>()
    val workerNodes = getKoin().get<WorkerNodes>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val telemetryStore = getKoin().get<TelemetryStore>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val sourceStore = getKoin().get<SourceStore>()
    val snapshotService = getKoin().get<PanelSnapshotService>()

    /** Authorized HTTP Blob Pull for remote workers (replaces WS binary chunk streaming). */
    get("/api/worker/jobs/{jobId}/blobs/{sha256}") {
        val uuidHeader = call.request.headers["X-User-UUID"]?.trim()
        val nodeNameHeader = call.request.headers["X-Node-Name"]?.trim()
        val jobId = call.parameters["jobId"]?.trim()
        val sha = call.parameters["sha256"]?.trim()?.lowercase()
        if (uuidHeader.isNullOrBlank() || nodeNameHeader.isNullOrBlank() || jobId.isNullOrBlank() || sha.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest)
            return@get
        }
        val owner = users.findByWorkUuid(uuidHeader)
        if (owner == null || owner.disabled) {
            call.respond(HttpStatusCode.Unauthorized)
            return@get
        }
        val live = workerRegistry.findOnlineByOwnerAndName(owner.id, nodeNameHeader)
        if (live == null || !jobDispatcher.isBlobAllowedForWorker(jobId, live.record.id, sha)) {
            call.respond(HttpStatusCode.Forbidden)
            return@get
        }
        val bytes = runCatching { sourceStore.readObjectBytes(sha) }.getOrNull()
        if (bytes == null) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }
        call.respondBytes(bytes, ContentType.Application.OctetStream)
    }

    webSocket("/ws/worker") {
        val uuidHeader = call.request.headers["X-User-UUID"]?.trim()
        val nodeNameHeader = call.request.headers["X-Node-Name"]?.trim()
        if (uuidHeader.isNullOrBlank() || nodeNameHeader.isNullOrBlank() || !nodeNameRegex.matches(nodeNameHeader)) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Missing or invalid X-User-UUID / X-Node-Name"))
            return@webSocket
        }
        val owner = users.findByWorkUuid(uuidHeader)
        if (owner == null || owner.disabled) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Invalid or disabled X-User-UUID"))
            return@webSocket
        }

        val firstFrame = incoming.receiveCatching().getOrNull() as? Frame.Text
        if (firstFrame == null) {
            close(CloseReason(CloseReason.Codes.PROTOCOL_ERROR, "Expected worker.hello"))
            return@webSocket
        }
        val hello = runCatching {
            wsJson.decodeFromString(WorkerFrame.serializer(), firstFrame.readText()) as? WorkerFrame.WorkerHello
        }.getOrNull()
        if (hello == null || hello.nodeName != nodeNameHeader || hello.protocolVersion < 1) {
            close(CloseReason(CloseReason.Codes.PROTOCOL_ERROR, "Invalid worker.hello frame or unsupported protocolVersion"))
            return@webSocket
        }

        val remoteIp = call.request.origin.remoteHost
        val record = workerNodes.upsertOnHello(owner.id, nodeNameHeader, hello, remoteIp)
        val live = workerRegistry.register(record, this, hello.runtimeSnapshot(), hello.runningJobs)
        snapshotService.notifyWorkersChanged()

        val reportedRunningIds = hello.runningJobs.mapTo(hashSetOf()) { it.jobId }
        // Reconcile DB jobs still marked DISPATCHING/RUNNING on this node that the restarted worker no longer runs.
        jobDispatcher.reconcileReconnectedWorker(record.id, reportedRunningIds)

        // Cancel any orphaned jobs still running on the reconnecting worker that Central no longer assigns to it.
        for (rj in hello.runningJobs) {
            val summary = jobs.findSummaryById(JobId(rj.jobId))
            if (summary == null || summary.state.isTerminal() || summary.workerNodeId != record.id) {
                workerRegistry.cancelJob(record.id, rj.jobId)
            }
        }

        val diskFree = hello.hardware.diskFreeBytes
        val diskOk = (diskFree <= 0L && hello.hardware.diskTotalBytes <= 0L) ||
            (diskFree > 0L && diskFree >= runtimeConfig.minFreeDiskBytesForProvision) ||
            (diskFree == 0L && hello.hardware.diskTotalBytes > 0L && hello.hardware.diskTotalBytes >= runtimeConfig.minFreeDiskBytesForProvision)
        val requiredSpecs = if (runtimeConfig.autoProvision && live.enabled && diskOk) {
            jobDispatcher.collectActiveRuntimeSpecs().filter { spec ->
                spec.runtimeEnvHash !in live.readyEnvs &&
                    spec.runtimeEnvHash !in live.preparingEnvs &&
                    !live.failedEnvs.containsKey(spec.runtimeEnvHash)
            }.onEach { spec ->
                workerRegistry.markRuntimePreparing(record.id, spec.runtimeEnvHash, spec.leanToolchain)
            }
        } else {
            emptyList()
        }
        val welcomeSent = workerRegistry.sendFrame(
            record.id,
            WorkerFrame.CentralWelcome(
                nodeId = record.id.value,
                requiredEnvs = requiredSpecs,
                enabled = live.enabled,
                configuredSlots = live.configuredSlots,
                allowDiagnostic = live.allowDiagnostic,
                allowAcceptance = live.allowAcceptance,
                heartbeatIntervalSeconds = 15L,
            )
        )
        if (!welcomeSent) {
            for (spec in requiredSpecs) live.preparingEnvs.remove(spec.runtimeEnvHash)
        } else {
            jobDispatcher.wake()
        }

        try {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                val msg = runCatching { wsJson.decodeFromString(WorkerFrame.serializer(), frame.readText()) }.getOrNull()
                if (msg == null) {
                    logger.warning("Failed decoding frame from ${live.record.nodeName}")
                    continue
                }
                runCatching {
                    when (msg) {
                        is WorkerFrame.WorkerHeartbeat -> {
                            val envsChanged = workerRegistry.updateHeartbeat(record.id, msg)
                            telemetryStore.recordWorkerHeartbeat(record.id, msg.metrics)
                            if (envsChanged) {
                                workerNodes.updateRuntimeReport(record.id, msg.readyEnvs, msg.failedEnvs, msg.envVersions)
                                snapshotService.notifyWorkersChanged()
                                jobDispatcher.wake()
                            }
                        }
                        else -> jobDispatcher.onWorkerFrame(live.record, msg)
                    }
                }.onFailure { err ->
                    logger.warning("Error handling frame ${msg.javaClass.simpleName} from ${live.record.nodeName}: ${err.message}", err)
                }
            }
        } finally {
            val removed = workerRegistry.unregister(record.id, live)
            if (removed) {
                runCatching { workerNodes.markDisconnected(record.id, live.lastHeartbeatAt) }
                snapshotService.notifyWorkersChanged()
                if (workerRegistry.getLive(record.id) == null) {
                    runCatching {
                        jobDispatcher.handleWorkerDisconnected(record.id, "Worker WebSocket disconnected")
                    }.onFailure { err ->
                        logger.warning("Failed recovering jobs after disconnect of ${live.record.nodeName}: ${err.message}", err)
                    }
                }
            }
        }
    }
}
