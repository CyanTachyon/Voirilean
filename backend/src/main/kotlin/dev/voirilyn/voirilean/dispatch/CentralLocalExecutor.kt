package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.localExecutorConfig
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.dataClass.WorkerNodeId
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.worker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds

/**
 * Built-in local executor hosted inside Central. Delegates all slot/job/runtime
 * execution logic to the shared [WorkerEngine] over an asynchronous in-process
 * [Channel]-backed [WorkerTransport] so outbound frames never re-enter [JobDispatcher] synchronously.
 */
class CentralLocalExecutor(
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val jobDispatcher: JobDispatcher,
    private val telemetryStore: TelemetryStore,
    private val toolchainManager: ToolchainManager,
    private val systemSampler: SystemSampler,
    private val engine: WorkerEngine,
) {
    private val logger = VoirileanLogger.getLogger<CentralLocalExecutor>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inboundMutex = Mutex()

    @Volatile
    private var nodeId: WorkerNodeId? = null

    @Volatile
    private var outboundFrames: Channel<WorkerFrame>? = null

    private var outboundPumpJob: Job? = null
    private var heartbeatJob: Job? = null

    private val localTransport = object : WorkerTransport {
        override suspend fun send(frame: WorkerFrame): Boolean {
            if (nodeId == null) return false
            return outboundFrames?.trySend(frame)?.isSuccess == true
        }

        override suspend fun fetchArtifactManifest(
            jobId: String,
            depProjectId: String?,
            depLeanRev: Long?,
        ): VerifiedArtifactManifestDto? {
            val id = nodeId ?: return null
            val depPid = depProjectId?.let { dev.voirilyn.voirilean.dataClass.ProjectId(it) }
            return jobDispatcher.getAuthorizedArtifactManifest(id, jobId, depPid, depLeanRev)
        }

        override suspend fun fetchArtifactBlobs(jobId: String, sha256s: List<String>): List<Pair<String, ByteArray>>? {
            val id = nodeId ?: return null
            return jobDispatcher.readAuthorizedArtifactBlobs(id, jobId, sha256s)
        }

        override suspend fun filterMissingArtifactBlobs(jobId: String, sha256s: List<String>): List<String>? {
            val id = nodeId ?: return null
            if (sha256s.isEmpty()) return emptyList()
            val missing = ArrayList<String>()
            for (chunk in sha256s.map { it.lowercase() }.distinct().chunked(2000)) {
                val part = jobDispatcher.filterMissingAuthorizedArtifactBlobs(id, jobId, chunk).getOrNull()
                    ?: return null
                missing.addAll(part)
            }
            return missing
        }

        override suspend fun uploadArtifactBlobs(jobId: String, blobs: List<Pair<String, ByteArray>>): Boolean {
            val id = nodeId ?: return false
            return jobDispatcher.uploadAuthorizedArtifactBlobPairs(id, jobId, blobs).isSuccess
        }

        override suspend fun stageVerifiedArtifacts(jobId: String, req: VerifiedArtifactStageRequest): Boolean {
            val id = nodeId ?: return false
            return jobDispatcher.stageAuthorizedJobArtifacts(id, jobId, req).isSuccess
        }
    }

    suspend fun start() {
        engine.cleanupStaleJobDirs()
        toolchainManager.scanExistingEnvs()
        val hw = systemSampler.hardwareInfo(
            reserveMemoryBytes = 2L * 1024 * 1024 * 1024,
            reserveCpuCores = 1,
        )
        val env = toolchainManager.runtimeSnapshot()
        val hostname = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("localhost")
        val rec = workerNodes.upsertBuiltinCentral(
            label = localExecutorConfig.label,
            defaultEnabled = localExecutorConfig.enabled,
            defaultAllowDiagnostic = localExecutorConfig.allowDiagnostic,
            defaultAllowAcceptance = localExecutorConfig.allowAcceptance,
            defaultPreferRemoteForDiagnostic = localExecutorConfig.preferRemoteForDiagnostic,
            configuredDefaultSlots = hw.recommendedSlots,
            hardwareMaxSlots = hw.hardwareMaxSlots,
            hostname = hostname,
            osPlatform = hw.osPlatform,
            cpuCores = hw.cpuCores,
            memoryTotalBytes = hw.memoryTotalBytes,
            diskTotalBytes = hw.diskTotalBytes,
            readyEnvs = env.readyEnvs,
            failedEnvs = env.failedEnvs,
            envVersions = env.envVersions,
        )
        nodeId = rec.id
        engine.initConfig(rec.configuredSlots, rec.enabled, rec.allowDiagnostic, rec.allowAcceptance)

        outboundPumpJob?.cancel()
        outboundFrames?.close()
        val channel = Channel<WorkerFrame>(Channel.UNLIMITED)
        outboundFrames = channel
        outboundPumpJob = scope.launch {
            for (frame in channel) {
                val id = nodeId ?: continue
                val currentRec = workerRegistry.getLive(id)?.record ?: continue
                runCatching { jobDispatcher.onWorkerFrame(currentRec, frame) }.onFailure {
                    logger.warning("Local executor outbound frame handling failed: ${it.message}", it)
                }
            }
        }

        workerRegistry.registerLocal(rec, ::handleFrame, env)
        emitHeartbeat()

        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(15.seconds)
                runCatching { emitHeartbeat() }.onFailure {
                    logger.warning("Built-in central heartbeat failed: ${it.message}")
                }
            }
        }

        if (rec.enabled && runtimeConfig.autoProvision) {
            scope.launch {
                runCatching { jobDispatcher.provisionNode(rec.id) }
            }
        }
    }

    fun stop() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        outboundPumpJob?.cancel()
        outboundPumpJob = null
        outboundFrames?.close()
        outboundFrames = null
        nodeId?.let { id ->
            workerRegistry.unregisterLocal(id)
            runCatching {
                runBlocking { workerNodes.markDisconnected(id, kotlinx.datetime.Clock.System.now()) }
            }
        }
        val parentJob = scope.coroutineContext[Job]
        scope.cancel()
        if (parentJob != null) {
            runCatching {
                runBlocking {
                    withTimeoutOrNull(2000L) { parentJob.join() }
                }
            }
        }
    }

    private suspend fun emitHeartbeat() {
        val id = nodeId ?: return
        val metrics = systemSampler.sampleMetrics()
        telemetryStore.recordWorkerHeartbeat(id, metrics)
        jobDispatcher.onWorkerRuntimeHeartbeat(id, engine.buildHeartbeat(metrics))
    }

    private suspend fun handleFrame(frame: WorkerFrame) = inboundMutex.withLock {
        if (nodeId == null) return@withLock
        engine.handleCentralFrame(scope, localTransport, frame)
    }
}
