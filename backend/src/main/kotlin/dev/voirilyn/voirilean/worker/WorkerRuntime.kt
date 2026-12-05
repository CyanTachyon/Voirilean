package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.logger.VoirileanLogger
import kotlinx.coroutines.*

class WorkerRuntime(
    private val wsClient: WorkerWsClient,
    private val blobCache: BlobCache,
    private val buildSeedCache: BuildSeedCache,
) {
    private val logger = VoirileanLogger.getLogger<WorkerRuntime>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var connectJob: Job? = null

    suspend fun run() {
        logger.info("Starting Voirilean WorkerRuntime...")
        blobCache.pruneIfNeeded()
        val job = scope.launch { wsClient.connectLoop(scope) }
        connectJob = job
        job.join()
    }

    fun stop() {
        logger.info("Stopping Voirilean WorkerRuntime...")
        connectJob?.cancel()
        scope.cancel()
        wsClient.close()
    }
}
