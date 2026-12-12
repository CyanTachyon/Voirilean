package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.LocalToolchainSpec
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataClass.RuntimeEnvSnapshot
import dev.voirilyn.voirilean.dataClass.RuntimeSourceSpec
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.workDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

class ToolchainManager {
    private val logger = VoirileanLogger.getLogger<ToolchainManager>()

    @Serializable
    data class ReadyMarker(
        val runtimeEnvHash: String,
        val leanToolchain: String,
        val preparedAt: String,
    )

    data class ResolvedExecutables(
        val lakeExe: String,
        val leanExe: String,
        val toolchainDir: String? = null,
    )

    private val envMutexes = ConcurrentHashMap<String, Mutex>()
    private val toolchainMutexes = ConcurrentHashMap<String, Mutex>()
    private val readyMarkers = ConcurrentHashMap<String, ReadyMarker>()
    private val preparing = ConcurrentHashMap.newKeySet<String>()
    private val failedReasons = ConcurrentHashMap<String, String>()
    private val versionsByEnv = ConcurrentHashMap<String, String>()
    private val sharedHttpClient: HttpClient by lazy {
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.ALWAYS)
            .connectTimeout(Duration.ofSeconds(30))
            .build()
    }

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

    fun scanExistingEnvs() {
        readyMarkers.clear()
        val root = packagesRoot
        if (!root.isDirectory) return
        root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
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
                }
            }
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

    fun runtimeSnapshot(): RuntimeEnvSnapshot {
        for ((envHash, marker) in readyMarkers.entries.toList()) {
            if (envHash in preparing) continue
            val err = diagnoseEnvHealth(envHash, marker)
            if (err != null) {
                invalidateEnv(envHash, err)
            }
        }
        return RuntimeEnvSnapshot(listReadyEnvs(), listPreparingEnvs(), listFailedEnvs(), envVersions())
    }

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

        @JvmStatic
        fun isMathlibCacheHealthy(pkgOrWorkDir: File): Boolean {
            val mathlibBuildLib = File(pkgOrWorkDir, ".lake/packages/mathlib/.lake/build/lib")
            val candidates = listOf(mathlibBuildLib, File(mathlibBuildLib, "lean"))
            return candidates.any { root ->
                File(root, "Mathlib.olean").isFile &&
                    File(root, "Mathlib.trace").isFile &&
                    File(root, "Mathlib/Init.olean").isFile &&
                    File(root, "Mathlib/Init.trace").isFile
            }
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
            val mathlibBuild = File(pkgWorkDir, ".lake/packages/mathlib/.lake/build")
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
                    runCatching { Files.createSymbolicLink(dst.toPath(), pkg.toPath().toAbsolutePath()) }
                        .onFailure { FileUtils.copyDirectory(pkg, dst) }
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
                if (force) {
                    cleanPackageNativeBins(pkgWorkDir)
                }
                File(pkgWorkDir, "src").mkdirs()
                File(pkgWorkDir, "test").mkdirs()
                FileUtils.atomicWriteText(File(pkgWorkDir, "lean-toolchain"), "${spec.leanToolchain.trim()}\n")
                FileUtils.atomicWriteText(File(pkgWorkDir, "lakefile.toml"), spec.lakefileToml)
                if (!spec.lakeManifestJson.isNullOrBlank()) {
                    FileUtils.atomicWriteText(File(pkgWorkDir, "lake-manifest.json"), spec.lakeManifestJson)
                }

                val hasManifestPackages = SourceStore.extractCanonicalManifestPackages(spec.lakeManifestJson).isNotBlank()
                val hasRequireBlocks = SourceStore.extractCanonicalLakeRequires(spec.lakefileToml).isNotBlank()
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

                if ((hasManifestPackages || hasRequireBlocks) &&
                    requiresMathlibCache(spec.lakefileToml, spec.lakeManifestJson, pkgWorkDir)
                ) {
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

                val postHealthErr = diagnosePackageEnvHealth(pkgWorkDir, spec.lakefileToml, spec.lakeManifestJson)
                if (postHealthErr != null) {
                    error("Runtime package verification failed after preparation: $postHealthErr")
                }

                val marker = ReadyMarker(
                    runtimeEnvHash = envHash,
                    leanToolchain = spec.leanToolchain,
                    preparedAt = Clock.System.now().toString(),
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
            val trimmed = mirror.trim().trimEnd('/')
            if (trimmed == "https://releases.lean-lang.org/lean") {
                logger.warning("Rewriting legacy mirror 'https://releases.lean-lang.org/lean' -> 'https://releases.lean-lang.org/lean4'")
                "https://releases.lean-lang.org/lean4"
            } else {
                trimmed
            }
        } + listOf(
            "https://releases.lean-lang.org/lean4",
            "https://github.com/leanprover/lean4/releases/download",
        )).filter { it.isNotBlank() }.distinct()
        val candidates = buildDownloadCandidates(normalizedMirrors, tag, platformSuffix)

        val freeDisk = toolchainsRoot.usableSpace
        if (freeDisk < runtimeConfig.minFreeDiskBytesForProvision) {
            error("Insufficient disk space for toolchain download (free=$freeDisk bytes)")
        }

        val client = sharedHttpClient

        var downloadedFile: File? = null
        var lastError: String? = null
        for (url in candidates) {
            onProgress("downloading", "Trying $url")
            val ext = when {
                url.endsWith(".zip") -> ".zip"
                url.endsWith(".tar.zst") -> ".tar.zst"
                else -> ".tar.gz"
            }
            val tmp = File(toolchainsRoot, ".download-${sanitizedVersion(spec.leanToolchain)}$ext")
            try {
                val req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(runtimeConfig.packageDownloadTimeoutSeconds.coerceAtLeast(60)))
                    .GET()
                    .build()
                val resp = client.send(req, HttpResponse.BodyHandlers.ofFile(tmp.toPath()))
                val contentType = resp.headers().firstValue("content-type").orElse("").lowercase()
                val magicOk = tmp.length() > 1024 && isValidArchiveMagic(tmp, ext)
                if (resp.statusCode() in 200..299 && !contentType.startsWith("text/") && magicOk) {
                    downloadedFile = tmp
                    break
                } else {
                    val sz = tmp.length()
                    tmp.delete()
                    lastError = "Invalid archive or HTTP ${resp.statusCode()} (content-type=${contentType.ifBlank { "unknown" }}, size=$sz) from $url"
                }
            } catch (e: Throwable) {
                tmp.delete()
                lastError = "${e.message} ($url)"
            }
        }
        val archive = downloadedFile ?: error("Failed to download Lean toolchain '$tag': $lastError")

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

    private fun isValidArchiveMagic(file: File, ext: String): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        val b = ByteArray(4)
        file.inputStream().use { ins ->
            if (ins.read(b) < 4) return false
        }
        return when (ext) {
            ".zip" -> b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() && b[2] == 0x03.toByte() && b[3] == 0x04.toByte()
            ".tar.zst" -> b[0] == 0x28.toByte() && b[1] == 0xB5.toByte() && b[2] == 0x2F.toByte() && b[3] == 0xFD.toByte()
            else -> b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte()
        }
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
