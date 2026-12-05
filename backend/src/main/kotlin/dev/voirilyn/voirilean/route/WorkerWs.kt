package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.dataClass.WorkerNodeRecord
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
import kotlinx.datetime.Clock

private val nodeNameRegex = Regex("^[A-Za-z0-9_.-]{1,64}$")

fun Route.workerWsRoutes() {
    val logger = VoirileanLogger.getLogger("WorkerWs")
    val users = getKoin().get<Users>()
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
        var record: WorkerNodeRecord = workerNodes.upsertOnHello(owner.id, nodeNameHeader, hello, remoteIp)
        val live = workerRegistry.register(record, this, hello.runtimeSnapshot(), hello.runningJobs)
        snapshotService.notifyWorkersChanged()
        jobDispatcher.wake()

        val requiredSpecs = jobDispatcher.collectActiveRuntimeSpecs()
        workerRegistry.sendFrame(
            record.id,
            WorkerFrame.CentralWelcome(
                ts = Clock.System.now(),
                nodeId = record.id.value,
                requiredEnvs = requiredSpecs,
                enabled = record.enabled,
                configuredSlots = record.configuredSlots,
                allowDiagnostic = record.allowDiagnostic,
                allowAcceptance = record.allowAcceptance,
                heartbeatIntervalSeconds = 15L,
            )
        )

        try {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                val msg = runCatching { wsJson.decodeFromString(WorkerFrame.serializer(), frame.readText()) }.getOrNull()
                if (msg == null) {
                    logger.warning("Failed decoding frame from ${record.nodeName}")
                    continue
                }
                runCatching {
                    when (msg) {
                        is WorkerFrame.WorkerHeartbeat -> {
                            val envsChanged = workerRegistry.updateHeartbeat(record.id, msg)
                            telemetryStore.recordWorkerHeartbeat(record.id, msg.metrics)
                            if (envsChanged) {
                                workerNodes.updateRuntimeReport(record.id, msg.readyEnvs, msg.preparingEnvs, msg.failedEnvs, msg.envVersions)
                                snapshotService.notifyWorkersChanged()
                                jobDispatcher.wake()
                            }
                        }
                        is WorkerFrame.WorkerJobResult -> {
                            record = workerNodes.findById(record.id) ?: record
                            jobDispatcher.onWorkerFrame(record, msg)
                        }
                        else -> jobDispatcher.onWorkerFrame(record, msg)
                    }
                }.onFailure { err ->
                    logger.warning("Error handling frame ${msg.javaClass.simpleName} from ${record.nodeName}: ${err.message}", err)
                }
            }
        } finally {
            workerRegistry.unregister(record.id, live)
            snapshotService.notifyWorkersChanged()
            if (workerRegistry.getLive(record.id) == null) {
                runCatching {
                    jobDispatcher.handleWorkerDisconnected(record.id, "Worker WebSocket disconnected")
                }.onFailure { err ->
                    logger.warning("Failed recovering jobs after disconnect of ${record.nodeName}: ${err.message}", err)
                }
            }
        }
    }
}
