package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.agent.AgentRunService
import dev.voirilyn.voirilean.config.localExecutorConfig
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.dataClass.WorkerNodeId
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.worker.*
import dev.voirilyn.voirilean.workspace.WorkspaceZipBuilder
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
    private val toolchainManager: ToolchainManager,
    private val systemSampler: SystemSampler,
    private val engine: WorkerEngine,
    private val workspaceZipBuilder: WorkspaceZipBuilder,
    private val agentRunServiceProvider: () -> AgentRunService,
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
        override suspend fun send(frame: WorkerFrame): Boolean =
            nodeId != null && outboundFrames?.trySend(frame)?.isSuccess == true

        override suspend fun fetchJobManifest(jobId: String): dev.voirilyn.voirilean.dataClass.JobDispatchManifestDto? =
            nodeId?.let { jobDispatcher.getAuthorizedJobManifest(it, jobId) }

        override suspend fun fetchSourceBlobs(sha256s: List<String>): List<Pair<String, ByteArray>>? =
            nodeId?.let { jobDispatcher.readAuthorizedSourceBlobs(it, sha256s) }

        override suspend fun fetchArtifactManifest(jobId: String, depProjectId: String?, depLeanRev: Long?): VerifiedArtifactManifestDto? =
            nodeId?.let { jobDispatcher.getAuthorizedArtifactManifest(it, jobId, depProjectId?.let(::ProjectId), depLeanRev) }

        override suspend fun fetchArtifactBlobs(sha256s: List<String>): List<Pair<String, ByteArray>>? =
            nodeId?.let { jobDispatcher.readAuthorizedArtifactBlobs(it, sha256s) }

        override suspend fun filterMissingArtifactBlobs(jobId: String, sha256s: List<String>): List<String>? {
            val id = nodeId ?: return null
            if (sha256s.isEmpty()) return emptyList()
            val missing = ArrayList<String>()
            for (chunk in sha256s.map { it.lowercase() }.distinct().chunked(2000)) {
                missing.addAll(jobDispatcher.filterMissingAuthorizedArtifactBlobs(id, jobId, chunk).getOrNull() ?: return null)
            }
            return missing
        }

        override suspend fun uploadArtifactBlobs(jobId: String, blobs: List<Pair<String, ByteArray>>): Boolean =
            nodeId?.let { jobDispatcher.uploadAuthorizedArtifactBlobPairs(it, jobId, blobs).isSuccess } == true

        override suspend fun stageVerifiedArtifacts(jobId: String, req: VerifiedArtifactStageRequest): Boolean =
            nodeId?.let { jobDispatcher.stageAuthorizedJobArtifacts(it, jobId, req).isSuccess } == true

        override suspend fun fetchSandboxWorkspaceZip(runToken: String): ByteArray? =
            agentRunServiceProvider().resolveRunToken(runToken)?.let { p ->
                runCatching { workspaceZipBuilder.buildZip(p.user, overrideWorkUuid = runToken) }.getOrNull()
            }
    }

    suspend fun start() {
        engine.cleanupStaleJobDirs()
        engine.cleanupStaleSandboxes()
        toolchainManager.scanExistingEnvs()
        val hw = systemSampler.hardwareInfo(
            reserveMemoryBytes = 2L * 1024 * 1024 * 1024,
            reserveCpuCores = 1,
        )
        val env = toolchainManager.runtimeSnapshot()
        val rec = workerNodes.upsertBuiltinCentral(
            label = localExecutorConfig.label,
            defaultEnabled = localExecutorConfig.enabled,
            defaultAllowDiagnostic = localExecutorConfig.allowDiagnostic,
            defaultAllowTypecheck = localExecutorConfig.allowTypecheck,
            defaultAllowAcceptance = localExecutorConfig.allowAcceptance,
            defaultPreferRemoteForDiagnostic = localExecutorConfig.preferRemoteForDiagnostic,
            configuredDefaultSlots = hw.recommendedSlots,
            osPlatform = hw.osPlatform,
            cpuCores = hw.cpuCores,
            memoryTotalBytes = hw.memoryTotalBytes,
            diskTotalBytes = hw.diskTotalBytes,
            readyEnvs = env.readyEnvs,
            failedEnvs = env.failedEnvs,
            envVersions = env.envVersions,
        )
        nodeId = rec.id
        engine.applyConfig(rec.toConfigUpdate())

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

        workerRegistry.registerLocal(rec, ::handleFrame, env, engine.sandboxSnapshot())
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
        engine.closeAllSandboxes("central_shutdown")
        heartbeatJob = null
        outboundPumpJob = null
        outboundFrames?.close()
        outboundFrames = null
        nodeId?.let { workerRegistry.unregister(it) }
        runCatching {
            runBlocking { withTimeoutOrNull(2000L) { scope.coroutineContext[Job]?.cancelAndJoin() } }
        }
    }

    private suspend fun emitHeartbeat() {
        val rec = nodeId?.let { workerRegistry.getLive(it)?.record } ?: return
        jobDispatcher.onWorkerFrame(rec, engine.buildHeartbeat(systemSampler.sampleMetrics()))
    }

    private suspend fun handleFrame(frame: WorkerFrame) = inboundMutex.withLock {
        if (nodeId == null) return@withLock
        engine.handleCentralFrame(scope, localTransport, frame)
    }
}
