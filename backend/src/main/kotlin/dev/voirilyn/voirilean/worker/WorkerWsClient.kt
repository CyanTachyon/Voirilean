package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.workerConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import dev.voirilyn.voirilean.utils.createWorkerHttpClient
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

class WorkerWsClient(
    private val blobCache: BlobCache,
    private val buildSeedCache: BuildSeedCache,
    private val cgroupGuard: CgroupGuard,
    private val systemSampler: SystemSampler,
    private val leanExecutor: LeanExecutor,
    private val toolchainManager: ToolchainManager,
) {
    private val logger = VoirileanLogger.getLogger<WorkerWsClient>()
    private val client = createWorkerHttpClient()

    @Volatile
    private var configuredSlots = 1

    @Volatile
    private var enabled = true

    @Volatile
    private var allowDiagnostic = true

    @Volatile
    private var allowAcceptance = false

    private val busySlots = ConcurrentHashMap.newKeySet<Int>()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val jobSlots = ConcurrentHashMap<String, Int>()
    private val cancelledJobs = ConcurrentHashMap.newKeySet<String>()
    private val awaitingBlobs = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val pendingResults = ConcurrentLinkedQueue<WorkerFrame.WorkerJobResult>()
    private val sendMutex = Mutex()

    @Volatile
    private var currentSession: DefaultClientWebSocketSession? = null

    fun close() {
        runCatching { client.close() }
    }

    suspend fun connectLoop(scope: CoroutineScope) {
        toolchainManager.scanExistingLocks()
        var backoff = workerConfig.reconnectInitialMs.coerceAtLeast(500)
        while (scope.isActive) {
            try {
                runConnection(scope)
                backoff = workerConfig.reconnectInitialMs.coerceAtLeast(500)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.warning("WebSocket connection to central failed: ${e.message}; retrying in ${backoff}ms")
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(workerConfig.reconnectMaxMs.coerceAtLeast(1000))
        }
    }

    private suspend fun runConnection(scope: CoroutineScope) {
        val url = "${if (workerConfig.useTls) "wss" else "ws"}://${workerConfig.centralHost}:${workerConfig.centralPort}${workerConfig.wsPath}"
        logger.info("Connecting worker WebSocket to $url (node=${workerConfig.nodeName})")

        client.webSocket(
            urlString = url,
            request = {
                header("X-User-UUID", workerConfig.userUuid)
                header("X-Node-Name", workerConfig.nodeName)
                header("X-Worker-Protocol", "1")
            }
        ) {
            currentSession = this
            val hw = systemSampler.hardwareInfo()

            sendControlFrame(
                WorkerFrame.WorkerHello(
                    ts = Clock.System.now(),
                    protocolVersion = 1,
                    machineId = systemSampler.machineId(),
                    nodeName = workerConfig.nodeName,
                    hostname = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("localhost"),
                    readyLocks = toolchainManager.listReadyLocks(),
                    preparingLocks = toolchainManager.listPreparingLocks(),
                    failedLocks = toolchainManager.listFailedLocks(),
                    lockVersions = toolchainManager.lockVersions(),
                    sandboxed = cgroupGuard.isSandboxedAvailable(),
                    hardware = WorkerFrame.HardwareProfile(
                        cpuCores = hw.cpuCores,
                        memoryTotalBytes = hw.memoryTotalBytes,
                        diskTotalBytes = hw.diskTotalBytes,
                        recommendedSlots = hw.recommendedSlots,
                        hardwareMaxSlots = hw.hardwareMaxSlots,
                    ),
                    runningJobs = jobSlots.entries.map { (jid, sl) ->
                        WorkerFrame.RunningJobBrief(jobId = jid, slotIndex = sl, phase = JobPhase.COMPILING)
                    },
                )
            )
            // Flush any terminal results produced while reconnecting
            while (true) {
                val queuedRes = pendingResults.peek() ?: break
                if (sendControlFrame(queuedRes)) {
                    pendingResults.poll()
                } else {
                    break
                }
            }

            val hbJob = launch {
                while (isActive) {
                    delay(workerConfig.heartbeatIntervalSeconds.coerceAtLeast(5) * 1000L)
                    val free = (0 until configuredSlots).filter { it !in busySlots }
                    sendControlFrame(
                        WorkerFrame.WorkerHeartbeat(
                            ts = Clock.System.now(),
                            metrics = systemSampler.sampleMetrics(),
                            busySlots = busySlots.toList().sorted(),
                            freeSlots = free,
                            runningJobIds = activeJobs.keys().toList(),
                            readyLocks = toolchainManager.listReadyLocks(),
                            preparingLocks = toolchainManager.listPreparingLocks(),
                            failedLocks = toolchainManager.listFailedLocks(),
                            lockVersions = toolchainManager.lockVersions(),
                        )
                    )
                }
            }

            try {
                for (frame in incoming) {
                    when (frame) {
                        is Frame.Text -> {
                            val msg = wsJson.decodeFromString(WorkerFrame.serializer(), frame.readText())
                            handleCentralFrame(scope, msg)
                        }
                        is Frame.Binary -> {
                            val chunk = BlobBinaryCodec.decode(frame.data)
                            blobCache.putChunk(chunk.sha256Bytes, chunk.totalSize, chunk.offset, chunk.payload)
                        }
                        else -> Unit
                    }
                }
            } finally {
                hbJob.cancel()
                if (currentSession === this) currentSession = null
                for ((jid, def) in awaitingBlobs.entries.toList()) {
                    awaitingBlobs.remove(jid, def)
                    def.cancel(CancellationException("WebSocket disconnected while awaiting blobs"))
                }
            }
        }
    }

    private fun triggerPrepareRuntime(scope: CoroutineScope, spec: RuntimeSourceSpec) {
        if (toolchainManager.isReady(spec.runtimeLockSha256)) return
        scope.launch(Dispatchers.IO) {
            val res = toolchainManager.prepareRuntime(spec) { stage, message ->
                sendControlFrame(
                    WorkerFrame.WorkerRuntimeProgress(
                        ts = Clock.System.now(),
                        runtimeLockSha256 = spec.runtimeLockSha256,
                        leanToolchain = spec.leanToolchain,
                        stage = stage,
                        message = message,
                    )
                )
            }
            if (res.isSuccess) {
                sendControlFrame(
                    WorkerFrame.WorkerRuntimeReady(
                        ts = Clock.System.now(),
                        runtimeLockSha256 = spec.runtimeLockSha256,
                        leanToolchain = spec.leanToolchain,
                    )
                )
            } else {
                sendControlFrame(
                    WorkerFrame.WorkerRuntimeFailed(
                        ts = Clock.System.now(),
                        runtimeLockSha256 = spec.runtimeLockSha256,
                        leanToolchain = spec.leanToolchain,
                        reason = res.exceptionOrNull()?.message ?: "Provision failed",
                    )
                )
            }
        }
    }

    private suspend fun handleCentralFrame(scope: CoroutineScope, frame: WorkerFrame) {
        when (frame) {
            is WorkerFrame.CentralWelcome -> {
                configuredSlots = frame.configuredSlots
                enabled = frame.enabled
                allowDiagnostic = frame.allowDiagnostic
                allowAcceptance = frame.allowAcceptance
                logger.info("Central welcome: nodeId=${frame.nodeId}, slots=$configuredSlots, requiredLocks=${frame.requiredLocks.size}")
                for (spec in frame.requiredLocks) {
                    triggerPrepareRuntime(scope, spec)
                }
            }
            is WorkerFrame.CentralPrepareRuntime -> {
                logger.info("Received CentralPrepareRuntime for lock=${frame.spec.runtimeLockSha256.take(12)} (${frame.spec.leanToolchain})")
                triggerPrepareRuntime(scope, frame.spec)
            }
            is WorkerFrame.CentralConfigUpdate -> {
                configuredSlots = frame.configuredSlots
                enabled = frame.enabled
                allowDiagnostic = frame.allowDiagnostic
                allowAcceptance = frame.allowAcceptance
                logger.info("Updated config from central: slots=$configuredSlots, enabled=$enabled, diag=$allowDiagnostic, accept=$allowAcceptance")
            }
            is WorkerFrame.CentralJobAssign -> {
                handleJobAssign(scope, frame)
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
                    sendControlFrame(
                        WorkerFrame.WorkerCancelAck(
                            ts = Clock.System.now(),
                            jobId = frame.jobId,
                            state = "CANCELLED",
                        )
                    )
                }
            }
            else -> Unit
        }
    }

    private suspend fun handleJobAssign(scope: CoroutineScope, assign: WorkerFrame.CentralJobAssign) {
        if (!enabled) {
            sendControlFrame(WorkerFrame.WorkerJobRejected(Clock.System.now(), assign.jobId, true, "Node is disabled"))
            return
        }
        if (!toolchainManager.isReady(assign.runtimeLockSha256)) {
            sendControlFrame(
                WorkerFrame.WorkerJobRejected(
                    Clock.System.now(),
                    assign.jobId,
                    true,
                    "Runtime lock ${assign.runtimeLockSha256.take(12)} not ready on worker"
                )
            )
            return
        }
        val slot = (0 until configuredSlots).firstOrNull { busySlots.add(it) }
        if (slot == null) {
            sendControlFrame(WorkerFrame.WorkerJobRejected(Clock.System.now(), assign.jobId, true, "All slots are busy"))
            return
        }

        val hw = systemSampler.hardwareInfo()
        val budget = cgroupGuard.computeBudget(slot, configuredSlots, hw.memoryTotalBytes, hw.cpuCores, assign.maxSeconds)
        val missing = assign.manifest.values
            .map { it.sha256 }
            .distinct()
            .filterNot { blobCache.hasBlob(it) }

        val blobsDeferred = if (missing.isEmpty()) null else CompletableDeferred<Unit>().also {
            awaitingBlobs[assign.jobId] = it
        }

        val acceptedSent = sendControlFrame(
            WorkerFrame.WorkerJobAccepted(
                ts = Clock.System.now(),
                jobId = assign.jobId,
                slotIndex = slot,
                memoryBudgetBytes = budget.memoryBytes,
                threads = budget.threads,
                missingBlobs = missing,
            )
        )
        if (!acceptedSent) {
            awaitingBlobs.remove(assign.jobId)
            busySlots.remove(slot)
            return
        }

        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var logOffset = 0L
            try {
                blobsDeferred?.await()
                val outcome = leanExecutor.execute(
                    assign = assign,
                    budget = budget,
                    cgroupGuard = cgroupGuard,
                    onPhaseAndLog = { phase, chunk ->
                        sendControlFrame(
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
                val resultFrame = WorkerFrame.WorkerJobResult(
                    ts = Clock.System.now(),
                    jobId = assign.jobId,
                    category = assign.category,
                    state = outcome.state,
                    exitCode = outcome.exitCode,
                    sourceTreeHash = assign.sourceTreeHash,
                    runtimeLockSha256 = assign.runtimeLockSha256,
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
                if (!sendControlFrame(resultFrame)) {
                    pendingResults.offer(resultFrame)
                }
            } catch (e: CancellationException) {
                if (cancelledJobs.contains(assign.jobId)) {
                    sendControlFrame(WorkerFrame.WorkerCancelAck(Clock.System.now(), assign.jobId, "CANCELLED"))
                } else {
                    throw e
                }
            } catch (t: Throwable) {
                logger.warning("Worker job ${assign.jobId} execution error: ${t.message}", t)
                val errFrame = WorkerFrame.WorkerJobResult(
                    ts = Clock.System.now(),
                    jobId = assign.jobId,
                    category = assign.category,
                    state = "RESOURCE_FAILED",
                    exitCode = 125,
                    sourceTreeHash = assign.sourceTreeHash,
                    runtimeLockSha256 = assign.runtimeLockSha256,
                    auditPassed = false,
                    auditedDeclarations = 0,
                    buildSeedUsed = false,
                    oomKilled = false,
                    retryable = true,
                    durationMs = 0L,
                    reason = t.message,
                )
                if (!sendControlFrame(errFrame)) {
                    pendingResults.offer(errFrame)
                }
            } finally {
                val wasCancelled = cancelledJobs.remove(assign.jobId)
                awaitingBlobs.remove(assign.jobId)
                activeJobs.remove(assign.jobId)
                jobSlots.remove(assign.jobId)
                busySlots.remove(slot)
                if (wasCancelled) {
                    sendControlFrame(WorkerFrame.WorkerCancelAck(Clock.System.now(), assign.jobId, "CANCELLED"))
                }
                blobCache.pruneIfNeeded()
                buildSeedCache.hashCode() // keep injected field used cleanly
            }
        }
        jobSlots[assign.jobId] = slot
        activeJobs[assign.jobId] = job
        job.start()
    }

    private suspend fun sendControlFrame(frame: WorkerFrame): Boolean {
        val sess = currentSession ?: return false
        val json = wsJson.encodeToString(WorkerFrame.serializer(), frame)
        return runCatching {
            sendMutex.withLock {
                sess.send(Frame.Text(json))
            }
            true
        }.getOrDefault(false)
    }
}
