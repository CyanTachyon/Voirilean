package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.config.localExecutorConfig
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.worker.CgroupGuard
import dev.voirilyn.voirilean.worker.LeanExecutor
import dev.voirilyn.voirilean.worker.SystemSampler
import dev.voirilyn.voirilean.worker.ToolchainManager
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

class CentralLocalExecutor(
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val runtimeProvisionManager: RuntimeProvisionManager,
    private val jobDispatcher: JobDispatcher,
    private val telemetryStore: TelemetryStore,
    private val toolchainManager: ToolchainManager,
    private val leanExecutor: LeanExecutor,
    private val cgroupGuard: CgroupGuard,
    private val systemSampler: SystemSampler,
) {
    private val logger = VoirileanLogger.getLogger<CentralLocalExecutor>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busySlots = ConcurrentHashMap.newKeySet<Int>()
    private val runningJobs = ConcurrentHashMap<String, Job>()
    private val cancelledJobs = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var nodeRecord: WorkerNodeRecord? = null

    @Volatile
    private var configuredSlots: Int = 1

    @Volatile
    private var enabled: Boolean = true

    @Volatile
    private var allowDiagnostic: Boolean = true

    @Volatile
    private var allowAcceptance: Boolean = true

    private var heartbeatJob: Job? = null

    suspend fun start() {
        toolchainManager.scanExistingLocks()
        val hw = systemSampler.hardwareInfo()
        val conservativeDefault = if (capacityConfig.defaultSlots > 0) {
            capacityConfig.defaultSlots.coerceIn(1, hw.hardwareMaxSlots)
        } else {
            // Reserve 1 core & 2 GiB headroom for central web/DB/coordinator loops
            val memSlots = ((hw.memoryTotalBytes - 2L * 1024 * 1024 * 1024).coerceAtLeast(3L * 1024 * 1024 * 1024) / (3L * 1024 * 1024 * 1024)).toInt()
            val cpuSlots = ((hw.cpuCores - 1).coerceAtLeast(1) / 2).coerceAtLeast(1)
            minOf(memSlots, cpuSlots, hw.hardwareMaxSlots).coerceAtLeast(1)
        }
        val hostname = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("localhost")
        val rec = workerNodes.upsertBuiltinCentral(
            label = localExecutorConfig.label,
            defaultEnabled = localExecutorConfig.enabled,
            defaultAllowDiagnostic = localExecutorConfig.allowDiagnostic,
            defaultAllowAcceptance = localExecutorConfig.allowAcceptance,
            defaultPreferRemoteForDiagnostic = localExecutorConfig.preferRemoteForDiagnostic,
            configuredDefaultSlots = conservativeDefault,
            hardwareMaxSlots = hw.hardwareMaxSlots,
            hostname = hostname,
            cpuCores = hw.cpuCores,
            memoryTotalBytes = hw.memoryTotalBytes,
            diskTotalBytes = hw.diskTotalBytes,
            sandboxed = cgroupGuard.isSandboxedAvailable(),
            readyLocks = toolchainManager.listReadyLocks(),
            preparingLocks = toolchainManager.listPreparingLocks(),
            failedLocks = toolchainManager.listFailedLocks(),
            lockVersions = toolchainManager.lockVersions(),
        )
        nodeRecord = rec
        configuredSlots = rec.configuredSlots
        enabled = rec.enabled
        allowDiagnostic = rec.allowDiagnostic
        allowAcceptance = rec.allowAcceptance

        workerRegistry.registerLocal(
            record = rec,
            localHandler = ::handleFrame,
            readyLocks = toolchainManager.listReadyLocks(),
            preparingLocks = toolchainManager.listPreparingLocks(),
            failedLocks = toolchainManager.listFailedLocks(),
            lockVersions = toolchainManager.lockVersions(),
        )

        val initialMetrics = systemSampler.sampleMetrics()
        telemetryStore.recordWorkerHeartbeat(rec.id, initialMetrics)
        workerRegistry.updateHeartbeat(
            rec.id,
            WorkerFrame.WorkerHeartbeat(
                ts = Clock.System.now(),
                busySlots = emptyList(),
                freeSlots = (0 until configuredSlots).toList(),
                runningJobIds = emptyList(),
                readyLocks = toolchainManager.listReadyLocks(),
                preparingLocks = toolchainManager.listPreparingLocks(),
                failedLocks = toolchainManager.listFailedLocks(),
                lockVersions = toolchainManager.lockVersions(),
                metrics = initialMetrics,
            )
        )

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
                runCatching { runtimeProvisionManager.provisionMissingForNode(rec.id) }
            }
        }
    }

    fun stop() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        nodeRecord?.let { workerRegistry.unregisterLocal(it.id) }
        scope.cancel()
    }

    private fun emitHeartbeat() {
        val rec = nodeRecord ?: return
        val metrics = systemSampler.sampleMetrics()
        telemetryStore.recordWorkerHeartbeat(rec.id, metrics)
        workerRegistry.updateHeartbeat(
            rec.id,
            WorkerFrame.WorkerHeartbeat(
                ts = Clock.System.now(),
                busySlots = busySlots.toList(),
                freeSlots = (0 until configuredSlots).filter { it !in busySlots },
                runningJobIds = runningJobs.keys.toList(),
                readyLocks = toolchainManager.listReadyLocks(),
                preparingLocks = toolchainManager.listPreparingLocks(),
                failedLocks = toolchainManager.listFailedLocks(),
                lockVersions = toolchainManager.lockVersions(),
                metrics = metrics,
            )
        )
    }

    private suspend fun handleFrame(frame: WorkerFrame) {
        val rec = nodeRecord ?: return
        when (frame) {
            is WorkerFrame.CentralPrepareRuntime -> triggerPrepareRuntime(rec, frame.spec)
            is WorkerFrame.CentralConfigUpdate -> {
                val prevEnabled = enabled
                configuredSlots = frame.configuredSlots
                enabled = frame.enabled
                allowDiagnostic = frame.allowDiagnostic
                allowAcceptance = frame.allowAcceptance
                nodeRecord = workerNodes.findById(rec.id) ?: rec
                if (!prevEnabled && frame.enabled && runtimeConfig.autoProvision) {
                    scope.launch {
                        runCatching { runtimeProvisionManager.provisionMissingForNode(rec.id) }
                    }
                }
            }
            is WorkerFrame.CentralJobAssign -> handleJobAssign(rec, frame)
            is WorkerFrame.CentralJobCancel -> {
                if (runningJobs.containsKey(frame.jobId)) {
                    cancelledJobs.add(frame.jobId)
                } else {
                    scope.launch {
                        jobDispatcher.onWorkerFrame(
                            nodeRecord ?: rec,
                            WorkerFrame.WorkerCancelAck(
                                ts = Clock.System.now(),
                                jobId = frame.jobId,
                                state = "CANCELLED",
                            )
                        )
                    }
                }
            }
            else -> Unit
        }
    }

    private fun triggerPrepareRuntime(rec: WorkerNodeRecord, spec: RuntimeSourceSpec) {
        if (toolchainManager.isReady(spec.runtimeLockSha256) || spec.runtimeLockSha256 in toolchainManager.listPreparingLocks()) {
            return
        }
        scope.launch {
            val res = toolchainManager.prepareRuntime(spec) { stage, msg ->
                jobDispatcher.onWorkerFrame(
                    nodeRecord ?: rec,
                    WorkerFrame.WorkerRuntimeProgress(
                        ts = Clock.System.now(),
                        runtimeLockSha256 = spec.runtimeLockSha256,
                        leanToolchain = spec.leanToolchain,
                        stage = stage,
                        message = msg,
                    )
                )
            }
            if (res.isSuccess) {
                jobDispatcher.onWorkerFrame(
                    nodeRecord ?: rec,
                    WorkerFrame.WorkerRuntimeReady(
                        ts = Clock.System.now(),
                        runtimeLockSha256 = spec.runtimeLockSha256,
                        leanToolchain = spec.leanToolchain,
                    )
                )
            } else {
                jobDispatcher.onWorkerFrame(
                    nodeRecord ?: rec,
                    WorkerFrame.WorkerRuntimeFailed(
                        ts = Clock.System.now(),
                        runtimeLockSha256 = spec.runtimeLockSha256,
                        leanToolchain = spec.leanToolchain,
                        reason = res.exceptionOrNull()?.message ?: "Provision failed",
                    )
                )
            }
        }
    }

    private fun handleJobAssign(rec: WorkerNodeRecord, assign: WorkerFrame.CentralJobAssign) {
        if (!enabled) {
            scope.launch {
                jobDispatcher.onWorkerFrame(
                    rec,
                    WorkerFrame.WorkerJobRejected(Clock.System.now(), assign.jobId, true, "Built-in central executor is disabled")
                )
            }
            return
        }
        if (!toolchainManager.isReady(assign.runtimeLockSha256)) {
            scope.launch {
                jobDispatcher.onWorkerFrame(
                    rec,
                    WorkerFrame.WorkerJobRejected(
                        Clock.System.now(),
                        assign.jobId,
                        true,
                        "Runtime lock ${assign.runtimeLockSha256.take(12)} not ready on central",
                    )
                )
            }
            return
        }
        val slot = (0 until configuredSlots).firstOrNull { busySlots.add(it) }
        if (slot == null) {
            scope.launch {
                jobDispatcher.onWorkerFrame(
                    rec,
                    WorkerFrame.WorkerJobRejected(Clock.System.now(), assign.jobId, true, "All central slots are busy")
                )
            }
            return
        }

        val hw = systemSampler.hardwareInfo()
        val budget = cgroupGuard.computeBudget(slot, configuredSlots, hw.memoryTotalBytes, hw.cpuCores, assign.maxSeconds)

        val job = scope.launch(start = CoroutineStart.LAZY) {
            var logOffset = 0L
            try {
                // Accept asynchronously after JobDispatcher finishes registering pendingByJob
                yield()
                jobDispatcher.onWorkerFrame(
                    nodeRecord ?: rec,
                    WorkerFrame.WorkerJobAccepted(
                        ts = Clock.System.now(),
                        jobId = assign.jobId,
                        slotIndex = slot,
                        memoryBudgetBytes = budget.memoryBytes,
                        threads = budget.threads,
                        missingBlobs = emptyList(),
                    )
                )
                val outcome = leanExecutor.execute(
                    assign = assign,
                    budget = budget,
                    cgroupGuard = cgroupGuard,
                    onPhaseAndLog = { phase, chunk ->
                        jobDispatcher.onWorkerFrame(
                            nodeRecord ?: rec,
                            WorkerFrame.WorkerJobProgress(
                                ts = Clock.System.now(),
                                jobId = assign.jobId,
                                phase = phase,
                                logOffset = logOffset,
                                logChunk = chunk,
                            )
                        )
                        logOffset += chunk.toByteArray(Charsets.UTF_8).size
                    },
                    isCancelled = { cancelledJobs.contains(assign.jobId) },
                )
                jobDispatcher.onWorkerFrame(
                    nodeRecord ?: rec,
                    WorkerFrame.WorkerJobResult(
                        ts = Clock.System.now(),
                        jobId = assign.jobId,
                        category = assign.category,
                        state = outcome.state,
                        exitCode = outcome.exitCode,
                        auditPassed = outcome.auditPassed,
                        auditedDeclarations = outcome.auditedDeclarations,
                        sourceTreeHash = assign.sourceTreeHash,
                        runtimeLockSha256 = assign.runtimeLockSha256,
                        buildSeedUsed = outcome.buildSeedUsed,
                        oomKilled = outcome.oomKilled,
                        retryable = outcome.retryable,
                        durationMs = outcome.durationMs,
                        reason = outcome.reason,
                        prepareMs = outcome.prepareMs,
                        buildMs = outcome.buildMs,
                        auditMs = outcome.auditMs,
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.warning("Built-in central job ${assign.jobId} execution failed: ${t.message}", t)
                jobDispatcher.onWorkerFrame(
                    nodeRecord ?: rec,
                    WorkerFrame.WorkerJobResult(
                        ts = Clock.System.now(),
                        jobId = assign.jobId,
                        category = assign.category,
                        state = "RESOURCE_FAILED",
                        exitCode = 125,
                        auditPassed = false,
                        auditedDeclarations = 0,
                        sourceTreeHash = assign.sourceTreeHash,
                        runtimeLockSha256 = assign.runtimeLockSha256,
                        buildSeedUsed = false,
                        oomKilled = false,
                        retryable = true,
                        durationMs = 0L,
                        reason = t.message,
                    )
                )
            } finally {
                val wasCancelled = cancelledJobs.remove(assign.jobId)
                runningJobs.remove(assign.jobId)
                busySlots.remove(slot)
                if (wasCancelled) {
                    runCatching {
                        withContext(NonCancellable) {
                            jobDispatcher.onWorkerFrame(
                                nodeRecord ?: rec,
                                WorkerFrame.WorkerCancelAck(
                                    ts = Clock.System.now(),
                                    jobId = assign.jobId,
                                    state = "CANCELLED",
                                )
                            )
                        }
                    }
                }
            }
        }
        runningJobs[assign.jobId] = job
        job.start()
    }
}
