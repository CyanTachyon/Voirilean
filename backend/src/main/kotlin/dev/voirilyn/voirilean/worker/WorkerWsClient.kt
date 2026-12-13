package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.WorkerServerUrls
import dev.voirilyn.voirilean.config.workerConfig
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import dev.voirilyn.voirilean.utils.createWorkerHttpClient
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import java.io.File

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

    private val transport = object : WorkerTransport {
        override suspend fun send(frame: WorkerFrame): Boolean = sendControlFrame(frame)

        override suspend fun fetchBlob(jobId: String, sha256: String): ByteArray? {
            val url = "$httpBaseUrl/api/worker/jobs/$jobId/blobs/$sha256"
            val resp = client.get(url) {
                header("X-User-UUID", workerConfig.userUuid)
                header("X-Node-Name", workerConfig.nodeName)
            }
            if (!resp.status.isSuccess()) {
                error("HTTP ${resp.status.value} pulling blob $sha256 for job $jobId")
            }
            return resp.readRawBytes()
        }

        override suspend fun fetchArtifactManifest(jobId: String): VerifiedArtifactManifestDto? {
            val url = "$httpBaseUrl/api/worker/jobs/$jobId/artifacts/manifest"
            val resp = client.get(url) {
                header("X-User-UUID", workerConfig.userUuid)
                header("X-Node-Name", workerConfig.nodeName)
            }
            if (resp.status == HttpStatusCode.NotFound) return null
            if (!resp.status.isSuccess()) {
                error("HTTP ${resp.status.value} fetching artifact manifest for job $jobId")
            }
            return dataJson.decodeFromString(resp.bodyAsText())
        }

        override suspend fun fetchArtifactBlobs(jobId: String, sha256s: List<String>): List<Pair<String, ByteArray>>? {
            if (sha256s.isEmpty()) return emptyList()
            val url = "$httpBaseUrl/api/worker/jobs/$jobId/artifacts/blobs/batch"
            val resp = client.post(url) {
                header("X-User-UUID", workerConfig.userUuid)
                header("X-Node-Name", workerConfig.nodeName)
                contentType(ContentType.Application.Json)
                setBody(dataJson.encodeToString(ArtifactBlobBatchRequest(sha256s)))
            }
            if (!resp.status.isSuccess()) {
                error("HTTP ${resp.status.value} fetching artifact blob batch (${sha256s.size}) for job $jobId")
            }
            return ArtifactBatchCodec.decode(resp.readRawBytes())
        }

        override suspend fun uploadArtifactBlobs(jobId: String, blobs: List<Pair<String, ByteArray>>): Boolean {
            if (blobs.isEmpty()) return true
            val url = "$httpBaseUrl/api/worker/jobs/$jobId/artifacts/blobs"
            val resp = client.post(url) {
                header("X-User-UUID", workerConfig.userUuid)
                header("X-Node-Name", workerConfig.nodeName)
                contentType(ContentType.Application.OctetStream)
                setBody(ArtifactBatchCodec.encode(blobs))
            }
            return resp.status.isSuccess()
        }

        override suspend fun stageVerifiedArtifacts(jobId: String, req: VerifiedArtifactStageRequest): Boolean {
            val url = "$httpBaseUrl/api/worker/jobs/$jobId/artifacts/stage"
            val resp = client.post(url) {
                header("X-User-UUID", workerConfig.userUuid)
                header("X-Node-Name", workerConfig.nodeName)
                contentType(ContentType.Application.Json)
                setBody(dataJson.encodeToString(req))
            }
            return resp.status.isSuccess()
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
