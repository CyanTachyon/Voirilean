package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.jobs.JobAttemptProgressTracker
import dev.voirilyn.voirilean.jobs.JobService
import dev.voirilyn.voirilean.jobs.ProjectDependencyService
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.storage.BuildArtifactStore
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.worker.ArtifactBatchCodec
import dev.voirilyn.voirilean.worker.BuildArtifactLayout
import dev.voirilyn.voirilean.worker.VerifiedArtifactManifestDto
import dev.voirilyn.voirilean.worker.VerifiedArtifactStageRequest
import dev.voirilyn.voirilean.worker.WorkerEngine
import io.ktor.websocket.CloseReason
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

class JobDispatcher(
    private val projects: Projects,
    private val jobs: Jobs,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val jobLogStore: JobLogStore,
    private val jobService: JobService,
    private val projectDependencyService: ProjectDependencyService,
    private val snapshotService: PanelSnapshotService,
    private val buildArtifactStore: BuildArtifactStore,
    private val progressTracker: JobAttemptProgressTracker,
    private val telemetryStore: TelemetryStore,
) {
    companion object {
        const val WORKER_DISCONNECT_GRACE_MS = 30_000L

        data class WorkerLoadSnapshot(
            val id: String,
            val configuredSlots: Int,
            val occupiedSlots: Int,
            val lastAssignedAtMs: Long = 0L,
        ) {
            val freeSlots: Int
                get() = (configuredSlots - occupiedSlots).coerceAtLeast(0)
            val slotLoadRatio: Double
                get() = occupiedSlots.toDouble() / configuredSlots.coerceAtLeast(1).toDouble()
        }

        /**
         * Selects the least-loaded eligible worker proportionally by active slot utilization:
         *   1. Lowest `slotLoadRatio = occupiedSlots / configuredSlots` (proportional active-slot balancing,
         *      so smaller workers are never starved while larger workers stay partially busy and every worker
         *      keeps its project build seed warm);
         *   2. Largest `freeSlots` when utilization ratios tie (e.g. both at 0% -> higher-capacity node first);
         *   3. Least-recently-assigned (`lastAssignedAtMs` ascending) for fair round-robin among identical idle peers;
         *   4. Deterministic tie-break by worker node ID.
         */
        fun pickLeastLoadedWorkerId(candidates: Collection<WorkerLoadSnapshot>): String? =
            candidates
                .filter { it.freeSlots > 0 }
                .minWithOrNull(
                    compareBy<WorkerLoadSnapshot> { it.slotLoadRatio }
                        .thenByDescending { it.freeSlots }
                        .thenBy { it.lastAssignedAtMs }
                        .thenBy { it.id }
                )?.id

        fun runtimeLimitSeconds(
            kind: JobKind,
            diagnosticTimeoutSeconds: Long = jobConfig.diagnosticTimeoutSeconds,
            splitTypecheckTimeoutSeconds: Long = jobConfig.splitTypecheckTimeoutSeconds,
            acceptanceTimeoutSeconds: Long = jobConfig.acceptanceTimeoutSeconds,
        ): Long = when {
            kind.isFormalAcceptance() || kind.isRebuild() -> acceptanceTimeoutSeconds
            kind.isTypecheck() -> splitTypecheckTimeoutSeconds
            else -> diagnosticTimeoutSeconds
        }

        fun pickLeastLoadedWorker(candidates: Collection<WorkerRegistry.LiveWorker>): WorkerRegistry.LiveWorker? {
            val winnerId = pickLeastLoadedWorkerId(
                candidates.map { WorkerLoadSnapshot(it.record.id.value, it.configuredSlots, it.occupiedSlotsCount, it.lastAssignedAtMs) }
            ) ?: return null
            return candidates.firstOrNull { it.record.id.value == winnerId }
        }
    }

    private val logger = VoirileanLogger.getLogger<JobDispatcher>()

    private data class DispatchedJobContext(
        val nodeId: WorkerNodeId,
        val projectId: ProjectId,
        val kind: JobKind,
        val attempt: Int,
        val dispatchManifest: JobDispatchManifestDto = JobDispatchManifestDto(emptyMap()),
        val snapshot: JobService.DispatchedJobSnapshot? = null,
        val allowedBlobs: Set<String> = emptySet(),
        val depsFingerprint: String = "",
        @Volatile var pendingAckAt: Instant? = null,
        @Volatile var lastFlushPhase: JobPhase? = null,
        @Volatile var lastFlushMs: Long = 0L,
        @Volatile var lastProgressPushMs: Long = 0L,
        @Volatile var lastProgressPhase: JobPhase? = null,
        @Volatile var lastProgressSteps: List<JobStepRecord>? = null,
        val pendingLogFlushScheduled: AtomicBoolean = AtomicBoolean(false),
    )

    private val activeJobs = ConcurrentHashMap<String, DispatchedJobContext>()
    private val disconnectGraceJobs = ConcurrentHashMap<WorkerNodeId, Job>()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private var dispatcherScope: CoroutineScope? = null

    @Volatile var onSandboxFrame: (suspend (WorkerNodeRecord, WorkerFrame) -> Unit)? = null
    @Volatile var hasActiveSandboxHook: ((WorkerNodeId) -> Boolean)? = null
    @Volatile var onWorkerLostHook: (suspend (WorkerNodeId) -> Unit)? = null
    private var loopJob: Job? = null
    private var lastZombieCheckMs: Long = 0L

    private fun activeCtx(jobId: String, nodeId: WorkerNodeId): DispatchedJobContext? =
        activeJobs[jobId]?.takeIf { it.nodeId == nodeId }

    private fun clearJobInMemoryAuth(jobId: String, nodeId: WorkerNodeId? = null) {
        if (nodeId == null) activeJobs.remove(jobId)
        else activeJobs.computeIfPresent(jobId) { _, ctx -> if (ctx.nodeId == nodeId) null else ctx }
    }

    private fun releaseInFlightJob(
        jobId: String,
        nodeId: WorkerNodeId? = null,
        discardArtifacts: Boolean = true,
        finishSlot: Boolean = true,
        clearProgress: Boolean = false,
    ) {
        clearJobInMemoryAuth(jobId, nodeId)
        if (discardArtifacts) buildArtifactStore.discardStagedArtifacts(jobId)
        if (finishSlot && nodeId != null) workerRegistry.markJobFinished(nodeId, jobId)
        if (clearProgress) progressTracker.clear(jobId)
    }

    init {
        workerRegistry.onJobCancelled = { nodeId, jobId -> clearJobInMemoryAuth(jobId, nodeId) }
    }

    fun wake() {
        wakeSignal.trySend(Unit)
    }

    /** Returns every source blob SHA-256 currently referenced by live in-flight dispatched jobs (GC root for [StorageJanitor]). */
    fun activeReferencedBlobs(): Set<String> =
        activeJobs.values.flatMapTo(hashSetOf()) { it.allowedBlobs }

    private suspend fun resolveActiveJobProjectForWorker(nodeId: WorkerNodeId, jobId: String): ProjectId? {
        val jid = jobId.toJobIdOrNull() ?: return null
        val summary = jobs.findSummaryById(jid) ?: return null
        if (summary.state.isTerminal() || summary.workerNodeId != nodeId) return null
        return summary.projectId
    }

    private suspend fun resolveJobDepClosure(projectId: ProjectId): ProjectDependencyService.ResolvedDependencyClosure? =
        runCatching { projectDependencyService.resolveTransitiveSnapshots(projectId) }.getOrNull()

    fun getAuthorizedJobManifest(nodeId: WorkerNodeId, jobId: String): JobDispatchManifestDto? =
        activeCtx(jobId, nodeId)?.dispatchManifest

    suspend fun getAuthorizedArtifactManifest(
        nodeId: WorkerNodeId,
        jobId: String,
        depProjectId: ProjectId? = null,
        depLeanRev: Long? = null,
    ): VerifiedArtifactManifestDto? {
        val projectId = resolveActiveJobProjectForWorker(nodeId, jobId) ?: return null
        if (depProjectId == null) return buildArtifactStore.getActiveManifest(projectId)
        val rev = depLeanRev ?: return null
        val allowed = activeCtx(jobId, nodeId)?.dispatchManifest?.dependencies?.any { it.projectId == depProjectId && it.leanRevisionSeq == rev }
            ?: resolveJobDepClosure(projectId)?.ordered?.any { it.snapshot.projectId == depProjectId && it.snapshot.leanRevisionSeq == rev }
            ?: false
        return if (allowed) buildArtifactStore.getManifestForRevision(depProjectId, rev) else null
    }

    private fun readAuthorizedBlobBatch(
        nodeId: WorkerNodeId,
        label: String,
        sha256s: List<String>,
        isAllowed: (String) -> Boolean,
        readBytes: (String) -> ByteArray?,
    ): List<Pair<String, ByteArray>>? {
        fun reject(reason: String): Nothing? {
            logger.warning("Rejected $label blob batch from node ${nodeId.value}: $reason")
            return null
        }
        if (sha256s.isEmpty()) return emptyList()
        if (sha256s.size > 512) return reject("requested ${sha256s.size} blobs (> 512)")
        val distinctShas = sha256s.map { it.lowercase() }.distinct()
        val out = ArrayList<Pair<String, ByteArray>>(distinctShas.size)
        var totalBytes = 0L
        for (sha in distinctShas) {
            if (!BuildArtifactLayout.isHexSha256(sha)) return reject("invalid sha256 '$sha'")
            if (!isAllowed(sha)) return reject("blob ${sha.take(12)} not authorized for any active job on node")
            val bytes = readBytes(sha) ?: return reject("blob ${sha.take(12)} missing on disk")
            totalBytes += bytes.size.toLong()
            if (totalBytes > 64L * 1024 * 1024) return reject("response exceeded 64 MiB limit")
            out.add(sha to bytes)
        }
        return out
    }

    fun readAuthorizedSourceBlobs(nodeId: WorkerNodeId, sha256s: List<String>): List<Pair<String, ByteArray>>? {
        val allowed = activeJobs.values.asSequence().filter { it.nodeId == nodeId }.flatMapTo(hashSetOf()) { it.allowedBlobs }
        return readAuthorizedBlobBatch(nodeId, "source", sha256s, { it in allowed }) { sha ->
            runCatching { sourceStore.readObjectBytes(sha) }.getOrNull()
        }
    }

    suspend fun readAuthorizedArtifactBlobs(nodeId: WorkerNodeId, sha256s: List<String>): List<Pair<String, ByteArray>>? {
        val nodeCtxs = activeJobs.values.filter { it.nodeId == nodeId }
        val authorizedProjects = nodeCtxs.mapTo(hashSetOf()) { it.projectId }
        if (authorizedProjects.isEmpty()) jobs.listInFlightSummariesByWorker(nodeId).mapTo(authorizedProjects) { it.projectId }
        val authorizedDeps = nodeCtxs.flatMap { it.dispatchManifest.dependencies }
        return readAuthorizedBlobBatch(
            nodeId, "artifact", sha256s,
            isAllowed = { sha ->
                authorizedProjects.any { buildArtifactStore.isBlobReferencedByProject(it, sha) } ||
                    authorizedDeps.any { buildArtifactStore.isBlobReferencedByRevision(it.projectId, it.leanRevisionSeq, sha) }
            },
            readBytes = { sha -> buildArtifactStore.readBlobOrNull(sha) },
        )
    }

    private suspend fun requirePublishableJobSummary(nodeId: WorkerNodeId, jobId: String, action: String): JobSummary {
        require(jobConfig.artifactCacheMaxBytes > 0L) { "Central artifact cache is disabled" }
        require(workerRegistry.getLive(nodeId) != null) { "Worker is offline" }
        val jid = jobId.toJobIdOrNull() ?: error("Invalid jobId")
        val summary = jobs.findSummaryById(jid) ?: error("Job not found")
        require(!summary.state.isTerminal() && summary.workerNodeId == nodeId && summary.kind.canPublishArtifacts()) {
            "Unauthorized job state or kind for verified artifact $action"
        }
        return summary
    }

    suspend fun uploadAuthorizedArtifactBlobPairs(
        nodeId: WorkerNodeId,
        jobId: String,
        blobs: List<Pair<String, ByteArray>>,
    ): Result<Int> = runCatching {
        requirePublishableJobSummary(nodeId, jobId, "upload")
        buildArtifactStore.putVerifiedBlobs(blobs, jobId = jobId)
    }

    suspend fun filterMissingAuthorizedArtifactBlobs(
        nodeId: WorkerNodeId,
        jobId: String,
        sha256s: List<String>,
    ): Result<List<String>> = runCatching {
        requirePublishableJobSummary(nodeId, jobId, "preflight")
        buildArtifactStore.filterMissingBlobsForJob(jobId, sha256s)
    }

    suspend fun uploadAuthorizedArtifactBlobs(nodeId: WorkerNodeId, jobId: String, rawBatch: ByteArray): Result<Int> =
        runCatching { uploadAuthorizedArtifactBlobPairs(nodeId, jobId, ArtifactBatchCodec.decode(rawBatch)).getOrThrow() }

    suspend fun stageAuthorizedJobArtifacts(
        nodeId: WorkerNodeId,
        jobId: String,
        req: VerifiedArtifactStageRequest,
    ): Result<Unit> = runCatching {
        val job = requirePublishableJobSummary(nodeId, jobId, "stage")
        require(job.attempt == req.attempt) { "Attempt mismatch for staging verified artifacts" }
        val project = projects.findById(job.projectId) ?: error("Project not found")
        val ctx = activeCtx(jobId, nodeId)
            ?: error("Missing active dispatch context for job $jobId")
        val manifestFiles = ctx.dispatchManifest.manifest
        require(manifestFiles.isNotEmpty()) { "Missing dispatched manifest for job $jobId" }
        val expectedPortableKey = BuildArtifactLayout.portableCompatibilityKey(manifestFiles, project.runtimeEnvHash, ctx.depsFingerprint)
        buildArtifactStore.stageJobArtifacts(
            jobId = jobId,
            attempt = job.attempt,
            projectId = job.projectId,
            expectedManifestFiles = manifestFiles,
            expectedPortableCompatKey = expectedPortableKey,
            req = req,
        )
    }

    // --- Runtime provisioning ---

    suspend fun collectActiveRuntimeSpecs(): List<RuntimeSourceSpec> =
        projects.listAll()
            .filter { it.status == ProjectStatus.ACTIVE }
            .distinctBy { it.runtimeEnvHash }
            .mapNotNull { p ->
                if (p.headRevisionSeq <= 0L) null
                else runCatching { sourceStore.buildRuntimeSourceSpec(p.id) }.getOrNull()
            }

    fun eligibleProvisionSpecs(
        live: WorkerRegistry.LiveWorker,
        specs: List<RuntimeSourceSpec>,
        force: Boolean = false,
        diskFreeBytes: Long? = live.lastMetrics?.diskFreeBytes,
    ): List<RuntimeSourceSpec> {
        if (!force && (!runtimeConfig.autoProvision || !live.enabled)) return emptyList()
        if (!force && diskFreeBytes != null && diskFreeBytes < runtimeConfig.minFreeDiskBytesForProvision) {
            return emptyList()
        }
        return specs.filter { spec ->
            spec.runtimeEnvHash !in live.readyEnvs &&
                spec.runtimeEnvHash !in live.preparingEnvs &&
                (force || !live.failedEnvs.containsKey(spec.runtimeEnvHash))
        }
    }

    /**
     * Unified runtime provisioning entry point for both automatic scheduling/hello and manual admin triggers.
     * - [force] = false: respects `runtimeConfig.autoProvision`, `live.enabled`, disk floor, and skips `failedEnvs`.
     * - [force] = true: retries `failedEnvs` and ignores `autoProvision` (used by `POST /api/workers/{id}/provision`).
     */
    private suspend fun dispatchPrepareRuntime(
        live: WorkerRegistry.LiveWorker,
        spec: RuntimeSourceSpec,
        force: Boolean,
    ) {
        val nodeId = live.record.id
        workerRegistry.markRuntimePreparing(nodeId, spec.runtimeEnvHash, spec.leanToolchain)
        if (!workerRegistry.sendFrame(nodeId, WorkerFrame.CentralPrepareRuntime(spec, force = force))) {
            workerRegistry.clearRuntimePreparing(nodeId, spec.runtimeEnvHash)
        }
    }

    suspend fun provisionNode(
        nodeId: WorkerNodeId,
        targetProjectId: ProjectId? = null,
        force: Boolean = false,
    ) {
        val live = workerRegistry.getLive(nodeId) ?: return
        val specs = if (targetProjectId != null) {
            listOfNotNull(runCatching { sourceStore.buildRuntimeSourceSpec(targetProjectId) }.getOrNull())
        } else {
            collectActiveRuntimeSpecs()
        }
        for (spec in eligibleProvisionSpecs(live, specs, force)) {
            logger.info("Dispatching CentralPrepareRuntime to ${live.record.nodeName} for env=${spec.runtimeEnvHash.take(12)} (${spec.leanToolchain}, force=$force)")
            dispatchPrepareRuntime(live, spec, force)
        }
    }

    suspend fun broadcastSpec(spec: RuntimeSourceSpec) {
        if (!runtimeConfig.autoProvision) return
        val single = listOf(spec)
        for (live in workerRegistry.listLive()) {
            if (eligibleProvisionSpecs(live, single, force = false).isNotEmpty()) {
                dispatchPrepareRuntime(live, spec, force = false)
            }
        }
    }

    private suspend fun handleWorkerRuntimeFrame(node: WorkerNodeRecord, frame: WorkerFrame) {
        when (frame) {
            is WorkerFrame.WorkerRuntimeProgress -> {
                workerRegistry.markRuntimePreparing(node.id, frame.runtimeEnvHash, frame.leanToolchain)
                logger.info("[${node.nodeName}] runtime ${frame.runtimeEnvHash.take(12)} (${frame.stage}): ${frame.message}")
            }
            is WorkerFrame.WorkerRuntimeReady -> {
                workerRegistry.markRuntimeReady(node.id, frame.runtimeEnvHash, frame.leanToolchain)
                persistLiveRuntime(node.id)
                snapshotService.notifyWorkersChanged()
                logger.info("[${node.nodeName}] runtime READY: ${frame.runtimeEnvHash.take(12)} (${frame.leanToolchain})")
                wake()
            }
            is WorkerFrame.WorkerRuntimeFailed -> {
                workerRegistry.markRuntimeFailed(node.id, frame.runtimeEnvHash, frame.leanToolchain, frame.reason)
                persistLiveRuntime(node.id)
                snapshotService.notifyWorkersChanged()
                logger.warning("[${node.nodeName}] runtime FAILED (${frame.runtimeEnvHash.take(12)}): ${frame.reason}")
            }
            else -> Unit
        }
    }

    private suspend fun persistLiveRuntime(nodeId: WorkerNodeId) {
        val snap = workerRegistry.getLive(nodeId)?.runtimeSnapshot() ?: return
        workerNodes.updateRuntimeReport(nodeId, snap.readyEnvs, snap.failedEnvs, snap.envVersions)
    }

    // --- Job lifecycle & scheduling ---

    suspend fun recoverOrphanedJobsOnStartup() {
        var recovered = 0
        for (job in jobs.listInFlightSummaries()) {
            jobs.requeue(
                id = job.id,
                reason = "Central server restarted during execution",
                logEndOffset = jobLogStore.currentSize(job.id),
            )
            progressTracker.clear(job.id.value)
            recovered++
        }
        if (recovered > 0) {
            logger.info("Recovered $recovered orphaned in-flight jobs back to QUEUED on startup")
        }
    }

    suspend fun disconnectOwnerWorkers(ownerUserId: UserId, reason: String) {
        val disconnected = workerRegistry.disconnectByOwner(ownerUserId, reason)
        for (wid in disconnected) {
            disconnectGraceJobs.remove(wid)?.cancel()
            reconcileWorkerInFlightJobs(wid, reason = reason)
            onWorkerLostHook?.invoke(wid)
        }
        if (disconnected.isNotEmpty()) snapshotService.notifyWorkersChanged()
    }

    suspend fun handleWorkerDisconnected(nodeId: WorkerNodeId, reason: String, immediate: Boolean = false) {
        disconnectGraceJobs.remove(nodeId)?.cancel()
        val scope = dispatcherScope
        val hasWork = jobs.listInFlightSummariesByWorker(nodeId).isNotEmpty() || hasActiveSandboxHook?.invoke(nodeId) == true
        if (immediate || scope == null || !hasWork) {
            reconcileWorkerInFlightJobs(nodeId, reason = reason)
            onWorkerLostHook?.invoke(nodeId)
            return
        }
        logger.info("Worker ${nodeId.value} disconnected with active work; waiting ${WORKER_DISCONNECT_GRACE_MS / 1000}s for reconnect before recovery ($reason)")
        val graceJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                delay(WORKER_DISCONNECT_GRACE_MS)
                if (workerRegistry.getLive(nodeId) != null) return@launch
                logger.warning("Worker ${nodeId.value} did not reconnect within ${WORKER_DISCONNECT_GRACE_MS / 1000}s; recovering in-flight jobs & sandboxes ($reason)")
                reconcileWorkerInFlightJobs(nodeId, reason = reason)
                onWorkerLostHook?.invoke(nodeId)
                wake()
            } finally {
                coroutineContext[Job]?.let { disconnectGraceJobs.remove(nodeId, it) }
            }
        }
        disconnectGraceJobs[nodeId] = graceJob
        graceJob.start()
    }

    suspend fun reconcileReconnectedWorker(nodeId: WorkerNodeId, reportedRunningJobIds: Set<String>) {
        disconnectGraceJobs.remove(nodeId)?.cancel()
        reconcileWorkerInFlightJobs(
            nodeId = nodeId,
            keepRunningJobIds = reportedRunningJobIds,
            reason = "Worker reconnected without previously assigned in-flight job",
        )
        if (reportedRunningJobIds.isEmpty()) return
        val live = workerRegistry.getLive(nodeId) ?: return
        var promoted = false
        for (job in jobs.listInFlightSummariesByWorker(nodeId)) {
            if (job.id.value !in reportedRunningJobIds) continue
            activeCtx(job.id.value, nodeId)?.pendingAckAt = null
            if (job.state == JobState.DISPATCHING) {
                val initialSteps = progressTracker.onAttemptRunning(job.id.value, job.kind, job.attempt)
                if (jobs.markRunning(job.id, nodeId, live.record.nodeName, jobLogStore.currentSize(job.id), initialSteps)) {
                    workerRegistry.markJobAccepted(nodeId, job.id.value)
                    promoted = true
                }
            }
        }
        if (promoted) snapshotService.notifyJobsChanged()
    }

    private suspend fun requeueOrTerminateInTx(
        job: JobSummary,
        expectedNodeId: WorkerNodeId,
        reason: String,
        dominoOut: MutableList<JobId>,
    ): Pair<Boolean, Boolean> = SqlDatabase.tx {
        dominoOut.clear()
        val lockedProject = projects.lockForUpdate(job.projectId)
        val fresh = jobs.lockForUpdate(job.id) ?: return@tx (false to false)
        if (fresh.state.isTerminal() || fresh.workerNodeId != expectedNodeId || fresh.attempt != job.attempt) {
            return@tx (false to false)
        }
        if (fresh.attempt <= jobConfig.maxDiagnosticRetries) {
            jobs.requeue(
                id = fresh.id,
                reason = reason,
                logEndOffset = jobLogStore.currentSize(fresh.id),
                attemptSteps = progressTracker.getLiveSteps(fresh.id.value, fresh.attempt),
            ) to false
        } else {
            jobService.terminateActiveJobInTx(lockedProject, fresh, reason, dominoOut)
        }
    }

    private suspend fun reconcileWorkerInFlightJobs(
        nodeId: WorkerNodeId,
        keepRunningJobIds: Set<String> = emptySet(),
        reason: String,
    ) {
        val dbJobs = jobs.listInFlightSummariesByWorker(nodeId).filter { it.id.value !in keepRunningJobIds }
        val dbJobIds = dbJobs.mapTo(hashSetOf()) { it.id.value }
        activeJobs.entries
            .filter { (jid, ctx) -> ctx.nodeId == nodeId && jid !in keepRunningJobIds && jid !in dbJobIds }
            .forEach { (jid, _) -> releaseInFlightJob(jid, nodeId, finishSlot = false) }
        var changed = false
        for (job in dbJobs) {
            releaseInFlightJob(job.id.value, nodeId, finishSlot = false)
            val dominoJobIds = mutableListOf<JobId>()
            val (jobChanged, projectChanged) = requeueOrTerminateInTx(job, nodeId, reason, dominoJobIds)
            if (jobChanged) {
                progressTracker.clear(job.id.value)
                changed = true
            }
            if (projectChanged) snapshotService.notifyChanged(job.projectId)
            jobService.finalizeDominoJobs(job.projectId, dominoJobIds)
        }
        if (changed) snapshotService.notifyJobsChanged()
    }

    fun start(scope: CoroutineScope) {
        dispatcherScope = scope
        loopJob?.cancel()
        loopJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { checkStaleWorkers() }.onFailure { logger.warning("Worker heartbeat check error", it) }
                runCatching { dispatchCycle() }.onFailure { logger.warning("Dispatch cycle error", it) }
                withTimeoutOrNull(1500L) { wakeSignal.receive() }
            }
        }
    }

    fun stop() {
        disconnectGraceJobs.values.forEach { it.cancel() }
        disconnectGraceJobs.clear()
        loopJob?.cancel()
        loopJob = null
        dispatcherScope = null
    }

    private fun emitJobProgressNow(
        jobId: String,
        ctx: DispatchedJobContext,
        phase: JobPhase,
        steps: List<JobStepRecord>,
        hasNewLog: Boolean,
        nowMs: Long,
    ) {
        ctx.lastProgressPushMs = nowMs
        ctx.lastProgressPhase = phase
        ctx.lastProgressSteps = steps
        val brief = JobAttemptProgressTracker.activeStepBriefFromSteps(steps)
        snapshotService.notifyJobProgress(
            JobProgressSseEvent(
                jobId = jobId,
                attempt = ctx.attempt,
                phase = phase.name.lowercase(),
                activeStepLabel = brief?.label,
                activeStepProgressCurrent = brief?.progressCurrent,
                activeStepProgressTotal = brief?.progressTotal,
                activeStepProgressUnit = brief?.progressUnit,
                activeStepStartedAt = brief?.startedAt,
                steps = steps,
                hasNewLog = hasNewLog,
            )
        )
    }

    private suspend fun dispatchCycle() {
        val liveWorkers = workerRegistry.listLive()
        if (liveWorkers.isEmpty()) return

        val queuedSummaries = jobs.listQueuedSummaries()
        if (queuedSummaries.isEmpty()) return

        val projectById = projects.listAll().associateBy { it.id }
        val provisionedNodesThisCycle = hashSetOf<WorkerNodeId>()
        val deferredFormalProjects = hashSetOf<ProjectId>()
        val specCache = hashMapOf<ProjectId, RuntimeSourceSpec?>()

        for (summary in queuedSummaries) {
            if (summary.kind.requiresTrustedWorker() && summary.projectId in deferredFormalProjects) continue
            val project = projectById[summary.projectId] ?: continue
            val worker = selectWorker(project.runtimeEnvHash, summary.kind, excludeJobId = summary.id.value)
            if (worker == null) {
                if (runtimeConfig.autoProvision) {
                    val spec = specCache.getOrPut(project.id) {
                        runCatching { sourceStore.buildRuntimeSourceSpec(project.id) }.getOrNull()
                    }
                    if (spec != null) {
                        val singleSpec = listOf(spec)
                        for (candidate in liveWorkers) {
                            if (
                                candidate.allowsJobKind(summary.kind) &&
                                eligibleProvisionSpecs(candidate, singleSpec, force = false).isNotEmpty() &&
                                provisionedNodesThisCycle.add(candidate.record.id)
                            ) {
                                dispatchPrepareRuntime(candidate, spec, force = false)
                            }
                        }
                    }
                }
                continue
            }

            val prepared = when (val claim = jobService.prepareAndClaimJobForDispatch(summary.id, worker.record.id, worker.record.nodeName)) {
                is JobService.DispatchClaim.Claimed -> claim.prepared
                is JobService.DispatchClaim.Deferred -> {
                    if (summary.kind.requiresTrustedWorker()) deferredFormalProjects.add(summary.projectId)
                    continue
                }
                is JobService.DispatchClaim.Skipped,
                is JobService.DispatchClaim.Aborted -> continue
            }
            val job = prepared.job
            val depClosure = runCatching {
                projectDependencyService.resolveTransitiveSnapshots(project.id)
            }.getOrElse { err ->
                logger.warning("Failed resolving dependencies for project ${project.id.value} (job ${job.id.value}): ${err.message}")
                jobs.requeue(job.id, "Failed resolving project dependencies: ${err.message}")
                continue
            }
            val assignedDeps = projectDependencyService.toAssignedDependencies(depClosure)
            val depsFingerprint = depClosure.depsFingerprint
            val allowedShas = (
                prepared.manifestFiles.values +
                    prepared.stagedTargets.values +
                    prepared.stagedStubs.values +
                    assignedDeps.flatMap { it.manifest.values }
                ).mapTo(hashSetOf()) { it.sha256.lowercase() }
            val dispatchManifest = JobDispatchManifestDto(
                manifest = prepared.manifestFiles,
                stagedTargets = prepared.stagedTargets,
                stagedStubs = prepared.stagedStubs,
                dependencies = assignedDeps,
            )
            val ctx = DispatchedJobContext(
                nodeId = worker.record.id,
                projectId = project.id,
                kind = job.kind,
                attempt = job.attempt,
                dispatchManifest = dispatchManifest,
                snapshot = prepared.snapshot,
                allowedBlobs = allowedShas,
                depsFingerprint = depsFingerprint,
                pendingAckAt = Clock.System.now(),
            )
            activeJobs[job.id.value] = ctx
            workerRegistry.markJobDispatched(worker.record.id, job.id.value)

            val maxSec = runtimeLimitSeconds(job.kind)
            val jobPortableKey = BuildArtifactLayout.portableCompatibilityKey(prepared.manifestFiles, project.runtimeEnvHash, depsFingerprint)
            val remoteArtifactCompat = if (prepared.forceClean) {
                null
            } else {
                buildArtifactStore.activePortableCompatKey(project.id)?.takeIf { it == jobPortableKey }
            }

            val sent = workerRegistry.sendFrame(
                worker.record.id,
                WorkerFrame.CentralJobAssign(
                    jobId = job.id.value,
                    sessionId = job.sessionId?.value,
                    attempt = job.attempt,
                    kind = job.kind,
                    projectId = project.id,
                    moduleRoot = project.moduleRoot,
                    targetPaths = job.targetPaths,
                    allowSorryPaths = prepared.allowSorryPaths,
                    auditTargetPaths = prepared.auditTargetPaths,
                    allowedAxioms = jobConfig.allowedAxioms,
                    runtimeEnvHash = project.runtimeEnvHash,
                    forbiddenTokens = jobConfig.forbiddenTokens,
                    maxSeconds = maxSec,
                    artifactCacheCompatibilityKey = remoteArtifactCompat,
                    depsFingerprint = depsFingerprint,
                    forceClean = prepared.forceClean,
                )
            )
            if (!sent) {
                releaseInFlightJob(job.id.value, worker.record.id)
                jobs.requeue(job.id, "Failed to transmit job assignment over WebSocket")
            } else {
                if (ctx.pendingAckAt != null) ctx.pendingAckAt = Clock.System.now()
                snapshotService.notifyJobsChanged()
            }
        }
    }

    private fun selectWorker(
        runtimeEnvHash: String,
        kind: JobKind,
        excludeJobId: String? = null,
    ): WorkerRegistry.LiveWorker? {
        val eligible = workerRegistry.listOnlineEnabledWorkers().filter {
            it.hasReadyEnv(runtimeEnvHash) &&
                it.freeSlotsCount > 0 &&
                (excludeJobId == null || !it.trackedJobs.containsKey(excludeJobId)) &&
                it.allowsJobKind(kind)
        }
        if (eligible.isEmpty()) return null
        if (!kind.requiresTrustedWorker()) {
            val central = eligible.firstOrNull { it.isBuiltinCentral }
            if (central != null && central.preferRemoteForDiagnostic) {
                pickLeastLoadedWorker(eligible.filterNot { it.isBuiltinCentral })?.let { return it }
            }
        }
        return pickLeastLoadedWorker(eligible)
    }

    private suspend fun checkStaleWorkers() {
        val now = Clock.System.now()
        val nowSec = now.epochSeconds
        for (live in workerRegistry.listLive()) {
            if (live.isBuiltinCentral) continue
            if (!WorkerRegistry.isOnline(live.record, live, nowSec)) {
                val removed = workerRegistry.unregister(live.record.id, live)
                runCatching { live.transport.close(CloseReason(4002.toShort(), "Heartbeat timeout")) }
                if (removed) {
                    logger.warning("Worker ${live.record.nodeName} heartbeat timed out; closed WebSocket")
                    handleWorkerDisconnected(live.record.id, "Worker heartbeat timeout")
                    snapshotService.notifyWorkersChanged()
                }
            }
        }
        val ackTimeout = 30.seconds
        for ((jid, ctx) in activeJobs.entries.toList()) {
            val ackAt = ctx.pendingAckAt ?: continue
            if (now - ackAt > ackTimeout && activeJobs.remove(jid, ctx)) {
                releaseInFlightJob(jid, ctx.nodeId)
                val job = jobs.findSummaryById(JobId(jid))
                if (job != null && job.state == JobState.DISPATCHING && job.workerNodeId == ctx.nodeId) {
                    jobs.requeue(job.id, "Dispatch acknowledgment timeout")
                    snapshotService.notifyJobsChanged()
                }
            }
        }

        val nowMs = System.currentTimeMillis()
        if (nowMs - lastZombieCheckMs >= 5_000L) {
            lastZombieCheckMs = nowMs
            reconcileZombieInFlightJobs(now, nowMs)
        }
    }

    private suspend fun reconcileZombieInFlightJobs(now: Instant, nowMs: Long) {
        var anyJobChanged = false
        for (job in jobs.listInFlightSummaries()) {
            val wid = job.workerNodeId ?: continue
            val live = workerRegistry.getLive(wid)
            val referenceTime = job.startedAt ?: job.createdAt
            val elapsedSec = (now - referenceTime).inWholeSeconds
            val hardTimeoutSec = runtimeLimitSeconds(job.kind) + 120L

            var cancelOnWorker = false
            val zombieReason = when {
                live == null -> if (disconnectGraceJobs.containsKey(wid)) null else "Assigned worker is no longer connected"
                job.state == JobState.RUNNING && elapsedSec > hardTimeoutSec -> {
                    cancelOnWorker = true
                    "Job exceeded server hard runtime limit (${hardTimeoutSec}s)"
                }
                job.state == JobState.RUNNING &&
                    !live.trackedJobs.containsKey(job.id.value) &&
                    (live.pendingResultDeadlines[job.id.value]?.let { nowMs > it } ?: true) &&
                    elapsedSec >= 45L -> {
                    "Assigned worker no longer reports in-flight job after heartbeat/grace window"
                }
                job.state == JobState.DISPATCHING &&
                    activeCtx(job.id.value, wid)?.pendingAckAt == null &&
                    !live.trackedJobs.containsKey(job.id.value) &&
                    elapsedSec >= 45L -> {
                    "Dispatching job orphaned without pending acknowledgement"
                }
                else -> null
            } ?: continue

            val dominoJobIds = mutableListOf<JobId>()
            val (jobChanged, projectChanged) = requeueOrTerminateInTx(job, wid, zombieReason, dominoJobIds)
            if (jobChanged) {
                logger.warning("Reconciling zombie job ${job.id.value} (state=${job.state}, worker=${wid.value}, attempt=${job.attempt}): $zombieReason")
                releaseInFlightJob(job.id.value, wid, finishSlot = !cancelOnWorker, clearProgress = true)
                if (cancelOnWorker) runCatching { workerRegistry.cancelJob(wid, job.id.value) }
                anyJobChanged = true
            }
            if (projectChanged) snapshotService.notifyChanged(job.projectId)
            jobService.finalizeDominoJobs(job.projectId, dominoJobIds)
        }
        if (anyJobChanged) snapshotService.notifyJobsChanged()
    }

    suspend fun onWorkerFrame(node: WorkerNodeRecord, frame: WorkerFrame) {
        when (frame) {
            is WorkerFrame.WorkerHeartbeat -> {
                telemetryStore.recordWorkerHeartbeat(node.id, frame.metrics)
                if (workerRegistry.updateHeartbeat(node.id, frame)) {
                    val snap = frame.runtime
                    workerNodes.updateRuntimeReport(node.id, snap.readyEnvs, snap.failedEnvs, snap.envVersions)
                    snapshotService.notifyWorkersChanged()
                    if (runtimeConfig.autoProvision) {
                        runCatching { provisionNode(node.id, force = false) }.onFailure { err ->
                            logger.warning("Auto-provision after runtime report change on ${node.id.value} failed: ${err.message}")
                        }
                    }
                    wake()
                }
            }
            is WorkerFrame.WorkerRuntimeProgress,
            is WorkerFrame.WorkerRuntimeReady,
            is WorkerFrame.WorkerRuntimeFailed -> handleWorkerRuntimeFrame(node, frame)

            is WorkerFrame.WorkerJobAccepted -> {
                val jobId = frame.jobId.toJobIdOrNull() ?: return
                val ctx = activeCtx(frame.jobId, node.id)
                if (ctx == null || ctx.pendingAckAt == null || ctx.attempt != frame.attempt) {
                    logger.warning("Rejected stale/unexpected job_accepted for job ${frame.jobId} (attempt=${frame.attempt}, expected=${ctx?.attempt}) from node ${node.nodeName} (${node.id})")
                    val summary = jobs.findSummaryById(jobId)
                    if (summary == null || summary.state.isTerminal() || summary.workerNodeId != node.id || summary.attempt != frame.attempt) {
                        workerRegistry.cancelJob(node.id, frame.jobId)
                    }
                    return
                }
                ctx.pendingAckAt = null
                val logStartOffset = jobLogStore.currentSize(jobId)
                if (ctx.attempt > 1) {
                    runCatching {
                        jobLogStore.appendLog(
                            jobId,
                            "\n========== Attempt #${ctx.attempt} · worker=${node.nodeName} ==========\n",
                        )
                    }
                }
                val initialSteps = progressTracker.onAttemptRunning(frame.jobId, ctx.kind, ctx.attempt)
                val marked = jobs.markRunning(
                    id = jobId,
                    workerNodeId = node.id,
                    workerNodeName = node.nodeName,
                    logStartOffset = logStartOffset,
                    initialSteps = initialSteps,
                )
                if (!marked) {
                    logger.warning("Job ${frame.jobId} is no longer dispatching on accept from ${node.nodeName}; cancelling")
                    progressTracker.clear(frame.jobId)
                    workerRegistry.cancelJob(node.id, frame.jobId)
                    return
                }
                workerRegistry.markJobAccepted(node.id, frame.jobId)
                snapshotService.notifyJobsChanged()
            }

            is WorkerFrame.WorkerJobRejected -> {
                val jobId = frame.jobId.toJobIdOrNull() ?: return
                val ctx = activeCtx(frame.jobId, node.id)
                if (ctx == null || ctx.pendingAckAt == null || ctx.attempt != frame.attempt) {
                    logger.warning("Rejected stale/unexpected job_rejected for job ${frame.jobId} (attempt=${frame.attempt}, expected=${ctx?.attempt}) from ${node.nodeName}")
                    return
                }
                if (!activeJobs.remove(frame.jobId, ctx)) return
                val alreadyRunning = frame.reason == WorkerEngine.REJECT_ALREADY_RUNNING
                releaseInFlightJob(frame.jobId, node.id, finishSlot = !alreadyRunning)
                if (alreadyRunning) workerRegistry.cancelJob(node.id, frame.jobId)
                jobs.requeue(jobId, frame.reason)
                snapshotService.notifyJobsChanged()
                wake()
            }

            is WorkerFrame.WorkerJobProgress -> {
                val chunk = if (frame.logChunk.length > 262_144) frame.logChunk.take(262_144) else frame.logChunk
                val jobId = frame.jobId.toJobIdOrNull() ?: return
                val ctx = activeCtx(frame.jobId, node.id) ?: run {
                    val summary = jobs.findSummaryById(jobId) ?: return
                    if (summary.state.isTerminal() || summary.workerNodeId != node.id) return
                    activeJobs.computeIfAbsent(frame.jobId) {
                        DispatchedJobContext(nodeId = node.id, projectId = summary.projectId, kind = summary.kind, attempt = summary.attempt)
                    }
                }
                if (chunk.isNotEmpty()) {
                    jobLogStore.appendLog(jobId, chunk)
                }
                val liveSteps = if (chunk.isNotEmpty() || frame.stepUpdates.isNotEmpty() || ctx.lastProgressPhase != frame.phase) {
                    progressTracker.onProgress(frame.jobId, ctx.kind, ctx.attempt, chunk, frame.stepUpdates, phase = frame.phase)
                } else {
                    null
                }
                val nowMs = System.currentTimeMillis()
                val stepsForEvent = liveSteps ?: progressTracker.getLiveSteps(frame.jobId, ctx.attempt).orEmpty()
                val phaseChanged = ctx.lastProgressPhase != frame.phase
                val stepsChanged = stepsForEvent != ctx.lastProgressSteps
                val hasNewLog = chunk.isNotEmpty()
                if (phaseChanged || stepsChanged || (hasNewLog && (nowMs - ctx.lastProgressPushMs) >= 300L)) {
                    emitJobProgressNow(frame.jobId, ctx, frame.phase, stepsForEvent, hasNewLog, nowMs)
                } else if (hasNewLog && ctx.pendingLogFlushScheduled.compareAndSet(false, true)) {
                    val scheduledAtPushMs = ctx.lastProgressPushMs
                    dispatcherScope?.launch(Dispatchers.IO) {
                        try {
                            delay(350L)
                            if (activeJobs[frame.jobId] === ctx && ctx.lastProgressPushMs == scheduledAtPushMs) {
                                val latestSteps = progressTracker.getLiveSteps(frame.jobId, ctx.attempt).orEmpty()
                                emitJobProgressNow(
                                    jobId = frame.jobId,
                                    ctx = ctx,
                                    phase = ctx.lastProgressPhase ?: frame.phase,
                                    steps = latestSteps,
                                    hasNewLog = true,
                                    nowMs = System.currentTimeMillis(),
                                )
                            }
                        } finally {
                            ctx.pendingLogFlushScheduled.set(false)
                        }
                    }
                }
                if (ctx.lastFlushPhase != frame.phase || (nowMs - ctx.lastFlushMs) >= 5_000L) {
                    ctx.lastFlushPhase = frame.phase
                    ctx.lastFlushMs = nowMs
                    jobs.updateProgress(jobId, frame.phase, liveSteps)
                }
            }

            is WorkerFrame.WorkerJobResult -> {
                val jobId = frame.jobId.toJobIdOrNull() ?: return
                val job = jobs.findSummaryById(jobId)
                if (job == null || job.state.isTerminal() || job.workerNodeId != node.id || job.attempt != frame.attempt) {
                    logger.warning(
                        "Rejected unauthorized/stale job result for ${frame.jobId} (attempt=${frame.attempt}, expected=${job?.attempt}) from ${node.nodeName}"
                    )
                    wake()
                    return
                }
                val snapshot = activeCtx(frame.jobId, node.id)?.snapshot
                releaseInFlightJob(frame.jobId, node.id, discardArtifacts = false)
                jobService.handleWorkerResult(job, node, frame, snapshot)
                wake()
            }

            is WorkerFrame.WorkerCancelAck -> {
                val ownsPending = activeCtx(frame.jobId, node.id)?.pendingAckAt != null
                val ownsInFlight = workerRegistry.getLive(node.id)?.trackedJobs?.containsKey(frame.jobId) == true
                if (!ownsPending && !ownsInFlight) return
                releaseInFlightJob(frame.jobId, node.id)
                wake()
            }

            is WorkerFrame.WorkerSandboxOpenAck,
            is WorkerFrame.WorkerSandboxToolResp,
            is WorkerFrame.WorkerSandboxClosed -> onSandboxFrame?.invoke(node, frame)

            else -> Unit
        }
    }
}
