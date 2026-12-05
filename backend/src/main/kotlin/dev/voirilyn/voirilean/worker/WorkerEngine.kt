package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.logger.VoirileanLogger
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Transport abstraction between [WorkerEngine] and Central (either remote WebSocket + HTTP blob pull
 * in [WorkerWsClient] or in-process dispatch in `CentralLocalExecutor`).
 */
interface WorkerTransport {
    suspend fun send(frame: WorkerFrame): Boolean
    suspend fun fetchBlob(jobId: String, sha256: String): ByteArray? = null
}

/**
 * Shared slot management, runtime preparation, job cancellation, HTTP blob sync, and Lean execution
 * engine used by both standalone Worker nodes and the built-in Central executor.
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
    private val pendingResults = ConcurrentLinkedQueue<WorkerFrame.WorkerJobResult>()

    fun cleanupStaleJobDirs() {
        leanExecutor.cleanupStaleJobDirs()
    }

    fun initConfig(slots: Int, enabled: Boolean, allowDiagnostic: Boolean, allowAcceptance: Boolean) {
        this.configuredSlots = slots
        this.enabled = enabled
        this.allowDiagnostic = allowDiagnostic
        this.allowAcceptance = allowAcceptance
    }

    fun runningJobBriefs(): List<WorkerFrame.RunningJobBrief> =
        jobSlots.entries.map { (jid, sl) ->
            WorkerFrame.RunningJobBrief(jobId = jid, slotIndex = sl)
        }

    fun buildHeartbeat(metrics: WorkerFrame.TelemetryMetrics = systemSampler.sampleMetrics()): WorkerFrame.WorkerHeartbeat {
        val env = toolchainManager.runtimeSnapshot()
        return WorkerFrame.WorkerHeartbeat(
            ts = Clock.System.now(),
            metrics = metrics,
            busySlots = busySlots.toList().sorted(),
            runningJobIds = activeJobs.keys.toList(),
            readyEnvs = env.readyEnvs,
            preparingEnvs = env.preparingEnvs,
            failedEnvs = env.failedEnvs,
            envVersions = env.envVersions,
        )
    }

    suspend fun flushPendingResults(transport: WorkerTransport) {
        while (true) {
            val queued = pendingResults.peek() ?: break
            if (transport.send(queued)) pendingResults.poll() else break
        }
    }

    suspend fun handleCentralFrame(
        scope: CoroutineScope,
        transport: WorkerTransport,
        frame: WorkerFrame,
        onHeartbeatInterval: ((Long) -> Unit)? = null,
        onConfigUpdated: (suspend (prevEnabled: Boolean, frame: WorkerFrame.CentralConfigUpdate) -> Unit)? = null,
    ) {
        when (frame) {
            is WorkerFrame.CentralWelcome -> {
                initConfig(frame.configuredSlots, frame.enabled, frame.allowDiagnostic, frame.allowAcceptance)
                onHeartbeatInterval?.invoke(frame.heartbeatIntervalSeconds)
                logger.info("Central welcome: nodeId=${frame.nodeId}, slots=$configuredSlots, requiredEnvs=${frame.requiredEnvs.size}")
                if (frame.enabled) {
                    for (spec in frame.requiredEnvs) {
                        triggerPrepareRuntime(scope, transport, spec)
                    }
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
            is WorkerFrame.CentralJobAssign -> handleJobAssign(scope, transport, frame)
            is WorkerFrame.CentralJobCancel -> {
                if (activeJobs.containsKey(frame.jobId)) {
                    cancelledJobs.add(frame.jobId)
                } else {
                    transport.send(WorkerFrame.WorkerCancelAck(Clock.System.now(), frame.jobId))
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
                transport.send(WorkerFrame.WorkerRuntimeReady(Clock.System.now(), spec.runtimeEnvHash, spec.leanToolchain))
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

    private suspend fun sendReject(transport: WorkerTransport, jobId: String, reason: String) {
        transport.send(WorkerFrame.WorkerJobRejected(Clock.System.now(), jobId, reason))
    }

    private suspend fun handleJobAssign(
        scope: CoroutineScope,
        transport: WorkerTransport,
        assign: WorkerFrame.CentralJobAssign,
    ) {
        if (!enabled) {
            sendReject(transport, assign.jobId, "Node is disabled")
            return
        }
        val roleAllowed = if (assign.kind.isFormalAcceptance()) allowAcceptance else allowDiagnostic
        if (!roleAllowed) {
            sendReject(transport, assign.jobId, "Node role does not allow ${assign.kind}")
            return
        }
        if (!toolchainManager.isReady(assign.runtimeEnvHash)) {
            sendReject(transport, assign.jobId, "Runtime env ${assign.runtimeEnvHash.take(12)} not ready on worker")
            return
        }
        val slot = synchronized(slotLock) {
            if (busySlots.size >= configuredSlots) null
            else (0 until configuredSlots).firstOrNull { busySlots.add(it) }
        }
        if (slot == null) {
            sendReject(transport, assign.jobId, "All slots are busy")
            return
        }

        val hw = systemSampler.hardwareInfo()
        val budget = cgroupGuard.computeBudget(slot, configuredSlots, hw.memoryTotalBytes, hw.cpuCores, assign.maxSeconds)
        val missing = assign.manifest.values.map { it.sha256 }.distinct().filterNot { blobCache.hasBlob(it) }

        val acceptedFrame = WorkerFrame.WorkerJobAccepted(
            ts = Clock.System.now(),
            jobId = assign.jobId,
            slotIndex = slot,
        )

        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                if (missing.isNotEmpty()) {
                    transport.send(
                        WorkerFrame.WorkerJobProgress(
                            ts = Clock.System.now(),
                            jobId = assign.jobId,
                            phase = JobPhase.SYNCING,
                            logChunk = "[Voirilean] Fetching ${missing.size} missing blob(s) over HTTP...\n",
                        )
                    )
                    for (sha in missing) {
                        if (cancelledJobs.contains(assign.jobId)) throw CancellationException("Cancelled")
                        if (blobCache.hasBlob(sha)) continue
                        val bytes = transport.fetchBlob(assign.jobId, sha)
                            ?: error("Failed to fetch blob $sha for job ${assign.jobId}")
                        blobCache.putVerified(sha, bytes)
                    }
                }
                val outcome = leanExecutor.execute(
                    assign = assign,
                    budget = budget,
                    cgroupGuard = cgroupGuard,
                    onPhaseAndLog = { phase, chunk ->
                        transport.send(WorkerFrame.WorkerJobProgress(Clock.System.now(), assign.jobId, phase, chunk))
                    },
                    isCancelled = { cancelledJobs.contains(assign.jobId) },
                )
                if (outcome.state != "CANCELLED") {
                    val resultFrame = WorkerFrame.WorkerJobResult(
                        ts = Clock.System.now(),
                        jobId = assign.jobId,
                        attempt = assign.attempt,
                        state = outcome.state,
                        exitCode = outcome.exitCode,
                        runtimeEnvHash = assign.runtimeEnvHash,
                        auditPassed = outcome.auditPassed,
                        auditedDeclarations = outcome.auditedDeclarations,
                        buildSeedUsed = outcome.buildSeedUsed,
                        retryable = outcome.retryable,
                        durationMs = outcome.durationMs,
                        reason = outcome.reason,
                        prepareMs = outcome.prepareMs,
                        buildMs = outcome.buildMs,
                        auditMs = outcome.auditMs,
                    )
                    if (!transport.send(resultFrame)) pendingResults.offer(resultFrame)
                }
            } catch (e: CancellationException) {
                if (!cancelledJobs.contains(assign.jobId)) throw e
            } catch (t: Throwable) {
                logger.warning("Worker job ${assign.jobId} execution error: ${t.message}", t)
                val errFrame = WorkerFrame.WorkerJobResult(
                    ts = Clock.System.now(),
                    jobId = assign.jobId,
                    attempt = assign.attempt,
                    state = "RESOURCE_FAILED",
                    exitCode = 125,
                    runtimeEnvHash = assign.runtimeEnvHash,
                    auditPassed = false,
                    auditedDeclarations = 0,
                    buildSeedUsed = false,
                    retryable = true,
                    durationMs = 0L,
                    reason = t.message,
                )
                if (!transport.send(errFrame)) pendingResults.offer(errFrame)
            } finally {
                val wasCancelled = cancelledJobs.remove(assign.jobId)
                activeJobs.remove(assign.jobId)
                jobSlots.remove(assign.jobId)
                synchronized(slotLock) { busySlots.remove(slot) }
                if (wasCancelled) {
                    runCatching {
                        withContext(NonCancellable) {
                            transport.send(WorkerFrame.WorkerCancelAck(Clock.System.now(), assign.jobId))
                        }
                    }
                }
                blobCache.pruneIfNeeded()
            }
        }
        jobSlots[assign.jobId] = slot
        activeJobs[assign.jobId] = job
        if (!transport.send(acceptedFrame)) {
            job.cancel()
            activeJobs.remove(assign.jobId, job)
            jobSlots.remove(assign.jobId)
            cancelledJobs.remove(assign.jobId)
            synchronized(slotLock) { busySlots.remove(slot) }
            return
        }
        job.start()
    }
}
