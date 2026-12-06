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

    private inner class SeedPool(
        private val subDir: String,
        private val maxEntries: () -> Int,
        private val maxBytes: () -> Long,
    ) {
        private val lock = Any()
        private val activeRestores = hashMapOf<String, Int>()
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

        fun restore(workDir: File, targetBuild: File, compatKey: String, inputs: Map<String, String>): Boolean {
            val root = rootDir()
            val chosen: Pair<String, File> = synchronized(lock) {
                val hit = root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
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
                    .firstOrNull()?.third ?: return false
                activeRestores[hit.first] = (activeRestores[hit.first] ?: 0) + 1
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
                    val left = (activeRestores[seedName] ?: 1) - 1
                    if (left <= 0) activeRestores.remove(seedName) else activeRestores[seedName] = left
                }
            }
        }

        fun save(built: File, compatKey: String, inputs: Map<String, String>) {
            val root = rootDir()
            val maxB = maxBytes()
            val size = FileUtils.treeBytes(built)
            if (size > maxB) return

            val staging = File(root, ".staging-${UUID.randomUUID()}")
            val target = File(root, UUID.randomUUID().toString())
            val toDelete = mutableListOf<File>()
            try {
                FileUtils.copyDirectory(built, File(staging, "build"))
                FileUtils.atomicWriteText(File(staging, "meta.json"), dataJson.encodeToString(SeedMetadata(compatKey, inputs, size)))
                synchronized(lock) {
                    if (staging.renameTo(target)) {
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
                ?.sortedByDescending { it.lastModified() }
                ?: return emptyList()
            var kept = 0
            var used = 0L
            val evicted = mutableListOf<File>()
            for (dir in dirs) {
                val size = runCatching {
                    val metaFile = File(dir, "meta.json")
                    if (metaFile.isFile) dataJson.decodeFromString<SeedMetadata>(metaFile.readText()).bytes else 0L
                }.getOrDefault(0L)
                val inUse = (activeRestores[dir.name] ?: 0) > 0
                if (!inUse && (kept >= maxE || used + size > maxB)) {
                    val tomb = File(root, ".evict-${dir.name}-${UUID.randomUUID().toString().take(8)}")
                    if (dir.renameTo(tomb)) evicted.add(tomb)
                } else {
                    kept++
                    used += size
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
        val libRoots = listOf(libDir, File(libDir, "lean")).filter { it.isDirectory }
        for (root in libRoots) {
            val basePath = root.toPath()
            for (subName in listOf("Impl", "Targets", "Specs")) {
                val subDir = File(root, subName)
                if (!subDir.isDirectory) continue
                subDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = basePath.relativize(f.toPath()).toString().replace('\\', '/')
                    if (stripArtifactExtensions(rel) !in expectedBases) f.delete()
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
    }

    fun restoreSeed(workDir: File, verifiedOnly: Boolean, compatKey: String, inputs: Map<String, String>): Boolean {
        val targetBuild = File(workDir, ".lake/build")
        if (targetBuild.exists()) return false
        if (verifiedOnly) return verifiedPool.restore(workDir, targetBuild, compatKey, inputs)
        return diagPool.restore(workDir, targetBuild, compatKey, inputs) ||
            verifiedPool.restore(workDir, targetBuild, compatKey, inputs)
    }

    fun saveSeed(workDir: File, verified: Boolean, compatKey: String, inputs: Map<String, String>) {
        val built = File(workDir, ".lake/build")
        if (!built.isDirectory) return
        (if (verified) verifiedPool else diagPool).save(built, compatKey, inputs)
    }
}
