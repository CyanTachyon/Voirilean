package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.ConfigLoader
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
    suspend fun fetchSandboxWorkspaceZip(runToken: String): ByteArray? = null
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
    private val sandboxManager: AgentSandboxManager = AgentSandboxManager(),
) {
    companion object {
        const val REJECT_ALREADY_RUNNING = "Job already running on worker"
    }

    private val logger = VoirileanLogger.getLogger<WorkerEngine>()

    @Volatile var configuredSlots: Int = 1
    @Volatile var enabled: Boolean = true
    @Volatile var trusted: Boolean = false
    @Volatile var allowDiagnostic: Boolean = true
    @Volatile var allowTypecheck: Boolean = false
    @Volatile var allowAcceptance: Boolean = false

    private val slotLock = Any()
    private val runningJobIds = ConcurrentHashMap.newKeySet<String>()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val cancelledJobs = ConcurrentHashMap.newKeySet<String>()
    private val pendingResults = ConcurrentLinkedQueue<WorkerFrame.WorkerJobResult>()

    fun cleanupStaleJobDirs() {
        leanExecutor.cleanupStaleJobDirs()
    }

    fun cleanupStaleSandboxes() = sandboxManager.cleanupStaleSandboxes()
    fun closeAllSandboxes(reason: String = "shutdown") = sandboxManager.closeAll(reason)
    fun sandboxSnapshot(): AgentSandboxSnapshot = sandboxManager.snapshot()

    fun cancelAllActiveJobs() {
        cancelledJobs.addAll(activeJobs.keys)
        activeJobs.values.forEach { runCatching { it.cancel() } }
    }

    fun applyConfig(cfg: WorkerFrame.CentralConfigUpdate) {
        this.configuredSlots = cfg.configuredSlots
        this.enabled = cfg.enabled
        this.trusted = cfg.trusted
        this.allowDiagnostic = cfg.allowDiagnostic
        this.allowTypecheck = cfg.allowTypecheck
        this.allowAcceptance = cfg.allowAcceptance
        ConfigLoader.applyWorkerCapacity(cfg.capacity)
        sandboxManager.configure(
            cfg.allowAgentSandbox,
            if (cfg.agentSandboxSlots > 0) cfg.agentSandboxSlots else 2,
            cfg.agentSandboxMemoryMb,
            cfg.agentSandboxCpuCores,
            cfg.agentSandboxPidsLimit,
        )
    }

    fun runningJobIds(): List<String> = runningJobIds.toList()

    fun pendingResultJobIds(): List<String> = pendingResults.map { it.jobId }.distinct()

    fun buildHeartbeat(metrics: WorkerFrame.TelemetryMetrics = systemSampler.sampleMetrics()): WorkerFrame.WorkerHeartbeat =
        WorkerFrame.WorkerHeartbeat(
            metrics = metrics,
            runningJobIds = runningJobIds.toList(),
            runtime = toolchainManager.runtimeSnapshot(),
            sandbox = sandboxManager.snapshot(),
        )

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
                applyConfig(frame.config)
                sandboxManager.reconcileActiveSandboxes(frame.activeSandboxIds.toSet())
                onHeartbeatInterval?.invoke(frame.heartbeatIntervalSeconds)
                logger.info("Central welcome: nodeId=${frame.nodeId}, slots=$configuredSlots, sandbox=${frame.config.allowAgentSandbox}, requiredEnvs=${frame.requiredEnvs.size}")
                if (frame.config.enabled) {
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
                applyConfig(frame)
                logger.info("Updated worker config from central: slots=$configuredSlots, enabled=$enabled, trusted=$trusted, diag=$allowDiagnostic, typecheck=$allowTypecheck, accept=$allowAcceptance, sandbox=${frame.allowAgentSandbox}/${frame.agentSandboxSlots} (${frame.agentSandboxMemoryMb}MiB, ${frame.agentSandboxCpuCores}CPU, ${frame.agentSandboxPidsLimit}pids)")
            }
            is WorkerFrame.CentralJobAssign -> handleJobAssign(scope, transport, frame)
            is WorkerFrame.CentralJobCancel -> {
                cancelledJobs.add(frame.jobId)
                val active = activeJobs[frame.jobId]
                if (active != null) {
                    active.cancel(CancellationException("Cancelled by central"))
                } else if (frame.jobId !in runningJobIds) {
                    cancelledJobs.remove(frame.jobId)
                    transport.send(WorkerFrame.WorkerCancelAck(frame.jobId))
                }
            }
            is WorkerFrame.CentralSandboxOpen -> scope.launch(Dispatchers.IO) {
                val zipBytes = runCatching { transport.fetchSandboxWorkspaceZip(frame.runToken) }.getOrNull()
                val res = if (zipBytes == null) Result.failure(IllegalStateException("无法拉取云电脑工作区 ZIP"))
                else sandboxManager.open(scope, frame.sandboxId, zipBytes, frame.maxLifetimeSec) { sid, reason ->
                    transport.send(WorkerFrame.WorkerSandboxClosed(sid, reason))
                }
                transport.send(WorkerFrame.WorkerSandboxOpenAck(frame.sandboxId, frame.requestId, res.isSuccess, res.exceptionOrNull()?.message))
            }
            is WorkerFrame.CentralSandboxToolReq -> scope.launch(Dispatchers.IO) { transport.send(sandboxManager.handleTool(frame)) }
            is WorkerFrame.CentralSandboxClose -> scope.launch(Dispatchers.IO) {
                sandboxManager.close(frame.sandboxId, frame.reason)
                transport.send(WorkerFrame.WorkerSandboxClosed(frame.sandboxId, frame.reason))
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

    private fun currentBusySlotCount(): Int = runningJobIds.size.coerceAtLeast(1)

    internal fun tryReserveSlot(jobId: String): String? = synchronized(slotLock) {
        when {
            jobId in runningJobIds -> REJECT_ALREADY_RUNNING
            runningJobIds.size >= configuredSlots -> "All slots are busy"
            else -> {
                runningJobIds.add(jobId)
                null
            }
        }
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
        if (!WorkerNodeRecord.allowsJobKind(assign.kind, trusted, allowDiagnostic, allowTypecheck, allowAcceptance)) {
            sendReject(transport, assign.jobId, "Node role does not allow ${assign.kind}")
            return
        }
        val envErr = toolchainManager.ensureReadyEnvHealthy(assign.runtimeEnvHash)
        if (envErr != null) {
            transport.send(buildHeartbeat())
            sendReject(transport, assign.jobId, envErr)
            return
        }
        val rejectReason = tryReserveSlot(assign.jobId)
        if (rejectReason != null) {
            sendReject(transport, assign.jobId, rejectReason)
            return
        }

        val hw: WorkerFrame.HardwareProfile
        val budget: CgroupGuard.SlotBudget
        val missing: List<String>
        fun currentBudget(h: WorkerFrame.HardwareProfile) = cgroupGuard.computeBudget(
            configuredSlots = configuredSlots,
            totalMemoryBytes = h.memoryTotalBytes,
            cpuCores = h.cpuCores,
            maxSeconds = assign.maxSeconds,
            activeBusySlots = currentBusySlotCount(),
        )
        try {
            hw = systemSampler.hardwareInfo()
            budget = currentBudget(hw)
            missing = (
                assign.manifest.values +
                    assign.stagedTargets.values +
                    assign.stagedStubs.values +
                    assign.dependencies.flatMap { it.manifest.values }
                )
                .map { it.sha256 }
                .distinct()
                .filterNot { blobCache.hasBlob(it) }
        } catch (t: Throwable) {
            runningJobIds.remove(assign.jobId)
            throw t
        }

        val acceptedFrame = WorkerFrame.WorkerJobAccepted(jobId = assign.jobId)

        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            suspend fun reportSourceSync(fetched: Int, log: String) {
                transport.send(
                    WorkerFrame.WorkerJobProgress(
                        jobId = assign.jobId,
                        phase = JobPhase.SYNCING,
                        logChunk = log,
                        stepUpdates = listOf(
                            JobStepUpdate("sync_source", "running", "拉取缺失源码 Blob", fetched.toLong(), missing.size.toLong(), "blobs")
                        ),
                    )
                )
            }
            suspend fun sendOrQueueResult(frame: WorkerFrame.WorkerJobResult) {
                if (!transport.send(frame)) pendingResults.offer(frame)
            }
            try {
                if (missing.isNotEmpty()) {
                    reportSourceSync(0, "[Voirilean] Fetching ${missing.size} missing blob(s) over HTTP...\n")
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
                            reportSourceSync(fetched, "[Voirilean] Source blob sync: $fetched/${missing.size} blob(s)\n")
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
                    budgetProvider = { currentBudget(hw) },
                    artifactTransport = transport,
                    canPublishVerifiedArtifacts = trusted && allowAcceptance && assign.kind.canPublishArtifacts(),
                )
                if (outcome.state != "CANCELLED" && !cancelledJobs.contains(assign.jobId)) {
                    if (!toolchainManager.isReady(assign.runtimeEnvHash)) {
                        transport.send(buildHeartbeat())
                    }
                    sendOrQueueResult(
                        WorkerFrame.WorkerJobResult(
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
                    )
                }
            } catch (e: CancellationException) {
                if (!cancelledJobs.contains(assign.jobId)) throw e
            } catch (t: Throwable) {
                logger.warning("Worker job ${assign.jobId} execution error: ${t.message}", t)
                sendOrQueueResult(
                    WorkerFrame.WorkerJobResult(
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
                )
            } finally {
                activeJobs.remove(assign.jobId)
                val wasCancelled = cancelledJobs.remove(assign.jobId)
                runningJobIds.remove(assign.jobId)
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
        activeJobs[assign.jobId] = job
        if (cancelledJobs.contains(assign.jobId)) {
            job.cancel()
            activeJobs.remove(assign.jobId, job)
            cancelledJobs.remove(assign.jobId)
            runningJobIds.remove(assign.jobId)
            transport.send(WorkerFrame.WorkerCancelAck(assign.jobId))
            return
        }
        if (!transport.send(acceptedFrame)) {
            job.cancel()
            activeJobs.remove(assign.jobId, job)
            runningJobIds.remove(assign.jobId)
            cancelledJobs.remove(assign.jobId)
            return
        }
        job.start()
    }
}
