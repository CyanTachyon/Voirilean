package dev.voirilyn.voirilean.storage

import dev.voirilyn.voirilean.database.Jobs
import dev.voirilyn.voirilean.database.McpOAuthRecords
import dev.voirilyn.voirilean.database.ProjectManifests
import dev.voirilyn.voirilean.database.ProjectRevisionSnapshots
import dev.voirilyn.voirilean.database.SessionFiles
import dev.voirilyn.voirilean.database.SqlDatabase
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
    private val projectManifests: ProjectManifests,
    private val projectRevisionSnapshots: ProjectRevisionSnapshots,
    private val sessionFiles: SessionFiles,
    private val jobs: Jobs,
    private val sourceStore: SourceStore,
    private val jobLogStore: JobLogStore,
    private val buildArtifactStore: BuildArtifactStore,
    private val mcpOAuthRecords: McpOAuthRecords,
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
                runCatching { gcBuildArtifacts() }.onFailure {
                    logger.warning("Storage janitor build artifact GC failed", it)
                }
                runCatching {
                    val purged = mcpOAuthRecords.purgeExpired()
                    if (purged > 0) logger.info("Storage janitor purged $purged expired MCP OAuth records")
                }.onFailure {
                    logger.warning("Storage janitor MCP OAuth GC failed", it)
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
        // Prune snapshots no longer transitively referenced by any project dependency or pending request.
        val activeSnapshotKeys = projectRevisionSnapshots.listActiveReferencedKeys()
        val prunedSnapshots = projectRevisionSnapshots.deleteUnreferencedSnapshots(activeSnapshotKeys)
        if (prunedSnapshots > 0) {
            logger.info("Storage janitor pruned $prunedSnapshots unreferenced project revision snapshot(s)")
        }
        // Capture grace cutoff BEFORE opening the MVCC snapshot so no concurrent publish/move can evade all tables.
        val cutoffMs = System.currentTimeMillis() - 60 * 60 * 1000L
        val referenced = SqlDatabase.txRepeatableReadOnly {
            val refs = hashSetOf<String>()
            refs.addAll(projectManifests.listAllReferencedBlobs())
            refs.addAll(projectRevisionSnapshots.listAllReferencedBlobs())
            refs.addAll(sessionFiles.listAllReferencedBlobs())
            refs.addAll(jobs.listReferencedBlobsForActive())
            refs
        }
        var removed = 0
        objectsDir.walkTopDown().filter { it.isFile }.forEach { f ->
            if (f.name !in referenced && sourceStore.deleteUnreferencedBlobIfOlderThan(f.name, cutoffMs)) {
                removed++
            }
        }
        if (removed > 0) {
            logger.info("Storage janitor removed $removed unreferenced object blobs")
        }
    }

    private suspend fun gcExpiredJobLogs() {
        val activeJobIds = jobs.listActiveIds()
        val removed = jobLogStore.gcExpiredLogs(activeJobIds)
        if (removed > 0) {
            logger.info("Storage janitor removed $removed expired job log files")
        }
    }

    private suspend fun gcBuildArtifacts() {
        val protectedKeys = projectRevisionSnapshots.listActiveReferencedKeys()
        val removed = buildArtifactStore.gcUnreferencedAndEnforceCap(protectedPinnedKeys = protectedKeys)
        if (removed > 0) {
            logger.info("Storage janitor removed $removed unreferenced build artifact blobs")
        }
    }
}
