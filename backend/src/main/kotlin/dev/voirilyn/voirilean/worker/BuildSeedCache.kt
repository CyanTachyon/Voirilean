package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class SeedMetadata(
    val compatibilityKey: String,
    val slotKey: String = compatibilityKey,
    val inputs: Map<String, String>,
    val bytes: Long,
    val savedAtMs: Long,
)

data class SeedRestoreResult(
    val restored: Boolean,
    val pool: String? = null,
    val matchedModules: Int = 0,
    val seedModules: Int = 0,
    val matchedPaths: Set<String> = emptySet(),
)

class BuildSeedCache(private val customCacheRoot: File? = null) {
    private val cacheRoot get() = customCacheRoot ?: File(dataDir, "cache")

    private data class AcquiredSeed(
        val pool: SeedPool,
        val poolName: String,
        val seedName: String,
        val buildDir: File,
        val score: Int,
        val seedModules: Int,
        val matchedPaths: Set<String>,
        val isVerified: Boolean,
        val savedAtMs: Long,
    ) : AutoCloseable {
        override fun close() = pool.release(seedName)
    }

    private inner class SeedPool(
        val subDir: String,
        private val maxBytes: () -> Long,
    ) {
        private val dirSupport = ManagedDirCacheSupport(
            rootProvider = { File(cacheRoot, subDir) },
            orphanPrefixes = listOf(".staging-", ".evict-"),
        )
        private val lastUsedMs = ConcurrentHashMap<String, Long>()

        private fun rootDir(): File = dirSupport.ensureRootDir()

        private fun loadValidMeta(dir: File): SeedMetadata? {
            val metaFile = File(dir, "meta.json")
            val buildDir = File(dir, "build")
            if (!metaFile.isFile || !buildDir.isDirectory) return null
            val raw = runCatching { dataJson.decodeFromString<SeedMetadata>(metaFile.readText()) }.getOrNull()
                ?: return null
            if (raw.savedAtMs <= 0L || raw.inputs.isEmpty() || !raw.inputs.keys.all { hasCompiledOlean(buildDir, it) }) {
                return null
            }
            return raw
        }

        fun acquireBest(compatKey: String, inputs: Map<String, String>, isVerified: Boolean): AcquiredSeed? {
            val root = rootDir()
            return synchronized(dirSupport.lock) {
                val dirs = dirSupport.listActiveDirs(root)
                data class Candidate(
                    val seedName: String,
                    val buildDir: File,
                    val matchedPaths: Set<String>,
                    val seedModules: Int,
                    val savedAtMs: Long,
                )
                val best = dirs.mapNotNull { dir ->
                    val meta = loadValidMeta(dir) ?: return@mapNotNull null
                    if (meta.compatibilityKey != compatKey) return@mapNotNull null
                    val matched = meta.inputs.filter { (k, v) -> inputs[k] == v }.keys
                    Candidate(
                        seedName = dir.name,
                        buildDir = File(dir, "build"),
                        matchedPaths = matched,
                        seedModules = meta.inputs.size,
                        savedAtMs = meta.savedAtMs,
                    )
                }.sortedWith(
                    compareByDescending<Candidate> { it.matchedPaths.size }
                        .thenByDescending { it.savedAtMs }
                        .thenByDescending { it.seedModules }
                ).firstOrNull() ?: return@synchronized null

                dirSupport.acquireRefLocked(best.seedName)
                AcquiredSeed(
                    pool = this,
                    poolName = subDir,
                    seedName = best.seedName,
                    buildDir = best.buildDir,
                    score = best.matchedPaths.size,
                    seedModules = best.seedModules,
                    matchedPaths = best.matchedPaths,
                    isVerified = isVerified,
                    savedAtMs = best.savedAtMs,
                )
            }
        }

        fun touch(seedName: String) {
            val now = System.currentTimeMillis()
            lastUsedMs[seedName] = now
            runCatching { File(rootDir(), "$seedName/meta.json").setLastModified(now) }
        }

        fun release(seedName: String) = dirSupport.releaseRef(seedName)

        fun save(built: File, compatKey: String, inputs: Map<String, String>, slotKey: String = compatKey) {
            val builtInputs = filterBuiltInputs(built, inputs)
            if (builtInputs.isEmpty()) return

            val root = rootDir()
            val maxB = maxBytes()
            val size = FileUtils.treeBytes(built)
            if (size > maxB) return

            val staging = File(root, ".staging-${UUID.randomUUID()}")
            val target = File(root, UUID.randomUUID().toString())
            val toDelete = mutableListOf<File>()
            try {
                val now = System.currentTimeMillis()
                val meta = SeedMetadata(
                    compatibilityKey = compatKey,
                    slotKey = slotKey,
                    inputs = builtInputs,
                    bytes = size,
                    savedAtMs = now,
                )
                FileUtils.copyDirectory(built, File(staging, "build"))
                FileUtils.atomicWriteText(File(staging, "meta.json"), dataJson.encodeToString(meta))
                synchronized(dirSupport.lock) {
                    if (staging.renameTo(target)) {
                        lastUsedMs[target.name] = now
                        toDelete.addAll(selectPruneCandidatesLocked(root, maxB))
                    }
                }
            } finally {
                FileUtils.deleteRecursivelySafe(staging)
            }
            dirSupport.deleteTombstones(toDelete)
        }

        private fun selectPruneCandidatesLocked(root: File, maxB: Long): List<File> {
            val dirs = dirSupport.listActiveDirs(root)
            if (dirs.isEmpty()) return emptyList()

            val valid = mutableListOf<Pair<File, SeedMetadata>>()
            val evicted = mutableListOf<File>()
            fun evictDir(dir: File) {
                if (dirSupport.isInUseLocked(dir.name)) return
                dirSupport.tombstoneLocked(root, dir)?.let { evicted.add(it); lastUsedMs.remove(dir.name) }
            }
            for (dir in dirs) {
                val meta = loadValidMeta(dir)
                if (meta == null) evictDir(dir) else valid.add(dir to meta)
            }

            // Keep strictly the newest entry per slotKey (project for verified, project+session for diagnostic)
            val seenSlots = hashSetOf<String>()
            val survivors = mutableListOf<Pair<File, SeedMetadata>>()
            for (entry in valid.sortedByDescending { it.second.savedAtMs }) {
                if (seenSlots.add(entry.second.slotKey)) survivors.add(entry) else evictDir(entry.first)
            }

            // Enforce global byte budget by true LRU (touch-refreshed on restoreSeed hits)
            var used = 0L
            for ((dir, meta) in survivors.sortedWith(
                compareByDescending<Pair<File, SeedMetadata>> { (d, m) ->
                    maxOf(m.savedAtMs, lastUsedMs[d.name] ?: 0L, File(d, "meta.json").lastModified())
                }.thenByDescending { it.second.savedAtMs }
            )) {
                val size = meta.bytes.coerceAtLeast(0L)
                if (used + size > maxB && !dirSupport.isInUseLocked(dir.name)) evictDir(dir) else used += size
            }
            return evicted
        }
    }

    private val diagPool = SeedPool(
        subDir = "diagnostic",
        maxBytes = { capacityConfig.diagnosticCacheMaxBytes },
    )
    private val verifiedPool = SeedPool(
        subDir = "verified",
        maxBytes = { capacityConfig.verifiedSeedMaxBytes },
    )

    /** Computes build-seed compatibility key directly from manifest blob hashes (no redundant disk hashing). */
    fun compatibilityKey(
        manifest: Map<String, FileEntry>,
        runtimeEnvHash: String?,
        depsFingerprint: String = "",
    ): String {
        val arch = System.getProperty("os.arch") ?: "unknown"
        val osName = System.getProperty("os.name") ?: "unknown"
        return FileUtils.sha256Hex(
            "seed-v2:$osName:$arch:${BuildArtifactLayout.envFingerprintParts(manifest, runtimeEnvHash, depsFingerprint)}"
        )
    }

    private fun pruneStaleBuildArtifacts(buildDir: File, moduleRoot: String, inputs: Map<String, String>) {
        val libDir = File(buildDir, "lib")
        val roots = listOf(libDir, File(libDir, "lean"), File(buildDir, "ir")).filter { it.isDirectory }
        if (roots.isEmpty()) return
        val expectedBases = inputs.keys
            .filter(BuildArtifactLayout::isCompilableSrcModule)
            .map { it.removePrefix("src/").removeSuffix(".lean") }
            .toSet()
        val subDirsToPrune = buildList {
            if (moduleRoot.isNotBlank()) add(moduleRoot)
            add("Targets")
        }
        for (root in roots) {
            val basePath = root.toPath()
            for (subName in subDirsToPrune) {
                val subDir = File(root, subName)
                if (!subDir.isDirectory) continue
                subDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = basePath.relativize(f.toPath()).toString().replace('\\', '/')
                    if (BuildArtifactLayout.stripArtifactExtensions(rel) !in expectedBases) f.delete()
                }
            }
            if (moduleRoot.isNotBlank() && moduleRoot !in expectedBases) {
                root.listFiles()?.forEach { f ->
                    if (f.isFile && BuildArtifactLayout.stripArtifactExtensions(f.name) == moduleRoot) {
                        f.delete()
                    }
                }
            }
        }
    }

    companion object {
        fun hasCompiledOlean(buildDir: File, srcPath: String): Boolean =
            BuildArtifactLayout.hasCompiledOlean(buildDir, srcPath, requireTrace = false)

        fun filterBuiltInputs(buildDir: File, inputs: Map<String, String>): Map<String, String> =
            inputs.filter { (path, _) -> hasCompiledOlean(buildDir, path) }
    }

    private fun materializeSeed(
        workDir: File,
        targetBuild: File,
        sourceBuild: File,
        moduleRoot: String,
        inputs: Map<String, String>,
    ): Boolean {
        val staged = File(workDir, ".lake/build.seed-${UUID.randomUUID()}")
        return try {
            FileUtils.copyDirectory(sourceBuild, staged)
            pruneStaleBuildArtifacts(staged, moduleRoot, inputs)
            targetBuild.parentFile?.mkdirs()
            val ok = staged.renameTo(targetBuild)
            if (!ok) FileUtils.deleteRecursivelySafe(staged)
            ok
        } catch (_: Throwable) {
            FileUtils.deleteRecursivelySafe(staged)
            false
        }
    }

    fun restoreSeed(
        workDir: File,
        verifiedOnly: Boolean,
        compatKey: String,
        inputs: Map<String, String>,
        moduleRoot: String = "",
    ): SeedRestoreResult {
        val targetBuild = File(workDir, ".lake/build")
        if (targetBuild.exists()) return SeedRestoreResult(false)

        val candidates = if (verifiedOnly) {
            listOfNotNull(verifiedPool.acquireBest(compatKey, inputs, isVerified = true))
        } else {
            listOfNotNull(
                diagPool.acquireBest(compatKey, inputs, isVerified = false),
                verifiedPool.acquireBest(compatKey, inputs, isVerified = true),
            ).sortedWith(
                compareByDescending<AcquiredSeed> { it.score }
                    .thenByDescending { it.isVerified }
                    .thenByDescending { it.savedAtMs }
                    .thenByDescending { it.seedModules }
            )
        }
        if (candidates.isEmpty()) return SeedRestoreResult(false)

        return try {
            for (cand in candidates) {
                if (materializeSeed(workDir, targetBuild, cand.buildDir, moduleRoot, inputs)) {
                    cand.pool.touch(cand.seedName)
                    return SeedRestoreResult(
                        restored = true,
                        pool = cand.poolName,
                        matchedModules = cand.score,
                        seedModules = cand.seedModules,
                        matchedPaths = cand.matchedPaths,
                    )
                }
            }
            SeedRestoreResult(false)
        } finally {
            candidates.forEach { it.close() }
        }
    }

    fun saveSeed(workDir: File, verified: Boolean, compatKey: String, inputs: Map<String, String>, slotKey: String = compatKey) {
        val built = File(workDir, ".lake/build")
        if (!built.isDirectory) return
        (if (verified) verifiedPool else diagPool).save(built, compatKey, inputs, slotKey)
    }
}
