package dev.voirilyn.voirilean.storage

import dev.voirilyn.voirilean.database.Jobs
import dev.voirilyn.voirilean.database.Revisions
import dev.voirilyn.voirilean.database.SessionFiles
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.SourceStore
import kotlinx.coroutines.*
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Periodically garbage-collects unreferenced content-addressed blobs under `source-store/objects/`
 * and expired job log files older than retention window.
 */
class StorageJanitor(
    private val revisions: Revisions,
    private val sessionFiles: SessionFiles,
    private val jobs: Jobs,
    private val sourceStore: SourceStore,
) {
    private val logger = VoirileanLogger.getLogger<StorageJanitor>()
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        job?.cancel()
        job = scope.launch(Dispatchers.IO) {
            delay(5.minutes)
            while (isActive) {
                runCatching { gcUnreferencedBlobs() }.onFailure {
                    logger.warning("Storage janitor blob GC failed", it)
                }
                runCatching { gcExpiredJobLogs() }.onFailure {
                    logger.warning("Storage janitor job log GC failed", it)
                }
                delay(1.hours)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun gcUnreferencedBlobs() {
        val objectsDir = sourceStore.objectsDir
        if (!objectsDir.isDirectory) return
        val referenced = hashSetOf<String>()
        referenced.addAll(revisions.listAllReferencedBlobs())
        referenced.addAll(sessionFiles.listAllReferencedBlobs())
        referenced.addAll(jobs.listReferencedBlobsForActive())
        val cutoffMs = System.currentTimeMillis() - 60 * 60 * 1000L // protect recently written blobs
        var removed = 0
        objectsDir.walkTopDown().filter { it.isFile }.forEach { f ->
            if (f.lastModified() < cutoffMs && f.name !in referenced) {
                if (f.delete()) removed++
            }
        }
        if (removed > 0) {
            logger.info("Storage janitor removed $removed unreferenced object blobs")
        }
    }

    private suspend fun gcExpiredJobLogs() {
        val jobsDir = sourceStore.jobsDir
        if (!jobsDir.isDirectory) return
        val activeJobIds = jobs.listActiveSummaries().mapTo(hashSetOf()) { it.id.value }
        val cutoffMs = System.currentTimeMillis() - JOB_LOG_RETENTION_MS
        var removed = 0
        jobsDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".log")) {
                val jobId = f.name.removeSuffix(".log")
                if (f.lastModified() < cutoffMs && jobId !in activeJobIds) {
                    if (f.delete()) removed++
                }
            }
        }
        if (removed > 0) {
            logger.info("Storage janitor removed $removed expired job log files")
        }
    }

    companion object {
        private const val JOB_LOG_RETENTION_MS = 7L * 24 * 60 * 60 * 1000L
    }
}
