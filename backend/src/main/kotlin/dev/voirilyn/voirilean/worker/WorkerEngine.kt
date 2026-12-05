package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.logger.VoirileanLogger
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Transport abstraction between [WorkerEngine] and Central (either remote WebSocket
 * in [WorkerWsClient] or in-process dispatch in `CentralLocalExecutor`).
 */
interface WorkerTransport {
    val isLocal: Boolean
    suspend fun send(frame: WorkerFrame): Boolean
}

/**
 * Shared slot management, runtime preparation, job cancellation, and Lean execution engine
 * used by both standalone Worker nodes and the built-in Central executor.
 */
class WorkerEngine(
    private val blobCache: BlobCache,
    private val cgroupGuard: CgroupGuard,
    private val systemSampler: SystemSampler,
    private val leanExecutor: LeanExecutor,
    private val toolchainManager: ToolchainManager,
) {
    private val logger = VoirileanLogger.getLogger<WorkerEngine>()

    @Volatile var configuredSlots: Int = 1
    @Volatile var enabled: Boolean = true
    @Volatile var allowDiagnostic: Boolean = true
    @Volatile var allowAcceptance: Boolean = false

    private val slotLock = Any()
    private val busySlots = ConcurrentHashMap.newKeySet<Int>()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val jobSlots = ConcurrentHashMap<String, Int>()
    private val cancelledJobs = ConcurrentHashMap.newKeySet<String>()
    private val awaitingBlobs = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val pendingResults = ConcurrentLinkedQueue<WorkerFrame.WorkerJobResult>()

    fun initConfig(slots: Int, enabled: Boolean, allowDiagnostic: Boolean, allowAcceptance: Boolean) {
        this.configuredSlots = slots
        this.enabled = enabled
        this.allowDiagnostic = allowDiagnostic
        this.allowAcceptance = allowAcceptance
    }

    fun runningJobBriefs(): List<WorkerFrame.RunningJobBrief> =
        jobSlots.entries.map { (jid, sl) ->
            WorkerFrame.RunningJobBrief(jobId = jid, slotIndex = sl, phase = JobPhase.COMPILING)
        }

    fun buildHeartbeat(metrics: WorkerFrame.TelemetryMetrics = systemSampler.sampleMetrics()): WorkerFrame.WorkerHeartbeat {
        val busy = busySlots.toList().sorted()
        val free = (0 until configuredSlots).filter { it !in busySlots }
        return WorkerFrame.WorkerHeartbeat(
            ts = Clock.System.now(),
            metrics = metrics,
            busySlots = busy,
            freeSlots = free,
            runningJobIds = activeJobs.keys.toList(),
            readyEnvs = toolchainManager.listReadyEnvs(),
            preparingEnvs = toolchainManager.listPreparingEnvs(),
            failedEnvs = toolchainManager.listFailedEnvs(),
            envVersions = toolchainManager.envVersions(),
        )
    }

    suspend fun flushPendingResults(transport: WorkerTransport) {
        while (true) {
            val queued = pendingResults.peek() ?: break
            if (transport.send(queued)) {
                pendingResults.poll()
            } else {
                break
            }
        }
    }

    fun onTransportDisconnected() {
        for ((jid, def) in awaitingBlobs.entries.toList()) {
            awaitingBlobs.remove(jid, def)
            def.cancel(CancellationException("Worker transport disconnected while awaiting blobs"))
        }
    }

    suspend fun handleCentralFrame(
        scope: CoroutineScope,
        transport: WorkerTransport,
        frame: WorkerFrame,
        onConfigUpdated: (suspend (prevEnabled: Boolean, frame: WorkerFrame.CentralConfigUpdate) -> Unit)? = null,
    ) {
        when (frame) {
            is WorkerFrame.CentralWelcome -> {
                initConfig(frame.configuredSlots, frame.enabled, frame.allowDiagnostic, frame.allowAcceptance)
                logger.info("Central welcome: nodeId=${frame.nodeId}, slots=$configuredSlots, requiredEnvs=${frame.requiredEnvs.size}")
                for (spec in frame.requiredEnvs) {
                    triggerPrepareRuntime(scope, transport, spec)
                }
            }
            is WorkerFrame.CentralPrepareRuntime -> {
                logger.info("Received CentralPrepareRuntime for env=${frame.spec.runtimeEnvHash.take(12)} (${frame.spec.leanToolchain})")
                triggerPrepareRuntime(scope, transport, frame.spec)
            }
            is WorkerFrame.CentralConfigUpdate -> {
                val prevEnabled = enabled
                initConfig(frame.configuredSlots, frame.enabled, frame.allowDiagnostic, frame.allowAcceptance)
                logger.info("Updated worker config from central: slots=$configuredSlots, enabled=$enabled, diag=$allowDiagnostic, accept=$allowAcceptance")
                onConfigUpdated?.invoke(prevEnabled, frame)
            }
            is WorkerFrame.CentralJobAssign -> {
                handleJobAssign(scope, transport, frame)
            }
            is WorkerFrame.CentralBlobsComplete -> {
                awaitingBlobs.remove(frame.jobId)?.complete(Unit)
            }
            is WorkerFrame.CentralJobCancel -> {
                val hadJob = activeJobs.containsKey(frame.jobId) || awaitingBlobs.containsKey(frame.jobId)
                if (hadJob) {
                    cancelledJobs.add(frame.jobId)
                    awaitingBlobs.remove(frame.jobId)?.cancel()
                } else {
                    val ack = WorkerFrame.WorkerCancelAck(Clock.System.now(), frame.jobId, "CANCELLED")
                    if (transport.isLocal) {
                        scope.launch { transport.send(ack) }
                    } else {
                        transport.send(ack)
                    }
                }
            }
            else -> Unit
        }
    }

    fun triggerPrepareRuntime(scope: CoroutineScope, transport: WorkerTransport, spec: RuntimeSourceSpec) {
        if (toolchainManager.isReady(spec.runtimeEnvHash) || spec.runtimeEnvHash in toolchainManager.listPreparingEnvs()) {
            return
        }
        scope.launch(Dispatchers.IO) {
            val res = toolchainManager.prepareRuntime(spec) { stage, message ->
                transport.send(
                    WorkerFrame.WorkerRuntimeProgress(
                        ts = Clock.System.now(),
                        runtimeEnvHash = spec.runtimeEnvHash,
                        leanToolchain = spec.leanToolchain,
                        stage = stage,
                        message = message,
                    )
                )
            }
            if (res.isSuccess) {
                transport.send(
                    WorkerFrame.WorkerRuntimeReady(
                        ts = Clock.System.now(),
                        runtimeEnvHash = spec.runtimeEnvHash,
                        leanToolchain = spec.leanToolchain,
                    )
                )
            } else {
                transport.send(
                    WorkerFrame.WorkerRuntimeFailed(
                        ts = Clock.System.now(),
                        runtimeEnvHash = spec.runtimeEnvHash,
                        leanToolchain = spec.leanToolchain,
                        reason = res.exceptionOrNull()?.message ?: "Provision failed",
                    )
                )
            }
        }
    }

    private suspend fun sendReject(scope: CoroutineScope, transport: WorkerTransport, jobId: String, reason: String) {
        val rej = WorkerFrame.WorkerJobRejected(Clock.System.now(), jobId, true, reason)
        if (transport.isLocal) {
            scope.launch { transport.send(rej) }
        } else {
            transport.send(rej)
        }
    }

    private suspend fun handleJobAssign(
        scope: CoroutineScope,
        transport: WorkerTransport,
        assign: WorkerFrame.CentralJobAssign,
    ) {
        if (!enabled) {
            sendReject(scope, transport, assign.jobId, "Node is disabled")
            return
        }
        if (!toolchainManager.isReady(assign.runtimeEnvHash)) {
            sendReject(scope, transport, assign.jobId, "Runtime env ${assign.runtimeEnvHash.take(12)} not ready on worker")
            return
        }
        val slot = synchronized(slotLock) {
            if (busySlots.size >= configuredSlots) {
                null
            } else {
                (0 until configuredSlots).firstOrNull { busySlots.add(it) }
            }
        }
        if (slot == null) {
            sendReject(scope, transport, assign.jobId, "All slots are busy")
            return
        }

        val hw = systemSampler.hardwareInfo()
        val budget = cgroupGuard.computeBudget(slot, configuredSlots, hw.memoryTotalBytes, hw.cpuCores, assign.maxSeconds)

        val missing = if (transport.isLocal) {
            emptyList()
        } else {
            assign.manifest.values.map { it.sha256 }.distinct().filterNot { blobCache.hasBlob(it) }
        }
        val blobsDeferred = if (missing.isEmpty()) null else CompletableDeferred<Unit>().also {
            awaitingBlobs[assign.jobId] = it
        }

        val acceptedFrame = WorkerFrame.WorkerJobAccepted(
            ts = Clock.System.now(),
            jobId = assign.jobId,
            slotIndex = slot,
            memoryBudgetBytes = budget.memoryBytes,
            threads = budget.threads,
            missingBlobs = missing,
        )

        if (!transport.isLocal) {
            if (!transport.send(acceptedFrame)) {
                awaitingBlobs.remove(assign.jobId)
                synchronized(slotLock) { busySlots.remove(slot) }
                return
            }
        }

        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var logOffset = 0L
            try {
                if (transport.isLocal) {
                    // Yield so JobDispatcher finishes returning from sendFrame before re-entering onWorkerFrame
                    yield()
                    if (!transport.send(acceptedFrame)) return@launch
                }
                if (blobsDeferred != null) {
                    withTimeout(120_000L) { blobsDeferred.await() }
                }
                val outcome = leanExecutor.execute(
                    assign = assign,
                    budget = budget,
                    cgroupGuard = cgroupGuard,
                    onPhaseAndLog = { phase, chunk ->
                        transport.send(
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
                if (outcome.state != "CANCELLED") {
                    val resultFrame = WorkerFrame.WorkerJobResult(
                        ts = Clock.System.now(),
                        jobId = assign.jobId,
                        attempt = assign.attempt,
                        kind = assign.kind,
                        state = outcome.state,
                        exitCode = outcome.exitCode,
                        runtimeEnvHash = assign.runtimeEnvHash,
                        auditPassed = outcome.auditPassed,
                        auditedDeclarations = outcome.auditedDeclarations,
                        buildSeedUsed = outcome.buildSeedUsed,
                        oomKilled = outcome.oomKilled,
                        retryable = outcome.retryable,
                        durationMs = outcome.durationMs,
                        reason = outcome.reason,
                        prepareMs = outcome.prepareMs,
                        buildMs = outcome.buildMs,
                        auditMs = outcome.auditMs,
                    )
                    if (!transport.send(resultFrame) && !transport.isLocal) {
                        pendingResults.offer(resultFrame)
                    }
                }
            } catch (e: CancellationException) {
                if (!cancelledJobs.contains(assign.jobId)) {
                    throw e
                }
            } catch (t: Throwable) {
                logger.warning("Worker job ${assign.jobId} execution error: ${t.message}", t)
                val errFrame = WorkerFrame.WorkerJobResult(
                    ts = Clock.System.now(),
                    jobId = assign.jobId,
                    attempt = assign.attempt,
                    kind = assign.kind,
                    state = "RESOURCE_FAILED",
                    exitCode = 125,
                    runtimeEnvHash = assign.runtimeEnvHash,
                    auditPassed = false,
                    auditedDeclarations = 0,
                    buildSeedUsed = false,
                    oomKilled = false,
                    retryable = true,
                    durationMs = 0L,
                    reason = t.message,
                )
                if (!transport.send(errFrame) && !transport.isLocal) {
                    pendingResults.offer(errFrame)
                }
            } finally {
                val wasCancelled = cancelledJobs.remove(assign.jobId)
                awaitingBlobs.remove(assign.jobId)
                activeJobs.remove(assign.jobId)
                jobSlots.remove(assign.jobId)
                synchronized(slotLock) { busySlots.remove(slot) }
                if (wasCancelled) {
                    runCatching {
                        withContext(NonCancellable) {
                            transport.send(WorkerFrame.WorkerCancelAck(Clock.System.now(), assign.jobId, "CANCELLED"))
                        }
                    }
                }
                if (!transport.isLocal) {
                    blobCache.pruneIfNeeded()
                }
            }
        }
        jobSlots[assign.jobId] = slot
        activeJobs[assign.jobId] = job
        job.start()
    }
}
