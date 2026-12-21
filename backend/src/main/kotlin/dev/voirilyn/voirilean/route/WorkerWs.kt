package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.dataClass.toJobIdOrNull
import dev.voirilyn.voirilean.dataClass.toProjectIdOrNull
import dev.voirilyn.voirilean.database.Jobs
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.TelemetryStore
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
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
import kotlinx.serialization.encodeToString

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
    val workerBundleService = getKoin().get<WorkerBundleService>()

    suspend fun authenticateOnlineWorker(call: ApplicationCall): WorkerRegistry.LiveWorker? {
        val uuidHeader = call.request.headers["X-User-UUID"]?.trim()
        val nodeNameHeader = call.request.headers["X-Node-Name"]?.trim()
        if (uuidHeader.isNullOrBlank() || nodeNameHeader.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest)
            return null
        }
        val owner = users.findByWorkUuid(uuidHeader)
        if (owner == null || owner.disabled) {
            call.respond(HttpStatusCode.Unauthorized)
            return null
        }
        val live = workerRegistry.findOnlineByOwnerAndName(owner.id, nodeNameHeader)
        if (live == null) {
            call.respond(HttpStatusCode.Forbidden)
            return null
        }
        return live
    }

    /**
     * Authenticated worker JAR download for automatic self-update.
     * Deliberately authenticates by active user `X-User-UUID` + valid `X-Node-Name` without
     * requiring the node to be registered online, since outdated workers are sent
     * `CentralUpdateRequired` before online registration.
     */
    get("/api/worker/jar") {
        val uuidHeader = call.request.headers["X-User-UUID"]?.trim()
        val nodeNameHeader = call.request.headers["X-Node-Name"]?.trim()
        if (uuidHeader.isNullOrBlank() || nodeNameHeader.isNullOrBlank() || !nodeNameRegex.matches(nodeNameHeader)) {
            call.respond(HttpStatusCode.BadRequest)
            return@get
        }
        val owner = users.findByWorkUuid(uuidHeader)
        if (owner == null || owner.disabled) {
            call.respond(HttpStatusCode.Unauthorized)
            return@get
        }
        val jarInfo = workerBundleService.resolveWorkerJarInfo()
        if (jarInfo == null || !jarInfo.file.isFile) {
            call.respond(HttpStatusCode.ServiceUnavailable)
            return@get
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header("X-Voirilean-Jar-Sha256", jarInfo.sha256)
        call.respondFile(jarInfo.file)
    }

    /** Authorized HTTP Blob Pull for remote workers (replaces WS binary chunk streaming). */
    get("/api/worker/jobs/{jobId}/blobs/{sha256}") {
        val jobId = call.parameters["jobId"]?.trim()
        val sha = call.parameters["sha256"]?.trim()?.lowercase()
        if (jobId.isNullOrBlank() || sha.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest)
            return@get
        }
        val live = authenticateOnlineWorker(call) ?: return@get
        if (!jobDispatcher.isBlobAllowedForWorker(jobId, live.record.id, sha)) {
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

    /** Authorized verified build artifact manifest pull for incremental pre-build cache sync (project or pinned upstream dep). */
    get("/api/worker/jobs/{jobId}/artifacts/manifest") {
        val jobId = call.parameters["jobId"]?.trim()
        if (jobId.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest)
            return@get
        }
        val live = authenticateOnlineWorker(call) ?: return@get
        val rawDepProjectId = call.request.queryParameters["depProjectId"]?.trim()?.takeIf { it.isNotEmpty() }
        val depProjectId = if (rawDepProjectId != null) {
            rawDepProjectId.toProjectIdOrNull()
                ?: run {
                    call.respond(HttpStatusCode.BadRequest)
                    return@get
                }
        } else null
        val depLeanRev = call.request.queryParameters["depLeanRev"]?.trim()?.toLongOrNull()
        val manifest = jobDispatcher.getAuthorizedArtifactManifest(live.record.id, jobId, depProjectId, depLeanRev)
        if (manifest == null) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }
        call.respondText(dataJson.encodeToString(manifest), ContentType.Application.Json)
    }

    /** Authorized batched download of verified build artifact blobs (gzip-compressed binary `VLAG` framing). */
    post("/api/worker/jobs/{jobId}/artifacts/blobs/batch") {
        val jobId = call.parameters["jobId"]?.trim()
        if (jobId.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        val live = authenticateOnlineWorker(call) ?: return@post
        val req = runCatching {
            dataJson.decodeFromString<ArtifactBlobBatchRequest>(call.receiveText())
        }.getOrNull()
        if (req == null) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        val blobs = jobDispatcher.readAuthorizedArtifactBlobs(live.record.id, jobId, req.sha256s)
        if (blobs == null) {
            call.respond(HttpStatusCode.Forbidden)
            return@post
        }
        call.respondBytes(ArtifactBatchCodec.encode(blobs), ContentType.Application.OctetStream)
    }

    /** Trusted-worker-only preflight check returning missing artifact blob SHA-256s while pinning existing blobs in-flight. */
    post("/api/worker/jobs/{jobId}/artifacts/blobs/missing") {
        val jobId = call.parameters["jobId"]?.trim()
        if (jobId.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        val live = authenticateOnlineWorker(call) ?: return@post
        if (!live.allowAcceptance) {
            call.respond(HttpStatusCode.Forbidden)
            return@post
        }
        val req = runCatching {
            dataJson.decodeFromString<ArtifactBlobBatchRequest>(call.receiveText())
        }.getOrNull()
        if (req == null || req.sha256s.size > 4096) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        val res = jobDispatcher.filterMissingAuthorizedArtifactBlobs(live.record.id, jobId, req.sha256s)
        if (res.isSuccess) {
            call.respondText(
                dataJson.encodeToString(ArtifactBlobBatchRequest(res.getOrThrow())),
                ContentType.Application.Json,
            )
        } else {
            logger.warning("Rejected artifact blob preflight for job $jobId from ${live.record.nodeName}: ${res.exceptionOrNull()?.message}")
            call.respond(HttpStatusCode.Forbidden)
        }
    }

    /** Trusted-worker-only batched upload of changed ACCEPTANCE/REBUILD artifact blobs (gzip `VLAG` framing). */
    post("/api/worker/jobs/{jobId}/artifacts/blobs") {
        val jobId = call.parameters["jobId"]?.trim()
        if (jobId.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        val live = authenticateOnlineWorker(call) ?: return@post
        if (!live.allowAcceptance) {
            call.respond(HttpStatusCode.Forbidden)
            return@post
        }
        val contentLen = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (contentLen != null && contentLen > 70L * 1024 * 1024) {
            call.respond(HttpStatusCode.PayloadTooLarge)
            return@post
        }
        val raw = runCatching { call.receive<ByteArray>() }.getOrNull()
        if (raw == null || raw.size.toLong() > 70L * 1024 * 1024) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        val res = jobDispatcher.uploadAuthorizedArtifactBlobs(live.record.id, jobId, raw)
        if (res.isSuccess) {
            call.respond(HttpStatusCode.OK)
        } else {
            logger.warning("Rejected artifact blob upload for job $jobId from ${live.record.nodeName}: ${res.exceptionOrNull()?.message}")
            call.respond(HttpStatusCode.Forbidden)
        }
    }

    /** Trusted-worker-only staging of a verified ACCEPTANCE/REBUILD artifact manifest (promoted only on PASSED). */
    post("/api/worker/jobs/{jobId}/artifacts/stage") {
        val jobId = call.parameters["jobId"]?.trim()
        if (jobId.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        val live = authenticateOnlineWorker(call) ?: return@post
        if (!live.allowAcceptance) {
            call.respond(HttpStatusCode.Forbidden)
            return@post
        }
        val req = runCatching {
            dataJson.decodeFromString<VerifiedArtifactStageRequest>(call.receiveText())
        }.getOrNull()
        if (req == null) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        val res = jobDispatcher.stageAuthorizedJobArtifacts(live.record.id, jobId, req)
        if (res.isSuccess) {
            call.respond(HttpStatusCode.OK)
        } else {
            logger.warning("Rejected artifact manifest stage for job $jobId from ${live.record.nodeName}: ${res.exceptionOrNull()?.message}")
            call.respond(HttpStatusCode.BadRequest)
        }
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

        val centralJar = workerBundleService.resolveWorkerJarInfo()
        if (centralJar != null && !hello.jarSha256.equals(centralJar.sha256, ignoreCase = true)) {
            workerNodes.findByOwnerAndName(owner.id, nodeNameHeader)?.let { existing ->
                jobDispatcher.reconcileReconnectedWorker(existing.id, emptySet())
            }
            logger.info(
                "Worker $nodeNameHeader jarSha256=${hello.jarSha256?.take(12) ?: "missing"} differs from central " +
                    "${centralJar.sha256.take(12)}; requesting self-update before registration"
            )
            send(
                Frame.Text(
                    wsJson.encodeToString(
                        WorkerFrame.serializer(),
                        WorkerFrame.CentralUpdateRequired(
                            expectedJarSha256 = centralJar.sha256,
                            jarSizeBytes = centralJar.sizeBytes,
                        ),
                    )
                )
            )
            close(CloseReason(CloseReason.Codes.NORMAL, "Worker JAR update required"))
            return@webSocket
        }

        val remoteIp = call.request.origin.remoteHost
        val record = workerNodes.upsertOnHello(owner.id, nodeNameHeader, hello, remoteIp)
        val live = workerRegistry.register(record, this, hello.runtimeSnapshot(), hello.runningJobs, hello.pendingResultJobIds)
        snapshotService.notifyWorkersChanged()

        val keepJobIds = (hello.runningJobs.map { it.jobId } + hello.pendingResultJobIds).toHashSet()
        // Reconcile DB jobs still marked DISPATCHING/RUNNING on this node that the restarted worker no longer runs or holds pending results for.
        jobDispatcher.reconcileReconnectedWorker(record.id, keepJobIds)

        // Cancel any orphaned jobs still running on the reconnecting worker that Central no longer assigns to it.
        for (rj in hello.runningJobs) {
            val jid = rj.jobId.toJobIdOrNull()
            val summary = jid?.let { jobs.findSummaryById(it) }
            if (summary == null || summary.state.isTerminal() || summary.workerNodeId != record.id) {
                workerRegistry.cancelJob(record.id, rj.jobId)
            }
        }

        val diskFree = hello.hardware.diskFreeBytes
        val diskOk = diskFree == null || diskFree >= runtimeConfig.minFreeDiskBytesForProvision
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
            for (spec in requiredSpecs) {
                live.preparingEnvs.remove(spec.runtimeEnvHash)
                live.preparingMarkedAtMs.remove(spec.runtimeEnvHash)
            }
        } else {
            jobDispatcher.wake()
        }

        try {
            for (frame in incoming) {
                if (workerRegistry.getLive(record.id) !== live) {
                    logger.warning("Closing unregistered/replaced WebSocket session for worker ${live.record.nodeName} (${record.id})")
                    runCatching { close(CloseReason(4002.toShort(), "Session no longer registered")) }
                    break
                }
                if (frame !is Frame.Text) continue
                val msg = runCatching { wsJson.decodeFromString(WorkerFrame.serializer(), frame.readText()) }.getOrNull()
                if (msg == null) {
                    logger.warning("Failed decoding frame from ${live.record.nodeName}")
                    continue
                }
                runCatching {
                    when (msg) {
                        is WorkerFrame.WorkerHeartbeat -> {
                            telemetryStore.recordWorkerHeartbeat(record.id, msg.metrics)
                            jobDispatcher.onWorkerRuntimeHeartbeat(record.id, msg)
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
