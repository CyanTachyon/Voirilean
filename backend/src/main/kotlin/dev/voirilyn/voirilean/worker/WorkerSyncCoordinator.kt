package dev.voirilyn.voirilean.worker

import kotlinx.coroutines.*

/** Node-wide coalescing & concurrency-bounded ZIP batch fetcher for content-addressed blobs. */
class BlobFetchHub(
    private val cache: BlobCache,
    private val concurrency: Int = DEFAULT_CONCURRENCY,
    private val maxBatchBlobs: Int = ArtifactBatchCodec.DEFAULT_MAX_BATCH_BLOBS,
    private val maxBatchBytes: Long = ArtifactBatchCodec.DEFAULT_MAX_BATCH_BYTES,
    private val progressIntervalMs: Long = 1_500L,
    private val pumpScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    companion object {
        const val DEFAULT_CONCURRENCY = 3
    }

    private class Entry(
        val sha: String,
        val sizeHint: Long,
        val fetchBatch: suspend (List<String>) -> List<Pair<String, ByteArray>>?,
    ) {
        val deferred = CompletableDeferred<Unit>()
        val waiters = hashSetOf<Any>()
        var dispatched = false
        @Volatile var fetchedSize = 0L
    }

    private val lock = Any()
    private val inFlight = hashMapOf<String, Entry>()
    private val pendingQueue = ArrayDeque<Entry>()
    private var activeWorkers = 0

    /** Ensures all [items] are cached locally; returns `(missingCount, fetchedBytes)`. */
    suspend fun ensureBlobs(
        items: Collection<Pair<String, Long>>,
        isCancelled: () -> Boolean,
        fetchBatch: suspend (List<String>) -> List<Pair<String, ByteArray>>?,
        onProgress: (suspend (downloaded: Int, total: Int, fetchedBytes: Long) -> Unit)? = null,
    ): Pair<Int, Long> {
        val missing = linkedMapOf<String, Long>()
        for ((rawSha, sizeHint) in items) {
            val sha = rawSha.lowercase()
            if (sha !in missing && !cache.hasBlob(sha)) missing[sha] = sizeHint.coerceAtLeast(0L)
        }
        if (missing.isEmpty()) return 0 to 0L

        val waiter = Any()
        val subscribed = ArrayList<Entry>(missing.size)
        synchronized(lock) {
            for ((sha, sizeHint) in missing) {
                val entry = inFlight[sha] ?: Entry(sha, sizeHint, fetchBatch).also {
                    inFlight[sha] = it
                    pendingQueue.addLast(it)
                }
                entry.waiters.add(waiter)
                subscribed.add(entry)
            }
            while (activeWorkers < concurrency && pendingQueue.isNotEmpty()) launchWorkerLocked()
        }

        try {
            onProgress?.invoke(0, subscribed.size, 0L)
            var bytes = 0L
            var lastReportMs = System.currentTimeMillis()
            for ((idx, e) in subscribed.withIndex()) {
                while (!e.deferred.isCompleted) {
                    if (isCancelled()) throw CancellationException("Cancelled")
                    withTimeoutOrNull(500L) { e.deferred.await() }
                }
                e.deferred.await()
                bytes += e.fetchedSize
                val done = idx + 1
                val nowMs = System.currentTimeMillis()
                if (onProgress != null && (done == subscribed.size || nowMs - lastReportMs >= progressIntervalMs)) {
                    lastReportMs = nowMs
                    onProgress(done, subscribed.size, bytes)
                }
            }
            return subscribed.size to bytes
        } finally {
            synchronized(lock) {
                for (e in subscribed) {
                    e.waiters.remove(waiter)
                    if (e.waiters.isEmpty() && !e.dispatched) inFlight.remove(e.sha, e)
                }
            }
        }
    }

    private fun launchWorkerLocked() {
        activeWorkers++
        pumpScope.launch {
            try {
                while (true) {
                    val batch = synchronized(lock) { popNextBatchLocked() } ?: break
                    fetchAndCompleteBatch(batch)
                }
            } finally {
                synchronized(lock) {
                    activeWorkers--
                    if (inFlight.isNotEmpty() && pendingQueue.isNotEmpty() && activeWorkers < concurrency) launchWorkerLocked()
                }
            }
        }
    }

    private fun popNextBatchLocked(): List<Entry>? {
        val batch = ArrayList<Entry>()
        var bytes = 0L
        while (true) {
            val head = pendingQueue.firstOrNull() ?: break
            if (head.waiters.isEmpty() || inFlight[head.sha] !== head) { pendingQueue.removeFirst(); continue }
            val sz = head.sizeHint.coerceAtLeast(0L)
            if (batch.isNotEmpty() && (batch.size >= maxBatchBlobs || bytes + sz > maxBatchBytes)) break
            pendingQueue.removeFirst()
            head.dispatched = true
            batch.add(head)
            bytes += sz
            if (batch.size >= maxBatchBlobs || bytes >= maxBatchBytes) break
        }
        return batch.takeIf { it.isNotEmpty() }
    }

    private suspend fun fetchAndCompleteBatch(batch: List<Entry>) {
        val toFetch = batch.filter { e -> if (cache.hasBlob(e.sha)) { completeEntry(e, 0L, null); false } else true }
        if (toFetch.isEmpty()) return
        val bySha = toFetch.associateBy { it.sha }
        try {
            val fetched = toFetch.first().fetchBatch(toFetch.map { it.sha })
                ?: error("Central rejected blob batch (${toFetch.size} blob(s))")
            val doneShas = hashSetOf<String>()
            for ((rawSha, bytes) in fetched) {
                val sha = rawSha.lowercase()
                cache.putVerified(sha, bytes)
                doneShas.add(sha)
                bySha[sha]?.let { completeEntry(it, bytes.size.toLong(), null) }
            }
            for (e in toFetch) {
                if (e.sha !in doneShas) completeEntry(e, 0L, IllegalStateException("Missing blob ${e.sha} in batch response"))
            }
        } catch (t: Throwable) {
            val err = if (t is CancellationException) IllegalStateException("Blob fetch cancelled", t) else t
            for (e in toFetch) if (!e.deferred.isCompleted) completeEntry(e, 0L, err)
        }
    }

    private fun completeEntry(entry: Entry, size: Long, error: Throwable?) {
        synchronized(lock) { inFlight.remove(entry.sha, entry) }
        if (error == null) { entry.fetchedSize = size; entry.deferred.complete(Unit) }
        else entry.deferred.completeExceptionally(error)
    }
}

/** Unified node-level sync coordinator for source blobs, verified artifact blobs, and manifest singleflight. */
class WorkerSyncCoordinator(
    sourceBlobCache: BlobCache,
    val artifactBlobCache: BlobCache,
    concurrency: Int = BlobFetchHub.DEFAULT_CONCURRENCY,
    private val manifestTtlMs: Long = 10_000L,
    private val pumpScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val sourceHub = BlobFetchHub(sourceBlobCache, concurrency, pumpScope = pumpScope)
    private val artifactHub = BlobFetchHub(artifactBlobCache, concurrency, progressIntervalMs = 2_000L, pumpScope = pumpScope)

    private data class ManifestKey(val projectId: String, val depLeanRev: Long?)
    private data class CachedManifest(val manifest: VerifiedArtifactManifestDto, val cachedAtMs: Long)

    private val manifestLock = Any()
    private val inFlightManifests = hashMapOf<ManifestKey, Deferred<VerifiedArtifactManifestDto?>>()
    private val manifestCache = hashMapOf<ManifestKey, CachedManifest>()

    suspend fun ensureSourceBlobs(
        items: Collection<Pair<String, Long>>, transport: WorkerTransport, isCancelled: () -> Boolean,
        onProgress: (suspend (downloaded: Int, total: Int, fetchedBytes: Long) -> Unit)? = null,
    ): Pair<Int, Long> = sourceHub.ensureBlobs(items, isCancelled, transport::fetchSourceBlobs, onProgress)

    suspend fun ensureArtifactBlobs(
        items: Collection<Pair<String, Long>>, transport: WorkerTransport, isCancelled: () -> Boolean,
        onProgress: (suspend (downloaded: Int, total: Int, fetchedBytes: Long) -> Unit)? = null,
    ): Pair<Int, Long> = artifactHub.ensureBlobs(items, isCancelled, transport::fetchArtifactBlobs, onProgress)

    suspend fun fetchArtifactManifest(
        jobId: String, projectId: String, transport: WorkerTransport,
        depProjectId: String? = null, depLeanRev: Long? = null, forceFresh: Boolean = false,
    ): VerifiedArtifactManifestDto? {
        val key = ManifestKey(depProjectId ?: projectId, depLeanRev)
        suspend fun load() = transport.fetchArtifactManifest(jobId, depProjectId, depLeanRev)?.also {
            synchronized(manifestLock) { manifestCache[key] = CachedManifest(it, System.currentTimeMillis()) }
        }
        if (forceFresh) return load()
        val nowMs = System.currentTimeMillis()
        val deferred = synchronized(manifestLock) {
            manifestCache[key]?.takeIf { nowMs - it.cachedAtMs < manifestTtlMs }?.let { return it.manifest }
            inFlightManifests[key] ?: run {
                lateinit var job: Deferred<VerifiedArtifactManifestDto?>
                job = pumpScope.async(start = CoroutineStart.LAZY) {
                    try { load() } finally { synchronized(manifestLock) { inFlightManifests.remove(key, job) } }
                }
                inFlightManifests[key] = job
                job
            }
        }
        return deferred.await()
    }
}
