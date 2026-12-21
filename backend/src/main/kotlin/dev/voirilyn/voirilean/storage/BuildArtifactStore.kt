package dev.voirilyn.voirilean.storage

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.JobId
import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.source.ContentAddressedStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.worker.BuildArtifactLayout
import dev.voirilyn.voirilean.worker.ModuleArtifactBundle
import dev.voirilyn.voirilean.worker.VerifiedArtifactManifestDto
import dev.voirilyn.voirilean.worker.VerifiedArtifactStageRequest
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Central content-addressed verified Lean build artifact store (`dataDir/build-artifacts/`).
 *
 * Strictly isolated from `SourceStore` (`dataDir/source-store/`) and PostgreSQL `project_manifests`:
 * - Only trusted `ACCEPTANCE` jobs (`allowAcceptance == true`) may upload blobs and stage manifests;
 * - Staged manifests are promoted to active per-project indices ONLY after `JobService.handleAcceptanceResult`
 *   commits `JobState.PASSED` (with monotonic `leanRevisionSeq` fencing);
 * - Any authorized worker holding an active job on a project may pull the project's active verified
 *   manifest and referenced blobs to hydrate `.lake/build/` when its local seed gap reaches `>= K`.
 */
class BuildArtifactStore @JvmOverloads constructor(
    private val customRootDir: File? = null,
) {
    private val logger = VoirileanLogger.getLogger<BuildArtifactStore>()

    val rootDir: File get() = customRootDir ?: File(dataDir, "build-artifacts")
    val objectsDir: File get() = File(rootDir, "objects")
    val projectsDir: File get() = File(rootDir, "projects")
    val pinnedDir: File get() = File(rootDir, "pinned")
    private val cas = ContentAddressedStore { objectsDir }

    private data class ActiveProjectCache(
        val manifest: VerifiedArtifactManifestDto,
        val referencedBlobs: Set<String>,
        val distinctBytes: Long,
    )

    private data class StagedEntry(
        val jobId: String,
        val attempt: Int,
        val projectId: ProjectId,
        val portableCompatKey: String,
        val modules: Map<String, ModuleArtifactBundle>,
        val referencedBlobs: Set<String>,
        val stagedAtMs: Long,
    )

    private data class InFlightUploadEntry(
        val blobs: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        @Volatile var lastActivityAtMs: Long = System.currentTimeMillis(),
    )

    companion object {
        const val RETIRED_BLOB_GRACE_MS: Long = 15L * 60 * 1000L
        const val IN_FLIGHT_UPLOAD_EXPIRE_MS: Long = 2L * 60 * 60 * 1000L
    }

    private val storeLock = Any()
    private val activeByProject = ConcurrentHashMap<ProjectId, ActiveProjectCache>()
    private val pinnedByKey = ConcurrentHashMap<Pair<ProjectId, Long>, ActiveProjectCache>()
    private val retiredBlobsByProject = ConcurrentHashMap<ProjectId, ConcurrentHashMap<String, Long>>()
    private val stagedByJob = ConcurrentHashMap<String, StagedEntry>()
    private val inFlightUploadsByJob = ConcurrentHashMap<String, InFlightUploadEntry>()

    @Volatile
    private var loadedFromDisk = false

    private fun loadManifestFileLocked(file: File): VerifiedArtifactManifestDto? {
        val parsed = runCatching {
            dataJson.decodeFromString<VerifiedArtifactManifestDto>(file.readText())
        }.getOrNull() ?: run {
            file.delete()
            return null
        }
        val validModules = sortedMapOf<String, ModuleArtifactBundle>()
        for ((srcPath, bundle) in parsed.modules) {
            if (bundle.srcPath != srcPath) continue
            if (!BuildArtifactLayout.isBundleComplete(srcPath, bundle.files)) continue
            if (BuildArtifactLayout.computeBundleHash(bundle.sourceSha256, bundle.files) != bundle.bundleHash) continue
            val allPresent = bundle.files.all { ref ->
                val blob = cas.openFileOrNull(ref.sha256)
                blob != null && blob.length() == ref.size
            }
            if (allPresent) validModules[srcPath] = bundle
        }
        if (validModules.isEmpty()) {
            file.delete()
            return null
        }
        val clean = parsed.copy(modules = validModules)
        if (validModules.size != parsed.modules.size) {
            runCatching { FileUtils.atomicWriteText(file, dataJson.encodeToString(clean)) }
        }
        return clean
    }

    private fun ensureLoaded() {
        if (loadedFromDisk) return
        synchronized(storeLock) {
            if (loadedFromDisk) return
            loadedFromDisk = true
            objectsDir.mkdirs()
            projectsDir.mkdirs()
            pinnedDir.mkdirs()
            projectsDir.listFiles()?.forEach { file ->
                if (!file.isFile || !file.name.endsWith(".json") || file.name.startsWith(".")) return@forEach
                val clean = loadManifestFileLocked(file) ?: return@forEach
                activeByProject[clean.projectId] = buildActiveCache(clean)
            }
            pinnedDir.listFiles()?.forEach { file ->
                if (!file.isFile || !file.name.endsWith(".json") || file.name.startsWith(".")) return@forEach
                val clean = loadManifestFileLocked(file) ?: return@forEach
                pinnedByKey[clean.projectId to clean.leanRevisionSeq] = buildActiveCache(clean)
            }
        }
    }

    private fun buildActiveCache(manifest: VerifiedArtifactManifestDto): ActiveProjectCache {
        val blobSizes = hashMapOf<String, Long>()
        for (bundle in manifest.modules.values) {
            for (ref in bundle.files) {
                blobSizes[ref.sha256.lowercase()] = ref.size
            }
        }
        return ActiveProjectCache(
            manifest = manifest,
            referencedBlobs = blobSizes.keys.toSet(),
            distinctBytes = blobSizes.values.sum(),
        )
    }

    @JvmOverloads
    fun activePortableCompatKey(
        projectId: ProjectId,
        maxCacheBytes: Long = jobConfig.artifactCacheMaxBytes,
    ): String? {
        if (maxCacheBytes <= 0L) return null
        ensureLoaded()
        return activeByProject[projectId]?.manifest?.portableCompatKey
    }

    @JvmOverloads
    fun getActiveManifest(
        projectId: ProjectId,
        maxCacheBytes: Long = jobConfig.artifactCacheMaxBytes,
    ): VerifiedArtifactManifestDto? {
        if (maxCacheBytes <= 0L) return null
        ensureLoaded()
        return activeByProject[projectId]?.manifest
    }

    @JvmOverloads
    fun getActiveManifestByProjectId(
        projectId: String,
        maxCacheBytes: Long = jobConfig.artifactCacheMaxBytes,
    ): VerifiedArtifactManifestDto? = getActiveManifest(ProjectId(projectId), maxCacheBytes)

    /**
     * Pins the currently active verified artifact manifest for `(projectId, leanRevisionSeq)` into
     * `pinned/<projectId>@<leanRevisionSeq>.json` so downstream projects pinning this snapshot can
     * continue pulling precompiled artifacts even after the upstream project advances.
     *
     * When [allowedSrcPaths] is provided, only exported modules in that set are kept (stripping
     * private `src/Targets/` modules); when [overridePortableCompatKey] is provided, the pinned
     * manifest is stamped with the exported 1-lib compatibility key so downstream workers match it.
     */
    @JvmOverloads
    fun pinRevisionArtifactsIfMatching(
        projectId: ProjectId,
        leanRevisionSeq: Long,
        overridePortableCompatKey: String? = null,
        allowedSrcPaths: Set<String>? = null,
    ): Boolean {
        if (jobConfig.artifactCacheMaxBytes <= 0L) return false
        ensureLoaded()
        val key = projectId to leanRevisionSeq
        synchronized(storeLock) {
            val active = activeByProject[projectId] ?: return false
            if (active.manifest.leanRevisionSeq != leanRevisionSeq) return false
            val filteredModules = if (allowedSrcPaths != null) {
                active.manifest.modules.filterKeys { it in allowedSrcPaths }.toSortedMap()
            } else {
                active.manifest.modules.toSortedMap()
            }
            if (filteredModules.isEmpty()) return false
            val targetCompatKey = overridePortableCompatKey ?: active.manifest.portableCompatKey
            val existingPinned = pinnedByKey[key]
            if (existingPinned != null &&
                existingPinned.manifest.portableCompatKey == targetCompatKey &&
                existingPinned.manifest.modules.keys == filteredModules.keys
            ) {
                return true
            }
            val pinnedManifest = active.manifest.copy(
                portableCompatKey = targetCompatKey,
                modules = filteredModules,
            )
            val pinnedCache = buildActiveCache(pinnedManifest)
            pinnedDir.mkdirs()
            val targetFile = File(pinnedDir, "${projectId.value}@$leanRevisionSeq.json")
            FileUtils.atomicWriteText(targetFile, dataJson.encodeToString(pinnedManifest))
            pinnedByKey[key] = pinnedCache
            logger.info("Pinned verified build artifacts for ${projectId.value}@#$leanRevisionSeq (${pinnedManifest.modules.size} modules)")
            return true
        }
    }

    @JvmOverloads
    fun pinRevisionArtifactsIfMatchingById(
        projectId: String,
        leanRevisionSeq: Long,
        overridePortableCompatKey: String? = null,
        allowedSrcPaths: Set<String>? = null,
    ): Boolean = pinRevisionArtifactsIfMatching(
        projectId = ProjectId(projectId),
        leanRevisionSeq = leanRevisionSeq,
        overridePortableCompatKey = overridePortableCompatKey,
        allowedSrcPaths = allowedSrcPaths,
    )

    @JvmOverloads
    fun getManifestForRevision(
        projectId: ProjectId,
        leanRevisionSeq: Long,
        maxCacheBytes: Long = jobConfig.artifactCacheMaxBytes,
    ): VerifiedArtifactManifestDto? {
        if (maxCacheBytes <= 0L) return null
        ensureLoaded()
        pinnedByKey[projectId to leanRevisionSeq]?.manifest?.let { return it }
        return activeByProject[projectId]?.manifest?.takeIf { it.leanRevisionSeq == leanRevisionSeq }
    }

    fun isBlobReferencedByRevision(
        projectId: ProjectId,
        leanRevisionSeq: Long,
        sha256: String,
    ): Boolean {
        ensureLoaded()
        val lower = sha256.lowercase()
        if (pinnedByKey[projectId to leanRevisionSeq]?.referencedBlobs?.contains(lower) == true) return true
        val active = activeByProject[projectId]
        return active != null && active.manifest.leanRevisionSeq == leanRevisionSeq && lower in active.referencedBlobs
    }

    @JvmOverloads
    fun isBlobReferencedByProject(
        projectId: ProjectId,
        sha256: String,
        nowMs: Long = System.currentTimeMillis(),
        graceMs: Long = RETIRED_BLOB_GRACE_MS,
    ): Boolean {
        ensureLoaded()
        val lower = sha256.lowercase()
        if (activeByProject[projectId]?.referencedBlobs?.contains(lower) == true) return true
        val retiredAt = retiredBlobsByProject[projectId]?.get(lower) ?: return false
        return graceMs > 0L && (nowMs - retiredAt) <= graceMs
    }

    @JvmOverloads
    fun isBlobReferencedByProjectId(
        projectId: String,
        sha256: String,
        nowMs: Long = System.currentTimeMillis(),
        graceMs: Long = RETIRED_BLOB_GRACE_MS,
    ): Boolean = isBlobReferencedByProject(ProjectId(projectId), sha256, nowMs, graceMs)

    fun hasBlob(sha256: String): Boolean {
        ensureLoaded()
        return cas.touchIfExists(sha256)
    }

    fun readBlobOrNull(sha256: String): ByteArray? {
        ensureLoaded()
        return runCatching { cas.readBytesAndTouch(sha256) }.getOrNull()
    }

    @JvmOverloads
    fun putVerifiedBlobs(
        blobs: List<Pair<String, ByteArray>>,
        maxCacheBytes: Long = jobConfig.artifactCacheMaxBytes,
        jobId: String? = null,
    ): Int {
        require(maxCacheBytes > 0L) { "Central build artifact cache is disabled" }
        ensureLoaded()
        val entry = jobId?.let { jid ->
            inFlightUploadsByJob.computeIfAbsent(jid) { InFlightUploadEntry() }
        }
        var written = 0
        for ((sha, bytes) in blobs) {
            require(bytes.size.toLong() <= BuildArtifactLayout.MAX_SINGLE_ARTIFACT_BYTES) {
                "Artifact blob exceeds max single size: ${bytes.size}"
            }
            val lower = sha.lowercase()
            val added = if (entry != null) {
                entry.lastActivityAtMs = System.currentTimeMillis()
                entry.blobs.add(lower)
            } else {
                false
            }
            try {
                cas.putVerified(lower, bytes)
            } catch (t: Throwable) {
                if (added) entry?.blobs?.remove(lower)
                throw t
            }
            written++
        }
        return written
    }

    @JvmOverloads
    fun filterMissingBlobsForJob(
        jobId: String,
        sha256s: List<String>,
        maxCacheBytes: Long = jobConfig.artifactCacheMaxBytes,
    ): List<String> {
        require(maxCacheBytes > 0L) { "Central build artifact cache is disabled" }
        require(sha256s.size <= 4096) { "Preflight blob batch too large: ${sha256s.size} (max 4096)" }
        ensureLoaded()
        val entry = inFlightUploadsByJob.computeIfAbsent(jobId) { InFlightUploadEntry() }
        entry.lastActivityAtMs = System.currentTimeMillis()
        val missing = ArrayList<String>()
        val seen = HashSet<String>(sha256s.size)
        for (rawSha in sha256s) {
            val lower = rawSha.lowercase()
            require(BuildArtifactLayout.isHexSha256(lower)) { "Invalid sha256 in preflight check: $rawSha" }
            if (!seen.add(lower)) continue
            val added = entry.blobs.add(lower)
            if (!cas.touchIfExists(lower)) {
                if (added) entry.blobs.remove(lower)
                missing.add(lower)
            }
        }
        return missing
    }

    @JvmOverloads
    fun stageJobArtifacts(
        jobId: String,
        attempt: Int,
        projectId: ProjectId,
        expectedManifestFiles: Map<String, FileEntry>,
        expectedPortableCompatKey: String,
        req: VerifiedArtifactStageRequest,
        maxCacheBytes: Long = jobConfig.artifactCacheMaxBytes,
    ) {
        require(maxCacheBytes > 0L) { "Central build artifact cache is disabled" }
        ensureLoaded()
        require(req.attempt == attempt) {
            "Staged artifact attempt mismatch: got=${req.attempt} expected=$attempt"
        }
        require(req.portableCompatKey == expectedPortableCompatKey) {
            "Staged artifact compatibility key mismatch"
        }
        require(req.modules.isNotEmpty() && req.modules.size <= 10_000) {
            "Invalid staged module count: ${req.modules.size}"
        }

        val verifiedModules = sortedMapOf<String, ModuleArtifactBundle>()
        val referenced = hashSetOf<String>()
        for ((srcPath, bundle) in req.modules) {
            require(bundle.srcPath == srcPath) { "Module srcPath key mismatch: $srcPath vs ${bundle.srcPath}" }
            require(BuildArtifactLayout.isCompilableSrcModule(srcPath)) { "Non-compilable srcPath: $srcPath" }
            val expectedSrc = expectedManifestFiles[srcPath]
                ?: throw IllegalArgumentException("Staged module not in job manifest: $srcPath")
            require(expectedSrc.sha256.equals(bundle.sourceSha256, ignoreCase = true)) {
                "Staged module sourceSha256 mismatch for $srcPath"
            }
            require(BuildArtifactLayout.isBundleComplete(srcPath, bundle.files)) {
                "Incomplete or invalid artifact bundle for $srcPath"
            }
            val expectedBundleHash = BuildArtifactLayout.computeBundleHash(bundle.sourceSha256, bundle.files)
            require(expectedBundleHash == bundle.bundleHash) {
                "Forged or mismatched bundleHash for $srcPath"
            }
            for (ref in bundle.files) {
                val lowerSha = ref.sha256.lowercase()
                val f = cas.openFileOrNull(lowerSha)
                    ?: throw IllegalArgumentException("Missing uploaded artifact blob $lowerSha for ${ref.relBuildPath}")
                require(f.length() == ref.size) {
                    "Uploaded artifact blob size mismatch for ${ref.relBuildPath}: expected=${ref.size} actual=${f.length()}"
                }
                cas.touchIfExists(lowerSha)
                referenced.add(lowerSha)
            }
            verifiedModules[srcPath] = bundle
        }

        stagedByJob[jobId] = StagedEntry(
            jobId = jobId,
            attempt = attempt,
            projectId = projectId,
            portableCompatKey = expectedPortableCompatKey,
            modules = verifiedModules,
            referencedBlobs = referenced,
            stagedAtMs = System.currentTimeMillis(),
        )
        inFlightUploadsByJob.remove(jobId)
    }

    @JvmOverloads
    fun stageJobArtifactsByProjectId(
        jobId: String,
        attempt: Int,
        projectId: String,
        expectedManifestFiles: Map<String, FileEntry>,
        expectedPortableCompatKey: String,
        req: VerifiedArtifactStageRequest,
        maxCacheBytes: Long = jobConfig.artifactCacheMaxBytes,
    ) = stageJobArtifacts(
        jobId = jobId,
        attempt = attempt,
        projectId = ProjectId(projectId),
        expectedManifestFiles = expectedManifestFiles,
        expectedPortableCompatKey = expectedPortableCompatKey,
        req = req,
        maxCacheBytes = maxCacheBytes,
    )

    fun promoteStagedArtifacts(jobId: JobId, attempt: Int, leanRevisionSeq: Long): Boolean =
        promoteStagedArtifactsById(jobId.value, attempt, leanRevisionSeq)

    fun promoteStagedArtifactsById(jobId: String, attempt: Int, leanRevisionSeq: Long): Boolean {
        ensureLoaded()
        inFlightUploadsByJob.remove(jobId)
        val entry = stagedByJob.remove(jobId) ?: return false
        if (entry.attempt != attempt) return false
        synchronized(storeLock) {
            val previous = activeByProject[entry.projectId]
            val current = previous?.manifest
            if (current != null &&
                current.portableCompatKey == entry.portableCompatKey &&
                current.leanRevisionSeq > leanRevisionSeq
            ) {
                return false
            }
            val promoted = VerifiedArtifactManifestDto(
                projectId = entry.projectId,
                portableCompatKey = entry.portableCompatKey,
                leanRevisionSeq = leanRevisionSeq,
                modules = entry.modules.toSortedMap(),
            )
            val nextCache = buildActiveCache(promoted)
            projectsDir.mkdirs()
            val targetFile = File(projectsDir, "${entry.projectId.value}.json")
            FileUtils.atomicWriteText(targetFile, dataJson.encodeToString(promoted))
            val nowMs = System.currentTimeMillis()
            val retiredMap = if (previous != null) {
                retiredBlobsByProject.computeIfAbsent(entry.projectId) { ConcurrentHashMap() }.also { map ->
                    for (oldSha in previous.referencedBlobs) {
                        if (oldSha !in nextCache.referencedBlobs) {
                            map[oldSha] = nowMs
                        }
                    }
                }
            } else {
                retiredBlobsByProject[entry.projectId]
            }
            activeByProject[entry.projectId] = nextCache
            if (retiredMap != null) {
                for (activeSha in nextCache.referencedBlobs) {
                    retiredMap.remove(activeSha)
                }
                retiredMap.entries.removeIf { (_, retiredAt) -> nowMs - retiredAt > RETIRED_BLOB_GRACE_MS }
                if (retiredMap.isEmpty()) {
                    retiredBlobsByProject.remove(entry.projectId, retiredMap)
                }
            }
            logger.info(
                "Promoted verified build artifact cache for project=${entry.projectId.value} " +
                    "(leanRev=#$leanRevisionSeq, modules=${promoted.modules.size}, compat=${promoted.portableCompatKey.take(12)})"
            )
            return true
        }
    }

    fun discardStagedArtifacts(jobId: JobId) {
        stagedByJob.remove(jobId.value)
        inFlightUploadsByJob.remove(jobId.value)
    }

    fun discardStagedArtifacts(jobId: String) {
        stagedByJob.remove(jobId)
        inFlightUploadsByJob.remove(jobId)
    }

    @JvmOverloads
    fun gcUnreferencedAndEnforceCap(
        maxCacheBytes: Long = jobConfig.artifactCacheMaxBytes,
        graceMs: Long = RETIRED_BLOB_GRACE_MS,
        protectedPinnedKeys: Set<Pair<ProjectId, Long>> = emptySet(),
    ): Int {
        ensureLoaded()
        val nowMs = System.currentTimeMillis()
        val stagedExpireMs = nowMs - 2L * 60 * 60 * 1000L
        stagedByJob.entries.removeIf { (_, entry) -> entry.stagedAtMs < stagedExpireMs }
        val inFlightExpireMs = nowMs - IN_FLIGHT_UPLOAD_EXPIRE_MS
        inFlightUploadsByJob.entries.removeIf { (_, entry) -> entry.lastActivityAtMs < inFlightExpireMs }

        val referenced = hashSetOf<String>()
        synchronized(storeLock) {
            if (maxCacheBytes <= 0L) {
                activeByProject.clear()
                pinnedByKey.clear()
                retiredBlobsByProject.clear()
                projectsDir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.endsWith(".json")) f.delete()
                }
                pinnedDir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.endsWith(".json")) f.delete()
                }
            } else {
                // Prune obsolete pinned indices that are no longer referenced by any dependency snapshot.
                val obsoletePinned = pinnedByKey.keys.filter { it !in protectedPinnedKeys }
                for (key in obsoletePinned) {
                    pinnedByKey.remove(key)
                    File(pinnedDir, "${key.first.value}@${key.second}.json").delete()
                }

                if (graceMs <= 0L) {
                    retiredBlobsByProject.clear()
                } else {
                    retiredBlobsByProject.entries.removeIf { (_, map) ->
                        map.entries.removeIf { (_, retiredAt) -> nowMs - retiredAt > graceMs }
                        map.isEmpty()
                    }
                }
                // Enforce global cap by evicting least-recently-updated active project indices first,
                // using O(P*M) reference-counted blob accounting while keeping pinned snapshots intact.
                if (activeByProject.isNotEmpty()) {
                    val blobRefCount = hashMapOf<String, Int>()
                    val blobSize = hashMapOf<String, Long>()
                    fun countCacheBlobs(cache: ActiveProjectCache) {
                        val seenInCache = hashSetOf<String>()
                        for (bundle in cache.manifest.modules.values) {
                            for (ref in bundle.files) {
                                val sha = ref.sha256.lowercase()
                                if (seenInCache.add(sha)) {
                                    blobRefCount[sha] = (blobRefCount[sha] ?: 0) + 1
                                    blobSize.putIfAbsent(sha, ref.size)
                                }
                            }
                        }
                    }
                    pinnedByKey.values.forEach(::countCacheBlobs)
                    activeByProject.values.forEach(::countCacheBlobs)
                    var totalBytes = blobSize.values.sum()
                    if (totalBytes > maxCacheBytes) {
                        val orderedPids = activeByProject.keys.sortedBy { pid ->
                            File(projectsDir, "${pid.value}.json").lastModified()
                        }
                        for (oldestPid in orderedPids) {
                            if (totalBytes <= maxCacheBytes) break
                            val evicted = activeByProject.remove(oldestPid) ?: continue
                            retiredBlobsByProject.remove(oldestPid)
                            File(projectsDir, "${oldestPid.value}.json").delete()
                            for (sha in evicted.referencedBlobs) {
                                val next = (blobRefCount[sha] ?: 1) - 1
                                if (next <= 0) {
                                    blobRefCount.remove(sha)
                                    totalBytes -= blobSize.remove(sha) ?: 0L
                                } else {
                                    blobRefCount[sha] = next
                                }
                            }
                            logger.info("Evicted build artifact cache index for project=${oldestPid.value} to enforce cap ($maxCacheBytes bytes)")
                        }
                    }
                }
                for (cache in pinnedByKey.values) {
                    referenced.addAll(cache.referencedBlobs)
                }
                for (cache in activeByProject.values) {
                    referenced.addAll(cache.referencedBlobs)
                }
                for (retiredMap in retiredBlobsByProject.values) {
                    referenced.addAll(retiredMap.keys)
                }
            }
            for (staged in stagedByJob.values) {
                referenced.addAll(staged.referencedBlobs)
            }
            for (inFlight in inFlightUploadsByJob.values) {
                referenced.addAll(inFlight.blobs)
            }
        }

        if (!objectsDir.isDirectory) return 0
        val cutoffMs = nowMs - graceMs.coerceAtLeast(0L)
        var removed = 0
        objectsDir.walkTopDown().filter { it.isFile && !it.name.startsWith(".tmp-") }.forEach { f ->
            if (!BuildArtifactLayout.isHexSha256(f.name)) return@forEach
            val lower = f.name.lowercase()
            if (lower !in referenced) {
                val deleted = if (graceMs <= 0L) {
                    cas.deleteIfOlderThan(lower, Long.MAX_VALUE)
                } else {
                    cas.deleteIfOlderThan(lower, cutoffMs)
                }
                if (deleted) removed++
            }
        }
        return removed
    }
}
