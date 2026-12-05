package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.jobs.CardSplitService
import dev.voirilyn.voirilean.jobs.JobService
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

class JobDispatcher(
    private val projects: Projects,
    private val jobs: Jobs,
    private val sessions: Sessions,
    private val workerRegistry: WorkerRegistry,
    private val runtimeProvisionManager: RuntimeProvisionManager,
    private val sourceStore: SourceStore,
    private val jobLogStore: JobLogStore,
    private val jobService: JobService,
    private val cardSplitService: CardSplitService,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<JobDispatcher>()

    private data class PendingDispatch(
        val jobId: String,
        val nodeId: WorkerNodeId,
        val manifestFiles: Map<String, FileEntry>,
        val dispatchedAt: Instant = Clock.System.now(),
    )

    private val pendingByJob = ConcurrentHashMap<String, PendingDispatch>()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private var loopJob: Job? = null
    private var dispatcherScope: CoroutineScope? = null

    fun wake() {
        wakeSignal.trySend(Unit)
    }

    suspend fun recoverOrphanedJobsOnStartup() {
        var recovered = 0
        for (job in jobs.listInFlight()) {
            jobs.requeue(job.id, "Central server restarted during execution")
            recovered++
        }
        if (recovered > 0) {
            logger.info("Recovered $recovered orphaned in-flight jobs back to QUEUED on startup")
        }
    }

    suspend fun handleWorkerDisconnected(nodeId: WorkerNodeId, reason: String) {
        pendingByJob.entries.removeIf { (_, p) -> p.nodeId == nodeId }
        var changed = false
        for (job in jobs.listInFlightByWorker(nodeId)) {
            changed = true
            if (job.attempt <= jobConfig.maxDiagnosticRetries) {
                jobs.requeue(job.id, reason)
            } else {
                jobs.markFinished(
                    id = job.id,
                    state = JobState.RESOURCE_FAILED,
                    exitCode = 125,
                    failureReason = reason,
                    buildSeedUsed = job.buildSeedUsed,
                    logExcerpt = job.logExcerpt,
                )
                if (job.kind.isTypecheck()) {
                    runCatching { cardSplitService.applyTypecheckResult(job, false, reason) }
                    snapshotService.notifyChanged(job.projectId)
                } else if (job.kind == JobKind.ACCEPTANCE) {
                    val sess = sessions.findById(job.sessionId)
                    if (sess != null && sess.state == SessionState.REVIEW) {
                        SqlDatabase.tx {
                            sessions.updateState(job.sessionId, SessionState.VALIDATION_FAILED, failureReason = reason)
                            projects.bumpStateVersion(job.projectId)
                        }
                        snapshotService.notifyChanged(job.projectId)
                    }
                }
            }
        }
        if (changed) {
            snapshotService.notifyJobsChanged()
        }
    }

    suspend fun cancelJobDispatch(nodeId: WorkerNodeId, jobId: String, reason: String) {
        pendingByJob.remove(jobId)
        workerRegistry.markJobFinished(nodeId, jobId)
        workerRegistry.sendCancel(nodeId, jobId, reason)
    }

    fun start(scope: CoroutineScope) {
        dispatcherScope = scope
        loopJob?.cancel()
        loopJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { checkStaleWorkers() }.onFailure {
                    logger.warning("Worker heartbeat check error", it)
                }
                runCatching { dispatchCycle() }.onFailure {
                    logger.warning("Dispatch cycle error", it)
                }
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

        val queued = jobs.listQueued()
        if (queued.isEmpty()) return

        val projectById = projects.listAll().associateBy { it.id }
        val provisionedNodesThisCycle = hashSetOf<WorkerNodeId>()

        for (job in queued) {
            val project = projectById[job.projectId] ?: continue
            val forAcceptance = job.kind.isFormalAcceptance()
            val worker = selectWorker(liveWorkers, project.runtimeEnvHash, forAcceptance)
            if (worker == null) {
                for (candidate in liveWorkers) {
                    val roleOk = if (forAcceptance) candidate.allowAcceptance else candidate.allowDiagnostic
                    if (
                        candidate.enabled &&
                        roleOk &&
                        project.runtimeEnvHash !in candidate.readyEnvs &&
                        provisionedNodesThisCycle.add(candidate.record.id)
                    ) {
                        runtimeProvisionManager.provisionMissingForNode(candidate.record.id)
                    }
                }
                continue
            }

            if (!jobs.markDispatching(job.id, worker.record.id)) continue
            pendingByJob[job.id.value] = PendingDispatch(job.id.value, worker.record.id, job.manifestFiles)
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
                project.config.allowSorryPaths
            }

            val sent = workerRegistry.sendFrame(
                worker.record.id,
                WorkerFrame.CentralJobAssign(
                    ts = Clock.System.now(),
                    jobId = job.id.value,
                    attempt = job.attempt,
                    kind = job.kind,
                    projectId = project.id,
                    targetPaths = job.targetPaths,
                    allowSorryPaths = allowSorry,
                    runtimeEnvHash = project.runtimeEnvHash,
                    leanToolchain = project.leanToolchain,
                    forbiddenTokens = jobConfig.forbiddenTokens,
                    maxSeconds = maxSec,
                    manifest = job.manifestFiles,
                )
            )
            if (!sent) {
                pendingByJob.remove(job.id.value)
                workerRegistry.markJobFinished(worker.record.id, job.id.value)
                jobs.requeue(job.id, "Failed to transmit job assignment over WebSocket")
            } else {
                snapshotService.notifyJobsChanged()
            }
        }
    }

    private fun selectWorker(
        liveWorkers: List<WorkerRegistry.LiveWorker>,
        runtimeEnvHash: String,
        forAcceptance: Boolean,
    ): WorkerRegistry.LiveWorker? {
        val now = Clock.System.now()
        val timeout = jobConfig.workerHeartbeatTimeoutSeconds.seconds
        val eligible = liveWorkers.filter {
            it.enabled &&
                (it.isBuiltinCentral || (now - it.lastHeartbeatAt <= timeout)) &&
                it.hasReadyEnv(runtimeEnvHash) &&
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
                snapshotService.notifyWorkersChanged()
            }
        }
        // Requeue any DISPATCHING job that was never acknowledged within 30s
        val ackTimeout = 30.seconds
        for ((jid, pending) in pendingByJob.entries.toList()) {
            if (now - pending.dispatchedAt > ackTimeout && pendingByJob.remove(jid, pending)) {
                workerRegistry.markJobFinished(pending.nodeId, jid)
                val job = jobs.findById(JobId(jid))
                if (job != null && job.state == JobState.DISPATCHING) {
                    jobs.requeue(job.id, "Dispatch acknowledgment timeout")
                    snapshotService.notifyJobsChanged()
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
                if (frame is WorkerFrame.WorkerRuntimeReady) wake()
            }

            is WorkerFrame.WorkerJobAccepted -> {
                val pending = pendingByJob[frame.jobId]
                if (pending == null || pending.nodeId != node.id) {
                    logger.warning("Rejected job_accepted for job ${frame.jobId} from node ${node.nodeName} (${node.id})")
                    return
                }
                if (!pendingByJob.remove(frame.jobId, pending)) return
                val marked = jobs.markRunning(JobId(frame.jobId), node.id, frame.slotIndex)
                if (!marked) {
                    logger.warning("Job ${frame.jobId} is no longer dispatching on accept from ${node.nodeName}; cancelling")
                    workerRegistry.markJobFinished(node.id, frame.jobId)
                    workerRegistry.sendCancel(node.id, frame.jobId, "Job no longer dispatching")
                    return
                }
                workerRegistry.markJobAccepted(node.id, frame.jobId, frame.slotIndex)
                snapshotService.notifyJobsChanged()

                val allowedShas = pending.manifestFiles.values.map { it.sha256 }.toSet()
                val requested = frame.missingBlobs.distinct()
                val sendBlobs: suspend () -> Unit = {
                    val chunkSize = jobConfig.blobChunkBytes.coerceIn(4096, 4 * 1024 * 1024)
                    var sentCount = 0
                    var failReason: String? = null
                    try {
                        for (sha in requested) {
                            if (sha !in allowedShas) {
                                logger.warning("Blocked unauthorized blob request $sha for job ${frame.jobId} from ${node.nodeName}")
                                continue
                            }
                            val bytes = runCatching { sourceStore.readObjectBytes(sha) }.getOrElse { err ->
                                failReason = "Missing blob $sha on central store: ${err.message}"
                                break
                            }
                            val shaBytes = runCatching { FileUtils.fromHex(sha) }.getOrElse { err ->
                                failReason = "Invalid blob sha256 $sha: ${err.message}"
                                break
                            }
                            val total = bytes.size.toLong()
                            var offset = 0
                            if (total == 0L) {
                                val bin = BlobBinaryCodec.encode(shaBytes, 0L, 0L, ByteArray(0), 0)
                                if (!workerRegistry.sendBinary(node.id, bin)) {
                                    failReason = "WebSocket binary send failed for blob $sha"
                                    break
                                }
                            } else {
                                while (offset < bytes.size) {
                                    val len = minOf(chunkSize, bytes.size - offset)
                                    val slice = bytes.copyOfRange(offset, offset + len)
                                    val bin = BlobBinaryCodec.encode(shaBytes, total, offset.toLong(), slice, len)
                                    if (!workerRegistry.sendBinary(node.id, bin)) {
                                        failReason = "WebSocket binary send failed for blob $sha"
                                        break
                                    }
                                    offset += len
                                }
                                if (failReason != null) break
                            }
                            sentCount++
                        }
                        if (failReason == null) {
                            val sentComplete = workerRegistry.sendFrame(
                                node.id,
                                WorkerFrame.CentralBlobsComplete(
                                    ts = Clock.System.now(),
                                    jobId = frame.jobId,
                                )
                            )
                            if (!sentComplete) {
                                failReason = "Failed to send CentralBlobsComplete"
                            }
                        }
                    } catch (t: Throwable) {
                        failReason = "Blob transfer exception: ${t.message}"
                    }
                    val err = failReason
                    if (err != null) {
                        logger.warning("Blob transfer failed for job ${frame.jobId} to ${node.nodeName}: $err")
                        workerRegistry.sendCancel(node.id, frame.jobId, err)
                        workerRegistry.markJobFinished(node.id, frame.jobId)
                        pendingByJob.remove(frame.jobId)
                        jobs.requeue(JobId(frame.jobId), "Blob transfer failed: $err")
                        snapshotService.notifyJobsChanged()
                    }
                }
                val bgScope = dispatcherScope
                if (requested.isNotEmpty() && bgScope != null) {
                    bgScope.launch(Dispatchers.IO) { sendBlobs() }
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
                jobs.requeue(JobId(frame.jobId), frame.reason)
                snapshotService.notifyJobsChanged()
                wake()
            }

            is WorkerFrame.WorkerJobProgress -> {
                val chunk = if (frame.logChunk.length > 262_144) frame.logChunk.take(262_144) else frame.logChunk
                val job = jobs.findSummaryById(JobId(frame.jobId)) ?: return
                if (job.state.isTerminal() || job.workerNodeId != node.id) return
                jobLogStore.appendLog(job.id, chunk)
                val excerpt = jobLogStore.readLogTail(job.id)
                jobs.updateProgress(job.id, frame.phase, excerpt)
            }

            is WorkerFrame.WorkerJobResult -> {
                val job = jobs.findSummaryById(JobId(frame.jobId))
                if (pendingByJob[frame.jobId]?.nodeId == node.id) {
                    pendingByJob.remove(frame.jobId)
                }
                workerRegistry.markJobFinished(node.id, frame.jobId)
                if (job == null || job.state.isTerminal() || job.workerNodeId != node.id) {
                    logger.warning("Rejected unauthorized/stale job result for ${frame.jobId} from ${node.nodeName}")
                    wake()
                    return
                }
                jobService.handleWorkerResult(job.id, node, frame)
                wake()
            }

            is WorkerFrame.WorkerCancelAck -> {
                val ownsPending = pendingByJob[frame.jobId]?.nodeId == node.id
                val ownsInFlight = workerRegistry.getLive(node.id)?.inFlightJobs?.contains(frame.jobId) == true
                if (!ownsPending && !ownsInFlight) return
                if (ownsPending) pendingByJob.remove(frame.jobId)
                workerRegistry.markJobFinished(node.id, frame.jobId)
                wake()
            }

            else -> Unit
        }
    }
}
