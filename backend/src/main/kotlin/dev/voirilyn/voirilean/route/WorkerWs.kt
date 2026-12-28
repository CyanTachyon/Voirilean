package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.agent.AgentRunService
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Jobs
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.getKoin
import dev.voirilyn.voirilean.worker.ArtifactBatchCodec
import dev.voirilyn.voirilean.worker.ArtifactBlobBatchRequest
import dev.voirilyn.voirilean.worker.VerifiedArtifactStageRequest
import dev.voirilyn.voirilean.workspace.WorkerBundleService
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.origin
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

fun Route.workerWsRoutes() {
    val logger = VoirileanLogger.getLogger("WorkerWs")
    val users = getKoin().get<Users>()
    val jobs = getKoin().get<Jobs>()
    val workerNodes = getKoin().get<WorkerNodes>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val sourceStore = getKoin().get<SourceStore>()
    val snapshotService = getKoin().get<PanelSnapshotService>()
    val workerBundleService = getKoin().get<WorkerBundleService>()
    val agentRunService = getKoin().get<AgentRunService>()

    suspend fun authenticateWorkerUser(call: ApplicationCall, validateNodeName: Boolean = false): Pair<UserRecord, String>? {
        val uuidHeader = call.request.headers["X-User-UUID"]?.trim()
        val nodeNameHeader = call.request.headers["X-Node-Name"]?.trim()
        if (uuidHeader.isNullOrBlank() || nodeNameHeader.isNullOrBlank() || (validateNodeName && !NODE_NAME_REGEX.matches(nodeNameHeader))) {
            call.respond(HttpStatusCode.BadRequest)
            return null
        }
        val owner = users.findByWorkUuid(uuidHeader)
        if (owner == null || owner.disabled) {
            call.respond(HttpStatusCode.Unauthorized)
            return null
        }
        return owner to nodeNameHeader
    }

    /** Authenticated worker JAR download for automatic self-update (does not require node online). */
    get("/api/worker/jar") {
        authenticateWorkerUser(call, validateNodeName = true) ?: return@get
        val jarInfo = workerBundleService.resolveWorkerJarInfo()
        if (jarInfo == null || !jarInfo.file.isFile) { call.respond(HttpStatusCode.ServiceUnavailable); return@get }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header("X-Voirilean-Jar-Sha256", jarInfo.sha256)
        call.respondFile(jarInfo.file)
    }

    route("/api/worker/jobs/{jobId}") {
        suspend fun RoutingContext.authenticateJobWorker(requireAcceptance: Boolean = false): Pair<String, WorkerRegistry.LiveWorker>? {
            val jobId = call.parameters["jobId"]?.trim()
            if (jobId.isNullOrBlank()) { call.respond(HttpStatusCode.BadRequest); return null }
            val (owner, nodeName) = authenticateWorkerUser(call) ?: return null
            val live = workerRegistry.findOnlineByOwnerAndName(owner.id, nodeName)
            if (live == null || (requireAcceptance && !(live.trusted && live.allowAcceptance))) {
                call.respond(HttpStatusCode.Forbidden)
                return null
            }
            return jobId to live
        }

        get("/blobs/{sha256}") {
            val sha = call.parameters["sha256"]?.trim()?.lowercase()
            if (sha.isNullOrBlank()) { call.respond(HttpStatusCode.BadRequest); return@get }
            val (jobId, live) = authenticateJobWorker() ?: return@get
            if (!jobDispatcher.isBlobAllowedForWorker(jobId, live.record.id, sha)) { call.respond(HttpStatusCode.Forbidden); return@get }
            val bytes = runCatching { sourceStore.readObjectBytes(sha) }.getOrNull()
            if (bytes == null) { call.respond(HttpStatusCode.NotFound); return@get }
            call.respondBytes(bytes, ContentType.Application.OctetStream)
        }

        get("/artifacts/manifest") {
            val (jobId, live) = authenticateJobWorker() ?: return@get
            val rawDepProjectId = call.request.queryParameters["depProjectId"]?.trim()?.takeIf { it.isNotEmpty() }
            val depProjectId = if (rawDepProjectId != null) {
                rawDepProjectId.toProjectIdOrNull() ?: run { call.respond(HttpStatusCode.BadRequest); return@get }
            } else null
            val depLeanRev = call.request.queryParameters["depLeanRev"]?.trim()?.toLongOrNull()
            val manifest = jobDispatcher.getAuthorizedArtifactManifest(live.record.id, jobId, depProjectId, depLeanRev)
            if (manifest == null) { call.respond(HttpStatusCode.NotFound); return@get }
            call.respond(manifest)
        }

        post("/artifacts/blobs/batch") {
            val (jobId, live) = authenticateJobWorker() ?: return@post
            val req = runCatching { call.receive<ArtifactBlobBatchRequest>() }.getOrNull()
                ?: run { call.respond(HttpStatusCode.BadRequest); return@post }
            val blobs = jobDispatcher.readAuthorizedArtifactBlobs(live.record.id, jobId, req.sha256s)
                ?: run { call.respond(HttpStatusCode.Forbidden); return@post }
            call.respondBytes(ArtifactBatchCodec.encode(blobs), ContentType.Application.OctetStream)
        }

        post("/artifacts/blobs/missing") {
            val (jobId, live) = authenticateJobWorker(requireAcceptance = true) ?: return@post
            val req = runCatching { call.receive<ArtifactBlobBatchRequest>() }.getOrNull()
            if (req == null || req.sha256s.size > 4096) { call.respond(HttpStatusCode.BadRequest); return@post }
            jobDispatcher.filterMissingAuthorizedArtifactBlobs(live.record.id, jobId, req.sha256s).fold(
                onSuccess = { call.respond(ArtifactBlobBatchRequest(it)) },
                onFailure = {
                    logger.warning("Rejected artifact blob preflight for job $jobId from ${live.record.nodeName}: ${it.message}")
                    call.respond(HttpStatusCode.Forbidden)
                },
            )
        }

        post("/artifacts/blobs") {
            val (jobId, live) = authenticateJobWorker(requireAcceptance = true) ?: return@post
            val maxBytes = 70L * 1024 * 1024
            if ((call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L) > maxBytes) {
                call.respond(HttpStatusCode.PayloadTooLarge); return@post
            }
            val raw = runCatching { call.receive<ByteArray>() }.getOrNull()
            if (raw == null || raw.size.toLong() > maxBytes) { call.respond(HttpStatusCode.BadRequest); return@post }
            jobDispatcher.uploadAuthorizedArtifactBlobs(live.record.id, jobId, raw).fold(
                onSuccess = { call.respond(HttpStatusCode.OK) },
                onFailure = {
                    logger.warning("Rejected artifact blob upload for job $jobId from ${live.record.nodeName}: ${it.message}")
                    call.respond(HttpStatusCode.Forbidden)
                },
            )
        }

        post("/artifacts/stage") {
            val (jobId, live) = authenticateJobWorker(requireAcceptance = true) ?: return@post
            val req = runCatching { call.receive<VerifiedArtifactStageRequest>() }.getOrNull()
                ?: run { call.respond(HttpStatusCode.BadRequest); return@post }
            jobDispatcher.stageAuthorizedJobArtifacts(live.record.id, jobId, req).fold(
                onSuccess = { call.respond(HttpStatusCode.OK) },
                onFailure = {
                    logger.warning("Rejected artifact manifest stage for job $jobId from ${live.record.nodeName}: ${it.message}")
                    call.respond(HttpStatusCode.BadRequest)
                },
            )
        }
    }

    webSocket("/ws/worker") {
        val uuidHeader = call.request.headers["X-User-UUID"]?.trim()
        val nodeNameHeader = call.request.headers["X-Node-Name"]?.trim()
        if (uuidHeader.isNullOrBlank() || nodeNameHeader.isNullOrBlank() || !NODE_NAME_REGEX.matches(nodeNameHeader)) {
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

        val centralJar = workerBundleService.resolveWorkerJarInfo()
        if (centralJar != null && !hello.jarSha256.equals(centralJar.sha256, ignoreCase = true)) {
            workerNodes.findByOwnerAndName(owner.id, nodeNameHeader)?.let { existing ->
                jobDispatcher.reconcileReconnectedWorker(existing.id, emptySet())
            }
            logger.info("Worker $nodeNameHeader jarSha256=${hello.jarSha256?.take(12) ?: "missing"} differs from central ${centralJar.sha256.take(12)}; requesting self-update")
            send(Frame.Text(wsJson.encodeToString(WorkerFrame.serializer(), WorkerFrame.CentralUpdateRequired(centralJar.sha256, centralJar.sizeBytes))))
            close(CloseReason(CloseReason.Codes.NORMAL, "Worker JAR update required"))
            return@webSocket
        }

        val record = workerNodes.upsertOnHello(owner.id, nodeNameHeader, hello, call.request.origin.remoteHost)
        val live = workerRegistry.register(record, this, hello.runtime, hello.runningJobIds, hello.pendingResultJobIds, hello.sandbox)
        snapshotService.notifyWorkersChanged()

        jobDispatcher.reconcileReconnectedWorker(record.id, (hello.runningJobIds + hello.pendingResultJobIds).toHashSet())

        for (rawJobId in hello.runningJobIds) {
            val summary = rawJobId.toJobIdOrNull()?.let { jobs.findSummaryById(it) }
            if (summary == null || summary.state.isTerminal() || summary.workerNodeId != record.id) {
                workerRegistry.cancelJob(record.id, rawJobId)
            }
        }

        val requiredSpecs = jobDispatcher.eligibleProvisionSpecs(
            live = live, specs = jobDispatcher.collectActiveRuntimeSpecs(),
            force = false, diskFreeBytes = hello.hardware.diskFreeBytes,
        ).onEach { workerRegistry.markRuntimePreparing(record.id, it.runtimeEnvHash, it.leanToolchain) }

        val welcomeSent = workerRegistry.sendFrame(
            record.id,
            WorkerFrame.CentralWelcome(
                nodeId = record.id.value,
                requiredEnvs = requiredSpecs,
                config = record.toConfigUpdate(),
                heartbeatIntervalSeconds = 15L,
                activeSandboxIds = agentRunService.activeSandboxIdsForWorker(record.id),
            ),
        )
        if (!welcomeSent) requiredSpecs.forEach { workerRegistry.clearRuntimePreparing(record.id, it.runtimeEnvHash) }
        else jobDispatcher.wake()

        try {
            for (frame in incoming) {
                if (workerRegistry.getLive(record.id) !== live) {
                    logger.warning("Closing unregistered/replaced WebSocket session for worker ${live.record.nodeName} (${record.id})")
                    runCatching { close(CloseReason(4002.toShort(), "Session no longer registered")) }
                    break
                }
                if (frame !is Frame.Text) continue
                val msg = runCatching { wsJson.decodeFromString(WorkerFrame.serializer(), frame.readText()) }.getOrNull()
                if (msg == null) { logger.warning("Failed decoding frame from ${live.record.nodeName}"); continue }
                val handle: suspend () -> Unit = {
                    runCatching { jobDispatcher.onWorkerFrame(live.record, msg) }.onFailure { err ->
                        logger.warning("Error handling frame ${msg.javaClass.simpleName} from ${live.record.nodeName}: ${err.message}", err)
                    }
                }
                if (msg is WorkerFrame.WorkerJobResult) application.launch(Dispatchers.IO) { handle() } else handle()
            }
        } finally {
            if (workerRegistry.unregister(record.id, live)) {
                snapshotService.notifyWorkersChanged()
                if (workerRegistry.getLive(record.id) == null) {
                    runCatching { jobDispatcher.handleWorkerDisconnected(record.id, "Worker WebSocket disconnected") }
                        .onFailure { logger.warning("Failed recovering jobs after disconnect of ${live.record.nodeName}: ${it.message}", it) }
                }
            }
        }
    }
}
