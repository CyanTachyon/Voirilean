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
        private val cache: ProjectDependencyCache,
    ) : AutoCloseable {
        @Volatile
        private var closed = false

        override fun close() {
            if (!closed) {
                closed = true
                cache.release(dep.depCacheKey)
            }
        }
    }

    private val stateLock = Any()
    private val activeUses = hashMapOf<String, Int>()
    private val keyMutexes = ConcurrentHashMap<String, Mutex>()

    @Volatile
    private var cleanedOrphans = false

    private fun ensureRootDir(): File = rootDir.apply {
        mkdirs()
        if (!cleanedOrphans) {
            synchronized(stateLock) {
                if (!cleanedOrphans) {
                    cleanedOrphans = true
                    listFiles()?.forEach { child ->
                        if (child.name.startsWith(".staging-") || child.name.startsWith(".tmp-") || child.name.startsWith(".evict-")) {
                            FileUtils.deleteRecursivelySafe(child)
                        }
                    }
                }
            }
        }
    }

    private fun release(depCacheKey: String) {
        synchronized(stateLock) {
            val left = (activeUses[depCacheKey] ?: 1) - 1
            if (left <= 0) activeUses.remove(depCacheKey) else activeUses[depCacheKey] = left
        }
    }

    private fun hasCompiledOleanAndTrace(buildDir: File, srcPath: String): Boolean {
        if (!BuildArtifactLayout.isCompilableSrcModule(srcPath)) return true
        val relBase = srcPath.removePrefix("src/").removeSuffix(".lean")
        val stdOk = File(buildDir, "lib/$relBase.olean").isFile && File(buildDir, "lib/$relBase.trace").isFile
        val v417Ok = File(buildDir, "lib/lean/$relBase.olean").isFile && File(buildDir, "lib/lean/$relBase.trace").isFile
        return stdOk || v417Ok
    }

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
        val root = ensureRootDir()
        val mutex = keyMutexes.computeIfAbsent(dep.depCacheKey) { Mutex() }
        return mutex.withLock {
            val finalDir = File(root, dep.depCacheKey)
            if (isReadyDirValid(finalDir, dep)) {
                File(finalDir, ".ready.json").setLastModified(System.currentTimeMillis())
                synchronized(stateLock) {
                    activeUses[dep.depCacheKey] = (activeUses[dep.depCacheKey] ?: 0) + 1
                }
                onPhaseAndLog(
                    JobPhase.SEEDING,
                    "[Voirilean] Reused cached upstream dep ${dep.projectId.value}@#${dep.leanRevisionSeq} (${dep.moduleRoot}, key=${dep.depCacheKey.take(12)})\n",
                )
                return@withLock AcquiredDependency(dep, finalDir, this)
            }

            if (finalDir.exists()) {
                val broken = File(root, ".evict-${dep.depCacheKey.take(12)}-${UUID.randomUUID().toString().take(8)}")
                if (finalDir.renameTo(broken)) FileUtils.deleteRecursivelySafe(broken)
                else FileUtils.deleteRecursivelySafe(finalDir)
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
                val extraBins = buildList {
                    execs.toolchainDir?.let { add(File(it, "bin")) }
                    File(execs.lakeExe).parentFile?.let { add(it) }
                    File(execs.leanExe).parentFile?.let { add(it) }
                }.filter { it.isDirectory }.map { it.canonicalPath }.distinct()
                val existingPath = System.getenv("PATH").orEmpty()
                val effectivePath = if (extraBins.isNotEmpty()) {
                    (extraBins + listOf(existingPath).filter { it.isNotBlank() }).joinToString(File.pathSeparator)
                } else existingPath
                val cmdEnv = linkedMapOf(
                    "TMPDIR" to tmpDir.absolutePath,
                    "TEMP" to tmpDir.absolutePath,
                    "TMP" to tmpDir.absolutePath,
                    "LEAN_NUM_THREADS" to stepThreads.toString(),
                    "PATH" to effectivePath,
                ).also { ToolchainManager.applyPlatformLeanEnv(it) }

                val roBindDirs = buildList {
                    execs.toolchainDir?.let { add(File(it)) }
                    File(execs.lakeExe).parentFile?.let { add(it) }
                    File(execs.leanExe).parentFile?.let { add(it) }
                    val pkgEnvDir = toolchainManager.packagesEnvDir(runtimeEnvHash)
                    if (pkgEnvDir.isDirectory) add(pkgEnvDir)
                    for (r in reachable) add(r.dir)
                }

                val (cmd, unitName) = cgroupGuard.wrapCommand(
                    jobId = "$jobId-dep-${dep.projectId.value}",
                    budget = budget,
                    workDir = stagingDir,
                    tmpDir = tmpDir,
                    env = cmdEnv,
                    command = rawCmd,
                    roBindDirs = roBindDirs,
                )
                val buf = StringBuilder()
                val procResult = ProcessRunner.runStreaming(
                    command = cmd,
                    workDir = stagingDir,
                    env = cmdEnv,
                    removeEnv = listOf("ELAN_HOME"),
                    timeoutMs = (budget.maxSeconds * 1000L).coerceAtLeast(30_000L),
                    isCancelled = isCancelled,
                    systemdUnit = unitName,
                    tailLimitChars = 16_384,
                ) { line ->
                    buf.append(line).append('\n')
                    if (buf.length >= 2048) {
                        val chunk = buf.toString()
                        buf.clear()
                        onPhaseAndLog(JobPhase.SEEDING, chunk)
                    }
                }
                if (buf.isNotEmpty()) {
                    onPhaseAndLog(JobPhase.SEEDING, buf.toString())
                }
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

                val acquired = synchronized(stateLock) {
                    if (!finalDir.exists()) {
                        if (!stagingDir.renameTo(finalDir)) {
                            error("Failed promoting hydrated dep dir ${stagingDir.name} -> ${finalDir.name}")
                        }
                    }
                    activeUses[dep.depCacheKey] = (activeUses[dep.depCacheKey] ?: 0) + 1
                    AcquiredDependency(dep, finalDir, this)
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
            if (remoteManifest.portableCompatKey != dep.portableCompatKey) return 0
            val srcShas = dep.manifest
                .filterKeys(BuildArtifactLayout::isCompilableSrcModule)
                .mapValues { it.value.sha256 }
            val buildDir = File(stagingDir, ".lake/build").apply { mkdirs() }
            val bundlesToApply = mutableListOf<ModuleArtifactBundle>()
            for ((srcPath, expectedSrcSha) in srcShas) {
                val bundle = remoteManifest.modules[srcPath] ?: continue
                if (!bundle.sourceSha256.equals(expectedSrcSha, ignoreCase = true)) continue
                if (!BuildArtifactLayout.isBundleComplete(srcPath, bundle.files)) continue
                if (BuildArtifactLayout.computeBundleHash(bundle.sourceSha256, bundle.files) != bundle.bundleHash) continue
                bundlesToApply.add(bundle)
            }
            if (bundlesToApply.isEmpty()) return 0

            val missingMap = linkedMapOf<String, Long>()
            for (bundle in bundlesToApply) {
                for (ref in bundle.files) {
                    val sha = ref.sha256.lowercase()
                    if (!artifactBlobCache.hasBlob(sha)) {
                        missingMap[sha] = ref.size
                    }
                }
            }
            for (batchShas in ArtifactBatchCodec.chunkHashesBySize(missingMap.entries.map { it.key to it.value })) {
                if (isCancelled()) throw CancellationException("Cancelled")
                val fetched = artifactTransport.fetchArtifactBlobs(jobId, batchShas) ?: return 0
                for ((sha, bytes) in fetched) {
                    artifactBlobCache.putVerified(sha, bytes)
                }
            }
            for (bundle in bundlesToApply) {
                if (isCancelled()) throw CancellationException("Cancelled")
                for (ref in bundle.files) {
                    val dst = FileUtils.resolveSafePath(buildDir, ref.relBuildPath)
                    dst.parentFile?.mkdirs()
                    dst.writeBytes(artifactBlobCache.readBlob(ref.sha256))
                }
            }
            bundlesToApply.size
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
        synchronized(stateLock) {
            val entries = root.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.map { dir ->
                    val marker = File(dir, ".ready.json")
                    val mtime = if (marker.isFile) marker.lastModified() else dir.lastModified()
                    val parsed = runCatching {
                        if (marker.isFile) dataJson.decodeFromString<ReadyMarker>(marker.readText()) else null
                    }.getOrNull()
                    val size = parsed?.bytes ?: FileUtils.treeBytes(dir)
                    Triple(dir, mtime, size)
                }
                ?.sortedByDescending { it.second }
                .orEmpty()

            var used = 0L
            for ((dir, _, size) in entries) {
                val inUse = (activeUses[dir.name] ?: 0) > 0
                if (!inUse && used + size > cap && used > 0L) {
                    val tomb = File(root, ".evict-${dir.name.take(12)}-${UUID.randomUUID().toString().take(8)}")
                    if (dir.renameTo(tomb)) {
                        toDelete.add(tomb)
                    }
                } else {
                    used += size
                }
            }
        }
        for (d in toDelete) FileUtils.deleteRecursivelySafe(d)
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
