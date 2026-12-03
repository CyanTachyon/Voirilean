package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Acceptances
import dev.voirilyn.voirilean.database.Diagnostics
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.jobs.AcceptanceService
import dev.voirilyn.voirilean.jobs.DiagnosticService
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

class JobDispatcher(
    private val diagnostics: Diagnostics,
    private val acceptances: Acceptances,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val diagnosticService: DiagnosticService,
) {
    private val logger = VoirileanLogger.getLogger<JobDispatcher>()
    private var acceptanceService: AcceptanceService? = null

    private data class PendingManifest(
        val jobId: String,
        val category: JobCategory,
        val nodeId: WorkerNodeId,
        val manifest: TreeManifest,
    )

    private val pendingByJob = ConcurrentHashMap<String, PendingManifest>()
    private var loopJob: Job? = null

    fun attachAcceptanceService(service: AcceptanceService) {
        this.acceptanceService = service
    }

    fun start(scope: CoroutineScope) {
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

        // 1. Acceptance jobs take priority
        for (acc in acceptances.listQueued()) {
            val worker = selectWorker(liveWorkers, forAcceptance = true) ?: break
            if (!acceptances.markDispatching(acc.id, worker.record.id)) continue
            val manifest = sourceStore.loadManifest(acc.manifestPath)
            pendingByJob[acc.id.value] = PendingManifest(acc.id.value, JobCategory.ACCEPTANCE, worker.record.id, manifest)
            workerRegistry.markJobDispatched(worker.record.id, acc.id.value)
            val sent = workerRegistry.sendFrame(
                worker.record.id,
                WorkerFrame.CentralJobAssign(
                    ts = Clock.System.now(),
                    jobId = acc.id.value,
                    category = JobCategory.ACCEPTANCE,
                    kind = "ACCEPTANCE_FULL",
                    targetPath = null,
                    sourceTreeHash = manifest.treeHash,
                    runtimeLockSha256 = sourceStore.runtimeLockSha256(),
                    libraries = systemConfig.leanLibraries + systemConfig.testLibraries,
                    axiomAuditModule = systemConfig.axiomAuditModule,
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

        // 2. Diagnostic jobs
        for (diag in diagnostics.listQueued()) {
            val worker = selectWorker(liveWorkers, forAcceptance = false) ?: break
            if (!diagnostics.markDispatching(diag.id, worker.record.id)) continue
            val manifest = sourceStore.loadManifest(diag.manifestPath)
            pendingByJob[diag.id.value] = PendingManifest(diag.id.value, JobCategory.DIAGNOSTIC, worker.record.id, manifest)
            workerRegistry.markJobDispatched(worker.record.id, diag.id.value)
            val sent = workerRegistry.sendFrame(
                worker.record.id,
                WorkerFrame.CentralJobAssign(
                    ts = Clock.System.now(),
                    jobId = diag.id.value,
                    category = JobCategory.DIAGNOSTIC,
                    kind = diag.kind.name,
                    targetPath = diag.targetPath,
                    sourceTreeHash = manifest.treeHash,
                    runtimeLockSha256 = sourceStore.runtimeLockSha256(),
                    libraries = systemConfig.leanLibraries + systemConfig.testLibraries,
                    axiomAuditModule = systemConfig.axiomAuditModule,
                    allowedAxioms = jobConfig.allowedAxioms,
                    forbiddenTokens = jobConfig.forbiddenTokens,
                    maxSeconds = jobConfig.diagnosticTimeoutSeconds,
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

    private fun selectWorker(liveWorkers: List<WorkerRegistry.LiveWorker>, forAcceptance: Boolean): WorkerRegistry.LiveWorker? {
        return liveWorkers
            .filter {
                it.enabled &&
                    it.runtimeMatched &&
                    it.freeSlotsCount > 0 &&
                    if (forAcceptance) it.allowAcceptance else it.allowDiagnostic
            }
            .maxByOrNull { it.freeSlotsCount }
    }

    private suspend fun checkStaleWorkers() {
        val now = Clock.System.now()
        val timeout = jobConfig.workerHeartbeatTimeoutSeconds.seconds
        for (live in workerRegistry.listLive()) {
            if (now - live.lastHeartbeatAt > timeout) {
                logger.warning("Worker ${live.record.nodeName} heartbeat timed out")
                // Requeue any jobs assigned to this node
                for (diag in diagnostics.listActiveAndRecent(200)) {
                    if (!diag.state.isTerminal() && diag.workerNodeId == live.record.id) {
                        if (diag.attempt <= jobConfig.maxDiagnosticRetries) {
                            diagnostics.requeue(diag.id, "Worker heartbeat timeout")
                        } else {
                            diagnostics.markFinished(
                                diag.id,
                                DiagnosticState.RESOURCE_FAILED,
                                125,
                                "Worker lost during execution",
                                diag.buildSeedUsed,
                                null,
                                diag.logExcerpt,
                            )
                        }
                    }
                }
                for (acc in acceptances.listActiveAndRecent(200)) {
                    if (!acc.state.isTerminal() && acc.workerNodeId == live.record.id) {
                        if (acc.attempt <= jobConfig.maxDiagnosticRetries) {
                            acceptances.requeueResourceFailure(acc.id, "Worker heartbeat timeout")
                        } else {
                            acceptances.markFinished(
                                acc.id,
                                AcceptanceState.RESOURCE_FAILED,
                                125,
                                "Worker lost during execution",
                            )
                        }
                    }
                }
            }
        }
    }

    suspend fun onWorkerFrame(node: WorkerNodeRecord, frame: WorkerFrame) {
        when (frame) {
            is WorkerFrame.WorkerJobAccepted -> {
                val pending = pendingByJob.remove(frame.jobId)
                if (pending == null) {
                    logger.warning("Received job_accepted for unknown job ${frame.jobId}")
                    return
                }
                workerRegistry.markJobAccepted(node.id, frame.jobId, frame.slotIndex)
                when (pending.category) {
                    JobCategory.DIAGNOSTIC -> diagnostics.markRunning(DiagnosticId(frame.jobId), node.id, frame.slotIndex)
                    JobCategory.ACCEPTANCE -> acceptances.markRunning(AcceptanceId(frame.jobId), node.id, frame.slotIndex)
                }
                // Stream missing blobs
                val chunkSize = jobConfig.blobChunkBytes.coerceIn(4096, 4 * 1024 * 1024)
                var sentCount = 0
                for (sha in frame.missingBlobs.distinct()) {
                    val bytes = runCatching { sourceStore.readObjectBytes(sha) }.getOrNull() ?: continue
                    val shaBytes = FileUtils.fromHex(sha)
                    val total = bytes.size.toLong()
                    var offset = 0
                    if (total == 0L) {
                        val bin = BlobBinaryCodec.encode(shaBytes, 0L, 0L, ByteArray(0), 0)
                        workerRegistry.sendBinary(node.id, bin)
                    } else {
                        while (offset < bytes.size) {
                            val len = minOf(chunkSize, bytes.size - offset)
                            val slice = bytes.copyOfRange(offset, offset + len)
                            val bin = BlobBinaryCodec.encode(shaBytes, total, offset.toLong(), slice, len)
                            workerRegistry.sendBinary(node.id, bin)
                            offset += len
                        }
                    }
                    sentCount++
                }
                workerRegistry.sendFrame(
                    node.id,
                    WorkerFrame.CentralBlobsComplete(
                        ts = Clock.System.now(),
                        jobId = frame.jobId,
                        sentCount = sentCount,
                    )
                )
            }

            is WorkerFrame.WorkerJobRejected -> {
                workerRegistry.markJobFinished(node.id, frame.jobId)
                val pending = pendingByJob.remove(frame.jobId) ?: return
                if (pending.category == JobCategory.DIAGNOSTIC) {
                    diagnostics.requeue(DiagnosticId(frame.jobId), frame.reason)
                } else {
                    acceptances.requeueResourceFailure(AcceptanceId(frame.jobId), frame.reason)
                }
            }

            is WorkerFrame.WorkerJobProgress -> {
                val diag = diagnostics.findById(DiagnosticId(frame.jobId))
                if (diag != null) {
                    diagnosticService.appendLog(diag.logPath, frame.logChunk)
                    val excerpt = diagnosticService.readLogTail(diag.logPath)
                    diagnostics.updateProgress(diag.id, frame.phase, excerpt)
                    return
                }
                val acc = acceptances.findById(AcceptanceId(frame.jobId))
                if (acc != null) {
                    acceptanceService?.appendLog(acc.logPath, frame.logChunk)
                    val excerpt = acceptanceService?.readLogTail(acc.logPath) ?: ""
                    acceptances.updateProgress(acc.id, frame.phase, excerpt)
                }
            }

            is WorkerFrame.WorkerJobResult -> {
                pendingByJob.remove(frame.jobId)
                workerRegistry.markJobFinished(node.id, frame.jobId)
                when (frame.category) {
                    JobCategory.DIAGNOSTIC -> diagnosticService.handleWorkerResult(DiagnosticId(frame.jobId), frame)
                    JobCategory.ACCEPTANCE -> acceptanceService?.handleWorkerResult(AcceptanceId(frame.jobId), node, frame)
                }
            }

            is WorkerFrame.WorkerCancelAck -> {
                pendingByJob.remove(frame.jobId)
                workerRegistry.markJobFinished(node.id, frame.jobId)
            }

            else -> Unit
        }
    }
}
