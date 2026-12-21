package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.jobs.CardSplitService
import dev.voirilyn.voirilean.jobs.JobAttemptProgressTracker
import dev.voirilyn.voirilean.jobs.JobService
import dev.voirilyn.voirilean.jobs.ProjectDependencyService
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.storage.BuildArtifactStore
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.worker.ArtifactBatchCodec
import dev.voirilyn.voirilean.worker.BuildArtifactLayout
import dev.voirilyn.voirilean.worker.VerifiedArtifactManifestDto
import dev.voirilyn.voirilean.worker.VerifiedArtifactStageRequest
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
    private val cardSplitService: CardSplitService,
    private val projectDependencyService: ProjectDependencyService,
    private val snapshotService: PanelSnapshotService,
    private val buildArtifactStore: BuildArtifactStore,
    private val progressTracker: JobAttemptProgressTracker,
) {
    companion object {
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
            diagnosticTimeoutSeconds: Long,
            splitTypecheckTimeoutSeconds: Long,
            acceptanceTimeoutSeconds: Long,
        ): Long = when {
            kind.isFormalAcceptance() || kind.isRebuild() -> acceptanceTimeoutSeconds
            kind.isTypecheck() -> splitTypecheckTimeoutSeconds
            else -> diagnosticTimeoutSeconds
        }

        fun pickLeastLoadedWorker(candidates: Collection<WorkerRegistry.LiveWorker>): WorkerRegistry.LiveWorker? {
            if (candidates.isEmpty()) return null
            val chosenId = pickLeastLoadedWorkerId(
                candidates.map {
                    WorkerLoadSnapshot(
                        id = it.record.id.value,
                        configuredSlots = it.configuredSlots,
                        occupiedSlots = it.occupiedSlotsCount,
                        lastAssignedAtMs = it.lastAssignedAtMs,
                    )
                }
            ) ?: return null
            return candidates.firstOrNull { it.record.id.value == chosenId }
        }
    }

    private val logger = VoirileanLogger.getLogger<JobDispatcher>()

    private data class DispatchedJobContext(
        val nodeId: WorkerNodeId,
        val kind: JobKind,
        val attempt: Int,
        val allowedBlobs: Set<String> = emptySet(),
        val depSnapshots: List<AssignedProjectDependency> = emptyList(),
        val depsFingerprint: String = "",
        @Volatile var pendingAckAt: Instant? = null,
        @Volatile var lastFlushPhase: JobPhase? = null,
        @Volatile var lastFlushMs: Long = 0L,
        @Volatile var lastProgressPushMs: Long = 0L,
        @Volatile var lastProgressPhase: JobPhase? = null,
        @Volatile var lastProgressStepSig: String? = null,
        val pendingLogFlushScheduled: AtomicBoolean = AtomicBoolean(false),
    )

    private val activeJobs = ConcurrentHashMap<String, DispatchedJobContext>()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private var dispatcherScope: CoroutineScope? = null
    private var loopJob: Job? = null
    private var lastZombieCheckMs: Long = 0L

    private fun clearJobInMemoryAuth(jobId: String, nodeId: WorkerNodeId? = null) {
        if (nodeId == null) {
            activeJobs.remove(jobId)
        } else {
            activeJobs.computeIfPresent(jobId) { _, ctx -> if (ctx.nodeId == nodeId) null else ctx }
        }
    }

    init {
        workerRegistry.registerCancelListener { nodeId, jobId ->
            clearJobInMemoryAuth(jobId, nodeId)
        }
    }

    fun wake() {
        wakeSignal.trySend(Unit)
    }

    /** Authorizes HTTP Blob Pull (`GET /api/worker/jobs/{jobId}/blobs/{sha256}`) strictly to the assigned worker and manifest hashes. */
    fun isBlobAllowedForWorker(jobId: String, nodeId: WorkerNodeId, sha256: String): Boolean {
        val ctx = activeJobs[jobId] ?: return false
        return ctx.nodeId == nodeId && sha256.lowercase() in ctx.allowedBlobs
    }

    private suspend fun resolveActiveJobProjectForWorker(nodeId: WorkerNodeId, jobId: String): ProjectId? {
        val jid = jobId.toJobIdOrNull() ?: return null
        val summary = jobs.findSummaryById(jid, includeLog = false) ?: return null
        if (summary.state.isTerminal() || summary.workerNodeId != nodeId) return null
        return summary.projectId
    }

    suspend fun getAuthorizedArtifactManifest(
        nodeId: WorkerNodeId,
        jobId: String,
        depProjectId: ProjectId? = null,
        depLeanRev: Long? = null,
    ): VerifiedArtifactManifestDto? {
        val projectId = resolveActiveJobProjectForWorker(nodeId, jobId) ?: return null
        if (depProjectId == null) {
            return buildArtifactStore.getActiveManifest(projectId)
        }
        val rev = depLeanRev ?: return null
        val authorizedDeps = activeJobs[jobId]?.takeIf { it.nodeId == nodeId }?.depSnapshots
        val allowed = authorizedDeps?.any { it.projectId == depProjectId && it.leanRevisionSeq == rev }
            ?: runCatching {
                projectDependencyService.resolveTransitiveSnapshots(projectId)
                    .ordered
                    .any { it.snapshot.projectId == depProjectId && it.snapshot.leanRevisionSeq == rev }
            }.getOrDefault(false)
        if (!allowed) return null
        return buildArtifactStore.getManifestForRevision(depProjectId, rev)
    }

    suspend fun readAuthorizedArtifactBlobs(
        nodeId: WorkerNodeId,
        jobId: String,
        sha256s: List<String>,
    ): List<Pair<String, ByteArray>>? {
        if (sha256s.isEmpty()) return emptyList()
        if (sha256s.size > 512) {
            logger.warning("Rejected artifact blob batch for job $jobId from node ${nodeId.value}: requested ${sha256s.size} blobs (> 512)")
            return null
        }
        val projectId = resolveActiveJobProjectForWorker(nodeId, jobId) ?: run {
            logger.warning("Rejected artifact blob batch for job $jobId from node ${nodeId.value}: job inactive, missing, or owned by another worker")
            return null
        }
        val authorizedDeps = activeJobs[jobId]?.takeIf { it.nodeId == nodeId }?.depSnapshots.orEmpty()
        val distinctShas = sha256s.map { it.lowercase() }.distinct()
        for (sha in distinctShas) {
            if (!BuildArtifactLayout.isHexSha256(sha)) {
                logger.warning("Rejected artifact blob batch for job $jobId from node ${nodeId.value}: invalid sha256 '$sha'")
                return null
            }
            val allowedByProject = buildArtifactStore.isBlobReferencedByProject(projectId, sha)
            val allowedByDep = !allowedByProject && authorizedDeps.any { dep ->
                buildArtifactStore.isBlobReferencedByRevision(dep.projectId, dep.leanRevisionSeq, sha)
            }
            if (!allowedByProject && !allowedByDep) {
                logger.warning("Rejected artifact blob batch for job $jobId from node ${nodeId.value}: blob ${sha.take(12)} not referenced by project ${projectId.value} or its authorized dependencies")
                return null
            }
        }
        val out = ArrayList<Pair<String, ByteArray>>(distinctShas.size)
        var totalBytes = 0L
        for (sha in distinctShas) {
            val bytes = buildArtifactStore.readBlobOrNull(sha) ?: run {
                logger.warning("Rejected artifact blob batch for job $jobId from node ${nodeId.value}: blob ${sha.take(12)} missing on disk")
                return null
            }
            totalBytes += bytes.size.toLong()
            if (totalBytes > 64L * 1024 * 1024) {
                logger.warning("Rejected artifact blob batch for job $jobId from node ${nodeId.value}: response exceeded 64 MiB limit")
                return null
            }
            out.add(sha to bytes)
        }
        return out
    }

    private fun requireArtifactPublishWorker(nodeId: WorkerNodeId, action: String): WorkerRegistry.LiveWorker {
        require(jobConfig.artifactCacheMaxBytes > 0L) { "Central artifact cache is disabled" }
        val live = workerRegistry.getLive(nodeId) ?: error("Worker is offline")
        require(live.allowAcceptance) { "Worker is not authorized to $action verified build artifacts" }
        return live
    }

    private suspend fun requirePublishableJobSummary(nodeId: WorkerNodeId, jobId: String, action: String): JobSummary {
        requireArtifactPublishWorker(nodeId, action)
        val jid = jobId.toJobIdOrNull() ?: error("Invalid jobId")
        val summary = jobs.findSummaryById(jid, includeLog = false) ?: error("Job not found")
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

    suspend fun uploadAuthorizedArtifactBlobs(
        nodeId: WorkerNodeId,
        jobId: String,
        rawBatch: ByteArray,
    ): Result<Int> = runCatching {
        val decoded = ArtifactBatchCodec.decode(rawBatch)
        uploadAuthorizedArtifactBlobPairs(nodeId, jobId, decoded).getOrThrow()
    }

    suspend fun stageAuthorizedJobArtifacts(
        nodeId: WorkerNodeId,
        jobId: String,
        req: VerifiedArtifactStageRequest,
    ): Result<Unit> = runCatching {
        requireArtifactPublishWorker(nodeId, "stage")
        val jid = jobId.toJobIdOrNull() ?: error("Invalid jobId")
        val job = jobs.findById(jid) ?: error("Job not found")
        require(
            !job.state.isTerminal() &&
                job.workerNodeId == nodeId &&
                job.kind.canPublishArtifacts() &&
                job.attempt == req.attempt
        ) {
            "Unauthorized job state, kind, or attempt for staging verified artifacts"
        }
        val project = projects.findById(job.projectId) ?: error("Project not found")
        val depsFp = activeJobs[jobId]?.takeIf { it.nodeId == nodeId }?.depsFingerprint
            ?: runCatching { projectDependencyService.resolveTransitiveSnapshots(job.projectId).depsFingerprint }.getOrDefault("")
        val expectedPortableKey = BuildArtifactLayout.portableCompatibilityKey(job.manifestFiles, project.runtimeEnvHash, depsFp)
        buildArtifactStore.stageJobArtifacts(
            jobId = jobId,
            attempt = job.attempt,
            projectId = job.projectId,
            expectedManifestFiles = job.manifestFiles,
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
            handleWorkerDisconnected(wid, reason)
        }
        if (disconnected.isNotEmpty()) {
            snapshotService.notifyWorkersChanged()
        }
    }

    suspend fun handleWorkerDisconnected(nodeId: WorkerNodeId, reason: String) {
        reconcileWorkerInFlightJobs(nodeId, keepRunningJobIds = emptySet(), reason = reason)
    }

    suspend fun reconcileReconnectedWorker(nodeId: WorkerNodeId, reportedRunningJobIds: Set<String>) {
        reconcileWorkerInFlightJobs(
            nodeId = nodeId,
            keepRunningJobIds = reportedRunningJobIds,
            reason = "Worker reconnected without previously assigned in-flight job",
        )
    }

    private suspend fun requeueOrTerminateInTx(
        job: JobSummary,
        expectedNodeId: WorkerNodeId,
        reason: String,
    ): Pair<Boolean, Boolean> = SqlDatabase.tx {
        projects.lockForUpdate(job.projectId)
        val fresh = jobs.lockForUpdate(job.id) ?: return@tx (false to false)
        if (fresh.state.isTerminal() || fresh.workerNodeId != expectedNodeId || fresh.attempt != job.attempt) {
            return@tx (false to false)
        }
        if (fresh.attempt - fresh.rebaseAttempt <= jobConfig.maxDiagnosticRetries) {
            jobs.requeue(
                id = fresh.id,
                reason = reason,
                logEndOffset = jobLogStore.currentSize(fresh.id),
                attemptSteps = progressTracker.getLiveSteps(fresh.id.value, fresh.attempt),
            ) to false
        } else {
            jobService.terminateActiveJobInTx(job = job, reason = reason)
        }
    }

    private suspend fun reconcileWorkerInFlightJobs(
        nodeId: WorkerNodeId,
        keepRunningJobIds: Set<String>,
        reason: String,
    ) {
        val removedJobs = activeJobs.entries
            .filter { (jid, ctx) -> ctx.nodeId == nodeId && jid !in keepRunningJobIds }
            .map { it.key }
        for (jid in removedJobs) {
            clearJobInMemoryAuth(jid, nodeId)
            buildArtifactStore.discardStagedArtifacts(jid)
        }
        var changed = false
        for (job in jobs.listInFlightSummariesByWorker(nodeId)) {
            if (job.id.value in keepRunningJobIds) continue
            clearJobInMemoryAuth(job.id.value, nodeId)
            buildArtifactStore.discardStagedArtifacts(job.id)
            val (jobChanged, projectChanged) = requeueOrTerminateInTx(job, nodeId, reason)
            if (jobChanged) {
                progressTracker.clear(job.id.value)
                changed = true
            }
            if (projectChanged) snapshotService.notifyChanged(job.projectId)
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
        loopJob?.cancel()
        loopJob = null
        dispatcherScope = null
    }

    private fun stepProgressSignature(steps: List<JobStepRecord>): String =
        steps.joinToString("|") { "${it.key}:${it.status}:${it.progressCurrent}:${it.progressTotal}:${it.detail}" }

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
        ctx.lastProgressStepSig = stepProgressSignature(steps)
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
        val inFlightAcceptanceProjects = jobs.listInFlightAcceptanceProjectIds().toMutableSet()
        val provisionedNodesThisCycle = hashSetOf<WorkerNodeId>()

        for (summary in queuedSummaries) {
            val project = projectById[summary.projectId] ?: continue
            if ((summary.kind == JobKind.ACCEPTANCE || summary.kind == JobKind.REBUILD) && summary.projectId in inFlightAcceptanceProjects) {
                continue
            }
            val requiresTrusted = summary.kind.requiresTrustedWorker()
            val worker = selectWorker(project.runtimeEnvHash, requiresTrusted)
            if (worker == null) {
                if (runtimeConfig.autoProvision) {
                    for (candidate in liveWorkers) {
                        val roleOk = if (requiresTrusted) candidate.allowAcceptance else candidate.allowDiagnostic
                        if (
                            candidate.enabled &&
                            roleOk &&
                            project.runtimeEnvHash !in candidate.readyEnvs &&
                            project.runtimeEnvHash !in candidate.preparingEnvs &&
                            !candidate.failedEnvs.containsKey(project.runtimeEnvHash) &&
                            provisionedNodesThisCycle.add(candidate.record.id)
                        ) {
                            provisionNode(candidate.record.id, targetProjectId = project.id, force = false)
                        }
                    }
                }
                continue
            }

            val job = if (summary.kind == JobKind.ACCEPTANCE) {
                when (val claim = jobService.prepareAndClaimAcceptanceForDispatch(summary.id, worker.record.id, worker.record.nodeName)) {
                    is JobService.AcceptanceDispatchClaim.Claimed -> {
                        inFlightAcceptanceProjects.add(summary.projectId)
                        claim.job
                    }
                    is JobService.AcceptanceDispatchClaim.Deferred -> {
                        inFlightAcceptanceProjects.add(summary.projectId)
                        continue
                    }
                    is JobService.AcceptanceDispatchClaim.Skipped,
                    is JobService.AcceptanceDispatchClaim.Aborted -> continue
                }
            } else {
                val found = jobs.findById(summary.id) ?: continue
                if (found.state != JobState.QUEUED) continue
                if (!jobs.markDispatching(found.id, worker.record.id, worker.record.nodeName)) continue
                found
            }
            val maintPayload = if (!job.kind.isTypecheck() && !job.kind.isRebuild() && !job.payloadJson.isNullOrBlank()) {
                runCatching { dataJson.decodeFromString<PendingMaintenancePayload>(job.payloadJson) }.getOrNull()
            } else null
            val rebuildPayload = if (job.kind.isRebuild() && !job.payloadJson.isNullOrBlank()) {
                runCatching { dataJson.decodeFromString<PendingRebuildPayload>(job.payloadJson) }.getOrNull()
            } else null
            val forceClean = rebuildPayload?.clean == true
            val stagedTargets = maintPayload?.stagedTargets.orEmpty()
            val stagedStubs = maintPayload?.stagedStubs.orEmpty()
            val depClosure = runCatching {
                projectDependencyService.resolveTransitiveSnapshots(project.id)
            }.getOrElse { err ->
                logger.warning("Failed resolving dependencies for project ${project.id.value} (job ${job.id.value}): ${err.message}")
                jobs.requeue(job.id, "Failed resolving project dependencies: ${err.message}")
                if (job.kind == JobKind.ACCEPTANCE) {
                    inFlightAcceptanceProjects.remove(summary.projectId)
                }
                continue
            }
            val assignedDeps = projectDependencyService.toAssignedDependencies(depClosure)
            val depsFingerprint = depClosure.depsFingerprint
            val allowedShas = (
                job.manifestFiles.values +
                    stagedTargets.values +
                    stagedStubs.values +
                    assignedDeps.flatMap { it.manifest.values }
                ).mapTo(hashSetOf()) { it.sha256.lowercase() }
            activeJobs[job.id.value] = DispatchedJobContext(
                nodeId = worker.record.id,
                kind = job.kind,
                attempt = job.attempt,
                allowedBlobs = allowedShas,
                depSnapshots = assignedDeps,
                depsFingerprint = depsFingerprint,
                pendingAckAt = Clock.System.now(),
            )
            workerRegistry.markJobDispatched(worker.record.id, job.id.value)

            val maxSec = runtimeLimitSeconds(
                kind = job.kind,
                diagnosticTimeoutSeconds = jobConfig.diagnosticTimeoutSeconds,
                splitTypecheckTimeoutSeconds = jobConfig.splitTypecheckTimeoutSeconds,
                acceptanceTimeoutSeconds = jobConfig.acceptanceTimeoutSeconds,
            )
            val allowSorry = if (job.kind.isTypecheck()) {
                val specsPfx = LeanImportsGenerator.specsPrefix(project.moduleRoot)
                val implPfx = LeanImportsGenerator.implPrefix(project.moduleRoot)
                val stubSpecs = cardSplitService.stubPathsForJob(job).filter { it.startsWith(specsPfx) }
                (job.manifestFiles.keys.filter { it.startsWith(implPfx) } + stubSpecs).distinct()
            } else {
                emptyList()
            }

            val jobPortableKey = BuildArtifactLayout.portableCompatibilityKey(job.manifestFiles, project.runtimeEnvHash, depsFingerprint)
            val remoteArtifactCompat = if (forceClean) {
                null
            } else {
                buildArtifactStore.activePortableCompatKey(project.id)?.takeIf { it == jobPortableKey }
            }

            val sent = workerRegistry.sendFrame(
                worker.record.id,
                WorkerFrame.CentralJobAssign(
                    jobId = job.id.value,
                    attempt = job.attempt,
                    kind = job.kind,
                    projectId = project.id,
                    moduleRoot = project.moduleRoot,
                    targetPaths = job.targetPaths,
                    allowSorryPaths = allowSorry,
                    runtimeEnvHash = project.runtimeEnvHash,
                    forbiddenTokens = jobConfig.forbiddenTokens,
                    maxSeconds = maxSec,
                    manifest = job.manifestFiles,
                    stagedTargets = stagedTargets,
                    stagedStubs = stagedStubs,
                    artifactCacheCompatibilityKey = remoteArtifactCompat,
                    dependencies = assignedDeps,
                    depsFingerprint = depsFingerprint,
                    forceClean = forceClean,
                )
            )
            if (!sent) {
                clearJobInMemoryAuth(job.id.value)
                buildArtifactStore.discardStagedArtifacts(job.id)
                workerRegistry.markJobFinished(worker.record.id, job.id.value)
                jobs.requeue(job.id, "Failed to transmit job assignment over WebSocket")
                if (job.kind == JobKind.ACCEPTANCE) {
                    inFlightAcceptanceProjects.remove(summary.projectId)
                }
            } else {
                snapshotService.notifyJobsChanged()
            }
        }
    }

    private fun selectWorker(
        runtimeEnvHash: String,
        requireTrusted: Boolean,
    ): WorkerRegistry.LiveWorker? {
        val eligible = workerRegistry.listOnlineEnabledWorkers().filter {
            it.hasReadyEnv(runtimeEnvHash) &&
                it.freeSlotsCount > 0 &&
                if (requireTrusted) it.allowAcceptance else it.allowDiagnostic
        }
        if (eligible.isEmpty()) return null
        if (!requireTrusted) {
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
                    runCatching { workerNodes.markDisconnected(live.record.id, live.lastHeartbeatAt) }
                    handleWorkerDisconnected(live.record.id, "Worker heartbeat timeout")
                    snapshotService.notifyWorkersChanged()
                }
            }
        }
        val ackTimeout = 30.seconds
        for ((jid, ctx) in activeJobs.entries.toList()) {
            val ackAt = ctx.pendingAckAt ?: continue
            if (now - ackAt > ackTimeout && activeJobs.remove(jid, ctx)) {
                buildArtifactStore.discardStagedArtifacts(jid)
                workerRegistry.markJobFinished(ctx.nodeId, jid)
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
            val hardTimeoutSec = runtimeLimitSeconds(
                kind = job.kind,
                diagnosticTimeoutSeconds = jobConfig.diagnosticTimeoutSeconds,
                splitTypecheckTimeoutSeconds = jobConfig.splitTypecheckTimeoutSeconds,
                acceptanceTimeoutSeconds = jobConfig.acceptanceTimeoutSeconds,
            ) + 120L

            var cancelOnWorker = false
            val zombieReason = when {
                live == null -> "Assigned worker is no longer connected"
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
                    activeJobs[job.id.value]?.let { it.nodeId == wid && it.pendingAckAt != null } != true &&
                    !live.trackedJobs.containsKey(job.id.value) &&
                    elapsedSec >= 45L -> {
                    "Dispatching job orphaned without pending acknowledgement"
                }
                else -> null
            } ?: continue

            val (jobChanged, projectChanged) = requeueOrTerminateInTx(job, wid, zombieReason)
            if (jobChanged) {
                logger.warning("Reconciling zombie job ${job.id.value} (state=${job.state}, worker=${wid.value}, attempt=${job.attempt}): $zombieReason")
                clearJobInMemoryAuth(job.id.value, wid)
                progressTracker.clear(job.id.value)
                buildArtifactStore.discardStagedArtifacts(job.id)
                live?.pendingResultDeadlines?.remove(job.id.value)
                if (cancelOnWorker) {
                    runCatching { workerRegistry.cancelJob(wid, job.id.value) }
                } else {
                    workerRegistry.markJobFinished(wid, job.id.value)
                }
                anyJobChanged = true
            }
            if (projectChanged) snapshotService.notifyChanged(job.projectId)
        }
        if (anyJobChanged) snapshotService.notifyJobsChanged()
    }

    suspend fun onWorkerRuntimeHeartbeat(nodeId: WorkerNodeId, msg: WorkerFrame.WorkerHeartbeat) {
        val envsChanged = workerRegistry.updateHeartbeat(nodeId, msg)
        if (envsChanged) {
            workerNodes.updateRuntimeReport(nodeId, msg.readyEnvs, msg.failedEnvs, msg.envVersions)
            snapshotService.notifyWorkersChanged()
            if (runtimeConfig.autoProvision) {
                runCatching { provisionNode(nodeId, force = false) }.onFailure { err ->
                    logger.warning("Auto-provision after runtime report change on ${nodeId.value} failed: ${err.message}")
                }
            }
            wake()
        }
    }

    suspend fun onWorkerFrame(node: WorkerNodeRecord, frame: WorkerFrame) {
        when (frame) {
            is WorkerFrame.WorkerHeartbeat -> onWorkerRuntimeHeartbeat(node.id, frame)
            is WorkerFrame.WorkerRuntimeProgress,
            is WorkerFrame.WorkerRuntimeReady,
            is WorkerFrame.WorkerRuntimeFailed -> handleWorkerRuntimeFrame(node, frame)

            is WorkerFrame.WorkerJobAccepted -> {
                val jobId = frame.jobId.toJobIdOrNull() ?: return
                val ctx = activeJobs[frame.jobId]
                if (ctx == null || ctx.nodeId != node.id || ctx.pendingAckAt == null) {
                    logger.warning("Rejected job_accepted for job ${frame.jobId} from node ${node.nodeName} (${node.id})")
                    val summary = jobs.findSummaryById(jobId)
                    if (summary == null || summary.state.isTerminal() || summary.workerNodeId != node.id) {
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
                            "\n========== Attempt #${ctx.attempt} · worker=${node.nodeName} (slot #${frame.slotIndex + 1}) ==========\n",
                        )
                    }
                }
                val initialSteps = progressTracker.onAttemptRunning(frame.jobId, ctx.kind, ctx.attempt)
                val marked = jobs.markRunning(
                    id = jobId,
                    workerNodeId = node.id,
                    slotIndex = frame.slotIndex,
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
                val ctx = activeJobs[frame.jobId]
                if (ctx == null || ctx.nodeId != node.id || ctx.pendingAckAt == null) {
                    logger.warning("Rejected job_rejected for job ${frame.jobId} from non-owner ${node.nodeName}")
                    return
                }
                if (!activeJobs.remove(frame.jobId, ctx)) return
                buildArtifactStore.discardStagedArtifacts(frame.jobId)
                workerRegistry.markJobFinished(node.id, frame.jobId)
                jobs.requeue(jobId, frame.reason)
                snapshotService.notifyJobsChanged()
                wake()
            }

            is WorkerFrame.WorkerJobProgress -> {
                val chunk = if (frame.logChunk.length > 262_144) frame.logChunk.take(262_144) else frame.logChunk
                val jobId = frame.jobId.toJobIdOrNull() ?: return
                val ownerInMem = workerRegistry.getJobNodeId(frame.jobId)
                var cachedSummary: JobSummary? = null
                val authorized = if (ownerInMem != null) {
                    ownerInMem == node.id
                } else {
                    cachedSummary = jobs.findSummaryById(jobId, includeLog = false)
                    cachedSummary != null && !cachedSummary.state.isTerminal() && cachedSummary.workerNodeId == node.id
                }
                if (!authorized) return
                if (chunk.isNotEmpty()) {
                    jobLogStore.appendLog(jobId, chunk)
                }
                val ctx = activeJobs[frame.jobId]?.takeIf { it.nodeId == node.id } ?: run {
                    val summary = cachedSummary ?: jobs.findSummaryById(jobId, includeLog = false)
                    summary?.let {
                        activeJobs.computeIfAbsent(frame.jobId) {
                            DispatchedJobContext(nodeId = node.id, kind = summary.kind, attempt = summary.attempt)
                        }
                    }
                }
                val liveSteps = if (chunk.isNotEmpty() || frame.stepUpdates.isNotEmpty()) {
                    ctx?.let {
                        progressTracker.onProgress(frame.jobId, it.kind, it.attempt, frame.phase, chunk, frame.stepUpdates)
                    }
                } else {
                    null
                }
                val nowMs = System.currentTimeMillis()
                if (ctx != null) {
                    val stepsForEvent = liveSteps ?: progressTracker.getLiveSteps(frame.jobId, ctx.attempt).orEmpty()
                    val stepSig = stepProgressSignature(stepsForEvent)
                    val phaseChanged = ctx.lastProgressPhase != frame.phase
                    val stepsChanged = stepSig != ctx.lastProgressStepSig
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
                }
                if (ctx == null || ctx.lastFlushPhase != frame.phase || (nowMs - ctx.lastFlushMs) >= 5_000L) {
                    ctx?.lastFlushPhase = frame.phase
                    ctx?.lastFlushMs = nowMs
                    jobs.updateProgress(jobId, frame.phase, jobLogStore.readLogTail(jobId), liveSteps)
                }
            }

            is WorkerFrame.WorkerJobResult -> {
                val jobId = frame.jobId.toJobIdOrNull() ?: return
                val job = jobs.findSummaryById(jobId, includeLog = false)
                if (job == null || job.state.isTerminal() || job.workerNodeId != node.id || job.attempt != frame.attempt) {
                    logger.warning(
                        "Rejected unauthorized/stale job result for ${frame.jobId} (attempt=${frame.attempt}, expected=${job?.attempt}) from ${node.nodeName}"
                    )
                    wake()
                    return
                }
                clearJobInMemoryAuth(frame.jobId, node.id)
                workerRegistry.markJobFinished(node.id, frame.jobId)
                jobService.handleWorkerResult(job, node, frame)
                wake()
            }

            is WorkerFrame.WorkerCancelAck -> {
                val ownsPending = activeJobs[frame.jobId]?.let { it.nodeId == node.id && it.pendingAckAt != null } == true
                val ownsInFlight = workerRegistry.getLive(node.id)?.trackedJobs?.containsKey(frame.jobId) == true
                if (!ownsPending && !ownsInFlight) return
                clearJobInMemoryAuth(frame.jobId, node.id)
                buildArtifactStore.discardStagedArtifacts(frame.jobId)
                workerRegistry.markJobFinished(node.id, frame.jobId)
                wake()
            }

            else -> Unit
        }
    }
}
