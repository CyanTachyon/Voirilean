package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.LocalToolchainSpec
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataClass.RuntimeEnvSnapshot
import dev.voirilyn.voirilean.dataClass.RuntimeSourceSpec
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.ArchiveDownloader
import dev.voirilyn.voirilean.utils.ArchiveKind
import dev.voirilyn.voirilean.utils.FileUtils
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
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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

    @Serializable
    data class PackageStoreMarker(
        val pkgKey: String,
        val name: String,
        val url: String,
        val rev: String,
        val leanToolchain: String,
        val preparedAt: String,
    )

    data class PackageStoreKey(
        val pkgKey: String,
        val name: String,
        val url: String,
        val rev: String,
        val subDir: String?,
    )

    data class ResolvedExecutables(
        val lakeExe: String,
        val leanExe: String,
        val toolchainDir: String? = null,
    )

    private val envMutexes = ConcurrentHashMap<String, Mutex>()
    private val pkgMutexes = ConcurrentHashMap<String, Mutex>()
    private val toolchainMutexes = ConcurrentHashMap<String, Mutex>()
    private val readyMarkers = ConcurrentHashMap<String, ReadyMarker>()
    private val preparing = ConcurrentHashMap.newKeySet<String>()
    private val failedReasons = ConcurrentHashMap<String, String>()
    private val versionsByEnv = ConcurrentHashMap<String, String>()

    private fun resolvePath(raw: String): File {
        val f = File(raw)
        return (if (f.isAbsolute) f else File(workDir, raw)).canonicalFile
    }

    private fun resolveExePath(raw: String): String {
        if (!raw.contains('/') && !raw.contains('\\')) return raw
        val f = File(raw)
        return if (f.isAbsolute) f.absolutePath else File(workDir, raw).canonicalPath
    }

    private val toolchainsRoot: File get() = resolvePath(runtimeConfig.toolchainsDir).apply { mkdirs() }
    private val packagesRoot: File get() = resolvePath(runtimeConfig.packagesDir).apply { mkdirs() }
    private val packageStoreRoot: File get() = File(packagesRoot, PACKAGE_STORE_DIR).apply { mkdirs() }

    fun scanExistingEnvs() {
        readyMarkers.clear()
        val root = packagesRoot
        if (!root.isDirectory) return
        root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.forEach { dir ->
            val markerFile = File(dir, ".ready.json")
            if (markerFile.isFile) {
                runCatching {
                    val m = dataJson.decodeFromString<ReadyMarker>(markerFile.readText())
                    if (dir.name == m.runtimeEnvHash && m.leanToolchain.isNotBlank()) {
                        versionsByEnv[m.runtimeEnvHash] = m.leanToolchain
                    }
                    val err = if (dir.name != m.runtimeEnvHash) {
                        "directory hash mismatch (${dir.name} != ${m.runtimeEnvHash})"
                    } else {
                        diagnoseEnvHealth(m.runtimeEnvHash, m)
                    }
                    if (err == null) {
                        readyMarkers[m.runtimeEnvHash] = m
                    } else {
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
        val gcCount = gcUnusedStorePackages(root, readyMarkers.keys)
        if (gcCount > 0) {
            logger.info("Removed $gcCount unreferenced package store directories")
        }
        logger.info("Scanned existing runtime environments: ready=${readyMarkers.keys.size}")
    }

    fun listReadyEnvs(): List<String> = readyMarkers.keys.sorted()
    fun listPreparingEnvs(): List<String> = preparing.toList().sorted()
    fun listFailedEnvs(): Map<String, String> = failedReasons.toMap()
    fun envVersions(): Map<String, String> = versionsByEnv.toMap()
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
        if (marker.layoutVersion != PACKAGE_STORE_LAYOUT_VERSION) {
            "Incompatible runtime layout version (${marker.layoutVersion} != $PACKAGE_STORE_LAYOUT_VERSION)"
        } else {
            diagnoseExecutableHealth(envHash, marker.leanToolchain)
                ?: diagnosePackageEnvHealth(File(packagesRoot, envHash))
        }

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
        RuntimeEnvSnapshot(listReadyEnvs(), listPreparingEnvs(), listFailedEnvs(), envVersions())

    fun isReady(envHash: String): Boolean = readyMarkers.containsKey(envHash)

    private fun sanitizedVersion(leanToolchain: String): String =
        leanToolchain.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun offlineSpecFor(leanToolchain: String): LocalToolchainSpec? {
        val norm = leanToolchain.trim()
        return runtimeConfig.offlineLocalToolchains[norm]
            ?: runtimeConfig.offlineLocalToolchains[norm.substringAfter(':')]
            ?: runtimeConfig.offlineLocalToolchains["*"]
    }

    private val isWindows: Boolean
        get() = (System.getProperty("os.name") ?: "").lowercase().contains("win")

    private fun findBinExecutable(binDir: File, baseName: String): File? {
        if (isWindows) {
            val exe = File(binDir, "$baseName.exe")
            if (exe.isFile) return exe
        }
        val plain = File(binDir, baseName)
        return if (plain.isFile) plain else null
    }

    fun resolveExecutables(envHash: String, leanToolchain: String): ResolvedExecutables {
        offlineSpecFor(leanToolchain)?.let { spec ->
            val lake = resolveExePath(spec.lakePath)
            val lean = resolveExePath(spec.leanPath)
            val tcDir = spec.toolchainDir.takeIf { it.isNotBlank() }?.let { resolvePath(it).canonicalPath }
            return ResolvedExecutables(lakeExe = lake, leanExe = lean, toolchainDir = tcDir)
        }
        val dir = File(toolchainsRoot, sanitizedVersion(leanToolchain))
        val bin = File(dir, "bin")
        val lake = findBinExecutable(bin, "lake")
        val lean = findBinExecutable(bin, "lean")
        if (lake != null && lean != null) {
            return ResolvedExecutables(lake.absolutePath, lean.absolutePath, dir.absolutePath)
        }
        error("No local or cached toolchain available for '$leanToolchain' (env=${envHash.take(12)})")
    }

    companion object {
        const val PACKAGE_STORE_LAYOUT_VERSION = 2
        const val PACKAGE_STORE_DIR = ".store"
        const val PKG_READY_FILE = ".pkg-ready.json"

        @JvmStatic
        fun hasExternalPackages(lakefileToml: String, lakeManifestJson: String?): Boolean {
            return SourceStore.extractCanonicalLakeRequires(lakefileToml).isNotBlank() ||
                SourceStore.extractCanonicalManifestPackages(lakeManifestJson).isNotBlank()
        }

        @JvmStatic
        @JvmOverloads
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

        @JvmStatic
        fun isMathlibCacheHealthy(pkgOrWorkDir: File): Boolean =
            isMathlibDirHealthy(File(pkgOrWorkDir, ".lake/packages/mathlib"))

        fun isStorePackageHealthy(storeDir: File, pkgName: String): Boolean =
            storeDir.isDirectory &&
                File(storeDir, PKG_READY_FILE).isFile &&
                (pkgName != "mathlib" || isMathlibDirHealthy(storeDir))

        fun computePackageStoreKeys(leanToolchain: String, pkgWorkDir: File): Map<String, PackageStoreKey> {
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
            val result = linkedMapOf<String, PackageStoreKey>()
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
                result[pkg.name] = PackageStoreKey(
                    pkgKey = FileUtils.sha256Hex(payload),
                    name = pkg.name,
                    url = pkg.url,
                    rev = pkg.rev,
                    subDir = pkg.subDir,
                )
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
            storeKeys: Map<String, PackageStoreKey>,
        ): Set<String> {
            val reused = linkedSetOf<String>()
            for ((pkgName, entry) in storeKeys) {
                val pkgDir = File(pkgWorkDir, ".lake/packages/$pkgName")
                if (!pkgDir.exists() || Files.isSymbolicLink(pkgDir.toPath())) continue
                val storeDir = File(storeRoot, entry.pkgKey)
                if (isStorePackageHealthy(storeDir, pkgName) && replaceDirWithSymlink(pkgDir, storeDir)) {
                    reused.add(pkgName)
                }
            }
            return reused
        }

        suspend fun promotePackagesToStore(
            leanToolchain: String,
            pkgWorkDir: File,
            storeRoot: File,
            storeKeys: Map<String, PackageStoreKey>,
            pkgMutexes: ConcurrentHashMap<String, Mutex>,
        ) {
            storeRoot.mkdirs()
            for ((pkgName, entry) in storeKeys) {
                val pkgDir = File(pkgWorkDir, ".lake/packages/$pkgName")
                if (!pkgDir.isDirectory || Files.isSymbolicLink(pkgDir.toPath())) continue
                if (pkgName == "mathlib" && !isMathlibDirHealthy(pkgDir)) continue
                val mutex = pkgMutexes.computeIfAbsent(entry.pkgKey) { Mutex() }
                mutex.withLock {
                    if (!pkgDir.isDirectory || Files.isSymbolicLink(pkgDir.toPath())) return@withLock
                    val storeDir = File(storeRoot, entry.pkgKey)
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
                    val marker = PackageStoreMarker(
                        pkgKey = entry.pkgKey,
                        name = entry.name,
                        url = entry.url,
                        rev = entry.rev,
                        leanToolchain = leanToolchain.trim(),
                        preparedAt = Clock.System.now().toString(),
                    )
                    FileUtils.atomicWriteText(markerFile, dataJson.encodeToString(marker))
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

        @JvmStatic
        @JvmOverloads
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

        @JvmStatic
        fun cleanPartialMathlibArtifacts(pkgWorkDir: File) {
            val mathlibPkg = File(pkgWorkDir, ".lake/packages/mathlib")
            if (Files.isSymbolicLink(mathlibPkg.toPath())) return
            val mathlibBuild = File(mathlibPkg, ".lake/build")
            if (!mathlibBuild.isDirectory) return
            val targetRoots = listOf(
                File(mathlibBuild, "lib"),
                File(mathlibBuild, "lib/lean"),
                File(mathlibBuild, "ir"),
            )
            val prefixes = listOf("Mathlib", "Archive", "Counterexamples")
            for (dir in targetRoots) {
                if (!dir.isDirectory) continue
                dir.listFiles()?.forEach { entry ->
                    val name = entry.name
                    if (prefixes.any { p -> name == p || name.startsWith("$p.") }) {
                        runCatching { FileUtils.deleteRecursivelySafe(entry) }
                    }
                }
            }
        }

        @JvmStatic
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

        @JvmStatic
        @JvmOverloads
        fun applyPlatformLeanEnv(
            env: MutableMap<String, String>,
            osName: String = System.getProperty("os.name").orEmpty(),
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

        @JvmStatic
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

        @JvmStatic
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
    }

    fun packagesEnvDir(envHash: String): File = File(packagesRoot, envHash).canonicalFile

    fun roBindDirsForEnv(envHash: String): List<File> = roBindDirsForEnvDir(packagesEnvDir(envHash))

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
                        val hadHealthyMathlib = isMathlibCacheHealthy(pkgWorkDir)
                        if (force || !hadHealthyMathlib) {
                            cleanPartialMathlibArtifacts(pkgWorkDir)
                        }
                        val hadPrebuiltCacheBin = File(pkgWorkDir, ".lake/packages/mathlib/.lake/build/bin").exists()
                        onProgress("cache", "Downloading Mathlib precompiled cache (lake exe cache get) for env ${envHash.take(12)}")
                        try {
                            runCommand(
                                listOf(execs.lakeExe, "exe", "cache", "get"),
                                pkgWorkDir,
                                execs.toolchainDir,
                                onOutputLine = { line -> onProgress("cache", line) },
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (firstErr: Throwable) {
                            cleanPackageNativeBins(pkgWorkDir)
                            cleanPartialMathlibArtifacts(pkgWorkDir)
                            if (!hadPrebuiltCacheBin) throw firstErr
                            onProgress("cache", "Cleaned stale cache executable artifacts; retrying lake exe cache get for env ${envHash.take(12)}")
                            try {
                                runCommand(
                                    listOf(execs.lakeExe, "exe", "cache", "get"),
                                    pkgWorkDir,
                                    execs.toolchainDir,
                                    onOutputLine = { line -> onProgress("cache", line) },
                                )
                            } catch (retryErr: Throwable) {
                                cleanPackageNativeBins(pkgWorkDir)
                                throw retryErr
                            }
                        }
                    }
                }

                if (storeKeys.isNotEmpty()) {
                    promotePackagesToStore(spec.leanToolchain, pkgWorkDir, packageStoreRoot, storeKeys, pkgMutexes)
                }

                val postHealthErr = diagnosePackageEnvHealth(pkgWorkDir, spec.lakefileToml, spec.lakeManifestJson)
                if (postHealthErr != null) {
                    error("Runtime package verification failed after preparation: $postHealthErr")
                }

                val marker = ReadyMarker(
                    runtimeEnvHash = envHash,
                    leanToolchain = spec.leanToolchain,
                    preparedAt = Clock.System.now().toString(),
                    layoutVersion = PACKAGE_STORE_LAYOUT_VERSION,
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
        offlineSpecFor(spec.leanToolchain)?.let { local ->
            val lake = resolveExePath(local.lakePath)
            val lean = resolveExePath(local.leanPath)
            val tcDir = local.toolchainDir.takeIf { it.isNotBlank() }?.let { resolvePath(it).canonicalPath }
            onProgress("toolchain", "Using offline local toolchain for ${spec.leanToolchain}")
            return ResolvedExecutables(lake, lean, tcDir)
        }

        val targetDir = File(toolchainsRoot, sanitizedVersion(spec.leanToolchain))
        val binDir = File(targetDir, "bin")
        val existingLake = findBinExecutable(binDir, "lake")
        val existingLean = findBinExecutable(binDir, "lean")
        if (existingLake != null && existingLean != null) {
            return ResolvedExecutables(existingLake.absolutePath, existingLean.absolutePath, targetDir.absolutePath)
        }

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
                val tarCmd = listOf("tar", "-xf", archive.absolutePath, "-C", extractStage.absolutePath, "--strip-components=1")
                runCommand(tarCmd, toolchainsRoot, null)
            }
            FileUtils.deleteRecursivelySafe(targetDir)
            if (!extractStage.renameTo(targetDir)) {
                FileUtils.copyDirectory(extractStage, targetDir)
            }
        } finally {
            archive.delete()
            FileUtils.deleteRecursivelySafe(extractStage)
        }
        val finalBin = File(targetDir, "bin")
        val finalLake = findBinExecutable(finalBin, "lake")
        val finalLean = findBinExecutable(finalBin, "lean")
        if (finalLake == null || finalLean == null) {
            error("Extracted toolchain missing bin/lake or bin/lean")
        }
        finalLake.setExecutable(true)
        finalLean.setExecutable(true)
        return ResolvedExecutables(finalLake.absolutePath, finalLean.absolutePath, targetDir.absolutePath)
    }

    private fun detectLeanReleasePlatform(): String {
        val os = (System.getProperty("os.name") ?: "").lowercase()
        val arch = (System.getProperty("os.arch") ?: "").lowercase()
        val isArm = arch.contains("aarch64") || arch.contains("arm64")
        return when {
            os.contains("mac") || os.contains("darwin") -> if (isArm) "darwin_aarch64" else "darwin"
            os.contains("linux") -> if (isArm) "linux_aarch64" else "linux"
            os.contains("win") -> "windows"
            else -> error("Unsupported OS for Lean auto-provision: $os/$arch")
        }
    }

    private fun probeExecutable(exe: String, arg: String) {
        val res = ProcessRunner.runQuick(listOf(exe, arg), timeoutSeconds = 30)
        if (res.timedOut) error("Executable probe timed out after 30s for $exe $arg")
        if (res.exitCode != 0) error("Executable probe failed for $exe $arg: ${res.outputTail}")
    }

    private fun cleanPackageNativeBins(pkgWorkDir: File) {
        val pkgsDir = File(pkgWorkDir, ".lake/packages")
        if (!pkgsDir.isDirectory) return
        pkgsDir.listFiles()?.forEach { pkg ->
            if (Files.isSymbolicLink(pkg.toPath())) return@forEach
            val binDir = File(pkg, ".lake/build/bin")
            if (binDir.exists()) {
                runCatching { FileUtils.deleteRecursivelySafe(binDir) }
            }
            if (pkg.name == "mathlib") {
                val irDir = File(pkg, ".lake/build/ir")
                irDir.listFiles()?.forEach { f ->
                    if (f.name == "Cache" || f.name.startsWith("Cache.")) {
                        runCatching { FileUtils.deleteRecursivelySafe(f) }
                    }
                }
            }
        }
    }

    private suspend fun runCommand(
        cmd: List<String>,
        dir: File,
        toolchainDir: String?,
        onOutputLine: (suspend (String) -> Unit)? = null,
    ) {
        val env = linkedMapOf(
            "XDG_CACHE_HOME" to File(packagesRoot, ".cache").apply { mkdirs() }.absolutePath,
            "MATHLIB_NO_CACHE_ON_UPDATE" to "1",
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
