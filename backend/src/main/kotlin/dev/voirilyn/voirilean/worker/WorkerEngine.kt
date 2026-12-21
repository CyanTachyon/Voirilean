package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.logger.VoirileanLogger
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Transport abstraction between [WorkerEngine] and Central (either remote WebSocket + HTTP blob pull
 * in [WorkerWsClient] or in-process dispatch in `CentralLocalExecutor`).
 */
interface WorkerTransport {
    suspend fun send(frame: WorkerFrame): Boolean
    suspend fun fetchBlob(jobId: String, sha256: String): ByteArray? = null
    suspend fun fetchArtifactManifest(
        jobId: String,
        depProjectId: String? = null,
        depLeanRev: Long? = null,
    ): VerifiedArtifactManifestDto? = null
    suspend fun fetchArtifactBlobs(jobId: String, sha256s: List<String>): List<Pair<String, ByteArray>>? = null
    suspend fun filterMissingArtifactBlobs(jobId: String, sha256s: List<String>): List<String>? = sha256s
    suspend fun uploadArtifactBlobs(jobId: String, blobs: List<Pair<String, ByteArray>>): Boolean = false
    suspend fun stageVerifiedArtifacts(jobId: String, req: VerifiedArtifactStageRequest): Boolean = false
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

    fun cancelAllActiveJobs() {
        cancelledJobs.addAll(activeJobs.keys)
        activeJobs.values.forEach { runCatching { it.cancel() } }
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

    fun pendingResultJobIds(): List<String> = pendingResults.map { it.jobId }.distinct()

    fun buildHeartbeat(metrics: WorkerFrame.TelemetryMetrics = systemSampler.sampleMetrics()): WorkerFrame.WorkerHeartbeat {
        val env = toolchainManager.runtimeSnapshot()
        return WorkerFrame.WorkerHeartbeat(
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
                logger.info("Received CentralPrepareRuntime for env=${frame.spec.runtimeEnvHash.take(12)} (${frame.spec.leanToolchain}, force=${frame.force})")
                triggerPrepareRuntime(scope, transport, frame.spec, force = frame.force)
            }
            is WorkerFrame.CentralConfigUpdate -> {
                initConfig(frame.configuredSlots, frame.enabled, frame.allowDiagnostic, frame.allowAcceptance)
                logger.info("Updated worker config from central: slots=$configuredSlots, enabled=$enabled, diag=$allowDiagnostic, accept=$allowAcceptance")
            }
            is WorkerFrame.CentralJobAssign -> handleJobAssign(scope, transport, frame)
            is WorkerFrame.CentralJobCancel -> {
                cancelledJobs.add(frame.jobId)
                if (!activeJobs.containsKey(frame.jobId)) {
                    cancelledJobs.remove(frame.jobId)
                    transport.send(WorkerFrame.WorkerCancelAck(frame.jobId))
                }
            }
            else -> Unit
        }
    }

    fun triggerPrepareRuntime(scope: CoroutineScope, transport: WorkerTransport, spec: RuntimeSourceSpec, force: Boolean = false) {
        if ((!force && toolchainManager.ensureReadyEnvHealthy(spec.runtimeEnvHash) == null) ||
            spec.runtimeEnvHash in toolchainManager.listPreparingEnvs()
        ) {
            return
        }
        scope.launch(Dispatchers.IO) {
            val res = toolchainManager.prepareRuntime(spec, force = force) { stage, message ->
                transport.send(
                    WorkerFrame.WorkerRuntimeProgress(
                        runtimeEnvHash = spec.runtimeEnvHash,
                        leanToolchain = spec.leanToolchain,
                        stage = stage,
                        message = message,
                    )
                )
            }
            if (res.isSuccess) {
                transport.send(WorkerFrame.WorkerRuntimeReady(spec.runtimeEnvHash, spec.leanToolchain))
            } else {
                transport.send(
                    WorkerFrame.WorkerRuntimeFailed(
                        runtimeEnvHash = spec.runtimeEnvHash,
                        leanToolchain = spec.leanToolchain,
                        reason = res.exceptionOrNull()?.message ?: "Provision failed",
                    )
                )
            }
        }
    }

    private fun currentBusySlotCount(): Int = synchronized(slotLock) {
        busySlots.size.coerceAtLeast(1)
    }

    private suspend fun sendReject(transport: WorkerTransport, jobId: String, reason: String) {
        transport.send(WorkerFrame.WorkerJobRejected(jobId, reason))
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
        val roleAllowed = if (assign.kind.requiresTrustedWorker()) allowAcceptance else allowDiagnostic
        if (!roleAllowed) {
            sendReject(transport, assign.jobId, "Node role does not allow ${assign.kind}")
            return
        }
        val envErr = toolchainManager.ensureReadyEnvHealthy(assign.runtimeEnvHash)
        if (envErr != null) {
            transport.send(buildHeartbeat())
            sendReject(transport, assign.jobId, envErr)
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
        val budget = cgroupGuard.computeBudget(
            configuredSlots = configuredSlots,
            totalMemoryBytes = hw.memoryTotalBytes,
            cpuCores = hw.cpuCores,
            maxSeconds = assign.maxSeconds,
            activeBusySlots = currentBusySlotCount(),
        )
        val missing = (
            assign.manifest.values +
                assign.stagedTargets.values +
                assign.stagedStubs.values +
                assign.dependencies.flatMap { it.manifest.values }
            )
            .map { it.sha256 }
            .distinct()
            .filterNot { blobCache.hasBlob(it) }

        val acceptedFrame = WorkerFrame.WorkerJobAccepted(
            jobId = assign.jobId,
            slotIndex = slot,
        )

        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                if (missing.isNotEmpty()) {
                    transport.send(
                        WorkerFrame.WorkerJobProgress(
                            jobId = assign.jobId,
                            phase = JobPhase.SYNCING,
                            logChunk = "[Voirilean] Fetching ${missing.size} missing blob(s) over HTTP...\n",
                            stepUpdates = listOf(
                                JobStepUpdate(
                                    key = "sync_source",
                                    status = "running",
                                    detail = "拉取缺失源码 Blob",
                                    progressCurrent = 0L,
                                    progressTotal = missing.size.toLong(),
                                    progressUnit = "blobs",
                                )
                            ),
                        )
                    )
                    var fetched = 0
                    var lastReportMs = System.currentTimeMillis()
                    for (sha in missing) {
                        if (cancelledJobs.contains(assign.jobId)) throw CancellationException("Cancelled")
                        if (!blobCache.hasBlob(sha)) {
                            val bytes = transport.fetchBlob(assign.jobId, sha) ?: run {
                                if (cancelledJobs.contains(assign.jobId)) throw CancellationException("Cancelled")
                                error("Failed to fetch blob $sha for job ${assign.jobId}")
                            }
                            blobCache.putVerified(sha, bytes)
                        }
                        fetched++
                        val nowMs = System.currentTimeMillis()
                        if (missing.size > 1 && (fetched == missing.size || nowMs - lastReportMs >= 1500L)) {
                            lastReportMs = nowMs
                            transport.send(
                                WorkerFrame.WorkerJobProgress(
                                    jobId = assign.jobId,
                                    phase = JobPhase.SYNCING,
                                    logChunk = "[Voirilean] Source blob sync: $fetched/${missing.size} blob(s)\n",
                                    stepUpdates = listOf(
                                        JobStepUpdate(
                                            key = "sync_source",
                                            status = "running",
                                            detail = "拉取缺失源码 Blob",
                                            progressCurrent = fetched.toLong(),
                                            progressTotal = missing.size.toLong(),
                                            progressUnit = "blobs",
                                        )
                                    ),
                                )
                            )
                        }
                    }
                }
                val outcome = leanExecutor.execute(
                    assign = assign,
                    budget = budget,
                    cgroupGuard = cgroupGuard,
                    onProgress = { phase, chunk, stepUpdates ->
                        transport.send(WorkerFrame.WorkerJobProgress(assign.jobId, phase, chunk, stepUpdates))
                    },
                    isCancelled = { cancelledJobs.contains(assign.jobId) },
                    threadsProvider = {
                        cgroupGuard.computeBudget(
                            configuredSlots = configuredSlots,
                            totalMemoryBytes = hw.memoryTotalBytes,
                            cpuCores = hw.cpuCores,
                            maxSeconds = assign.maxSeconds,
                            activeBusySlots = currentBusySlotCount(),
                        ).threads
                    },
                    artifactTransport = transport,
                    canPublishVerifiedArtifacts = allowAcceptance && assign.kind.canPublishArtifacts(),
                )
                if (outcome.state != "CANCELLED") {
                    if (!toolchainManager.isReady(assign.runtimeEnvHash)) {
                        transport.send(buildHeartbeat())
                    }
                    val resultFrame = WorkerFrame.WorkerJobResult(
                        jobId = assign.jobId,
                        attempt = assign.attempt,
                        state = outcome.state,
                        exitCode = outcome.exitCode,
                        runtimeEnvHash = assign.runtimeEnvHash,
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
                    jobId = assign.jobId,
                    attempt = assign.attempt,
                    state = "RESOURCE_FAILED",
                    exitCode = 125,
                    runtimeEnvHash = assign.runtimeEnvHash,
                    auditedDeclarations = 0,
                    buildSeedUsed = false,
                    retryable = true,
                    durationMs = 0L,
                    reason = t.message,
                )
                if (!transport.send(errFrame)) pendingResults.offer(errFrame)
            } finally {
                activeJobs.remove(assign.jobId)
                val wasCancelled = cancelledJobs.remove(assign.jobId)
                jobSlots.remove(assign.jobId)
                synchronized(slotLock) { busySlots.remove(slot) }
                if (wasCancelled) {
                    runCatching {
                        withContext(NonCancellable) {
                            transport.send(WorkerFrame.WorkerCancelAck(assign.jobId))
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
