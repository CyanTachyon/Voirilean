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
import kotlinx.coroutines.withTimeoutOrNull

fun Route.workerWsRoutes() {
    val logger = VoirileanLogger.getLogger("WorkerWs")
    val users = getKoin().get<Users>()
    val jobs = getKoin().get<Jobs>()
    val workerNodes = getKoin().get<WorkerNodes>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val snapshotService = getKoin().get<PanelSnapshotService>()
    val workerBundleService = getKoin().get<WorkerBundleService>()
    val agentRunService = getKoin().get<AgentRunService>()

    suspend fun resolveWorkerRecord(call: ApplicationCall): Pair<WorkerNodeRecord?, HttpStatusCode> {
        val tokenHeader = call.request.headers["X-Worker-Token"]?.trim()
        if (tokenHeader.isNullOrBlank()) return null to HttpStatusCode.BadRequest
        val rec = workerNodes.findByAuthToken(tokenHeader) ?: return null to HttpStatusCode.Unauthorized
        val owner = rec.ownerUserId?.let { users.findById(it) }
        if (owner == null || owner.disabled) return null to HttpStatusCode.Unauthorized
        return rec to HttpStatusCode.OK
    }

    suspend fun authenticateWorkerRecord(call: ApplicationCall): WorkerNodeRecord? {
        val (rec, status) = resolveWorkerRecord(call)
        if (rec == null) call.respond(status)
        return rec
    }

    /** Authenticated worker JAR download for automatic self-update (does not require node online). */
    get("/api/worker/jar") {
        authenticateWorkerRecord(call) ?: return@get
        val jarInfo = workerBundleService.resolveWorkerJarInfo()
        if (jarInfo == null || !jarInfo.file.isFile) { call.respond(HttpStatusCode.ServiceUnavailable); return@get }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header("X-Voirilean-Jar-Sha256", jarInfo.sha256)
        call.respondFile(jarInfo.file)
    }

    suspend fun authenticateWorkerNode(call: ApplicationCall): WorkerRegistry.LiveWorker? {
        val rec = authenticateWorkerRecord(call) ?: return null
        val live = workerRegistry.getLive(rec.id)?.takeIf { WorkerRegistry.isOnline(it.record, it) }
        if (live == null) {
            call.respond(HttpStatusCode.Forbidden)
            return null
        }
        return live
    }

    suspend fun handleBlobBatch(
        call: ApplicationCall,
        readBlobs: suspend (WorkerNodeId, List<String>) -> List<Pair<String, ByteArray>>?,
    ) {
        val live = authenticateWorkerNode(call) ?: return
        val req = runCatching { call.receive<ArtifactBlobBatchRequest>() }.getOrNull()
            ?: run { call.respond(HttpStatusCode.BadRequest); return }
        val blobs = readBlobs(live.record.id, req.sha256s)
            ?: run { call.respond(HttpStatusCode.Forbidden); return }
        call.respondBytes(ArtifactBatchCodec.encode(blobs), ContentType.Application.OctetStream)
    }

    post("/api/worker/blobs/batch") { handleBlobBatch(call) { nid, shas -> jobDispatcher.readAuthorizedSourceBlobs(nid, shas) } }
    post("/api/worker/artifacts/blobs/batch") { handleBlobBatch(call) { nid, shas -> jobDispatcher.readAuthorizedArtifactBlobs(nid, shas) } }

    route("/api/worker/jobs/{jobId}") {
        suspend fun RoutingContext.authenticateJobWorker(): Pair<String, WorkerRegistry.LiveWorker>? {
            val jobId = call.parameters["jobId"]?.trim()
            if (jobId.isNullOrBlank()) { call.respond(HttpStatusCode.BadRequest); return null }
            val live = authenticateWorkerNode(call) ?: return null
            return jobId to live
        }

        get("/manifest") {
            val (jobId, live) = authenticateJobWorker() ?: return@get
            val manifest = jobDispatcher.getAuthorizedJobManifest(live.record.id, jobId)
                ?: run { call.respond(HttpStatusCode.NotFound); return@get }
            call.respond(manifest)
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

        post("/artifacts/blobs/missing") {
            val (jobId, live) = authenticateJobWorker() ?: return@post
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
            val (jobId, live) = authenticateJobWorker() ?: return@post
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
            val (jobId, live) = authenticateJobWorker() ?: return@post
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
        val (authRecord, status) = resolveWorkerRecord(call)
        if (authRecord == null) {
            val msg = if (status == HttpStatusCode.BadRequest) "Missing X-Worker-Token" else "Invalid or revoked X-Worker-Token"
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, msg))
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
        if (hello == null || hello.protocolVersion < 1) {
            close(CloseReason(CloseReason.Codes.PROTOCOL_ERROR, "Invalid worker.hello frame or unsupported protocolVersion"))
            return@webSocket
        }

        val centralJar = workerBundleService.resolveWorkerJarInfo()
        if (centralJar != null && !hello.jarSha256.equals(centralJar.sha256, ignoreCase = true)) {
            jobDispatcher.reconcileReconnectedWorker(authRecord.id, emptySet())
            logger.info("Worker ${authRecord.nodeName} jarSha256=${hello.jarSha256?.take(12) ?: "missing"} differs from central ${centralJar.sha256.take(12)}; requesting self-update")
            send(Frame.Text(wsJson.encodeToString(WorkerFrame.serializer(), WorkerFrame.CentralUpdateRequired(centralJar.sha256, centralJar.sizeBytes))))
            close(CloseReason(CloseReason.Codes.NORMAL, "Worker JAR update required"))
            return@webSocket
        }

        val record = workerNodes.updateOnHelloById(authRecord.id, hello, call.request.origin.remoteHost)
            ?: run {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Worker node revoked or deleted"))
                return@webSocket
            }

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
            runCatching { withTimeoutOrNull(200L) { closeReason.await() } }.getOrNull()?.let { cr ->
                logger.info("Worker ${live.record.nodeName} (${record.id}) WS closeReason: ${cr.code} ${cr.message}".trim())
            }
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
