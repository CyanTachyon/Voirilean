package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.LocalToolchainSpec
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataClass.RuntimeEnvSnapshot
import dev.voirilyn.voirilean.dataClass.RuntimeSourceSpec
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.source.LakefileToml
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.ArchiveDownloader
import dev.voirilyn.voirilean.utils.ArchiveKind
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HostOs
import dev.voirilyn.voirilean.workDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import io.airlift.compress.zstd.ZstdInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

class ToolchainManager {
    private val logger = VoirileanLogger.getLogger<ToolchainManager>()

    @Serializable
    data class ReadyMarker(
        val runtimeEnvHash: String,
        val leanToolchain: String,
        val preparedAt: String,
        val layoutVersion: Int,
    )

    data class ResolvedExecutables(
        val lakeExe: String,
        val leanExe: String,
        val toolchainDir: String? = null,
    )

    private val envMutexes = ConcurrentHashMap<String, Mutex>()
    private val pkgMutexes = ConcurrentHashMap<String, Mutex>()
    private val toolchainMutexes = ConcurrentHashMap<String, Mutex>()
    private val warmupBuildMutex = Mutex()
    private val readyMarkers = ConcurrentHashMap<String, ReadyMarker>()
    private val preparing = ConcurrentHashMap.newKeySet<String>()
    private val failedReasons = ConcurrentHashMap<String, String>()
    private val versionsByEnv = ConcurrentHashMap<String, String>()

    private fun resolveExePath(raw: String): String {
        if (!raw.contains('/') && !raw.contains('\\')) return raw
        val f = File(raw)
        return if (f.isAbsolute) f.absolutePath else File(workDir, raw).canonicalPath
    }

    private val toolchainsRoot: File get() = FileUtils.resolvePath(workDir, runtimeConfig.toolchainsDir).apply { mkdirs() }
    private val packagesRoot: File get() = FileUtils.resolvePath(workDir, runtimeConfig.packagesDir).apply { mkdirs() }
    private val packageStoreRoot: File get() = File(packagesRoot, PACKAGE_STORE_DIR).apply { mkdirs() }

    fun scanExistingEnvs() {
        readyMarkers.clear()
        val root = packagesRoot
        if (!root.isDirectory) return
        val upgradeKeepEnvs = hashSetOf<String>()
        root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.forEach { dir ->
            val markerFile = File(dir, ".ready.json")
            if (markerFile.isFile) {
                runCatching {
                    val m = dataJson.decodeFromString<ReadyMarker>(markerFile.readText())
                    if (dir.name == m.runtimeEnvHash && m.leanToolchain.isNotBlank()) {
                        versionsByEnv[m.runtimeEnvHash] = m.leanToolchain
                    }
                    val err = when {
                        m.layoutVersion != CURRENT_LAYOUT_VERSION ->
                            "layout version mismatch (${m.layoutVersion} != $CURRENT_LAYOUT_VERSION)"
                        dir.name != m.runtimeEnvHash ->
                            "directory hash mismatch (${dir.name} != ${m.runtimeEnvHash})"
                        else -> diagnoseEnvHealth(m.runtimeEnvHash, m)
                    }
                    if (err == null) {
                        readyMarkers[m.runtimeEnvHash] = m
                    } else {
                        if (m.layoutVersion in 2 until CURRENT_LAYOUT_VERSION && dir.name == m.runtimeEnvHash) {
                            upgradeKeepEnvs.add(dir.name)
                        }
                        logger.warning(
                            "Invalidating stale runtime marker for env ${m.runtimeEnvHash.take(12)} (${m.leanToolchain}): $err"
                        )
                        markerFile.delete()
                    }
                }.onFailure { err ->
                    logger.warning("Invalidating incompatible runtime marker in ${dir.name}: ${err.message}")
                    markerFile.delete()
                }
            }
        }
        val gcCount = gcUnusedStorePackages(root, readyMarkers.keys + upgradeKeepEnvs)
        if (gcCount > 0) {
            logger.info("Removed $gcCount unreferenced package store directories")
        }
        logger.info("Scanned existing runtime environments: ready=${readyMarkers.keys.size}")
    }

    fun listPreparingEnvs(): List<String> = preparing.toList().sorted()
    fun envVersion(envHash: String): String? = versionsByEnv[envHash] ?: readyMarkers[envHash]?.leanToolchain

    private fun diagnoseExecutableHealth(envHash: String, leanToolchain: String): String? {
        val execs = runCatching { resolveExecutables(envHash, leanToolchain) }.getOrElse {
            return it.message ?: "Toolchain binaries missing"
        }
        if ((execs.lakeExe.contains('/') || execs.lakeExe.contains('\\')) && !File(execs.lakeExe).isFile) {
            return "Missing lake binary: ${execs.lakeExe}"
        }
        if ((execs.leanExe.contains('/') || execs.leanExe.contains('\\')) && !File(execs.leanExe).isFile) {
            return "Missing lean binary: ${execs.leanExe}"
        }
        return null
    }

    private fun diagnoseEnvHealth(envHash: String, marker: ReadyMarker): String? =
        diagnoseExecutableHealth(envHash, marker.leanToolchain)
            ?: diagnosePackageEnvHealth(File(packagesRoot, envHash))

    fun invalidateEnv(envHash: String, reason: String): Boolean {
        if (envHash in preparing) return false
        val removed = readyMarkers.remove(envHash)
        val markerFile = File(File(packagesRoot, envHash), ".ready.json")
        val deleted = if (envHash !in preparing && markerFile.isFile) markerFile.delete() else false
        if (removed != null || deleted) {
            logger.warning("Invalidated runtime environment ${envHash.take(12)}: $reason")
            return true
        }
        return false
    }

    fun ensureReadyEnvHealthy(envHash: String): String? {
        val marker = readyMarkers[envHash] ?: return "Runtime env ${envHash.take(12)} not ready on worker"
        val err = diagnoseEnvHealth(envHash, marker) ?: return null
        invalidateEnv(envHash, err)
        return "Runtime env ${envHash.take(12)} invalidated ($err)"
    }

    fun runtimeSnapshot(): RuntimeEnvSnapshot =
        RuntimeEnvSnapshot(readyMarkers.keys.sorted(), listPreparingEnvs(), failedReasons.toMap(), versionsByEnv.toMap())

    fun isReady(envHash: String): Boolean = readyMarkers.containsKey(envHash)

    private fun sanitizedVersion(leanToolchain: String): String =
        leanToolchain.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun offlineSpecFor(leanToolchain: String): LocalToolchainSpec? {
        val norm = leanToolchain.trim()
        return runtimeConfig.offlineLocalToolchains[norm]
            ?: runtimeConfig.offlineLocalToolchains[norm.substringAfter(':')]
            ?: runtimeConfig.offlineLocalToolchains["*"]
    }

    private fun findBinExecutable(binDir: File, baseName: String): File? {
        if (HostOs.isWindows) {
            File(binDir, "$baseName.exe").takeIf { it.isFile }?.let { return it }
        }
        return File(binDir, baseName).takeIf { it.isFile }
    }

    private fun findToolchainPair(dir: File): ResolvedExecutables? {
        val bin = File(dir, "bin")
        val lake = findBinExecutable(bin, "lake") ?: return null
        val lean = findBinExecutable(bin, "lean") ?: return null
        return ResolvedExecutables(lake.absolutePath, lean.absolutePath, dir.absolutePath)
    }

    private fun resolveExecutablesOrNull(leanToolchain: String): ResolvedExecutables? {
        offlineSpecFor(leanToolchain)?.let { spec ->
            val tcDir = spec.toolchainDir.takeIf { it.isNotBlank() }?.let { FileUtils.resolvePath(workDir, it).canonicalPath }
            return ResolvedExecutables(resolveExePath(spec.lakePath), resolveExePath(spec.leanPath), tcDir)
        }
        return findToolchainPair(File(toolchainsRoot, sanitizedVersion(leanToolchain)))
    }

    fun resolveExecutables(envHash: String, leanToolchain: String): ResolvedExecutables =
        resolveExecutablesOrNull(leanToolchain)
            ?: error("No local or cached toolchain available for '$leanToolchain' (env=${envHash.take(12)})")

    companion object {
        const val CURRENT_LAYOUT_VERSION = 3
        const val PACKAGE_STORE_DIR = ".store"
        const val PKG_READY_FILE = ".pkg-ready.json"
        const val PKG_READY_MARKER = "v2\n"

        fun hasExternalPackages(lakefileToml: String, lakeManifestJson: String?): Boolean {
            return SourceStore.extractCanonicalLakeRequires(lakefileToml).isNotBlank() ||
                SourceStore.extractCanonicalManifestPackages(lakeManifestJson).isNotBlank()
        }

        fun requiresMathlibCache(
            lakefileToml: String,
            lakeManifestJson: String?,
            pkgWorkDir: File? = null,
        ): Boolean {
            if (pkgWorkDir != null && File(pkgWorkDir, ".lake/packages/mathlib").isDirectory) return true
            val requires = SourceStore.extractCanonicalLakeRequires(lakefileToml)
            if (Regex("""(?mi)^name\s*=\s*(?:"mathlib"|'mathlib')\s*$""").containsMatchIn(requires)) return true
            val manifestPkgs = SourceStore.extractCanonicalManifestPackages(lakeManifestJson)
            if (manifestPkgs.contains("\"name\":\"mathlib\"")) return true
            return false
        }

        fun isMathlibDirHealthy(mathlibDir: File): Boolean {
            val mathlibBuildLib = File(mathlibDir, ".lake/build/lib")
            val candidates = listOf(mathlibBuildLib, File(mathlibBuildLib, "lean"))
            return candidates.any { root ->
                File(root, "Mathlib.olean").isFile &&
                    File(root, "Mathlib.trace").isFile &&
                    File(root, "Mathlib/Init.olean").isFile &&
                    File(root, "Mathlib/Init.trace").isFile
            }
        }

        fun isMathlibCacheHealthy(pkgOrWorkDir: File): Boolean =
            isMathlibDirHealthy(File(pkgOrWorkDir, ".lake/packages/mathlib"))

        fun isStorePackageReusable(storeDir: File, pkgName: String): Boolean =
            storeDir.isDirectory && File(storeDir, PKG_READY_FILE).isFile &&
                (!pkgName.equals("mathlib", ignoreCase = true) || isMathlibDirHealthy(storeDir))

        fun isStorePackageHealthy(storeDir: File, pkgName: String): Boolean =
            isStorePackageReusable(storeDir, pkgName) &&
                runCatching { File(storeDir, PKG_READY_FILE).readText().trim() == PKG_READY_MARKER.trim() }.getOrDefault(false)

        fun externalBuildTargets(pkgWorkDir: File, lakefileToml: String): List<String> {
            val dirs = File(pkgWorkDir, ".lake/packages").listFiles()?.filter { it.isDirectory } ?: return emptyList()
            return LakefileToml.extractExternalDependencies(lakefileToml).mapNotNull { dep ->
                dirs.firstOrNull { it.name.equals(dep.name, ignoreCase = true) }?.name?.let { "@$it" }
            }.distinct()
        }

        fun computePackageStoreKeys(leanToolchain: String, pkgWorkDir: File): Map<String, String> {
            val rootManifestFile = File(pkgWorkDir, "lake-manifest.json")
            if (!rootManifestFile.isFile) return emptyMap()
            val rootObj = runCatching { dataJson.parseToJsonElement(rootManifestFile.readText()) as? JsonObject }.getOrNull()
                ?: return emptyMap()
            val pkgArr = rootObj["packages"] as? JsonArray ?: return emptyMap()
            data class GitPkg(val name: String, val url: String, val rev: String, val subDir: String?, val manifestFile: String)
            val gitPkgs = linkedMapOf<String, GitPkg>()
            for (el in pkgArr) {
                val obj = el as? JsonObject ?: continue
                if ((obj["type"] as? JsonPrimitive)?.content != "git") continue
                val name = (obj["name"] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val url = (obj["url"] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val rev = (obj["rev"] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val subDir = (obj["subDir"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                val manifestFile = (obj["manifestFile"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "lake-manifest.json"
                gitPkgs[name] = GitPkg(name, url, rev, subDir, manifestFile)
            }
            if (gitPkgs.isEmpty()) return emptyMap()

            val tc = leanToolchain.trim()
            val result = linkedMapOf<String, String>()
            for (pkg in gitPkgs.values) {
                val pkgDir = File(pkgWorkDir, ".lake/packages/${pkg.name}")
                if (!pkgDir.isDirectory) continue
                val subBase = pkg.subDir?.let { File(pkgDir, it) }?.takeIf { it.isDirectory } ?: pkgDir
                val ownManifest = File(subBase, pkg.manifestFile).takeIf { it.isFile }
                    ?: File(pkgDir, pkg.manifestFile).takeIf { it.isFile }
                val depNames: List<String> = if (ownManifest != null) {
                    val ownObj = runCatching { dataJson.parseToJsonElement(ownManifest.readText()) as? JsonObject }.getOrNull()
                    val ownArr = ownObj?.get("packages") as? JsonArray
                    ownArr?.mapNotNull { (it as? JsonObject)?.get("name")?.let { n -> (n as? JsonPrimitive)?.content?.trim() } }
                        ?.filter { it.isNotEmpty() && it != pkg.name }
                        .orEmpty()
                } else {
                    val hasRequires = listOf(File(subBase, "lakefile.toml"), File(subBase, "lakefile.lean"))
                        .any { f -> f.isFile && runCatching { "require" in f.readText() }.getOrDefault(false) }
                    if (hasRequires) gitPkgs.keys.filter { it != pkg.name } else emptyList()
                }
                val payload = buildString {
                    append("pkg-v1\n").append(tc).append('\n')
                    append(pkg.name).append('\n').append(pkg.url).append('\n')
                    append(pkg.rev).append('\n').append(pkg.subDir ?: "").append('\n')
                    for (dep in depNames.distinct().sorted()) {
                        append(dep).append('=').append(gitPkgs[dep]?.rev ?: "missing").append('\n')
                    }
                }
                result[pkg.name] = FileUtils.sha256Hex(payload)
            }
            return result
        }

        fun replaceDirWithSymlink(targetDir: File, linkTarget: File): Boolean {
            val parent = targetDir.parentFile ?: return false
            val canonicalTarget = linkTarget.canonicalFile.toPath()
            val tmpLink = File(parent, ".link-${targetDir.name}-${System.nanoTime()}").toPath()
            return try {
                Files.createSymbolicLink(tmpLink, canonicalTarget)
                FileUtils.deleteRecursivelySafe(targetDir)
                Files.move(tmpLink, targetDir.toPath(), StandardCopyOption.REPLACE_EXISTING)
                true
            } catch (_: Throwable) {
                runCatching { Files.deleteIfExists(tmpLink) }
                false
            }
        }

        fun reuseHealthyStorePackages(
            pkgWorkDir: File,
            storeRoot: File,
            storeKeys: Map<String, String>,
        ): Set<String> {
            val reused = linkedSetOf<String>()
            for ((pkgName, pkgKey) in storeKeys) {
                val pkgDir = File(pkgWorkDir, ".lake/packages/$pkgName")
                if (!pkgDir.exists() || Files.isSymbolicLink(pkgDir.toPath())) continue
                val storeDir = File(storeRoot, pkgKey)
                if (isStorePackageReusable(storeDir, pkgName) && replaceDirWithSymlink(pkgDir, storeDir)) {
                    reused.add(pkgName)
                }
            }
            return reused
        }

        suspend fun promotePackagesToStore(
            pkgWorkDir: File,
            storeRoot: File,
            storeKeys: Map<String, String>,
            pkgMutexes: ConcurrentHashMap<String, Mutex>,
        ) {
            storeRoot.mkdirs()
            for ((pkgName, pkgKey) in storeKeys) {
                val pkgDir = File(pkgWorkDir, ".lake/packages/$pkgName")
                if (!pkgDir.isDirectory || Files.isSymbolicLink(pkgDir.toPath())) continue
                if (pkgName.equals("mathlib", ignoreCase = true) && !isMathlibDirHealthy(pkgDir)) continue
                val mutex = pkgMutexes.computeIfAbsent(pkgKey) { Mutex() }
                mutex.withLock {
                    if (!pkgDir.isDirectory || Files.isSymbolicLink(pkgDir.toPath())) return@withLock
                    val storeDir = File(storeRoot, pkgKey)
                    if (isStorePackageHealthy(storeDir, pkgName)) {
                        replaceDirWithSymlink(pkgDir, storeDir)
                        return@withLock
                    }
                    // Probe symlink capability before moving pkgDir (graceful fallback on restricted Windows hosts).
                    val probe = File(pkgDir.parentFile, ".symprobe-${System.nanoTime()}").toPath()
                    val canSymlink = runCatching { Files.createSymbolicLink(probe, storeRoot.canonicalFile.toPath()); true }
                        .getOrDefault(false)
                    runCatching { Files.deleteIfExists(probe) }
                    if (!canSymlink) return@withLock

                    if (storeDir.exists()) FileUtils.deleteRecursivelySafe(storeDir)
                    val markerFile = File(pkgDir, PKG_READY_FILE)
                    FileUtils.atomicWriteText(markerFile, PKG_READY_MARKER)
                    if (pkgDir.renameTo(storeDir)) {
                        runCatching { Files.createSymbolicLink(pkgDir.toPath(), storeDir.canonicalFile.toPath()) }
                            .onFailure { storeDir.renameTo(pkgDir) }
                    } else {
                        markerFile.delete()
                    }
                }
            }
        }

        fun roBindDirsForEnvDir(envDir: File): List<File> = buildList {
            if (envDir.isDirectory) add(envDir.canonicalFile)
            File(envDir, ".lake/packages").listFiles()?.forEach { pkg ->
                val target = runCatching { pkg.canonicalFile }.getOrNull()
                if (target != null && target.isDirectory && target != envDir.canonicalFile) {
                    add(target)
                }
            }
        }.distinct()

        fun gcUnusedStorePackages(packagesRootDir: File, activeEnvHashes: Set<String>): Int {
            val storeRoot = File(packagesRootDir, PACKAGE_STORE_DIR)
            if (!storeRoot.isDirectory) return 0
            val referenced = hashSetOf<String>()
            for (envHash in activeEnvHashes) {
                File(File(packagesRootDir, envHash), ".lake/packages").listFiles()?.forEach { pkg ->
                    runCatching { pkg.canonicalPath }.getOrNull()?.let(referenced::add)
                }
            }
            var deleted = 0
            storeRoot.listFiles()?.filter { it.isDirectory }?.forEach { storeEntry ->
                val canon = runCatching { storeEntry.canonicalPath }.getOrNull() ?: return@forEach
                if (canon !in referenced) {
                    runCatching {
                        FileUtils.deleteRecursivelySafe(storeEntry)
                        deleted++
                    }
                }
            }
            return deleted
        }

        fun diagnosePackageEnvHealth(
            pkgWorkDir: File,
            lakefileToml: String? = null,
            lakeManifestJson: String? = null,
        ): String? {
            if (!pkgWorkDir.isDirectory) return "Package runtime directory does not exist"
            val effectiveLakefile = lakefileToml
                ?: File(pkgWorkDir, "lakefile.toml").takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
                ?: return "Missing lakefile.toml in package runtime directory"
            val effectiveManifest = lakeManifestJson
                ?: File(pkgWorkDir, "lake-manifest.json").takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
            if (hasExternalPackages(effectiveLakefile, effectiveManifest)) {
                val pkgsDir = File(pkgWorkDir, ".lake/packages")
                if (!pkgsDir.isDirectory || pkgsDir.listFiles()?.any { it.isDirectory } != true) {
                    return "Missing materialized .lake/packages directory"
                }
            }
            if (requiresMathlibCache(effectiveLakefile, effectiveManifest, pkgWorkDir)) {
                if (!File(pkgWorkDir, ".lake/packages/mathlib").isDirectory) {
                    return "Missing .lake/packages/mathlib directory"
                }
                if (!isMathlibCacheHealthy(pkgWorkDir)) {
                    return "Missing precompiled Mathlib cache artifacts (.lake/packages/mathlib/.lake/build/lib/Mathlib.olean)"
                }
            }
            return null
        }

        fun linkOrCopyPackagesFromRoot(packagesRootDir: File, lockSha: String, targetWorkDir: File) {
            val lockBase = File(packagesRootDir, lockSha)
            val manifestInLock = File(lockBase, "lake-manifest.json")
            val targetManifest = File(targetWorkDir, "lake-manifest.json")
            if (manifestInLock.isFile && !targetManifest.isFile) {
                targetManifest.parentFile?.mkdirs()
                manifestInLock.copyTo(targetManifest, overwrite = false)
            }
            val lockPkgDir = File(lockBase, ".lake/packages")
            if (!lockPkgDir.isDirectory) return
            val children = lockPkgDir.listFiles()?.takeIf { it.isNotEmpty() } ?: return
            val dstPackages = File(targetWorkDir, ".lake/packages")
            dstPackages.mkdirs()
            for (pkg in children) {
                val dst = File(dstPackages, pkg.name)
                if (!dst.exists()) {
                    val resolved = pkg.canonicalFile
                    runCatching { Files.createSymbolicLink(dst.toPath(), resolved.toPath()) }
                        .onFailure { FileUtils.copyDirectory(resolved, dst) }
                }
            }
        }

        const val DEFAULT_MACOS_DEPLOYMENT_TARGET = "14.0"

        fun applyPlatformLeanEnv(
            env: MutableMap<String, String>,
            osName: String = HostOs.osName,
            hostTarget: String? = System.getenv("MACOSX_DEPLOYMENT_TARGET"),
        ) {
            if (env["MATHLIB_NO_CACHE_ON_UPDATE"].isNullOrBlank()) {
                env["MATHLIB_NO_CACHE_ON_UPDATE"] = "1"
            }
            val lower = osName.lowercase()
            if (lower.contains("mac") || lower.contains("darwin")) {
                if (env["MACOSX_DEPLOYMENT_TARGET"].isNullOrBlank()) {
                    env["MACOSX_DEPLOYMENT_TARGET"] = hostTarget?.trim()?.takeIf { it.isNotEmpty() }
                        ?: DEFAULT_MACOS_DEPLOYMENT_TARGET
                }
            }
        }

        fun buildDownloadCandidates(mirrors: List<String>, tag: String, platformSuffix: String): List<String> {
            val cleanVer = tag.removePrefix("v")
            return mirrors.flatMap { base ->
                val cleanBase = base.trim().trimEnd('/')
                if (platformSuffix == "windows") {
                    listOf(
                        "$cleanBase/$tag/lean-$cleanVer-$platformSuffix.zip",
                        "$cleanBase/$tag/lean-$cleanVer-$platformSuffix.tar.zst",
                        "$cleanBase/$tag/lean-$cleanVer-$platformSuffix.tar.gz",
                    )
                } else {
                    listOf(
                        "$cleanBase/$tag/lean-$cleanVer-$platformSuffix.tar.zst",
                        "$cleanBase/$tag/lean-$cleanVer-$platformSuffix.tar.gz",
                    )
                }
            }
        }

        fun extractZipStrippingTopLevel(zipFile: File, targetDir: File) {
            targetDir.mkdirs()
            val targetCanonical = targetDir.canonicalPath
            val targetPrefix = if (targetCanonical.endsWith(File.separator)) targetCanonical else "$targetCanonical${File.separator}"
            ZipFile(zipFile).use { jf ->
                val entries = jf.entries().toList()
                val normalized = entries.mapNotNull { entry ->
                    val clean = entry.name.replace('\\', '/').trimStart('/').trimEnd('/')
                    if (clean.isEmpty()) null else entry to clean
                }
                val topSegments = normalized.map { it.second.substringBefore('/') }.toSet()
                val stripPrefix = if (topSegments.size == 1 && normalized.any { '/' in it.second }) {
                    "${topSegments.first()}/"
                } else {
                    null
                }
                for ((entry, clean) in normalized) {
                    val rel = if (stripPrefix != null) {
                        if (clean == stripPrefix.removeSuffix("/")) continue
                        clean.removePrefix(stripPrefix)
                    } else {
                        clean
                    }
                    if (rel.isEmpty()) continue
                    val parts = rel.split('/')
                    if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
                        throw SecurityException("Unsafe zip entry path: ${entry.name}")
                    }
                    val outFile = File(targetDir, rel).canonicalFile
                    if (outFile.path != targetCanonical && !outFile.path.startsWith(targetPrefix)) {
                        throw SecurityException("Zip slip detected: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        jf.getInputStream(entry).use { ins ->
                            outFile.outputStream().use { outs -> ins.copyTo(outs, 64 * 1024) }
                        }
                    }
                }
            }
        }

        fun extractTarStrippingTopLevel(archive: File, targetDir: File) {
            targetDir.mkdirs()
            val root = targetDir.toPath().toAbsolutePath().normalize()
            fun safeRel(raw: String): String? {
                val rel = raw.replace('\\', '/').removePrefix("./").trimStart('/').trimEnd('/').substringAfter('/', "")
                if (rel.isEmpty()) return null
                if (rel.split('/').any { it.isEmpty() || it == "." || it == ".." }) throw SecurityException("Unsafe tar entry path: $raw")
                return rel
            }
            val rawIn = BufferedInputStream(archive.inputStream(), 64 * 1024)
            val decompressed = when (ArchiveDownloader.detectArchiveKind(archive)) {
                ArchiveKind.ZSTD_TAR -> ZstdInputStream(rawIn)
                ArchiveKind.GZIP_TAR -> GzipCompressorInputStream(rawIn)
                else -> { rawIn.close(); error("Unsupported tar archive format: ${archive.name}") }
            }
            TarArchiveInputStream(decompressed).use { tis ->
                generateSequence { tis.nextEntry }.forEach { e ->
                    val rel = safeRel(e.name) ?: return@forEach
                    val out = root.resolve(rel).normalize()
                    if (!out.startsWith(root)) throw SecurityException("Tar slip detected: ${e.name}")
                    if (e.isDirectory) { Files.createDirectories(out); return@forEach }
                    Files.createDirectories(out.parent)
                    when {
                        e.isSymbolicLink -> {
                            val target = Paths.get(e.linkName)
                            val resolved = (if (target.isAbsolute) target else out.parent.resolve(target)).normalize()
                            if (!resolved.startsWith(root)) throw SecurityException("Unsafe tar symlink target: ${e.name} -> ${e.linkName}")
                            Files.deleteIfExists(out); Files.createSymbolicLink(out, target)
                        }
                        e.isLink -> {
                            val src = root.resolve(safeRel(e.linkName) ?: throw SecurityException("Unsafe tar hardlink: ${e.linkName}")).normalize()
                            if (!src.startsWith(root)) throw SecurityException("Unsafe tar hardlink: ${e.linkName}")
                            Files.deleteIfExists(out)
                            if (runCatching { Files.createLink(out, src) }.isFailure) Files.copy(src, out, StandardCopyOption.REPLACE_EXISTING)
                        }
                        e.isFile -> {
                            Files.newOutputStream(out).use { tis.copyTo(it, 64 * 1024) }
                            if (e.mode > 0) {
                                val perms = PosixFilePermission.entries.filterIndexed { i, _ -> (e.mode and (1 shl (8 - i))) != 0 }.toSet()
                                if (runCatching { Files.setPosixFilePermissions(out, perms) }.isFailure && (e.mode and 0x049) != 0) out.toFile().setExecutable(true, false)
                            }
                        }
                    }
                }
            }
        }
    }

    fun roBindDirsForEnv(envHash: String): List<File> = roBindDirsForEnvDir(File(packagesRoot, envHash).canonicalFile)

    fun linkOrCopyPackages(envHash: String, targetWorkDir: File) {
        linkOrCopyPackagesFromRoot(packagesRoot, envHash, targetWorkDir)
    }

    suspend fun prepareRuntime(
        spec: RuntimeSourceSpec,
        force: Boolean = false,
        onProgress: suspend (stage: String, message: String) -> Unit,
    ): Result<ReadyMarker> {
        val envHash = spec.runtimeEnvHash
        versionsByEnv[envHash] = spec.leanToolchain
        val mutex = envMutexes.computeIfAbsent(envHash) { Mutex() }
        return mutex.withLock {
            if (!force) {
                readyMarkers[envHash]?.let { existing ->
                    if (diagnoseEnvHealth(envHash, existing) == null) {
                        return@withLock Result.success(existing)
                    }
                    readyMarkers.remove(envHash)
                }
            } else {
                readyMarkers.remove(envHash)
            }
            preparing.add(envHash)
            failedReasons.remove(envHash)
            try {
                // 1. Ensure toolchain binaries exist (offline or auto-download)
                onProgress("toolchain", "Checking toolchain ${spec.leanToolchain}")
                val tcMutex = toolchainMutexes.computeIfAbsent(sanitizedVersion(spec.leanToolchain)) { Mutex() }
                val execs = tcMutex.withLock { ensureToolchainBinaries(spec, force, onProgress) }

                // 2. Verify executable versions
                probeExecutable(execs.leanExe, "--version")
                probeExecutable(execs.lakeExe, "--version")

                // 3. Prepare per-env Lake package workspace
                val pkgWorkDir = File(packagesRoot, envHash)
                pkgWorkDir.mkdirs()
                File(pkgWorkDir, ".ready.json").delete()
                val hasManifestPackages = SourceStore.extractCanonicalManifestPackages(spec.lakeManifestJson).isNotBlank()
                val hasRequireBlocks = SourceStore.extractCanonicalLakeRequires(spec.lakefileToml).isNotBlank()
                // Unlink old symlinks / stale entity dirs safely before running Lake (never mutates .store/).
                val envPkgsDir = File(pkgWorkDir, ".lake/packages")
                if (envPkgsDir.exists()) {
                    FileUtils.deleteRecursivelySafe(envPkgsDir)
                }
                if (!hasManifestPackages) {
                    File(pkgWorkDir, "lake-manifest.json").delete()
                }
                File(pkgWorkDir, "src").mkdirs()
                File(pkgWorkDir, "test").mkdirs()
                FileUtils.atomicWriteText(File(pkgWorkDir, "lean-toolchain"), "${spec.leanToolchain.trim()}\n")
                FileUtils.atomicWriteText(File(pkgWorkDir, "lakefile.toml"), spec.lakefileToml)
                if (!spec.lakeManifestJson.isNullOrBlank()) {
                    FileUtils.atomicWriteText(File(pkgWorkDir, "lake-manifest.json"), spec.lakeManifestJson)
                }

                if (hasManifestPackages) {
                    onProgress("packages", "Materializing locked Lake packages for env ${envHash.take(12)}")
                    runCommand(
                        listOf(execs.lakeExe, "env", execs.leanExe, "--version"),
                        pkgWorkDir,
                        execs.toolchainDir,
                        onOutputLine = { line -> onProgress("packages", line) },
                    )
                } else if (hasRequireBlocks) {
                    onProgress("packages", "Fetching Lake packages (lake update --keep-toolchain) for env ${envHash.take(12)}")
                    runCommand(
                        listOf(execs.lakeExe, "update", "--keep-toolchain"),
                        pkgWorkDir,
                        execs.toolchainDir,
                        onOutputLine = { line -> onProgress("packages", line) },
                    )
                }

                val storeKeys = if (hasManifestPackages || hasRequireBlocks) {
                    computePackageStoreKeys(spec.leanToolchain, pkgWorkDir).also { keys ->
                        val reused = reuseHealthyStorePackages(pkgWorkDir, packageStoreRoot, keys)
                        if (reused.isNotEmpty()) {
                            onProgress("packages", "Reused ${reused.size} cached package(s) from shared store for env ${envHash.take(12)}")
                        }
                    }
                } else emptyMap()

                if ((hasManifestPackages || hasRequireBlocks) &&
                    requiresMathlibCache(spec.lakefileToml, spec.lakeManifestJson, pkgWorkDir)
                ) {
                    val mathlibLink = File(pkgWorkDir, ".lake/packages/mathlib")
                    if (Files.isSymbolicLink(mathlibLink.toPath()) && isMathlibCacheHealthy(pkgWorkDir)) {
                        onProgress("cache", "Reused shared Mathlib cache from package store for env ${envHash.take(12)}")
                    } else {
                        onProgress("cache", "Downloading Mathlib precompiled cache (lake exe cache get) for env ${envHash.take(12)}")
                        runCommand(
                            listOf(execs.lakeExe, "exe", "cache", "get"),
                            pkgWorkDir,
                            execs.toolchainDir,
                            onOutputLine = { line -> onProgress("cache", line) },
                        )
                    }
                }

                if (storeKeys.isNotEmpty()) {
                    if (requiresMathlibCache(spec.lakefileToml, spec.lakeManifestJson, pkgWorkDir) && !isMathlibCacheHealthy(pkgWorkDir)) {
                        error("Missing precompiled Mathlib cache artifacts before warmup (.lake/packages/mathlib/.lake/build/lib/Mathlib.olean)")
                    }
                    warmupBuildMutex.withLock {
                        val allVerified = storeKeys.all { (pkgName, pkgKey) ->
                            Files.isSymbolicLink(File(pkgWorkDir, ".lake/packages/$pkgName").toPath()) &&
                                isStorePackageHealthy(File(packageStoreRoot, pkgKey), pkgName)
                        }
                        if (!allVerified) {
                            val targets = externalBuildTargets(pkgWorkDir, spec.lakefileToml)
                            if (targets.isNotEmpty()) {
                                onProgress("cache", "Warming up external package(s) ${targets.joinToString(", ")} for env ${envHash.take(12)}")
                                runCommand(listOf(execs.lakeExe, "build") + targets, pkgWorkDir, execs.toolchainDir, onOutputLine = { onProgress("cache", it) })
                            }
                            for ((pkgName, pkgKey) in storeKeys) {
                                val storeDir = File(packageStoreRoot, pkgKey)
                                if (Files.isSymbolicLink(File(pkgWorkDir, ".lake/packages/$pkgName").toPath()) && isStorePackageReusable(storeDir, pkgName) && !isStorePackageHealthy(storeDir, pkgName)) {
                                    FileUtils.atomicWriteText(File(storeDir, PKG_READY_FILE), PKG_READY_MARKER)
                                }
                            }
                            promotePackagesToStore(pkgWorkDir, packageStoreRoot, storeKeys, pkgMutexes)
                        }
                    }
                }

                val postHealthErr = diagnosePackageEnvHealth(pkgWorkDir, spec.lakefileToml, spec.lakeManifestJson)
                if (postHealthErr != null) {
                    error("Runtime package verification failed after preparation: $postHealthErr")
                }

                val marker = ReadyMarker(
                    runtimeEnvHash = envHash,
                    leanToolchain = spec.leanToolchain,
                    preparedAt = Clock.System.now().toString(),
                    layoutVersion = CURRENT_LAYOUT_VERSION,
                )
                FileUtils.atomicWriteText(File(pkgWorkDir, ".ready.json"), dataJson.encodeToString(marker))
                readyMarkers[envHash] = marker
                preparing.remove(envHash)
                failedReasons.remove(envHash)
                onProgress("ready", "Toolchain ${spec.leanToolchain} ready for env ${envHash.take(12)}")
                Result.success(marker)
            } catch (e: CancellationException) {
                preparing.remove(envHash)
                throw e
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                preparing.remove(envHash)
                failedReasons[envHash] = msg
                logger.warning("Failed preparing runtime $envHash (${spec.leanToolchain}): $msg", t)
                Result.failure(t)
            }
        }
    }

    private suspend fun ensureToolchainBinaries(
        spec: RuntimeSourceSpec,
        force: Boolean,
        onProgress: suspend (stage: String, message: String) -> Unit,
    ): ResolvedExecutables {
        resolveExecutablesOrNull(spec.leanToolchain)?.let {
            if (offlineSpecFor(spec.leanToolchain) != null) {
                onProgress("toolchain", "Using offline local toolchain for ${spec.leanToolchain}")
            }
            return it
        }
        val targetDir = File(toolchainsRoot, sanitizedVersion(spec.leanToolchain))

        if (!force && !runtimeConfig.autoProvision) {
            error("autoProvision=false and no offlineLocalToolchains entry matched '${spec.leanToolchain}'")
        }

        val tag = spec.leanToolchain.substringAfter(':', spec.leanToolchain).trim()
        val platformSuffix = detectLeanReleasePlatform()
        val normalizedMirrors = (runtimeConfig.toolchainDownloadMirrors.map { mirror ->
            mirror.trim().trimEnd('/')
        } + listOf(
            "https://releases.lean-lang.org/lean4",
            "https://github.com/leanprover/lean4/releases/download",
        )).filter { it.isNotBlank() }.distinct()
        val candidates = buildDownloadCandidates(normalizedMirrors, tag, platformSuffix)

        val freeDisk = toolchainsRoot.usableSpace
        if (freeDisk < runtimeConfig.minFreeDiskBytesForProvision) {
            error("Insufficient disk space for toolchain download (free=$freeDisk bytes)")
        }

        val (archive, _) = ArchiveDownloader.downloadFirstValid(
            urls = candidates,
            destFileForUrl = { url ->
                val ext = when {
                    url.endsWith(".zip") -> ".zip"
                    url.endsWith(".tar.zst") -> ".tar.zst"
                    else -> ".tar.gz"
                }
                File(toolchainsRoot, ".download-${sanitizedVersion(spec.leanToolchain)}$ext")
            },
            timeoutSeconds = runtimeConfig.packageDownloadTimeoutSeconds.coerceAtLeast(60),
            validateArchive = { file, url ->
                val expectedKind = when {
                    url.endsWith(".zip") -> ArchiveKind.ZIP
                    url.endsWith(".tar.zst") -> ArchiveKind.ZSTD_TAR
                    else -> ArchiveKind.GZIP_TAR
                }
                ArchiveDownloader.detectArchiveKind(file) == expectedKind
            },
            onAttempt = { url -> onProgress("downloading", "Trying $url") },
            errorPrefix = "Failed to download Lean toolchain '$tag'",
        )

        onProgress("extracting", "Extracting toolchain archive into ${targetDir.name}")
        val extractStage = File(toolchainsRoot, ".extract-${sanitizedVersion(spec.leanToolchain)}-${System.currentTimeMillis()}")
        extractStage.mkdirs()
        try {
            if (archive.name.endsWith(".zip")) {
                extractZipStrippingTopLevel(archive, extractStage)
            } else {
                extractTarStrippingTopLevel(archive, extractStage)
            }
            FileUtils.deleteRecursivelySafe(targetDir)
            if (!extractStage.renameTo(targetDir)) {
                FileUtils.copyDirectory(extractStage, targetDir)
            }
        } finally {
            archive.delete()
            FileUtils.deleteRecursivelySafe(extractStage)
        }
        val pair = findToolchainPair(targetDir)
            ?: error("Extracted toolchain missing bin/lake or bin/lean")
        File(pair.lakeExe).setExecutable(true)
        File(pair.leanExe).setExecutable(true)
        return pair
    }

    private fun detectLeanReleasePlatform(): String {
        val arch = (System.getProperty("os.arch") ?: "").lowercase()
        val isArm = arch.contains("aarch64") || arch.contains("arm64")
        return when {
            HostOs.isMac -> if (isArm) "darwin_aarch64" else "darwin"
            HostOs.isLinux -> if (isArm) "linux_aarch64" else "linux"
            HostOs.isWindows -> "windows"
            else -> error("Unsupported OS for Lean auto-provision: ${HostOs.osName}/$arch")
        }
    }

    private fun probeExecutable(exe: String, arg: String) {
        val res = ProcessRunner.runQuick(listOf(exe, arg), timeoutSeconds = 30)
        if (res.timedOut) error("Executable probe timed out after 30s for $exe $arg")
        if (res.exitCode != 0) error("Executable probe failed for $exe $arg: ${res.outputTail}")
    }

    private suspend fun runCommand(
        cmd: List<String>,
        dir: File,
        toolchainDir: String?,
        onOutputLine: (suspend (String) -> Unit)? = null,
    ) {
        val env = linkedMapOf(
            "XDG_CACHE_HOME" to File(packagesRoot, ".cache").apply { mkdirs() }.absolutePath,
        )
        applyPlatformLeanEnv(env)
        if (!toolchainDir.isNullOrBlank()) {
            val oldPath = System.getenv("PATH") ?: ""
            env["PATH"] = "${File(toolchainDir, "bin").absolutePath}${File.pathSeparator}$oldPath"
        }
        val timeoutSec = runtimeConfig.packageDownloadTimeoutSeconds.coerceAtLeast(60)
        var lastEmitMs = 0L
        val res = ProcessRunner.runStreaming(
            command = cmd,
            workDir = dir,
            env = env,
            removeEnv = listOf("ELAN_HOME"),
            timeoutMs = timeoutSec * 1000L,
            tailLimitChars = 3000,
        ) { line ->
            val trimmed = line.trim()
            if (onOutputLine != null && trimmed.isNotEmpty()) {
                val now = System.currentTimeMillis()
                if (now - lastEmitMs >= 3000L) {
                    lastEmitMs = now
                    runCatching { onOutputLine(trimmed.take(240)) }
                }
            }
        }
        if (res.timedOut) error("Command timed out after ${timeoutSec}s: ${cmd.joinToString(" ")}")
        if (res.exitCode != 0) error("Command exited ${res.exitCode}: ${cmd.joinToString(" ")}\n${res.outputTail.takeLast(1500)}")
    }
}
