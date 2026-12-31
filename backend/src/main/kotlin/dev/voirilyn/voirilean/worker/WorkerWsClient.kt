package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.WorkerServerUrls
import dev.voirilyn.voirilean.config.workerConfig
import dev.voirilyn.voirilean.dataClass.JobDispatchManifestDto
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.contentNegotiationJson
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import kotlin.time.Duration.Companion.seconds

class WorkerWsClient(
    private val systemSampler: SystemSampler,
    private val toolchainManager: ToolchainManager,
    private val engine: WorkerEngine,
) {
    private val logger = VoirileanLogger.getLogger<WorkerWsClient>()
    private val client = HttpClient(CIO) {
        engine {
            dispatcher = Dispatchers.IO
            requestTimeout = 0
            endpoint {
                connectTimeout = 15_000
                socketTimeout = 120_000
                keepAliveTime = 5_000
            }
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 120_000
        }
        install(WebSockets) {
            pingInterval = 15.seconds
            maxFrameSize = 8L * 1024 * 1024
        }
    }
    private val sendMutex = Mutex()
    private val localJarSha256: String? by lazy { WorkerSelfUpdate.computeRunningWorkerJarSha256() }

    private sealed interface SessionExit {
        data class Closed(val reason: CloseReason?) : SessionExit
        data class UpdateRequired(val req: WorkerFrame.CentralUpdateRequired) : SessionExit
    }

    @Volatile
    private var currentSession: DefaultClientWebSocketSession? = null

    @Volatile
    private var heartbeatIntervalSec: Long = 15L

    private val httpBaseUrl: String
        get() = WorkerServerUrls.resolveEndpoints(workerConfig.serverUrl).second

    companion object {
        private const val HTTP_MAX_ATTEMPTS = 3
        private val HTTP_RETRY_DELAYS_MS = longArrayOf(250L, 750L)

        fun isTransientHttpStatus(statusCode: Int): Boolean =
            statusCode == 502 || statusCode == 503 || statusCode == 504

        fun isTransientHttpFailure(e: Throwable): Boolean {
            if (e is CancellationException) return false
            var cur: Throwable? = e
            val seen = HashSet<Throwable>()
            while (cur != null && seen.add(cur)) {
                if (cur is CancellationException) return false
                if (cur is IOException ||
                    cur is HttpRequestTimeoutException ||
                    cur is ClosedReceiveChannelException ||
                    cur is ClosedSendChannelException
                ) {
                    return true
                }
                if (cur is IllegalStateException) {
                    val msg = cur.message.orEmpty()
                    if (msg.contains("Content-Length mismatch", ignoreCase = true) ||
                        msg.contains("prematurely closed", ignoreCase = true) ||
                        msg.contains("Not enough data available", ignoreCase = true)
                    ) {
                        return true
                    }
                }
                cur = cur.cause
            }
            return false
        }
    }

    private class TransientHttpStatusException(val statusCode: Int, message: String) : IOException(message)

    private suspend fun <T> retryTransientHttp(
        opName: String,
        block: suspend () -> T,
    ): T {
        var attempt = 1
        while (true) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (attempt >= HTTP_MAX_ATTEMPTS || !isTransientHttpFailure(e)) {
                    throw e
                }
                val delayMs = HTTP_RETRY_DELAYS_MS[(attempt - 1).coerceAtMost(HTTP_RETRY_DELAYS_MS.lastIndex)]
                logger.warning(
                    "Transient HTTP failure during $opName (attempt $attempt/$HTTP_MAX_ATTEMPTS): " +
                        "${e.message ?: e.javaClass.simpleName}; retrying in ${delayMs}ms"
                )
                delay(delayMs)
                attempt++
            }
        }
    }

    private suspend fun <T> workerHttpRequest(
        opName: String,
        method: HttpMethod,
        path: String,
        errorContext: String,
        body: Any? = null,
        contentType: ContentType? = null,
        onResponse: suspend (HttpResponse) -> T,
    ): T = retryTransientHttp(opName) {
        val resp = client.request("$httpBaseUrl$path") {
            this.method = method
            header("X-User-UUID", workerConfig.userUuid)
            header("X-Node-Name", workerConfig.nodeName)
            if (method == HttpMethod.Get) header(HttpHeaders.AcceptEncoding, "gzip")
            if (contentType != null) this.contentType(contentType)
            if (body != null) setBody(body)
        }
        if (isTransientHttpStatus(resp.status.value)) {
            throw TransientHttpStatusException(resp.status.value, "HTTP ${resp.status.value} $errorContext")
        }
        onResponse(resp)
    }

    private suspend fun fetchBlobBatch(
        opName: String,
        path: String,
        sha256s: List<String>,
    ): List<Pair<String, ByteArray>> {
        if (sha256s.isEmpty()) return emptyList()
        val reqBody = contentNegotiationJson.encodeToString(ArtifactBlobBatchRequest(sha256s))
        return workerHttpRequest(
            opName = "$opName(${sha256s.size})",
            method = HttpMethod.Post,
            path = path,
            errorContext = "$opName (${sha256s.size})",
            body = reqBody,
            contentType = ContentType.Application.Json,
        ) { resp ->
            if (!resp.status.isSuccess()) error("HTTP ${resp.status.value} $opName (${sha256s.size})")
            ArtifactBatchCodec.decode(resp.readRawBytes())
        }
    }

    private suspend fun readJsonText(resp: HttpResponse): String =
        if (resp.headers[HttpHeaders.ContentEncoding].equals("gzip", ignoreCase = true)) {
            GZIPInputStream(ByteArrayInputStream(resp.readRawBytes())).use { it.readBytes().toString(Charsets.UTF_8) }
        } else resp.bodyAsText()

    private val transport = object : WorkerTransport {
        override suspend fun send(frame: WorkerFrame): Boolean = sendControlFrame(frame)

        override suspend fun fetchJobManifest(jobId: String): JobDispatchManifestDto? =
            workerHttpRequest(
                opName = "fetchJobManifest(job=$jobId)",
                method = HttpMethod.Get,
                path = "/api/worker/jobs/$jobId/manifest",
                errorContext = "fetching job manifest for job $jobId",
            ) { resp ->
                if (resp.status == HttpStatusCode.NotFound) return@workerHttpRequest null
                if (!resp.status.isSuccess()) error("HTTP ${resp.status.value} fetching job manifest for job $jobId")
                contentNegotiationJson.decodeFromString(readJsonText(resp))
            }

        override suspend fun fetchSourceBlobs(sha256s: List<String>): List<Pair<String, ByteArray>> =
            fetchBlobBatch("fetchSourceBlobs", "/api/worker/blobs/batch", sha256s)

        override suspend fun fetchArtifactManifest(
            jobId: String,
            depProjectId: String?,
            depLeanRev: Long?,
        ): VerifiedArtifactManifestDto? {
            val query = if (depProjectId != null && depLeanRev != null) {
                "?depProjectId=${depProjectId.encodeURLParameter()}&depLeanRev=$depLeanRev"
            } else ""
            return workerHttpRequest(
                opName = "fetchArtifactManifest(job=$jobId, dep=${depProjectId ?: "self"})",
                method = HttpMethod.Get,
                path = "/api/worker/jobs/$jobId/artifacts/manifest$query",
                errorContext = "fetching artifact manifest for job $jobId",
            ) { resp ->
                if (resp.status == HttpStatusCode.NotFound) return@workerHttpRequest null
                if (!resp.status.isSuccess()) error("HTTP ${resp.status.value} fetching artifact manifest for job $jobId")
                contentNegotiationJson.decodeFromString(readJsonText(resp))
            }
        }

        override suspend fun fetchArtifactBlobs(sha256s: List<String>): List<Pair<String, ByteArray>> =
            fetchBlobBatch("fetchArtifactBlobs", "/api/worker/artifacts/blobs/batch", sha256s)

        override suspend fun filterMissingArtifactBlobs(jobId: String, sha256s: List<String>): List<String>? {
            if (sha256s.isEmpty()) return emptyList()
            val distinct = sha256s.map { it.lowercase() }.distinct()
            val missing = ArrayList<String>()
            for (chunk in distinct.chunked(2000)) {
                val reqBody = contentNegotiationJson.encodeToString(ArtifactBlobBatchRequest(chunk))
                val chunkMissing = workerHttpRequest(
                    opName = "filterMissingArtifactBlobs(${chunk.size}, job=$jobId)",
                    method = HttpMethod.Post,
                    path = "/api/worker/jobs/$jobId/artifacts/blobs/missing",
                    errorContext = "checking missing artifact blobs (${chunk.size}) for job $jobId",
                    body = reqBody,
                    contentType = ContentType.Application.Json,
                ) { resp ->
                    if (!resp.status.isSuccess()) return@workerHttpRequest null
                    contentNegotiationJson.decodeFromString<ArtifactBlobBatchRequest>(resp.bodyAsText()).sha256s
                } ?: return null
                missing.addAll(chunkMissing)
            }
            return missing
        }

        override suspend fun uploadArtifactBlobs(jobId: String, blobs: List<Pair<String, ByteArray>>): Boolean {
            if (blobs.isEmpty()) return true
            return workerHttpRequest(
                opName = "uploadArtifactBlobs(${blobs.size}, job=$jobId)",
                method = HttpMethod.Post,
                path = "/api/worker/jobs/$jobId/artifacts/blobs",
                errorContext = "uploading artifact blobs (${blobs.size}) for job $jobId",
                body = ArtifactBatchCodec.encode(blobs),
                contentType = ContentType.Application.OctetStream,
            ) { it.status.isSuccess() }
        }

        override suspend fun stageVerifiedArtifacts(jobId: String, req: VerifiedArtifactStageRequest): Boolean =
            workerHttpRequest(
                opName = "stageVerifiedArtifacts(job=$jobId)",
                method = HttpMethod.Post,
                path = "/api/worker/jobs/$jobId/artifacts/stage",
                errorContext = "staging verified artifacts for job $jobId",
                body = contentNegotiationJson.encodeToString(req),
                contentType = ContentType.Application.Json,
            ) { it.status.isSuccess() }

        override suspend fun fetchSandboxWorkspaceZip(runToken: String): ByteArray? =
            runCatching {
                val resp = client.get("$httpBaseUrl/work/workspace.zip") { header("X-User-UUID", runToken) }
                if (resp.status.isSuccess()) resp.readRawBytes() else null
            }.getOrNull()
    }

    @Volatile private var disconnectReaperJob: Job? = null

    fun close() {
        disconnectReaperJob?.cancel()
        disconnectReaperJob = null
        runCatching { client.close() }
    }

    suspend fun connectLoop(scope: CoroutineScope): Int {
        engine.cleanupStaleJobDirs()
        engine.cleanupStaleSandboxes()
        toolchainManager.scanExistingEnvs()
        logger.info("Worker JAR sha256=${localJarSha256?.take(12) ?: "unavailable"}")
        var backoff = workerConfig.reconnectInitialMs.coerceAtLeast(500)
        while (scope.isActive) {
            val startedAtMs = System.currentTimeMillis()
            try {
                when (val outcome = runConnection(scope)) {
                    is SessionExit.UpdateRequired -> {
                        val req = outcome.req
                        val targetJar = WorkerSelfUpdate.resolveRunningWorkerJar()
                        if (targetJar == null) {
                            logger.severe("Central requested worker JAR update (${req.expectedJarSha256.take(12)}), but running JAR path could not be resolved; retrying in 30s")
                            delay(30_000L)
                            continue
                        }
                        val markerFile = File(dev.voirilyn.voirilean.dataDir, ".last-self-update.txt")
                        if (WorkerSelfUpdate.isRecentDuplicateUpdateAttempt(markerFile, req.expectedJarSha256)) {
                            logger.severe(
                                "Self-update loop guard triggered: already exited ${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE} for " +
                                    "sha256=${req.expectedJarSha256.take(12)} within 60s, but running JAR is still ${localJarSha256?.take(12) ?: "unknown"}! " +
                                    "Check wrapper script and file permissions; backing off 60s."
                            )
                            delay(60_000L)
                            continue
                        }
                        logger.info(
                            "Central requires worker JAR update (${localJarSha256?.take(12) ?: "none"} -> " +
                                "${req.expectedJarSha256.take(12)}, ${req.jarSizeBytes} bytes); downloading and running pre-flight verification..."
                        )
                        try {
                            val staged = WorkerSelfUpdate.downloadVerifyAndStage(
                                client = client,
                                downloadUrl = "$httpBaseUrl/api/worker/jar",
                                userUuid = workerConfig.userUuid,
                                nodeName = workerConfig.nodeName,
                                expectedSha256 = req.expectedJarSha256,
                                expectedSizeBytes = req.jarSizeBytes,
                                targetJar = targetJar,
                            )
                            WorkerSelfUpdate.recordUpdateAttempt(markerFile, req.expectedJarSha256)
                            engine.cancelAllActiveJobs()
                            engine.closeAllSandboxes("worker_self_update")
                            logger.warning(
                                "Verified and staged new worker JAR at ${staged.absolutePath} (sha256=${req.expectedJarSha256.take(12)}); " +
                                    "exiting with code ${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE} for launcher restart."
                            )
                            return WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE
                        } catch (e: CancellationException) {
                            if (!scope.isActive) throw e
                            logger.warning("Worker self-update cancelled (${e.message ?: e.javaClass.simpleName}); retrying in ${backoff}ms")
                        } catch (e: Throwable) {
                            logger.warning("Worker self-update failed (current JAR kept intact): ${e.message}; retrying in ${backoff}ms")
                        }
                    }
                    is SessionExit.Closed -> {
                        if (System.currentTimeMillis() - startedAtMs >= 10_000L) {
                            backoff = workerConfig.reconnectInitialMs.coerceAtLeast(500)
                        }
                        if (scope.isActive) {
                            val reasonDesc = outcome.reason?.let { "${it.code} ${it.message}".trim() } ?: "EOF / connection closed"
                            logger.warning("WebSocket connection to central closed ($reasonDesc); reconnecting in ${backoff}ms")
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (!scope.isActive) throw e
                logger.warning("WebSocket session cancelled (${e.message ?: e.javaClass.simpleName}); retrying in ${backoff}ms")
            } catch (e: Throwable) {
                logger.warning("WebSocket connection to central failed: ${e.message}; retrying in ${backoff}ms")
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(workerConfig.reconnectMaxMs.coerceAtLeast(1000))
        }
        return 0
    }

    private suspend fun runConnection(scope: CoroutineScope): SessionExit {
        val (url, _) = WorkerServerUrls.resolveEndpoints(workerConfig.serverUrl)
        logger.info("Connecting worker WebSocket to $url (node=${workerConfig.nodeName})")
        var closedReason: CloseReason? = null
        var updateRequired: WorkerFrame.CentralUpdateRequired? = null

        client.webSocket(
            urlString = url,
            request = {
                header("X-User-UUID", workerConfig.userUuid)
                header("X-Node-Name", workerConfig.nodeName)
            }
        ) {
            val hw = systemSampler.hardwareInfo()
            val helloFrame = WorkerFrame.WorkerHello(
                protocolVersion = 1,
                nodeName = workerConfig.nodeName,
                runtime = toolchainManager.runtimeSnapshot(),
                hardware = hw,
                runningJobIds = engine.runningJobIds(),
                pendingResultJobIds = engine.pendingResultJobIds(),
                jarSha256 = localJarSha256,
                sandbox = engine.sandboxSnapshot(),
            )
            disconnectReaperJob?.cancel()
            disconnectReaperJob = null
            // Send WorkerHello strictly as the first frame on the socket before exposing currentSession
            // to concurrent progress/result senders.
            sendMutex.withLock {
                send(Frame.Text(wsJson.encodeToString(WorkerFrame.serializer(), helloFrame)))
                currentSession = this
            }
            engine.flushPendingResults(transport)

            val hbJob = launch {
                while (isActive) {
                    delay(heartbeatIntervalSec.coerceAtLeast(5) * 1000L)
                    if (!sendControlFrame(engine.buildHeartbeat())) {
                        logger.warning("Failed sending heartbeat to central; closing stale WebSocket session")
                        runCatching { this@webSocket.cancel() }
                        break
                    }
                }
            }

            try {
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    val decoded = runCatching {
                        wsJson.decodeFromString(WorkerFrame.serializer(), frame.readText())
                    }.onFailure { err ->
                        logger.warning("Failed decoding control frame from central: ${err.message}")
                    }.getOrNull() ?: continue
                    if (decoded is WorkerFrame.CentralUpdateRequired) {
                        updateRequired = decoded
                        runCatching { close(CloseReason(CloseReason.Codes.NORMAL, "Applying worker update")) }
                        break
                    }
                    runCatching {
                        engine.handleCentralFrame(
                            scope = scope,
                            transport = transport,
                            frame = decoded,
                            onHeartbeatInterval = { sec -> heartbeatIntervalSec = sec.coerceIn(5L, 300L) },
                        )
                    }.onFailure { err ->
                        logger.warning("Failed handling control frame from central: ${err.message}")
                    }
                }
                if (updateRequired == null) {
                    closedReason = runCatching { withTimeoutOrNull(500L) { closeReason.await() } }.getOrNull()
                }
            } finally {
                hbJob.cancel()
                if (currentSession === this) currentSession = null
                // Layer 6 anti-leak: if Central stays unreachable for >45s, unilaterally tear down all sandboxes
                disconnectReaperJob?.cancel()
                disconnectReaperJob = scope.launch(Dispatchers.IO) {
                    delay(45_000L)
                    if (currentSession == null) {
                        engine.closeAllSandboxes("central_disconnected_grace_expired")
                    }
                }
            }
        }
        return updateRequired?.let { SessionExit.UpdateRequired(it) } ?: SessionExit.Closed(closedReason)
    }

    private suspend fun sendControlFrame(frame: WorkerFrame): Boolean {
        val json = wsJson.encodeToString(WorkerFrame.serializer(), frame)
        return runCatching {
            sendMutex.withLock {
                val sess = currentSession ?: return false
                sess.send(Frame.Text(json))
            }
            true
        }.getOrDefault(false)
    }
}
