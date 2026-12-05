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

@Serializable
data class SeedMetadata(
    val compatibilityKey: String,
    val inputs: Map<String, String>,
    val bytes: Long,
)

class BuildSeedCache(private val customCacheRoot: File? = null) {
    private val cacheRoot get() = customCacheRoot ?: File(dataDir, "cache")
    private val diagDir get() = File(cacheRoot, "diagnostic").apply { mkdirs() }
    private val verifiedDir get() = File(cacheRoot, "verified").apply { mkdirs() }
    private val diagLock = Any()
    private val verifiedLock = Any()
    private val activeDiagRestores = hashMapOf<String, Int>()
    private val activeVerifiedRestores = hashMapOf<String, Int>()

    private fun lockFor(verified: Boolean): Any = if (verified) verifiedLock else diagLock
    private fun activeRestoresFor(verified: Boolean): MutableMap<String, Int> =
        if (verified) activeVerifiedRestores else activeDiagRestores

    /** Computes build-seed compatibility key directly from manifest blob hashes (no redundant disk hashing). */
    fun compatibilityKey(manifest: Map<String, FileEntry>, runtimeEnvHash: String?): String {
        val arch = System.getProperty("os.arch") ?: "unknown"
        val osName = System.getProperty("os.name") ?: "unknown"
        val tc = manifest["lean-toolchain"]?.sha256 ?: ""
        val lm = manifest["lake-manifest.json"]?.sha256 ?: ""
        val lf = manifest["lakefile.toml"]?.sha256 ?: manifest["lakefile.lean"]?.sha256 ?: ""
        return FileUtils.sha256Hex("$osName:$arch:${runtimeEnvHash ?: ""}:$tc:$lm:$lf")
    }

    private fun pruneStaleBuildArtifacts(buildDir: File, inputs: Map<String, String>) {
        val libDir = File(buildDir, "lib")
        if (!libDir.isDirectory) return
        val expectedBases = inputs.keys
            .filter {
                (it.startsWith("src/Impl/") || it.startsWith("src/Targets/") || it.startsWith("src/Specs/")) &&
                    it.endsWith(".lean")
            }
            .map { it.removePrefix("src/").removeSuffix(".lean") }
            .toSet()
        // Support both legacy `.lake/build/lib/{Impl,Targets,Specs}` and Lean 4.16+ `.lake/build/lib/lean/{Impl,Targets,Specs}`.
        val libRoots = listOf(libDir, File(libDir, "lean")).filter { it.isDirectory }
        for (root in libRoots) {
            val basePath = root.toPath()
            for (subName in listOf("Impl", "Targets", "Specs")) {
                val subDir = File(root, subName)
                if (!subDir.isDirectory) continue
                subDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = basePath.relativize(f.toPath()).toString().replace('\\', '/')
                    val stem = rel.substringBefore('.')
                    if (stem !in expectedBases) {
                        f.delete()
                    }
                }
            }
        }
    }

    fun restoreSeed(workDir: File, verifiedOnly: Boolean, compatKey: String, inputs: Map<String, String>): Boolean {
        val targetBuild = File(workDir, ".lake/build")
        if (targetBuild.exists()) return false
        if (verifiedOnly) {
            return restoreFromDir(workDir, targetBuild, verified = true, compatKey = compatKey, inputs = inputs)
        }
        return restoreFromDir(workDir, targetBuild, verified = false, compatKey = compatKey, inputs = inputs) ||
            restoreFromDir(workDir, targetBuild, verified = true, compatKey = compatKey, inputs = inputs)
    }

    private fun restoreFromDir(
        workDir: File,
        targetBuild: File,
        verified: Boolean,
        compatKey: String,
        inputs: Map<String, String>,
    ): Boolean {
        val root = if (verified) verifiedDir else diagDir
        val lock = lockFor(verified)
        val activeMap = activeRestoresFor(verified)
        val chosen: Pair<String, File> = synchronized(lock) {
            val candidates = root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
                .mapNotNull { dir ->
                    val metaFile = File(dir, "meta.json")
                    val buildDir = File(dir, "build")
                    if (!metaFile.isFile || !buildDir.isDirectory) return@mapNotNull null
                    val meta = runCatching { dataJson.decodeFromString<SeedMetadata>(metaFile.readText()) }.getOrNull()
                        ?: return@mapNotNull null
                    if (meta.compatibilityKey != compatKey) return@mapNotNull null
                    val score = inputs.count { (k, v) -> meta.inputs[k] == v }
                    Triple(score, dir.lastModified(), dir.name to buildDir)
                }
                .sortedWith(compareByDescending<Triple<Int, Long, Pair<String, File>>> { it.first }.thenByDescending { it.second })
            val hit = candidates.firstOrNull()?.third ?: return false
            activeMap[hit.first] = (activeMap[hit.first] ?: 0) + 1
            hit
        }
        val (seedName, best) = chosen
        val staged = File(workDir, ".lake/build.seed-${UUID.randomUUID()}")
        return try {
            FileUtils.copyDirectory(best, staged)
            pruneStaleBuildArtifacts(staged, inputs)
            targetBuild.parentFile?.mkdirs()
            val ok = staged.renameTo(targetBuild)
            if (!ok) FileUtils.deleteRecursivelySafe(staged)
            ok
        } catch (_: Throwable) {
            FileUtils.deleteRecursivelySafe(staged)
            false
        } finally {
            synchronized(lock) {
                val left = (activeMap[seedName] ?: 1) - 1
                if (left <= 0) activeMap.remove(seedName) else activeMap[seedName] = left
            }
        }
    }

    fun saveSeed(
        workDir: File,
        verified: Boolean,
        compatKey: String,
        inputs: Map<String, String>,
    ) {
        val built = File(workDir, ".lake/build")
        if (!built.isDirectory) return
        val root = if (verified) verifiedDir else diagDir
        val maxEntries = if (verified) capacityConfig.verifiedSeedEntries else capacityConfig.diagnosticCacheEntries
        val maxBytes = if (verified) capacityConfig.verifiedSeedMaxBytes else capacityConfig.diagnosticCacheMaxBytes
        val size = FileUtils.treeBytes(built)
        if (size > maxBytes) return

        val staging = File(root, ".staging-${UUID.randomUUID()}")
        val target = File(root, UUID.randomUUID().toString())
        val toDelete = mutableListOf<File>()
        try {
            FileUtils.copyDirectory(built, File(staging, "build"))
            val meta = SeedMetadata(compatKey, inputs, size)
            FileUtils.atomicWriteText(File(staging, "meta.json"), dataJson.encodeToString(meta))
            val lock = lockFor(verified)
            val activeMap = activeRestoresFor(verified)
            synchronized(lock) {
                if (staging.renameTo(target)) {
                    toDelete.addAll(selectPruneCandidatesLocked(root, maxEntries, maxBytes, activeMap))
                }
            }
        } finally {
            FileUtils.deleteRecursivelySafe(staging)
        }
        for (evicted in toDelete) {
            FileUtils.deleteRecursivelySafe(evicted)
        }
    }

    /**
     * Selects expired seed directories and atomically renames them to hidden `.evict-*`
     * while holding the lock, so the actual recursive disk deletion runs lock-free outside `synchronized`.
     */
    private fun selectPruneCandidatesLocked(
        root: File,
        maxEntries: Int,
        maxBytes: Long,
        activeMap: Map<String, Int>,
    ): List<File> {
        val dirs = root.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedByDescending { it.lastModified() }
            ?: return emptyList()
        var used = 0L
        val evicted = mutableListOf<File>()
        dirs.forEachIndexed { idx, dir ->
            val metaSize = runCatching {
                val metaFile = File(dir, "meta.json")
                if (metaFile.isFile) dataJson.decodeFromString<SeedMetadata>(metaFile.readText()).bytes else null
            }.getOrNull()
            val size = metaSize ?: 0L
            val inUse = (activeMap[dir.name] ?: 0) > 0
            if (!inUse && (idx >= maxEntries || used + size > maxBytes)) {
                val tomb = File(root, ".evict-${dir.name}-${UUID.randomUUID().toString().take(8)}")
                if (dir.renameTo(tomb)) {
                    evicted.add(tomb)
                }
            } else {
                used += size
            }
        }
        return evicted
    }
}
