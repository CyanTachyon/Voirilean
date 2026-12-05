package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.localExecutorConfig
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.dataClass.WorkerNodeRecord
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.worker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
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
    private val cgroupGuard: CgroupGuard,
    private val systemSampler: SystemSampler,
    private val engine: WorkerEngine,
) {
    private val logger = VoirileanLogger.getLogger<CentralLocalExecutor>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var nodeRecord: WorkerNodeRecord? = null

    @Volatile
    private var outboundFrames: Channel<WorkerFrame>? = null

    private var outboundPumpJob: Job? = null
    private var heartbeatJob: Job? = null

    private val localTransport = object : WorkerTransport {
        override suspend fun send(frame: WorkerFrame): Boolean {
            if (nodeRecord == null) return false
            return outboundFrames?.trySend(frame)?.isSuccess == true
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
            cpuCores = hw.cpuCores,
            memoryTotalBytes = hw.memoryTotalBytes,
            diskTotalBytes = hw.diskTotalBytes,
            sandboxed = cgroupGuard.isSandboxedAvailable(),
            readyEnvs = env.readyEnvs,
            preparingEnvs = env.preparingEnvs,
            failedEnvs = env.failedEnvs,
            envVersions = env.envVersions,
        )
        nodeRecord = rec
        engine.initConfig(rec.configuredSlots, rec.enabled, rec.allowDiagnostic, rec.allowAcceptance)

        outboundPumpJob?.cancel()
        outboundFrames?.close()
        val channel = Channel<WorkerFrame>(Channel.UNLIMITED)
        outboundFrames = channel
        outboundPumpJob = scope.launch {
            for (frame in channel) {
                val currentRec = nodeRecord ?: continue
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
        nodeRecord?.let { workerRegistry.unregisterLocal(it.id) }
        scope.cancel()
    }

    private fun emitHeartbeat() {
        val rec = nodeRecord ?: return
        val metrics = systemSampler.sampleMetrics()
        telemetryStore.recordWorkerHeartbeat(rec.id, metrics)
        workerRegistry.updateHeartbeat(rec.id, engine.buildHeartbeat(metrics))
    }

    private suspend fun handleFrame(frame: WorkerFrame) {
        val rec = nodeRecord ?: return
        engine.handleCentralFrame(scope, localTransport, frame) { prevEnabled, cfgFrame ->
            nodeRecord = workerRegistry.getLive(rec.id)?.record ?: rec
            if (!prevEnabled && cfgFrame.enabled && runtimeConfig.autoProvision) {
                scope.launch {
                    runCatching { jobDispatcher.provisionNode(rec.id) }
                }
            }
        }
    }
}
