package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.workerConfig
import dev.voirilyn.voirilean.dataClass.BlobBinaryCodec
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import dev.voirilyn.voirilean.utils.createWorkerHttpClient
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock

class WorkerWsClient(
    private val blobCache: BlobCache,
    private val cgroupGuard: CgroupGuard,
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
    private var heartbeatIntervalSec: Long = workerConfig.heartbeatIntervalSeconds.coerceAtLeast(5)

    private val transport = object : WorkerTransport {
        override val isLocal: Boolean = false
        override suspend fun send(frame: WorkerFrame): Boolean = sendControlFrame(frame)
    }

    fun close() {
        runCatching { client.close() }
    }

    suspend fun connectLoop(scope: CoroutineScope) {
        toolchainManager.scanExistingEnvs()
        var backoff = workerConfig.reconnectInitialMs.coerceAtLeast(500)
        while (scope.isActive) {
            try {
                runConnection(scope)
                backoff = workerConfig.reconnectInitialMs.coerceAtLeast(500)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.warning("WebSocket connection to central failed: ${e.message}; retrying in ${backoff}ms")
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(workerConfig.reconnectMaxMs.coerceAtLeast(1000))
        }
    }

    private suspend fun runConnection(scope: CoroutineScope) {
        val url = "${if (workerConfig.useTls) "wss" else "ws"}://${workerConfig.centralHost}:${workerConfig.centralPort}${workerConfig.wsPath}"
        logger.info("Connecting worker WebSocket to $url (node=${workerConfig.nodeName})")

        client.webSocket(
            urlString = url,
            request = {
                header("X-User-UUID", workerConfig.userUuid)
                header("X-Node-Name", workerConfig.nodeName)
                header("X-Worker-Protocol", "1")
            }
        ) {
            currentSession = this
            val hw = systemSampler.hardwareInfo()

            sendControlFrame(
                WorkerFrame.WorkerHello(
                    ts = Clock.System.now(),
                    protocolVersion = 1,
                    nodeName = workerConfig.nodeName,
                    hostname = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("localhost"),
                    readyEnvs = toolchainManager.listReadyEnvs(),
                    preparingEnvs = toolchainManager.listPreparingEnvs(),
                    failedEnvs = toolchainManager.listFailedEnvs(),
                    envVersions = toolchainManager.envVersions(),
                    sandboxed = cgroupGuard.isSandboxedAvailable(),
                    hardware = WorkerFrame.HardwareProfile(
                        cpuCores = hw.cpuCores,
                        memoryTotalBytes = hw.memoryTotalBytes,
                        diskTotalBytes = hw.diskTotalBytes,
                        recommendedSlots = hw.recommendedSlots,
                        hardwareMaxSlots = hw.hardwareMaxSlots,
                    ),
                    runningJobs = engine.runningJobBriefs(),
                )
            )
            engine.flushPendingResults(transport)

            val hbJob = launch {
                while (isActive) {
                    delay(heartbeatIntervalSec.coerceAtLeast(5) * 1000L)
                    sendControlFrame(engine.buildHeartbeat())
                }
            }

            try {
                for (frame in incoming) {
                    when (frame) {
                        is Frame.Text -> {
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
                        is Frame.Binary -> {
                            runCatching {
                                val chunk = BlobBinaryCodec.decode(frame.data)
                                blobCache.putChunk(chunk.sha256Bytes, chunk.totalSize, chunk.offset, chunk.payload)
                            }.onFailure { err ->
                                logger.warning("Failed decoding/storing binary blob chunk: ${err.message}")
                            }
                        }
                        else -> Unit
                    }
                }
            } finally {
                hbJob.cancel()
                if (currentSession === this) currentSession = null
                engine.onTransportDisconnected()
            }
        }
    }

    private suspend fun sendControlFrame(frame: WorkerFrame): Boolean {
        val sess = currentSession ?: return false
        val json = wsJson.encodeToString(WorkerFrame.serializer(), frame)
        return runCatching {
            sendMutex.withLock {
                sess.send(Frame.Text(json))
            }
            true
        }.getOrDefault(false)
    }
}
