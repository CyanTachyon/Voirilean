package dev.voirilyn.voirilean.storage

import dev.voirilyn.voirilean.database.Sessions
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.*
import kotlin.time.Duration.Companion.minutes

class StorageJanitor(
    private val sessions: Sessions,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
) {
    private val logger = VoirileanLogger.getLogger<StorageJanitor>()
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        job?.cancel()
        job = scope.launch(Dispatchers.IO) {
            delay(1.minutes)
            while (isActive) {
                runCatching { cleanOrphanWorkspaces() }.onFailure {
                    logger.warning("Storage janitor failed", it)
                }
                delay(15.minutes)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun cleanOrphanWorkspaces() {
        val wsRoot = sourceStore.workspacesDir
        if (!wsRoot.isDirectory) return
        val activeIds = sessions.listActive().map { it.id.value }.toSet()
        wsRoot.listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.name !in activeIds) {
                val ageMs = System.currentTimeMillis() - dir.lastModified()
                if (ageMs > 5 * 60 * 1000L) {
                    logger.info("Removing orphan workspace directory: ${dir.name}")
                    FileUtils.deleteRecursivelySafe(dir)
                }
            }
        }
    }
}
