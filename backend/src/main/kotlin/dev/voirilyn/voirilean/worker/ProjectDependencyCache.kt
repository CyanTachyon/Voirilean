package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataClass.AssignedProjectDependency
import dev.voirilyn.voirilean.dataClass.JobPhase
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Local worker cache for hydrated, pre-built upstream project dependencies (`dataDir/project-deps/<depCacheKey>/`).
 *
 * Every upstream project revision is materialized, optionally populated from Central's pinned
 * `BuildArtifactStore`, verified/built once with `lake build <DepModuleRoot>`, promoted atomically,
 * and then mounted strictly read-only (`--ro-bind` in Bubblewrap) into downstream jobs.
 */
class ProjectDependencyCache @JvmOverloads constructor(
    private val customRootDir: File? = null,
) {
    private val logger = VoirileanLogger.getLogger<ProjectDependencyCache>()
    val rootDir: File get() = customRootDir ?: File(dataDir, "project-deps")

    @Serializable
    private data class ReadyMarker(
        val depCacheKey: String,
        val projectId: String,
        val moduleRoot: String,
        val leanRevisionSeq: Long,
        val bytes: Long,
        val hydratedAtMs: Long,
    )

    class AcquiredDependency internal constructor(
        val dep: AssignedProjectDependency,
        val dir: File,
        private val cacheDirKey: String,
        private val cache: ProjectDependencyCache,
    ) : AutoCloseable {
        @Volatile
        private var closed = false

        override fun close() {
            if (!closed) {
                closed = true
                cache.release(cacheDirKey)
            }
        }
    }

    private val dirSupport = ManagedDirCacheSupport(rootProvider = { rootDir })
    private val keyMutexes = ConcurrentHashMap<String, Mutex>()

    private fun release(depCacheKey: String) = dirSupport.releaseRef(depCacheKey)

    private fun hasCompiledOleanAndTrace(buildDir: File, srcPath: String): Boolean =
        !BuildArtifactLayout.isCompilableSrcModule(srcPath) ||
            BuildArtifactLayout.hasCompiledOlean(buildDir, srcPath, requireTrace = true)

    private fun isReadyDirValid(dir: File, dep: AssignedProjectDependency): Boolean {
        val marker = File(dir, ".ready.json")
        val buildDir = File(dir, ".lake/build")
        if (!marker.isFile || !buildDir.isDirectory) return false
        if (!File(dir, "lakefile.toml").isFile || !File(dir, "lean-toolchain").isFile) return false
        return dep.manifest.keys
            .filter(BuildArtifactLayout::isCompilableSrcModule)
            .all { hasCompiledOleanAndTrace(buildDir, it) }
    }

    suspend fun acquireOrHydrate(
        dep: AssignedProjectDependency,
        priorAcquired: Map<String, AcquiredDependency>,
        jobId: String,
        runtimeEnvHash: String,
        execs: ToolchainManager.ResolvedExecutables,
        blobCache: BlobCache,
        artifactBlobCache: BlobCache,
        toolchainManager: ToolchainManager,
        budget: CgroupGuard.SlotBudget,
        cgroupGuard: CgroupGuard,
        artifactTransport: WorkerTransport?,
        threadsProvider: () -> Int,
        onPhaseAndLog: suspend (JobPhase, String) -> Unit,
        isCancelled: () -> Boolean,
    ): AcquiredDependency {
        val root = dirSupport.ensureRootDir()
        val cacheDirKey = FileUtils.sha256Hex("${dep.depCacheKey}\n$runtimeEnvHash")
        val mutex = keyMutexes.computeIfAbsent(cacheDirKey) { Mutex() }
        return mutex.withLock {
            val finalDir = File(root, cacheDirKey)
            if (isReadyDirValid(finalDir, dep)) {
                File(finalDir, ".ready.json").setLastModified(System.currentTimeMillis())
                synchronized(dirSupport.lock) {
                    dirSupport.acquireRefLocked(cacheDirKey)
                }
                onPhaseAndLog(
                    JobPhase.SEEDING,
                    "[Voirilean] Reused cached upstream dep ${dep.projectId.value}@#${dep.leanRevisionSeq} (${dep.moduleRoot}, key=${cacheDirKey.take(12)})\n",
                )
                return@withLock AcquiredDependency(dep, finalDir, cacheDirKey, this)
            }

            if (finalDir.exists()) {
                val tomb = dirSupport.tombstoneLocked(root, finalDir)
                FileUtils.deleteRecursivelySafe(tomb ?: finalDir)
            }

            val suffix = "${dep.depCacheKey.take(12)}-${UUID.randomUUID().toString().take(8)}"
            val stagingDir = File(root, ".staging-$suffix")
            val tmpDir = File(root, ".tmp-$suffix").apply { mkdirs() }
            try {
                stagingDir.mkdirs()
                for ((relPath, entry) in dep.manifest) {
                    val dst = FileUtils.resolveSafePath(stagingDir, relPath)
                    dst.parentFile?.mkdirs()
                    dst.writeBytes(blobCache.readBlob(entry.sha256))
                }
                toolchainManager.linkOrCopyPackages(runtimeEnvHash, stagingDir)

                // Compute transitive subset of priorAcquired needed by `dep`
                val reachable = collectReachableDeps(dep.directDepSlugs, priorAcquired)
                if (reachable.isNotEmpty()) {
                    linkDependenciesIntoWorkDir(stagingDir, reachable)
                    mergeLocalPathPackagesIntoLakeManifest(
                        workDir = stagingDir,
                        packageName = dep.lakePackageName,
                        deps = reachable.map { it.dep },
                        directDepSlugs = dep.directDepSlugs.toSet(),
                    )
                }

                // Pull pinned prebuilt artifacts from Central when available
                var pulledModules = 0
                if (artifactTransport != null && dep.artifactCacheCompatibilityKey == dep.portableCompatKey) {
                    pulledModules = pullPinnedDepArtifacts(
                        jobId = jobId,
                        dep = dep,
                        stagingDir = stagingDir,
                        artifactBlobCache = artifactBlobCache,
                        artifactTransport = artifactTransport,
                        isCancelled = isCancelled,
                    )
                }

                val stepThreads = threadsProvider().coerceAtLeast(1)
                val rawCmd = listOf(execs.lakeExe, "build", dep.moduleRoot)
                onPhaseAndLog(
                    JobPhase.SEEDING,
                    "[Voirilean] Hydrating upstream dep ${dep.projectId.value}@#${dep.leanRevisionSeq} (${dep.moduleRoot}, pulledArtifacts=$pulledModules): ${rawCmd.joinToString(" ")}\n",
                )
                val roBindDirs = LeanCommandRunner.buildRoBindDirs(
                    execs = execs,
                    pkgEnvDirs = toolchainManager.roBindDirsForEnv(runtimeEnvHash),
                    extraReadOnlyDirs = reachable.map { it.dir },
                )
                val procResult = LeanCommandRunner.runGuarded(
                    jobId = "$jobId-dep-${dep.projectId.value}",
                    rawCommand = rawCmd,
                    workDir = stagingDir,
                    tmpDir = tmpDir,
                    execs = execs,
                    threads = stepThreads,
                    budget = budget,
                    cgroupGuard = cgroupGuard,
                    roBindDirs = roBindDirs,
                    timeoutMs = (budget.maxSeconds * 1000L).coerceAtLeast(30_000L),
                    isCancelled = isCancelled,
                    tailLimitChars = 16_384,
                    flushIntervalMs = 0L,
                    onChunk = { chunk -> onPhaseAndLog(JobPhase.SEEDING, chunk) },
                )
                if (procResult.cancelled) throw CancellationException("Cancelled while hydrating upstream dep ${dep.projectId.value}")
                if (procResult.timedOut) error("Timed out hydrating upstream dep ${dep.projectId.value}@#${dep.leanRevisionSeq}")
                if (procResult.exitCode != 0) {
                    error("Failed building upstream dep ${dep.projectId.value}@#${dep.leanRevisionSeq} (${dep.moduleRoot}): exit=${procResult.exitCode}")
                }

                val buildDir = File(stagingDir, ".lake/build")
                val missingOlean = dep.manifest.keys
                    .filter(BuildArtifactLayout::isCompilableSrcModule)
                    .filterNot { hasCompiledOleanAndTrace(buildDir, it) }
                if (missingOlean.isNotEmpty()) {
                    error("Upstream dep ${dep.projectId.value}@#${dep.leanRevisionSeq} missing compiled artifacts for: ${missingOlean.take(5).joinToString(", ")}")
                }

                val bytes = FileUtils.treeBytes(stagingDir)
                val marker = ReadyMarker(
                    depCacheKey = dep.depCacheKey,
                    projectId = dep.projectId.value,
                    moduleRoot = dep.moduleRoot,
                    leanRevisionSeq = dep.leanRevisionSeq,
                    bytes = bytes,
                    hydratedAtMs = System.currentTimeMillis(),
                )
                FileUtils.atomicWriteText(File(stagingDir, ".ready.json"), dataJson.encodeToString(marker))

                val acquired = synchronized(dirSupport.lock) {
                    if (!finalDir.exists()) {
                        if (!stagingDir.renameTo(finalDir)) {
                            error("Failed promoting hydrated dep dir ${stagingDir.name} -> ${finalDir.name}")
                        }
                    }
                    dirSupport.acquireRefLocked(cacheDirKey)
                    AcquiredDependency(dep, finalDir, cacheDirKey, this)
                }
                evictLruIfNeeded(root)
                acquired
            } finally {
                if (stagingDir.exists()) FileUtils.deleteRecursivelySafe(stagingDir)
                if (tmpDir.exists()) FileUtils.deleteRecursivelySafe(tmpDir)
            }
        }
    }

    private fun collectReachableDeps(
        directSlugs: List<String>,
        priorAcquired: Map<String, AcquiredDependency>,
    ): List<AcquiredDependency> {
        if (directSlugs.isEmpty()) return emptyList()
        val visited = linkedSetOf<String>()
        val result = mutableListOf<AcquiredDependency>()
        fun dfs(slug: String) {
            if (!visited.add(slug)) return
            val acq = priorAcquired[slug] ?: return
            for (child in acq.dep.directDepSlugs) dfs(child)
            result.add(acq)
        }
        for (s in directSlugs) dfs(s)
        return result
    }

    private suspend fun pullPinnedDepArtifacts(
        jobId: String,
        dep: AssignedProjectDependency,
        stagingDir: File,
        artifactBlobCache: BlobCache,
        artifactTransport: WorkerTransport,
        isCancelled: () -> Boolean,
    ): Int {
        return try {
            val remoteManifest = artifactTransport.fetchArtifactManifest(
                jobId = jobId,
                depProjectId = dep.projectId.value,
                depLeanRev = dep.leanRevisionSeq,
            ) ?: return 0
            val srcShas = dep.manifest
                .filterKeys(BuildArtifactLayout::isCompilableSrcModule)
                .mapValues { it.value.sha256 }
            BuildArtifactSync.syncRemoteBundles(
                jobId = jobId,
                remoteManifest = remoteManifest,
                expectedPortableCompatKey = dep.portableCompatKey,
                srcModuleShas = srcShas,
                buildDir = File(stagingDir, ".lake/build"),
                artifactBlobCache = artifactBlobCache,
                artifactTransport = artifactTransport,
                skipAlreadyMaterialized = false,
                cleanBeforeWrite = false,
                verifyBatchCompleteness = false,
                isCancelled = isCancelled,
            )?.appliedModules ?: 0
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warning("Skipped pinned artifact pull for dep ${dep.projectId.value}@#${dep.leanRevisionSeq}: ${t.message}")
            0
        }
    }

    private fun evictLruIfNeeded(root: File) {
        val cap = capacityConfig.dependencyCacheMaxBytes
        if (cap <= 0L) return
        val toDelete = mutableListOf<File>()
        synchronized(dirSupport.lock) {
            val entries = dirSupport.listActiveDirs(root)
                .map { dir ->
                    val marker = File(dir, ".ready.json")
                    val mtime = if (marker.isFile) marker.lastModified() else dir.lastModified()
                    val parsed = runCatching {
                        if (marker.isFile) dataJson.decodeFromString<ReadyMarker>(marker.readText()) else null
                    }.getOrNull()
                    val size = parsed?.bytes ?: FileUtils.treeBytes(dir)
                    Triple(dir, mtime, size)
                }
                .sortedByDescending { it.second }

            var used = 0L
            for ((dir, _, size) in entries) {
                if (!dirSupport.isInUseLocked(dir.name) && used + size > cap && used > 0L) {
                    dirSupport.tombstoneLocked(root, dir)?.let { toDelete.add(it) }
                } else {
                    used += size
                }
            }
        }
        dirSupport.deleteTombstones(toDelete)
    }

    companion object {
        private val prettyJson = Json { prettyPrint = true }

        fun linkDependenciesIntoWorkDir(
            workDir: File,
            acquiredDeps: List<AcquiredDependency>,
        ) {
            if (acquiredDeps.isEmpty()) return
            val depsDir = File(workDir, LeanImportsGenerator.INTERNAL_DEPS_DIR).apply { mkdirs() }
            for (acq in acquiredDeps) {
                val linkFile = File(depsDir, acq.dep.projectId.value)
                val linkPath = linkFile.toPath()
                if (Files.exists(linkPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    FileUtils.deleteRecursivelySafe(linkFile)
                }
                val targetPath = acq.dir.toPath().toAbsolutePath().normalize()
                try {
                    Files.createSymbolicLink(linkPath, targetPath)
                } catch (_: Throwable) {
                    // Fallback copy if OS/FS does not allow symlinks
                    FileUtils.copyDirectory(acq.dir, linkFile)
                }
            }
        }

        /**
         * Merges local Lake `"type": "path"` entries for `.voirilean-deps/<slug>` into `workDir/lake-manifest.json`
         * while preserving all external packages (e.g. Mathlib & its transitive git dependencies).
         */
        fun mergeLocalPathPackagesIntoLakeManifest(
            workDir: File,
            packageName: String,
            deps: List<AssignedProjectDependency>,
            directDepSlugs: Set<String>,
        ) {
            if (deps.isEmpty()) return
            val manifestFile = File(workDir, "lake-manifest.json")
            val existingRoot = if (manifestFile.isFile) {
                runCatching { Json.parseToJsonElement(manifestFile.readText()) as? JsonObject }.getOrNull()
            } else null

            val version = (existingRoot?.get("version") as? JsonPrimitive)?.content ?: "1.1.0"
            val packagesDir = (existingRoot?.get("packagesDir") as? JsonPrimitive)?.content ?: ".lake/packages"
            val lakeDir = (existingRoot?.get("lakeDir") as? JsonPrimitive)?.content ?: ".lake"

            val externalPackages = (existingRoot?.get("packages") as? JsonArray)
                ?.filterNot { el ->
                    val obj = el as? JsonObject ?: return@filterNot false
                    val type = (obj["type"] as? JsonPrimitive)?.content
                    val dir = (obj["dir"] as? JsonPrimitive)?.content
                    type == "path" && dir != null && LeanImportsGenerator.isInternalDepPath(dir)
                }
                .orEmpty()

            val localPackages = deps.map { dep ->
                buildJsonObject {
                    put("type", "path")
                    put("scope", "")
                    put("name", dep.lakePackageName)
                    put("manifestFile", "lake-manifest.json")
                    put("inherited", dep.projectId.value !in directDepSlugs)
                    put("dir", "${LeanImportsGenerator.INTERNAL_DEPS_DIR}/${dep.projectId.value}")
                    put("configFile", "lakefile.toml")
                }
            }

            val merged = buildJsonObject {
                put("version", version)
                put("packagesDir", packagesDir)
                put("packages", JsonArray(externalPackages + localPackages))
                put("name", packageName)
                put("lakeDir", lakeDir)
            }
            val pretty = prettyJson.encodeToString(JsonObject.serializer(), merged) + "\n"
            FileUtils.atomicWriteText(manifestFile, pretty)
        }
    }
}
