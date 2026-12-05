package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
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
    val sourceTreeHash: String,
    val inputs: Map<String, String>,
    val bytes: Long,
)

class BuildSeedCache {
    private val cacheRoot get() = File(dataDir, "cache")
    private val diagDir get() = File(cacheRoot, "diagnostic").apply { mkdirs() }
    private val verifiedDir get() = File(cacheRoot, "verified").apply { mkdirs() }
    private val diagLock = Any()
    private val verifiedLock = Any()

    private fun lockFor(verified: Boolean): Any = if (verified) verifiedLock else diagLock

    fun compatibilityKey(workDir: File, runtimeLockSha: String?): String {
        val arch = System.getProperty("os.arch") ?: "unknown"
        val osName = System.getProperty("os.name") ?: "unknown"
        val tc = File(workDir, "lean-toolchain").takeIf { it.isFile }?.let(FileUtils::sha256File) ?: ""
        val lm = File(workDir, "lake-manifest.json").takeIf { it.isFile }?.let(FileUtils::sha256File) ?: ""
        val lf = (File(workDir, "lakefile.toml").takeIf { it.isFile } ?: File(workDir, "lakefile.lean").takeIf { it.isFile })
            ?.let(FileUtils::sha256File) ?: ""
        return FileUtils.sha256Hex("$osName:$arch:${runtimeLockSha ?: ""}:$tc:$lm:$lf")
    }

    private fun pruneStaleBuildArtifacts(buildDir: File, inputs: Map<String, String>) {
        val libDir = File(buildDir, "lib")
        if (!libDir.isDirectory) return
        val expectedBases = inputs.keys
            .filter { (it.startsWith("src/Impl/") || it.startsWith("src/Targets/")) && it.endsWith(".lean") }
            .map { it.removePrefix("src/").removeSuffix(".lean") }
            .toSet()
        for (subName in listOf("Impl", "Targets")) {
            val subDir = File(libDir, subName)
            if (!subDir.isDirectory) continue
            val basePath = libDir.toPath()
            subDir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = basePath.relativize(f.toPath()).toString().replace('\\', '/')
                val stem = rel.substringBefore('.')
                if (stem !in expectedBases) {
                    f.delete()
                }
            }
        }
    }

    fun restoreSeed(workDir: File, verifiedOnly: Boolean, compatKey: String, inputs: Map<String, String>): Boolean {
        val targetBuild = File(workDir, ".lake/build")
        if (targetBuild.exists()) return false
        val root = if (verifiedOnly) verifiedDir else diagDir
        val best = synchronized(lockFor(verifiedOnly)) {
            val candidates = root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
                .mapNotNull { dir ->
                    val metaFile = File(dir, "meta.json")
                    val buildDir = File(dir, "build")
                    if (!metaFile.isFile || !buildDir.isDirectory) return@mapNotNull null
                    val meta = runCatching { dataJson.decodeFromString<SeedMetadata>(metaFile.readText()) }.getOrNull()
                        ?: return@mapNotNull null
                    if (meta.compatibilityKey != compatKey) return@mapNotNull null
                    val score = inputs.count { (k, v) -> meta.inputs[k] == v }
                    Triple(score, dir.lastModified(), buildDir)
                }
                .sortedWith(compareByDescending<Triple<Int, Long, File>> { it.first }.thenByDescending { it.second })
            candidates.firstOrNull()?.third
        } ?: return false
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
        }
    }

    fun saveSeed(
        workDir: File,
        verified: Boolean,
        compatKey: String,
        treeHash: String,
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
        try {
            FileUtils.copyDirectory(built, File(staging, "build"))
            val meta = SeedMetadata(compatKey, treeHash, inputs, size)
            FileUtils.atomicWriteText(File(staging, "meta.json"), dataJson.encodeToString(meta))
            synchronized(lockFor(verified)) {
                if (staging.renameTo(target)) {
                    pruneDir(root, maxEntries, maxBytes)
                }
            }
        } finally {
            FileUtils.deleteRecursivelySafe(staging)
        }
    }

    private fun pruneDir(root: File, maxEntries: Int, maxBytes: Long) {
        val dirs = root.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        var used = 0L
        dirs.forEachIndexed { idx, dir ->
            val size = FileUtils.treeBytes(dir)
            if (idx >= maxEntries || used + size > maxBytes) {
                FileUtils.deleteRecursivelySafe(dir)
            } else {
                used += size
            }
        }
    }
}
