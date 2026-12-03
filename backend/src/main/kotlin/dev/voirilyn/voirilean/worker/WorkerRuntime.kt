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

    suspend fun run() {
        logger.info("Starting Voirilean WorkerRuntime...")
        blobCache.pruneIfNeeded()
        wsClient.connectLoop(scope)
    }

    fun stop() {
        logger.info("Stopping Voirilean WorkerRuntime...")
        scope.cancel()
    }
}
