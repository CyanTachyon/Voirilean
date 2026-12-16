package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.jobs.CardSplitService
import dev.voirilyn.voirilean.jobs.JobService
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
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
    private val snapshotService: PanelSnapshotService,
    private val buildArtifactStore: BuildArtifactStore,
) {
    companion object {
        data class WorkerLoadSnapshot @JvmOverloads constructor(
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
        @JvmStatic
        fun pickLeastLoadedWorkerId(candidates: Collection<WorkerLoadSnapshot>): String? =
            candidates
                .filter { it.freeSlots > 0 }
                .minWithOrNull(
                    compareBy<WorkerLoadSnapshot> { it.slotLoadRatio }
                        .thenByDescending { it.freeSlots }
                        .thenBy { it.lastAssignedAtMs }
                        .thenBy { it.id }
                )?.id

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

    private data class PendingAck(
        val nodeId: WorkerNodeId,
        val dispatchedAt: Instant = Clock.System.now(),
    )

    private val pendingAckByJob = ConcurrentHashMap<String, PendingAck>()
    private val activeJobBlobs = ConcurrentHashMap<String, Pair<WorkerNodeId, Set<String>>>()
    private val lastProgressFlushByJob = ConcurrentHashMap<String, Pair<JobPhase, Long>>()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private var loopJob: Job? = null
    private var lastZombieCheckMs: Long = 0L

    init {
        workerRegistry.registerCancelListener { nodeId, jobId ->
            var removed = false
            pendingAckByJob.computeIfPresent(jobId) { _, pending ->
                if (pending.nodeId == nodeId) {
                    removed = true
                    null
                } else {
                    pending
                }
            }
            activeJobBlobs.computeIfPresent(jobId) { _, entry ->
                if (entry.first == nodeId) {
                    removed = true
                    null
                } else {
                    entry
                }
            }
            if (removed) {
                lastProgressFlushByJob.remove(jobId)
            }
        }
    }

    fun wake() {
        wakeSignal.trySend(Unit)
    }

    /** Authorizes HTTP Blob Pull (`GET /api/worker/jobs/{jobId}/blobs/{sha256}`) strictly to the assigned worker and manifest hashes. */
    fun isBlobAllowedForWorker(jobId: String, nodeId: WorkerNodeId, sha256: String): Boolean {
        val (owner, shas) = activeJobBlobs[jobId] ?: return false
        return owner == nodeId && sha256.lowercase() in shas
    }

    private suspend fun resolveActiveJobProjectForWorker(nodeId: WorkerNodeId, jobId: String): ProjectId? {
        val jid = jobId.toJobIdOrNull() ?: return null
        val summary = jobs.findSummaryById(jid, includeLog = false) ?: return null
        if (summary.state.isTerminal() || summary.workerNodeId != nodeId) return null
        return summary.projectId
    }

    suspend fun getAuthorizedArtifactManifest(nodeId: WorkerNodeId, jobId: String): VerifiedArtifactManifestDto? {
        val projectId = resolveActiveJobProjectForWorker(nodeId, jobId) ?: return null
        return buildArtifactStore.getActiveManifest(projectId)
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
        val distinctShas = sha256s.map { it.lowercase() }.distinct()
        for (sha in distinctShas) {
            if (!BuildArtifactLayout.isHexSha256(sha)) {
                logger.warning("Rejected artifact blob batch for job $jobId from node ${nodeId.value}: invalid sha256 '$sha'")
                return null
            }
            if (!buildArtifactStore.isBlobReferencedByProject(projectId, sha)) {
                logger.warning("Rejected artifact blob batch for job $jobId from node ${nodeId.value}: blob ${sha.take(12)} not referenced by project ${projectId.value}")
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

    suspend fun uploadAuthorizedArtifactBlobPairs(
        nodeId: WorkerNodeId,
        jobId: String,
        blobs: List<Pair<String, ByteArray>>,
    ): Result<Int> = runCatching {
        require(jobConfig.artifactCacheMaxBytes > 0L) { "Central artifact cache is disabled" }
        val live = workerRegistry.getLive(nodeId) ?: error("Worker is offline")
        require(live.allowAcceptance) { "Worker is not authorized to upload verified build artifacts" }
        val jid = jobId.toJobIdOrNull() ?: error("Invalid jobId")
        val summary = jobs.findSummaryById(jid, includeLog = false) ?: error("Job not found")
        require(!summary.state.isTerminal() && summary.workerNodeId == nodeId && summary.kind == JobKind.ACCEPTANCE) {
            "Unauthorized job state or kind for verified artifact upload"
        }
        buildArtifactStore.putVerifiedBlobs(blobs)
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
        require(jobConfig.artifactCacheMaxBytes > 0L) { "Central artifact cache is disabled" }
        val live = workerRegistry.getLive(nodeId) ?: error("Worker is offline")
        require(live.allowAcceptance) { "Worker is not authorized to stage verified build artifacts" }
        val jid = jobId.toJobIdOrNull() ?: error("Invalid jobId")
        val job = jobs.findById(jid) ?: error("Job not found")
        require(
            !job.state.isTerminal() &&
                job.workerNodeId == nodeId &&
                job.kind == JobKind.ACCEPTANCE &&
                job.attempt == req.attempt
        ) {
            "Unauthorized job state, kind, or attempt for staging verified artifacts"
        }
        val project = projects.findById(job.projectId) ?: error("Project not found")
        val expectedPortableKey = BuildArtifactLayout.portableCompatibilityKey(job.manifestFiles, project.runtimeEnvHash)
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
            live.preparingEnvs.remove(spec.runtimeEnvHash)
            live.preparingMarkedAtMs.remove(spec.runtimeEnvHash)
        }
    }

    suspend fun provisionNode(
        nodeId: WorkerNodeId,
        targetProjectId: ProjectId? = null,
        force: Boolean = false,
    ) {
        if (!force && !runtimeConfig.autoProvision) return
        val live = workerRegistry.getLive(nodeId) ?: return
        if (!force && !live.enabled) return
        if (!force) {
            val diskFree = live.lastMetrics?.diskFreeBytes
            if (diskFree != null && diskFree < runtimeConfig.minFreeDiskBytesForProvision) {
                logger.warning("Skipping auto-provision on ${live.record.nodeName}: low disk ($diskFree bytes)")
                return
            }
        }
        val specs = if (targetProjectId != null) {
            listOfNotNull(runCatching { sourceStore.buildRuntimeSourceSpec(targetProjectId) }.getOrNull())
        } else {
            collectActiveRuntimeSpecs()
        }
        for (spec in specs) {
            if (spec.runtimeEnvHash in live.readyEnvs || spec.runtimeEnvHash in live.preparingEnvs) continue
            if (!force && live.failedEnvs.containsKey(spec.runtimeEnvHash)) continue
            logger.info("Dispatching CentralPrepareRuntime to ${live.record.nodeName} for env=${spec.runtimeEnvHash.take(12)} (${spec.leanToolchain}, force=$force)")
            dispatchPrepareRuntime(live, spec, force)
        }
    }

    suspend fun broadcastSpec(spec: RuntimeSourceSpec) {
        if (!runtimeConfig.autoProvision) return
        for (live in workerRegistry.listLive()) {
            if (!live.enabled) continue
            val diskFree = live.lastMetrics?.diskFreeBytes
            if (diskFree != null && diskFree < runtimeConfig.minFreeDiskBytesForProvision) continue
            if (spec.runtimeEnvHash in live.readyEnvs || spec.runtimeEnvHash in live.preparingEnvs) continue
            if (live.failedEnvs.containsKey(spec.runtimeEnvHash)) continue
            dispatchPrepareRuntime(live, spec, force = false)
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
            jobs.requeue(job.id, "Central server restarted during execution")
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

    private suspend fun reconcileWorkerInFlightJobs(
        nodeId: WorkerNodeId,
        keepRunningJobIds: Set<String>,
        reason: String,
    ) {
        pendingAckByJob.entries.removeIf { (jid, p) -> p.nodeId == nodeId && jid !in keepRunningJobIds }
        val removedJobs = activeJobBlobs.entries
            .filter { (jid, v) -> v.first == nodeId && jid !in keepRunningJobIds }
            .map { it.key }
        for (jid in removedJobs) {
            activeJobBlobs.remove(jid)
            lastProgressFlushByJob.remove(jid)
            buildArtifactStore.discardStagedArtifacts(jid)
        }
        var changed = false
        for (job in jobs.listInFlightSummariesByWorker(nodeId)) {
            if (job.id.value in keepRunningJobIds) continue
            lastProgressFlushByJob.remove(job.id.value)
            buildArtifactStore.discardStagedArtifacts(job.id)
            val (jobChanged, projectChanged) = SqlDatabase.tx {
                projects.lockForUpdate(job.projectId)
                val fresh = jobs.lockForUpdate(job.id) ?: return@tx (false to false)
                if (fresh.state.isTerminal() || fresh.workerNodeId != nodeId || fresh.attempt != job.attempt) {
                    return@tx (false to false)
                }
                if (fresh.attempt - fresh.rebaseAttempt <= jobConfig.maxDiagnosticRetries) {
                    jobs.requeue(fresh.id, reason) to false
                } else {
                    jobService.terminateActiveJobInTx(job = job, reason = reason)
                }
            }
            if (jobChanged) changed = true
            if (projectChanged) snapshotService.notifyChanged(job.projectId)
        }
        if (changed) snapshotService.notifyJobsChanged()
    }

    fun start(scope: CoroutineScope) {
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
            if (summary.kind == JobKind.ACCEPTANCE && summary.projectId in inFlightAcceptanceProjects) {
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
                when (val claim = jobService.prepareAndClaimAcceptanceForDispatch(summary.id, worker.record.id)) {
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
                if (!jobs.markDispatching(found.id, worker.record.id)) continue
                found
            }
            val maintPayload = if (!job.kind.isTypecheck() && !job.payloadJson.isNullOrBlank()) {
                runCatching { dataJson.decodeFromString<PendingMaintenancePayload>(job.payloadJson) }.getOrNull()
            } else null
            val stagedTargets = maintPayload?.stagedTargets.orEmpty()
            val stagedStubs = maintPayload?.stagedStubs.orEmpty()
            val allowedShas = (job.manifestFiles.values + stagedTargets.values + stagedStubs.values)
                .mapTo(hashSetOf()) { it.sha256.lowercase() }
            activeJobBlobs[job.id.value] = worker.record.id to allowedShas
            pendingAckByJob[job.id.value] = PendingAck(worker.record.id)
            workerRegistry.markJobDispatched(worker.record.id, job.id.value)

            val maxSec = when {
                job.kind.isFormalAcceptance() -> jobConfig.acceptanceTimeoutSeconds
                job.kind.isTypecheck() -> jobConfig.splitTypecheckTimeoutSeconds
                else -> jobConfig.diagnosticTimeoutSeconds
            }
            val allowSorry = if (job.kind.isTypecheck()) {
                val stubSpecs = cardSplitService.stubPathsForJob(job).filter { it.startsWith("src/Specs/") }
                (job.manifestFiles.keys.filter { it.startsWith("src/Impl/") } + stubSpecs).distinct()
            } else {
                emptyList()
            }

            val jobPortableKey = BuildArtifactLayout.portableCompatibilityKey(job.manifestFiles, project.runtimeEnvHash)
            val remoteArtifactCompat = buildArtifactStore.activePortableCompatKey(project.id)
                ?.takeIf { it == jobPortableKey }

            val sent = workerRegistry.sendFrame(
                worker.record.id,
                WorkerFrame.CentralJobAssign(
                    jobId = job.id.value,
                    attempt = job.attempt,
                    kind = job.kind,
                    projectId = project.id,
                    targetPaths = job.targetPaths,
                    allowSorryPaths = allowSorry,
                    runtimeEnvHash = project.runtimeEnvHash,
                    forbiddenTokens = jobConfig.forbiddenTokens,
                    maxSeconds = maxSec,
                    manifest = job.manifestFiles,
                    stagedTargets = stagedTargets,
                    stagedStubs = stagedStubs,
                    artifactCacheCompatibilityKey = remoteArtifactCompat,
                )
            )
            if (!sent) {
                pendingAckByJob.remove(job.id.value)
                activeJobBlobs.remove(job.id.value)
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
        for ((jid, pending) in pendingAckByJob.entries.toList()) {
            if (now - pending.dispatchedAt > ackTimeout && pendingAckByJob.remove(jid, pending)) {
                activeJobBlobs.computeIfPresent(jid) { _, entry -> if (entry.first == pending.nodeId) null else entry }
                buildArtifactStore.discardStagedArtifacts(jid)
                workerRegistry.markJobFinished(pending.nodeId, jid)
                val job = jobs.findSummaryById(JobId(jid))
                if (job != null && job.state == JobState.DISPATCHING && job.workerNodeId == pending.nodeId) {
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
            val hardTimeoutSec = when {
                job.kind.isFormalAcceptance() -> jobConfig.acceptanceTimeoutSeconds
                job.kind.isTypecheck() -> jobConfig.splitTypecheckTimeoutSeconds
                else -> jobConfig.diagnosticTimeoutSeconds
            } + 120L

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
                    pendingAckByJob[job.id.value]?.nodeId != wid &&
                    !live.trackedJobs.containsKey(job.id.value) &&
                    elapsedSec >= 45L -> {
                    "Dispatching job orphaned without pending acknowledgement"
                }
                else -> null
            } ?: continue

            val (jobChanged, projectChanged) = SqlDatabase.tx {
                projects.lockForUpdate(job.projectId)
                val fresh = jobs.lockForUpdate(job.id) ?: return@tx (false to false)
                if (fresh.state.isTerminal() || fresh.workerNodeId != wid || fresh.attempt != job.attempt) {
                    return@tx (false to false)
                }
                if (fresh.attempt - fresh.rebaseAttempt <= jobConfig.maxDiagnosticRetries) {
                    jobs.requeue(fresh.id, zombieReason) to false
                } else {
                    jobService.terminateActiveJobInTx(job = job, reason = zombieReason)
                }
            }
            if (jobChanged) {
                logger.warning("Reconciling zombie job ${job.id.value} (state=${job.state}, worker=${wid.value}, attempt=${job.attempt}): $zombieReason")
                pendingAckByJob.computeIfPresent(job.id.value) { _, p -> if (p.nodeId == wid) null else p }
                activeJobBlobs.computeIfPresent(job.id.value) { _, entry -> if (entry.first == wid) null else entry }
                lastProgressFlushByJob.remove(job.id.value)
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
                val pending = pendingAckByJob[frame.jobId]
                if (pending == null || pending.nodeId != node.id) {
                    logger.warning("Rejected job_accepted for job ${frame.jobId} from node ${node.nodeName} (${node.id})")
                    val summary = jobs.findSummaryById(jobId)
                    if (summary == null || summary.state.isTerminal() || summary.workerNodeId != node.id) {
                        workerRegistry.cancelJob(node.id, frame.jobId)
                    }
                    return
                }
                if (!pendingAckByJob.remove(frame.jobId, pending)) return
                val marked = jobs.markRunning(jobId, node.id, frame.slotIndex)
                if (!marked) {
                    logger.warning("Job ${frame.jobId} is no longer dispatching on accept from ${node.nodeName}; cancelling")
                    workerRegistry.cancelJob(node.id, frame.jobId)
                    return
                }
                workerRegistry.markJobAccepted(node.id, frame.jobId)
                snapshotService.notifyJobsChanged()
            }

            is WorkerFrame.WorkerJobRejected -> {
                val jobId = frame.jobId.toJobIdOrNull() ?: return
                val pending = pendingAckByJob[frame.jobId]
                if (pending == null || pending.nodeId != node.id) {
                    logger.warning("Rejected job_rejected for job ${frame.jobId} from non-owner ${node.nodeName}")
                    return
                }
                if (!pendingAckByJob.remove(frame.jobId, pending)) return
                activeJobBlobs.remove(frame.jobId)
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
                val authorized = if (ownerInMem != null) {
                    ownerInMem == node.id
                } else {
                    val summary = jobs.findSummaryById(jobId)
                    summary != null && !summary.state.isTerminal() && summary.workerNodeId == node.id
                }
                if (!authorized) return
                jobLogStore.appendLog(jobId, chunk)
                val nowMs = System.currentTimeMillis()
                val prev = lastProgressFlushByJob[frame.jobId]
                if (prev == null || prev.first != frame.phase || (nowMs - prev.second) >= 5_000L) {
                    lastProgressFlushByJob[frame.jobId] = frame.phase to nowMs
                    jobs.updateProgress(jobId, frame.phase, jobLogStore.readLogTail(jobId))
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
                pendingAckByJob.computeIfPresent(frame.jobId) { _, pending -> if (pending.nodeId == node.id) null else pending }
                activeJobBlobs.computeIfPresent(frame.jobId) { _, entry -> if (entry.first == node.id) null else entry }
                workerRegistry.markJobFinished(node.id, frame.jobId)
                lastProgressFlushByJob.remove(frame.jobId)
                jobService.handleWorkerResult(job, node, frame)
                wake()
            }

            is WorkerFrame.WorkerCancelAck -> {
                val ownsPending = pendingAckByJob[frame.jobId]?.nodeId == node.id
                val ownsInFlight = workerRegistry.getLive(node.id)?.trackedJobs?.containsKey(frame.jobId) == true
                if (!ownsPending && !ownsInFlight) return
                if (ownsPending) pendingAckByJob.remove(frame.jobId)
                if (activeJobBlobs[frame.jobId]?.first == node.id) activeJobBlobs.remove(frame.jobId)
                lastProgressFlushByJob.remove(frame.jobId)
                buildArtifactStore.discardStagedArtifacts(frame.jobId)
                workerRegistry.markJobFinished(node.id, frame.jobId)
                wake()
            }

            else -> Unit
        }
    }
}
