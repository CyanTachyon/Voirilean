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

class WorkerWsClient(
    private val systemSampler: SystemSampler,
    private val toolchainManager: ToolchainManager,
    private val engine: WorkerEngine,
) {
    private val logger = VoirileanLogger.getLogger<WorkerWsClient>()
    private val client = createWorkerHttpClient()
    private val sendMutex = Mutex()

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

    suspend fun connectLoop(scope: CoroutineScope) {
        engine.cleanupStaleJobDirs()
        toolchainManager.scanExistingEnvs()
        var backoff = workerConfig.reconnectInitialMs.coerceAtLeast(500)
        while (scope.isActive) {
            val startedAtMs = System.currentTimeMillis()
            try {
                val closeReason = runConnection(scope)
                if (System.currentTimeMillis() - startedAtMs >= 10_000L) {
                    backoff = workerConfig.reconnectInitialMs.coerceAtLeast(500)
                }
                if (scope.isActive) {
                    val reasonDesc = closeReason?.let { "${it.code} ${it.message}".trim() } ?: "EOF / connection closed"
                    logger.warning("WebSocket connection to central closed ($reasonDesc); reconnecting in ${backoff}ms")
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
    }

    private suspend fun runConnection(scope: CoroutineScope): CloseReason? {
        val (url, _) = WorkerServerUrls.resolveEndpoints(workerConfig.serverUrl)
        logger.info("Connecting worker WebSocket to $url (node=${workerConfig.nodeName})")
        var closedReason: CloseReason? = null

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
                    runCatching {
                        val msg = wsJson.decodeFromString(WorkerFrame.serializer(), frame.readText())
                        engine.handleCentralFrame(
                            scope = scope,
                            transport = transport,
                            frame = msg,
                            onHeartbeatInterval = { sec -> heartbeatIntervalSec = sec.coerceIn(5L, 300L) },
                        )
                    }.onFailure { err ->
                        logger.warning("Failed decoding/handling control frame from central: ${err.message}")
                    }
                }
                closedReason = runCatching { withTimeoutOrNull(500L) { closeReason.await() } }.getOrNull()
            } finally {
                hbJob.cancel()
                if (currentSession === this) currentSession = null
            }
        }
        return closedReason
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
