package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.jobs.AcceptanceService
import dev.voirilyn.voirilean.jobs.CardSplitService
import dev.voirilyn.voirilean.jobs.DiagnosticService
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

class JobDispatcher(
    private val projects: Projects,
    private val diagnostics: Diagnostics,
    private val acceptances: Acceptances,
    private val sessions: Sessions,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val runtimeProvisionManager: RuntimeProvisionManager,
    private val sourceStore: SourceStore,
    private val diagnosticService: DiagnosticService,
    private val cardSplitService: CardSplitService,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<JobDispatcher>()
    private var acceptanceService: AcceptanceService? = null

    private data class PendingManifest(
        val jobId: String,
        val category: JobCategory,
        val nodeId: WorkerNodeId,
        val manifest: TreeManifest,
        val dispatchedAt: Instant = Clock.System.now(),
    )

    private val pendingByJob = ConcurrentHashMap<String, PendingManifest>()
    private var loopJob: Job? = null
    private var dispatcherScope: CoroutineScope? = null

    fun attachAcceptanceService(service: AcceptanceService) {
        this.acceptanceService = service
    }

    suspend fun recoverOrphanedJobsOnStartup() {
        var recovered = 0
        for (diag in diagnostics.listInFlight()) {
            diagnostics.requeue(diag.id, "Central server restarted during execution")
            recovered++
        }
        for (acc in acceptances.listInFlight()) {
            acceptances.requeueResourceFailure(acc.id, "Central server restarted during execution")
            recovered++
        }
        if (recovered > 0) {
            logger.info("Recovered $recovered orphaned in-flight jobs back to QUEUED on startup")
        }
    }

    suspend fun handleWorkerDisconnected(nodeId: WorkerNodeId, reason: String) {
        pendingByJob.entries.removeIf { (_, p) -> p.nodeId == nodeId }
        for (diag in diagnostics.listInFlightByWorker(nodeId)) {
            if (diag.attempt <= jobConfig.maxDiagnosticRetries) {
                diagnostics.requeue(diag.id, reason)
            } else {
                diagnostics.markFinished(
                    diag.id,
                    DiagnosticState.RESOURCE_FAILED,
                    125,
                    reason,
                    diag.buildSeedUsed,
                    null,
                    diag.logExcerpt,
                )
                if (diag.kind == DiagnosticKind.SPLIT_TYPECHECK) {
                    runCatching { cardSplitService.handleSplitTypecheckResult(diag, false, reason) }
                }
            }
        }
        for (acc in acceptances.listInFlightByWorker(nodeId)) {
            if (acc.attempt <= jobConfig.maxDiagnosticRetries) {
                acceptances.requeueResourceFailure(acc.id, reason)
            } else {
                acceptances.markFinished(
                    acc.id,
                    AcceptanceState.RESOURCE_FAILED,
                    125,
                    reason,
                )
                val sess = sessions.findById(acc.sessionId)
                if (sess != null && sess.state == SessionState.REVIEW) {
                    sessions.updateState(acc.sessionId, SessionState.VALIDATION_FAILED, failureReason = reason)
                    snapshotService.notifyChanged(acc.projectId)
                }
            }
        }
    }

    fun start(scope: CoroutineScope) {
        dispatcherScope = scope
        loopJob?.cancel()
        loopJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { dispatchCycle() }.onFailure {
                    logger.warning("Dispatch cycle error", it)
                }
                runCatching { checkStaleWorkers() }.onFailure {
                    logger.warning("Worker heartbeat check error", it)
                }
                delay(1500)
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

        val projectById = projects.listAll().associateBy { it.id }

        // 1. Acceptance jobs take priority
        for (acc in acceptances.listQueued()) {
            val project = projectById[acc.projectId] ?: continue
            val worker = selectWorker(liveWorkers, project.runtimeLockSha256, forAcceptance = true)
            if (worker == null) {
                // Trigger runtime provision if any enabled worker lacks this lock
                for (candidate in liveWorkers) {
                    if (candidate.enabled && candidate.allowAcceptance && project.runtimeLockSha256 !in candidate.readyLocks) {
                        runtimeProvisionManager.provisionMissingForNode(candidate.record.id)
                    }
                }
                continue
            }
            val manifest = runCatching { sourceStore.loadManifest(acc.manifestPath) }.getOrElse { err ->
                logger.warning("Failed loading acceptance manifest ${acc.manifestPath}: ${err.message}")
                acceptances.markFinished(acc.id, AcceptanceState.FAILED, 1, "Failed loading job manifest: ${err.message}")
                val sess = sessions.findById(acc.sessionId)
                if (sess != null && sess.state == SessionState.REVIEW) {
                    sessions.updateState(acc.sessionId, SessionState.VALIDATION_FAILED, failureReason = "Failed loading job manifest")
                    snapshotService.notifyChanged(acc.projectId)
                }
                continue
            }
            if (!acceptances.markDispatching(acc.id, worker.record.id)) continue
            pendingByJob[acc.id.value] = PendingManifest(acc.id.value, JobCategory.ACCEPTANCE, worker.record.id, manifest)
            workerRegistry.markJobDispatched(worker.record.id, acc.id.value)
            val targetPath = manifest.files.keys.firstOrNull { it == "src/Targets/${acc.cardId.cardCode()}.lean" }
            val sent = workerRegistry.sendFrame(
                worker.record.id,
                WorkerFrame.CentralJobAssign(
                    ts = Clock.System.now(),
                    jobId = acc.id.value,
                    category = JobCategory.ACCEPTANCE,
                    kind = "ACCEPTANCE_FULL",
                    projectId = project.id,
                    targetPath = targetPath,
                    checkTargetOnly = false,
                    allowSorryPaths = project.config.allowSorryPaths,
                    sourceTreeHash = acc.candidateTreeHash,
                    runtimeLockSha256 = project.runtimeLockSha256,
                    leanToolchain = project.leanToolchain,
                    allowedAxioms = jobConfig.allowedAxioms,
                    forbiddenTokens = jobConfig.forbiddenTokens,
                    maxSeconds = jobConfig.acceptanceTimeoutSeconds,
                    manifest = manifest.files,
                )
            )
            if (!sent) {
                pendingByJob.remove(acc.id.value)
                workerRegistry.markJobFinished(worker.record.id, acc.id.value)
                acceptances.requeueResourceFailure(acc.id, "Failed to transmit job assignment over WebSocket")
            }
        }

        // 2. Diagnostic jobs (LEAN / CHECK / SPLIT_TYPECHECK)
        for (diag in diagnostics.listQueued()) {
            val project = projectById[diag.projectId] ?: continue
            val worker = selectWorker(liveWorkers, project.runtimeLockSha256, forAcceptance = false)
            if (worker == null) {
                for (candidate in liveWorkers) {
                    if (candidate.enabled && candidate.allowDiagnostic && project.runtimeLockSha256 !in candidate.readyLocks) {
                        runtimeProvisionManager.provisionMissingForNode(candidate.record.id)
                    }
                }
                continue
            }
            val manifest = runCatching { sourceStore.loadManifest(diag.manifestPath) }.getOrElse { err ->
                logger.warning("Failed loading diagnostic manifest ${diag.manifestPath}: ${err.message}")
                diagnostics.markFinished(diag.id, DiagnosticState.FAILED, 1, "Failed loading job manifest: ${err.message}", false, null, diag.logExcerpt)
                if (diag.kind == DiagnosticKind.SPLIT_TYPECHECK) {
                    runCatching { cardSplitService.handleSplitTypecheckResult(diag, false, "Failed loading job manifest") }
                }
                continue
            }
            if (!diagnostics.markDispatching(diag.id, worker.record.id)) continue
            pendingByJob[diag.id.value] = PendingManifest(diag.id.value, JobCategory.DIAGNOSTIC, worker.record.id, manifest)
            workerRegistry.markJobDispatched(worker.record.id, diag.id.value)
            val maxSec = if (diag.kind == DiagnosticKind.SPLIT_TYPECHECK) {
                jobConfig.splitTypecheckTimeoutSeconds
            } else {
                jobConfig.diagnosticTimeoutSeconds
            }
            val allowSorry = if (diag.kind == DiagnosticKind.SPLIT_TYPECHECK) {
                val stubSpecs = diag.splitId?.let { cardSplitService.stubPathsForSplit(diag.projectId, it) }
                    ?.filter { it.startsWith("src/Specs/") }
                    .orEmpty()
                (manifest.files.keys.filter { it.startsWith("src/Impl/") } + stubSpecs).distinct()
            } else {
                project.config.allowSorryPaths
            }
            val sent = workerRegistry.sendFrame(
                worker.record.id,
                WorkerFrame.CentralJobAssign(
                    ts = Clock.System.now(),
                    jobId = diag.id.value,
                    category = JobCategory.DIAGNOSTIC,
                    kind = diag.kind.name,
                    projectId = project.id,
                    targetPath = diag.targetPath,
                    checkTargetOnly = diag.kind == DiagnosticKind.SPLIT_TYPECHECK,
                    allowSorryPaths = allowSorry,
                    sourceTreeHash = diag.sourceTreeHash,
                    runtimeLockSha256 = project.runtimeLockSha256,
                    leanToolchain = project.leanToolchain,
                    allowedAxioms = jobConfig.allowedAxioms,
                    forbiddenTokens = jobConfig.forbiddenTokens,
                    maxSeconds = maxSec,
                    manifest = manifest.files,
                )
            )
            if (!sent) {
                pendingByJob.remove(diag.id.value)
                workerRegistry.markJobFinished(worker.record.id, diag.id.value)
                diagnostics.requeue(diag.id, "Failed to transmit job assignment over WebSocket")
            }
        }
    }

    private fun selectWorker(
        liveWorkers: List<WorkerRegistry.LiveWorker>,
        runtimeLockSha256: String,
        forAcceptance: Boolean,
    ): WorkerRegistry.LiveWorker? {
        val eligible = liveWorkers.filter {
            it.enabled &&
                it.hasReadyLock(runtimeLockSha256) &&
                it.freeSlotsCount > 0 &&
                if (forAcceptance) it.allowAcceptance else it.allowDiagnostic
        }
        if (eligible.isEmpty()) return null
        if (!forAcceptance) {
            val central = eligible.firstOrNull { it.isBuiltinCentral }
            if (central != null && central.preferRemoteForDiagnostic) {
                val remoteBest = eligible.filterNot { it.isBuiltinCentral }.maxByOrNull { it.freeSlotsCount }
                if (remoteBest != null) return remoteBest
            }
        }
        return eligible.maxByOrNull { it.freeSlotsCount }
    }

    private suspend fun checkStaleWorkers() {
        val now = Clock.System.now()
        val timeout = jobConfig.workerHeartbeatTimeoutSeconds.seconds
        for (live in workerRegistry.listLive()) {
            if (live.isBuiltinCentral) continue
            if (now - live.lastHeartbeatAt > timeout) {
                logger.warning("Worker ${live.record.nodeName} heartbeat timed out")
                workerRegistry.unregister(live.record.id, live.session)
                handleWorkerDisconnected(live.record.id, "Worker heartbeat timeout")
            }
        }
        // Requeue any DISPATCHING job that was never acknowledged within 30s
        val ackTimeout = 30.seconds
        for ((jid, pending) in pendingByJob.entries.toList()) {
            if (now - pending.dispatchedAt > ackTimeout && pendingByJob.remove(jid, pending)) {
                workerRegistry.markJobFinished(pending.nodeId, jid)
                when (pending.category) {
                    JobCategory.DIAGNOSTIC -> {
                        val diag = diagnostics.findById(DiagnosticId(jid))
                        if (diag != null && diag.state == DiagnosticState.DISPATCHING) {
                            diagnostics.requeue(diag.id, "Dispatch acknowledgment timeout")
                        }
                    }
                    JobCategory.ACCEPTANCE -> {
                        val acc = acceptances.findById(AcceptanceId(jid))
                        if (acc != null && acc.state == AcceptanceState.DISPATCHING) {
                            acceptances.requeueResourceFailure(acc.id, "Dispatch acknowledgment timeout")
                        }
                    }
                }
            }
        }
    }

    suspend fun onWorkerFrame(node: WorkerNodeRecord, frame: WorkerFrame) {
        when (frame) {
            is WorkerFrame.WorkerRuntimeProgress,
            is WorkerFrame.WorkerRuntimeReady,
            is WorkerFrame.WorkerRuntimeFailed -> {
                runtimeProvisionManager.handleWorkerRuntimeFrame(node, frame)
            }

            is WorkerFrame.WorkerJobAccepted -> {
                val pending = pendingByJob[frame.jobId]
                if (pending == null || pending.nodeId != node.id) {
                    logger.warning("Rejected job_accepted for job ${frame.jobId} from node ${node.nodeName} (${node.id})")
                    return
                }
                if (!pendingByJob.remove(frame.jobId, pending)) return
                workerRegistry.markJobAccepted(node.id, frame.jobId, frame.slotIndex)
                when (pending.category) {
                    JobCategory.DIAGNOSTIC -> diagnostics.markRunning(DiagnosticId(frame.jobId), node.id, frame.slotIndex)
                    JobCategory.ACCEPTANCE -> acceptances.markRunning(AcceptanceId(frame.jobId), node.id, frame.slotIndex)
                }
                val allowedShas = pending.manifest.files.values.map { it.sha256 }.toSet()
                val requested = frame.missingBlobs.distinct()
                val sendBlobs: suspend () -> Unit = {
                    val chunkSize = jobConfig.blobChunkBytes.coerceIn(4096, 4 * 1024 * 1024)
                    var sentCount = 0
                    var transferOk = true
                    for (sha in requested) {
                        if (sha !in allowedShas) {
                            logger.warning("Blocked unauthorized blob request $sha for job ${frame.jobId} from ${node.nodeName}")
                            continue
                        }
                        val bytes = runCatching { sourceStore.readObjectBytes(sha) }.getOrNull() ?: continue
                        val shaBytes = runCatching { FileUtils.fromHex(sha) }.getOrNull() ?: continue
                        val total = bytes.size.toLong()
                        var offset = 0
                        if (total == 0L) {
                            val bin = BlobBinaryCodec.encode(shaBytes, 0L, 0L, ByteArray(0), 0)
                            if (!workerRegistry.sendBinary(node.id, bin)) {
                                transferOk = false
                                break
                            }
                        } else {
                            while (offset < bytes.size) {
                                val len = minOf(chunkSize, bytes.size - offset)
                                val slice = bytes.copyOfRange(offset, offset + len)
                                val bin = BlobBinaryCodec.encode(shaBytes, total, offset.toLong(), slice, len)
                                if (!workerRegistry.sendBinary(node.id, bin)) {
                                    transferOk = false
                                    break
                                }
                                offset += len
                            }
                            if (!transferOk) break
                        }
                        sentCount++
                    }
                    if (transferOk) {
                        workerRegistry.sendFrame(
                            node.id,
                            WorkerFrame.CentralBlobsComplete(
                                ts = Clock.System.now(),
                                jobId = frame.jobId,
                                sentCount = sentCount,
                            )
                        )
                    } else {
                        logger.warning("Blob transfer failed for job ${frame.jobId} to ${node.nodeName}")
                    }
                }
                val bgScope = dispatcherScope
                if (requested.isNotEmpty() && bgScope != null) {
                    bgScope.launch(Dispatchers.IO) { runCatching { sendBlobs() } }
                } else {
                    sendBlobs()
                }
            }

            is WorkerFrame.WorkerJobRejected -> {
                val pending = pendingByJob[frame.jobId]
                if (pending == null || pending.nodeId != node.id) {
                    logger.warning("Rejected job_rejected for job ${frame.jobId} from non-owner ${node.nodeName}")
                    return
                }
                if (!pendingByJob.remove(frame.jobId, pending)) return
                workerRegistry.markJobFinished(node.id, frame.jobId)
                if (pending.category == JobCategory.DIAGNOSTIC) {
                    diagnostics.requeue(DiagnosticId(frame.jobId), frame.reason)
                } else {
                    acceptances.requeueResourceFailure(AcceptanceId(frame.jobId), frame.reason)
                }
            }

            is WorkerFrame.WorkerJobProgress -> {
                val chunk = if (frame.logChunk.length > 262_144) frame.logChunk.take(262_144) else frame.logChunk
                val diag = diagnostics.findById(DiagnosticId(frame.jobId))
                if (diag != null) {
                    if (diag.state.isTerminal() || diag.workerNodeId != node.id) return
                    diagnosticService.appendLog(diag.logPath, chunk)
                    val excerpt = diagnosticService.readLogTail(diag.logPath)
                    diagnostics.updateProgress(diag.id, frame.phase, excerpt)
                    return
                }
                val acc = acceptances.findById(AcceptanceId(frame.jobId))
                if (acc != null) {
                    if (acc.state.isTerminal() || acc.workerNodeId != node.id) return
                    acceptanceService?.appendLog(acc.logPath, chunk)
                    val excerpt = acceptanceService?.readLogTail(acc.logPath) ?: ""
                    acceptances.updateProgress(acc.id, frame.phase, excerpt)
                }
            }

            is WorkerFrame.WorkerJobResult -> {
                when (frame.category) {
                    JobCategory.DIAGNOSTIC -> {
                        val diag = diagnostics.findById(DiagnosticId(frame.jobId))
                        if (diag == null || diag.state.isTerminal() || diag.workerNodeId != node.id) {
                            logger.warning("Rejected unauthorized diagnostic result for ${frame.jobId} from ${node.nodeName}")
                            return
                        }
                        pendingByJob.remove(frame.jobId)
                        workerRegistry.markJobFinished(node.id, frame.jobId)
                        diagnosticService.handleWorkerResult(diag.id, node, frame)
                    }
                    JobCategory.ACCEPTANCE -> {
                        val acc = acceptances.findById(AcceptanceId(frame.jobId))
                        if (acc == null || acc.state.isTerminal() || acc.workerNodeId != node.id) {
                            logger.warning("Rejected unauthorized acceptance result for ${frame.jobId} from ${node.nodeName}")
                            return
                        }
                        pendingByJob.remove(frame.jobId)
                        workerRegistry.markJobFinished(node.id, frame.jobId)
                        acceptanceService?.handleWorkerResult(acc.id, node, frame)
                    }
                }
            }

            is WorkerFrame.WorkerCancelAck -> {
                val ownsPending = pendingByJob[frame.jobId]?.nodeId == node.id
                val ownsInFlight = workerRegistry.getLive(node.id)?.inFlightJobs?.contains(frame.jobId) == true
                if (!ownsPending && !ownsInFlight) return
                if (ownsPending) pendingByJob.remove(frame.jobId)
                workerRegistry.markJobFinished(node.id, frame.jobId)
            }

            else -> Unit
        }
    }
}
