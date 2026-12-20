package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.WorkerServerUrls
import dev.voirilyn.voirilean.config.workerConfig
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import dev.voirilyn.voirilean.utils.createWorkerHttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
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
import java.io.File
import java.io.IOException

class WorkerWsClient(
    private val systemSampler: SystemSampler,
    private val toolchainManager: ToolchainManager,
    private val engine: WorkerEngine,
) {
    private val logger = VoirileanLogger.getLogger<WorkerWsClient>()
    private val client = createWorkerHttpClient()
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

        @JvmStatic
        fun isTransientHttpStatus(statusCode: Int): Boolean =
            statusCode == 502 || statusCode == 503 || statusCode == 504

        @JvmStatic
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

    private val transport = object : WorkerTransport {
        override suspend fun send(frame: WorkerFrame): Boolean = sendControlFrame(frame)

        override suspend fun fetchBlob(jobId: String, sha256: String): ByteArray? =
            retryTransientHttp("fetchBlob(${sha256.take(12)}, job=$jobId)") {
                val url = "$httpBaseUrl/api/worker/jobs/$jobId/blobs/$sha256"
                val resp = client.get(url) {
                    header("X-User-UUID", workerConfig.userUuid)
                    header("X-Node-Name", workerConfig.nodeName)
                }
                if (isTransientHttpStatus(resp.status.value)) {
                    throw TransientHttpStatusException(resp.status.value, "HTTP ${resp.status.value} pulling blob $sha256 for job $jobId")
                }
                if (!resp.status.isSuccess()) {
                    error("HTTP ${resp.status.value} pulling blob $sha256 for job $jobId")
                }
                resp.readRawBytes()
            }

        override suspend fun fetchArtifactManifest(
            jobId: String,
            depProjectId: String?,
            depLeanRev: Long?,
        ): VerifiedArtifactManifestDto? =
            retryTransientHttp("fetchArtifactManifest(job=$jobId, dep=${depProjectId ?: "self"})") {
                val query = if (depProjectId != null && depLeanRev != null) {
                    "?depProjectId=${depProjectId.encodeURLParameter()}&depLeanRev=$depLeanRev"
                } else ""
                val url = "$httpBaseUrl/api/worker/jobs/$jobId/artifacts/manifest$query"
                val resp = client.get(url) {
                    header("X-User-UUID", workerConfig.userUuid)
                    header("X-Node-Name", workerConfig.nodeName)
                }
                if (resp.status == HttpStatusCode.NotFound) return@retryTransientHttp null
                if (isTransientHttpStatus(resp.status.value)) {
                    throw TransientHttpStatusException(resp.status.value, "HTTP ${resp.status.value} fetching artifact manifest for job $jobId")
                }
                if (!resp.status.isSuccess()) {
                    error("HTTP ${resp.status.value} fetching artifact manifest for job $jobId")
                }
                dataJson.decodeFromString(resp.bodyAsText())
            }

        override suspend fun fetchArtifactBlobs(jobId: String, sha256s: List<String>): List<Pair<String, ByteArray>>? {
            if (sha256s.isEmpty()) return emptyList()
            val reqBody = dataJson.encodeToString(ArtifactBlobBatchRequest(sha256s))
            return retryTransientHttp("fetchArtifactBlobs(${sha256s.size}, job=$jobId)") {
                val url = "$httpBaseUrl/api/worker/jobs/$jobId/artifacts/blobs/batch"
                val resp = client.post(url) {
                    header("X-User-UUID", workerConfig.userUuid)
                    header("X-Node-Name", workerConfig.nodeName)
                    contentType(ContentType.Application.Json)
                    setBody(reqBody)
                }
                if (isTransientHttpStatus(resp.status.value)) {
                    throw TransientHttpStatusException(
                        resp.status.value,
                        "HTTP ${resp.status.value} fetching artifact blob batch (${sha256s.size}) for job $jobId"
                    )
                }
                if (!resp.status.isSuccess()) {
                    error("HTTP ${resp.status.value} fetching artifact blob batch (${sha256s.size}) for job $jobId")
                }
                ArtifactBatchCodec.decode(resp.readRawBytes())
            }
        }

        override suspend fun filterMissingArtifactBlobs(jobId: String, sha256s: List<String>): List<String>? {
            if (sha256s.isEmpty()) return emptyList()
            val distinct = sha256s.map { it.lowercase() }.distinct()
            val missing = ArrayList<String>()
            for (chunk in distinct.chunked(2000)) {
                val reqBody = dataJson.encodeToString(ArtifactBlobBatchRequest(chunk))
                val chunkMissing = retryTransientHttp("filterMissingArtifactBlobs(${chunk.size}, job=$jobId)") {
                    val url = "$httpBaseUrl/api/worker/jobs/$jobId/artifacts/blobs/missing"
                    val resp = client.post(url) {
                        header("X-User-UUID", workerConfig.userUuid)
                        header("X-Node-Name", workerConfig.nodeName)
                        contentType(ContentType.Application.Json)
                        setBody(reqBody)
                    }
                    if (isTransientHttpStatus(resp.status.value)) {
                        throw TransientHttpStatusException(
                            resp.status.value,
                            "HTTP ${resp.status.value} checking missing artifact blobs (${chunk.size}) for job $jobId"
                        )
                    }
                    if (!resp.status.isSuccess()) return@retryTransientHttp null
                    dataJson.decodeFromString<ArtifactBlobBatchRequest>(resp.bodyAsText()).sha256s
                } ?: return null
                missing.addAll(chunkMissing)
            }
            return missing
        }

        override suspend fun uploadArtifactBlobs(jobId: String, blobs: List<Pair<String, ByteArray>>): Boolean {
            if (blobs.isEmpty()) return true
            val payload = ArtifactBatchCodec.encode(blobs)
            return retryTransientHttp("uploadArtifactBlobs(${blobs.size}, job=$jobId)") {
                val url = "$httpBaseUrl/api/worker/jobs/$jobId/artifacts/blobs"
                val resp = client.post(url) {
                    header("X-User-UUID", workerConfig.userUuid)
                    header("X-Node-Name", workerConfig.nodeName)
                    contentType(ContentType.Application.OctetStream)
                    setBody(payload)
                }
                if (isTransientHttpStatus(resp.status.value)) {
                    throw TransientHttpStatusException(
                        resp.status.value,
                        "HTTP ${resp.status.value} uploading artifact blobs (${blobs.size}) for job $jobId"
                    )
                }
                resp.status.isSuccess()
            }
        }

        override suspend fun stageVerifiedArtifacts(jobId: String, req: VerifiedArtifactStageRequest): Boolean {
            val payload = dataJson.encodeToString(req)
            return retryTransientHttp("stageVerifiedArtifacts(job=$jobId)") {
                val url = "$httpBaseUrl/api/worker/jobs/$jobId/artifacts/stage"
                val resp = client.post(url) {
                    header("X-User-UUID", workerConfig.userUuid)
                    header("X-Node-Name", workerConfig.nodeName)
                    contentType(ContentType.Application.Json)
                    setBody(payload)
                }
                if (isTransientHttpStatus(resp.status.value)) {
                    throw TransientHttpStatusException(
                        resp.status.value,
                        "HTTP ${resp.status.value} staging verified artifacts for job $jobId"
                    )
                }
                resp.status.isSuccess()
            }
        }
    }

    fun close() {
        runCatching { client.close() }
    }

    suspend fun connectLoop(scope: CoroutineScope): Int {
        engine.cleanupStaleJobDirs()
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
            val env = toolchainManager.runtimeSnapshot()
            val hostname = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("localhost")
            val helloFrame = WorkerFrame.WorkerHello(
                protocolVersion = 1,
                nodeName = workerConfig.nodeName,
                hostname = hostname,
                readyEnvs = env.readyEnvs,
                preparingEnvs = env.preparingEnvs,
                failedEnvs = env.failedEnvs,
                envVersions = env.envVersions,
                hardware = WorkerFrame.HardwareProfile(
                    cpuCores = hw.cpuCores,
                    memoryTotalBytes = hw.memoryTotalBytes,
                    diskTotalBytes = hw.diskTotalBytes,
                    diskFreeBytes = hw.diskFreeBytes,
                    recommendedSlots = hw.recommendedSlots,
                    hardwareMaxSlots = hw.hardwareMaxSlots,
                ),
                runningJobs = engine.runningJobBriefs(),
                pendingResultJobIds = engine.pendingResultJobIds(),
                jarSha256 = localJarSha256,
            )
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
