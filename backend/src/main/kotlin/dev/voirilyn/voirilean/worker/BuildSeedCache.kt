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
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class SeedMetadata(
    val compatibilityKey: String,
    val inputs: Map<String, String>,
    val bytes: Long,
    val savedAtOrder: Long,
)

data class SeedRestoreResult(
    val restored: Boolean,
    val pool: String? = null,
    val matchedModules: Int = 0,
    val seedModules: Int = 0,
)

class BuildSeedCache(private val customCacheRoot: File? = null) {
    private val cacheRoot get() = customCacheRoot ?: File(dataDir, "cache")
    private val orderCounter = AtomicLong(System.currentTimeMillis() * 1000L)

    private fun nextOrder(): Long =
        orderCounter.updateAndGet { prev -> maxOf(System.currentTimeMillis() * 1000L, prev + 1L) }

    private data class CachedEntry(
        val metaMtime: Long,
        val meta: SeedMetadata,
    )

    private data class AcquiredSeed(
        val pool: SeedPool,
        val poolName: String,
        val seedName: String,
        val buildDir: File,
        val score: Int,
        val seedModules: Int,
        val isVerified: Boolean,
        val order: Long,
    ) : AutoCloseable {
        override fun close() = pool.release(seedName)
    }

    private inner class SeedPool(
        val subDir: String,
        private val maxEntries: () -> Int,
        private val maxBytes: () -> Long,
    ) {
        private val lock = Any()
        private val activeRestores = hashMapOf<String, Int>()
        private val metaCache = hashMapOf<String, CachedEntry>()
        @Volatile
        private var cleanedOrphans = false

        private fun rootDir(): File = File(cacheRoot, subDir).apply {
            mkdirs()
            if (!cleanedOrphans) {
                synchronized(lock) {
                    if (!cleanedOrphans) {
                        cleanedOrphans = true
                        listFiles()?.forEach { child ->
                            if (child.name.startsWith(".staging-") || child.name.startsWith(".evict-")) {
                                FileUtils.deleteRecursivelySafe(child)
                            }
                        }
                    }
                }
            }
        }

        private fun loadEffectiveEntryLocked(dir: File): CachedEntry? {
            val metaFile = File(dir, "meta.json")
            val buildDir = File(dir, "build")
            if (!metaFile.isFile || !buildDir.isDirectory) {
                metaCache.remove(dir.name)
                return null
            }
            val metaMtime = metaFile.lastModified()
            val cached = metaCache[dir.name]
            if (cached != null && cached.metaMtime == metaMtime) {
                return cached
            }
            val raw = runCatching { dataJson.decodeFromString<SeedMetadata>(metaFile.readText()) }.getOrNull()
                ?: run {
                    metaCache.remove(dir.name)
                    return null
                }
            if (raw.savedAtOrder <= 0L || raw.inputs.isEmpty() || !raw.inputs.keys.all { hasCompiledOlean(buildDir, it) }) {
                metaCache.remove(dir.name)
                return null
            }
            val entry = CachedEntry(
                metaMtime = metaMtime,
                meta = raw,
            )
            metaCache[dir.name] = entry
            return entry
        }

        fun acquireBest(compatKey: String, inputs: Map<String, String>, isVerified: Boolean): AcquiredSeed? {
            val root = rootDir()
            return synchronized(lock) {
                val dirs = root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
                data class Candidate(
                    val seedName: String,
                    val buildDir: File,
                    val score: Int,
                    val seedModules: Int,
                    val order: Long,
                )
                val best = dirs.mapNotNull { dir ->
                    val entry = loadEffectiveEntryLocked(dir) ?: return@mapNotNull null
                    if (entry.meta.compatibilityKey != compatKey || entry.meta.inputs.isEmpty()) return@mapNotNull null
                    val score = entry.meta.inputs.count { (k, v) -> inputs[k] == v }
                    Candidate(
                        seedName = dir.name,
                        buildDir = File(dir, "build"),
                        score = score,
                        seedModules = entry.meta.inputs.size,
                        order = entry.meta.savedAtOrder,
                    )
                }.sortedWith(
                    compareByDescending<Candidate> { it.score }
                        .thenByDescending { it.order }
                        .thenByDescending { it.seedModules }
                ).firstOrNull() ?: return@synchronized null

                activeRestores[best.seedName] = (activeRestores[best.seedName] ?: 0) + 1
                AcquiredSeed(
                    pool = this,
                    poolName = subDir,
                    seedName = best.seedName,
                    buildDir = best.buildDir,
                    score = best.score,
                    seedModules = best.seedModules,
                    isVerified = isVerified,
                    order = best.order,
                )
            }
        }

        fun release(seedName: String) {
            synchronized(lock) {
                val left = (activeRestores[seedName] ?: 1) - 1
                if (left <= 0) activeRestores.remove(seedName) else activeRestores[seedName] = left
            }
        }

        fun save(built: File, compatKey: String, inputs: Map<String, String>) {
            val builtInputs = filterBuiltInputs(built, inputs)
            if (builtInputs.isEmpty()) return

            val root = rootDir()
            val maxB = maxBytes()

            // Skip redundant disk copies if this pool already has a superset seed for the same compatibilityKey.
            val coveredByExisting = synchronized(lock) {
                val dirs = root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
                val superset = dirs.mapNotNull { dir ->
                    val entry = loadEffectiveEntryLocked(dir) ?: return@mapNotNull null
                    if (entry.meta.compatibilityKey != compatKey) return@mapNotNull null
                    if (builtInputs.size <= entry.meta.inputs.size &&
                        builtInputs.all { (k, v) -> entry.meta.inputs[k] == v }
                    ) {
                        dir to entry
                    } else {
                        null
                    }
                }.maxWithOrNull(
                    compareBy<Pair<File, CachedEntry>> { it.second.meta.inputs.size }
                        .thenBy { it.second.meta.savedAtOrder }
                )
                if (superset != null) {
                    val (dir, entry) = superset
                    val bumpedOrder = nextOrder()
                    val updatedMeta = entry.meta.copy(savedAtOrder = bumpedOrder)
                    val metaFile = File(dir, "meta.json")
                    FileUtils.atomicWriteText(metaFile, dataJson.encodeToString(updatedMeta))
                    dir.setLastModified(System.currentTimeMillis())
                    metaCache[dir.name] = CachedEntry(
                        metaMtime = metaFile.lastModified(),
                        meta = updatedMeta,
                    )
                    true
                } else {
                    false
                }
            }
            if (coveredByExisting) return

            val size = FileUtils.treeBytes(built)
            if (size > maxB) return

            val staging = File(root, ".staging-${UUID.randomUUID()}")
            val target = File(root, UUID.randomUUID().toString())
            val toDelete = mutableListOf<File>()
            try {
                val savedOrder = nextOrder()
                val meta = SeedMetadata(compatKey, builtInputs, size, savedAtOrder = savedOrder)
                FileUtils.copyDirectory(built, File(staging, "build"))
                FileUtils.atomicWriteText(File(staging, "meta.json"), dataJson.encodeToString(meta))
                synchronized(lock) {
                    if (staging.renameTo(target)) {
                        val metaMtime = File(target, "meta.json").lastModified()
                        metaCache[target.name] = CachedEntry(
                            metaMtime = metaMtime,
                            meta = meta,
                        )
                        toDelete.addAll(selectPruneCandidatesLocked(root, maxEntries(), maxB))
                    }
                }
            } finally {
                FileUtils.deleteRecursivelySafe(staging)
            }
            for (evicted in toDelete) FileUtils.deleteRecursivelySafe(evicted)
        }

        private fun selectPruneCandidatesLocked(root: File, maxE: Int, maxB: Long): List<File> {
            val dirs = root.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?: return emptyList()
            val presentNames = dirs.mapTo(hashSetOf()) { it.name }
            metaCache.keys.retainAll(presentNames)

            val valid = mutableListOf<Pair<File, CachedEntry>>()
            val invalid = mutableListOf<File>()
            for (dir in dirs) {
                val entry = loadEffectiveEntryLocked(dir)
                if (entry == null || entry.meta.inputs.isEmpty()) {
                    invalid.add(dir)
                } else {
                    valid.add(dir to entry)
                }
            }

            val newestDirName = valid.maxByOrNull { it.second.meta.savedAtOrder }?.first?.name
            val richestPerCompat = valid
                .groupBy { it.second.meta.compatibilityKey }
                .values
                .mapNotNull { group ->
                    group.maxWithOrNull(
                        compareBy<Pair<File, CachedEntry>> { it.second.meta.inputs.size }
                            .thenBy { it.second.meta.savedAtOrder }
                    )?.first?.name
                }
                .toSet()

            val orderedValid = valid.sortedWith(
                compareBy<Pair<File, CachedEntry>> { (dir, _) ->
                    when {
                        dir.name == newestDirName -> 0
                        dir.name in richestPerCompat -> 1
                        else -> 2
                    }
                }.thenByDescending { it.second.meta.savedAtOrder }
            )

            var kept = 0
            var used = 0L
            val evicted = mutableListOf<File>()
            for ((dir, entry) in orderedValid) {
                val size = entry.meta.bytes.coerceAtLeast(0L)
                val inUse = (activeRestores[dir.name] ?: 0) > 0
                if (!inUse && (kept >= maxE || used + size > maxB)) {
                    val tomb = File(root, ".evict-${dir.name}-${UUID.randomUUID().toString().take(8)}")
                    if (dir.renameTo(tomb)) {
                        metaCache.remove(dir.name)
                        evicted.add(tomb)
                    }
                } else {
                    kept++
                    used += size
                }
            }
            for (dir in invalid) {
                val inUse = (activeRestores[dir.name] ?: 0) > 0
                if (!inUse) {
                    val tomb = File(root, ".evict-${dir.name}-${UUID.randomUUID().toString().take(8)}")
                    if (dir.renameTo(tomb)) {
                        metaCache.remove(dir.name)
                        evicted.add(tomb)
                    }
                }
            }
            return evicted
        }
    }

    private val diagPool = SeedPool(
        subDir = "diagnostic",
        maxEntries = { capacityConfig.diagnosticCacheEntries },
        maxBytes = { capacityConfig.diagnosticCacheMaxBytes },
    )
    private val verifiedPool = SeedPool(
        subDir = "verified",
        maxEntries = { capacityConfig.verifiedSeedEntries },
        maxBytes = { capacityConfig.verifiedSeedMaxBytes },
    )

    /** Computes build-seed compatibility key directly from manifest blob hashes (no redundant disk hashing). */
    @JvmOverloads
    fun compatibilityKey(
        manifest: Map<String, FileEntry>,
        runtimeEnvHash: String?,
        depsFingerprint: String = "",
    ): String {
        val arch = System.getProperty("os.arch") ?: "unknown"
        val osName = System.getProperty("os.name") ?: "unknown"
        val tc = manifest["lean-toolchain"]?.sha256 ?: ""
        val lm = manifest["lake-manifest.json"]?.sha256 ?: ""
        val lf = manifest["lakefile.toml"]?.sha256 ?: ""
        return FileUtils.sha256Hex("seed-v2:$osName:$arch:${runtimeEnvHash ?: ""}:$tc:$lm:$lf:$depsFingerprint")
    }

    private fun pruneStaleBuildArtifacts(buildDir: File, moduleRoot: String, inputs: Map<String, String>) {
        val libDir = File(buildDir, "lib")
        val roots = listOf(libDir, File(libDir, "lean"), File(buildDir, "ir")).filter { it.isDirectory }
        if (roots.isEmpty()) return
        val expectedBases = inputs.keys
            .filter { it.startsWith("src/") && it.endsWith(".lean") }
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
                    if (stripArtifactExtensions(rel) !in expectedBases) f.delete()
                }
            }
            if (moduleRoot.isNotBlank() && moduleRoot !in expectedBases) {
                root.listFiles()?.forEach { f ->
                    if (f.isFile && stripArtifactExtensions(f.name) == moduleRoot) {
                        f.delete()
                    }
                }
            }
        }
    }

    private fun stripArtifactExtensions(rel: String): String {
        var cur = rel
        var changed = true
        while (changed) {
            changed = false
            for (ext in ARTIFACT_SUFFIXES) {
                if (cur.endsWith(ext) && cur.length > ext.length) {
                    cur = cur.removeSuffix(ext)
                    changed = true
                    break
                }
            }
        }
        return if (cur == rel) rel.substringBeforeLast('.') else cur
    }

    companion object {
        private val ARTIFACT_SUFFIXES = listOf(".hash", ".trace", ".o", ".c", ".ir", ".olean", ".ilean", ".arts", ".private", ".server")

        @JvmStatic
        fun hasCompiledOlean(buildDir: File, srcPath: String): Boolean {
            if (!srcPath.startsWith("src/") || !srcPath.endsWith(".lean")) return false
            val relOlean = srcPath.removePrefix("src/").removeSuffix(".lean") + ".olean"
            return File(buildDir, "lib/$relOlean").isFile || File(buildDir, "lib/lean/$relOlean").isFile
        }

        @JvmStatic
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

    @JvmOverloads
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
                    .thenByDescending { it.order }
            )
        }
        if (candidates.isEmpty()) return SeedRestoreResult(false)

        return try {
            for (cand in candidates) {
                if (materializeSeed(workDir, targetBuild, cand.buildDir, moduleRoot, inputs)) {
                    return SeedRestoreResult(
                        restored = true,
                        pool = cand.poolName,
                        matchedModules = cand.score,
                        seedModules = cand.seedModules,
                    )
                }
            }
            SeedRestoreResult(false)
        } finally {
            candidates.forEach { it.close() }
        }
    }

    fun saveSeed(workDir: File, verified: Boolean, compatKey: String, inputs: Map<String, String>) {
        val built = File(workDir, ".lake/build")
        if (!built.isDirectory) return
        (if (verified) verifiedPool else diagPool).save(built, compatKey, inputs)
    }
}
