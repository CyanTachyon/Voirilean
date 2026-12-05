package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.LocalToolchainSpec
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataClass.RuntimeSourceSpec
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.workDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.TimeUnit

class ToolchainManager {
    private val logger = VoirileanLogger.getLogger<ToolchainManager>()

    @Serializable
    data class ReadyMarker(
        val runtimeLockSha256: String,
        val leanToolchain: String,
        val preparedAt: String,
    )

    data class ResolvedExecutables(
        val lakeExe: String,
        val leanExe: String,
        val toolchainDir: String? = null,
    )

    private val lockMutexes = ConcurrentHashMap<String, Mutex>()
    private val toolchainMutexes = ConcurrentHashMap<String, Mutex>()
    private val readyMarkers = ConcurrentHashMap<String, ReadyMarker>()
    private val preparing = ConcurrentHashMap.newKeySet<String>()
    private val failedReasons = ConcurrentHashMap<String, String>()
    private val versionsByLock = ConcurrentHashMap<String, String>()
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

    fun scanExistingLocks() {
        readyMarkers.clear()
        val root = packagesRoot
        if (!root.isDirectory) return
        root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            val markerFile = File(dir, ".ready.json")
            if (markerFile.isFile) {
                runCatching {
                    val m = dataJson.decodeFromString<ReadyMarker>(markerFile.readText())
                    readyMarkers[m.runtimeLockSha256] = m
                    versionsByLock[m.runtimeLockSha256] = m.leanToolchain
                }
            }
        }
        logger.info("Scanned existing runtime locks: ready=${readyMarkers.keys.size}")
    }

    fun listReadyLocks(): List<String> = readyMarkers.keys.sorted()
    fun listPreparingLocks(): List<String> = preparing.toList().sorted()
    fun listFailedLocks(): Map<String, String> = failedReasons.toMap()
    fun lockVersions(): Map<String, String> = versionsByLock.toMap()

    fun isReady(lockSha: String): Boolean = readyMarkers.containsKey(lockSha)

    private fun sanitizedVersion(leanToolchain: String): String =
        leanToolchain.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun offlineSpecFor(leanToolchain: String): LocalToolchainSpec? {
        val norm = leanToolchain.trim()
        return runtimeConfig.offlineLocalToolchains[norm]
            ?: runtimeConfig.offlineLocalToolchains[norm.substringAfter(':')]
            ?: runtimeConfig.offlineLocalToolchains["*"]
    }

    fun resolveExecutables(lockSha: String, leanToolchain: String): ResolvedExecutables {
        offlineSpecFor(leanToolchain)?.let { spec ->
            val lake = resolveExePath(spec.lakePath)
            val lean = resolveExePath(spec.leanPath)
            val tcDir = spec.toolchainDir.takeIf { it.isNotBlank() }?.let { resolvePath(it).canonicalPath }
            return ResolvedExecutables(lakeExe = lake, leanExe = lean, toolchainDir = tcDir)
        }
        val dir = File(toolchainsRoot, sanitizedVersion(leanToolchain))
        val bin = File(dir, "bin")
        val lake = File(bin, "lake")
        val lean = File(bin, "lean")
        if (lake.isFile && lean.isFile) {
            return ResolvedExecutables(lake.absolutePath, lean.absolutePath, dir.absolutePath)
        }
        error("No local or cached toolchain available for '$leanToolchain' (lock=${lockSha.take(12)})")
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
    }

    fun linkOrCopyPackages(lockSha: String, targetWorkDir: File) {
        linkOrCopyPackagesFromRoot(packagesRoot, lockSha, targetWorkDir)
    }

    suspend fun prepareRuntime(
        spec: RuntimeSourceSpec,
        onProgress: suspend (stage: String, message: String) -> Unit,
    ): Result<ReadyMarker> {
        val lockSha = spec.runtimeLockSha256
        versionsByLock[lockSha] = spec.leanToolchain
        val mutex = lockMutexes.computeIfAbsent(lockSha) { Mutex() }
        return mutex.withLock {
            readyMarkers[lockSha]?.let { return@withLock Result.success(it) }
            preparing.add(lockSha)
            failedReasons.remove(lockSha)
            try {
                // 1. Ensure toolchain binaries exist (offline or auto-download)
                onProgress("toolchain", "Checking toolchain ${spec.leanToolchain}")
                val tcMutex = toolchainMutexes.computeIfAbsent(sanitizedVersion(spec.leanToolchain)) { Mutex() }
                val execs = tcMutex.withLock { ensureToolchainBinaries(spec, onProgress) }

                // 2. Verify executable versions
                probeExecutable(execs.leanExe, "--version")
                probeExecutable(execs.lakeExe, "--version")

                // 3. Prepare per-lock Lake package workspace
                val pkgWorkDir = File(packagesRoot, lockSha)
                pkgWorkDir.mkdirs()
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
                    onProgress("packages", "Materializing locked Lake packages for lock ${lockSha.take(12)}")
                    runCommand(
                        listOf(execs.lakeExe, "env", "true"),
                        pkgWorkDir,
                        execs.toolchainDir,
                        onOutputLine = { line -> onProgress("packages", line) },
                    )
                } else if (hasRequireBlocks) {
                    onProgress("packages", "Fetching Lake packages (lake update --keep-toolchain) for lock ${lockSha.take(12)}")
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
                    onProgress("cache", "Downloading Mathlib precompiled cache (lake exe cache get) for lock ${lockSha.take(12)}")
                    runCommand(
                        listOf(execs.lakeExe, "exe", "cache", "get"),
                        pkgWorkDir,
                        execs.toolchainDir,
                        onOutputLine = { line -> onProgress("cache", line) },
                    )
                }

                val marker = ReadyMarker(
                    runtimeLockSha256 = lockSha,
                    leanToolchain = spec.leanToolchain,
                    preparedAt = Clock.System.now().toString(),
                )
                FileUtils.atomicWriteText(File(pkgWorkDir, ".ready.json"), dataJson.encodeToString(marker))
                readyMarkers[lockSha] = marker
                preparing.remove(lockSha)
                failedReasons.remove(lockSha)
                onProgress("ready", "Toolchain ${spec.leanToolchain} ready for lock ${lockSha.take(12)}")
                Result.success(marker)
            } catch (e: CancellationException) {
                preparing.remove(lockSha)
                throw e
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                preparing.remove(lockSha)
                failedReasons[lockSha] = msg
                logger.warning("Failed preparing runtime $lockSha (${spec.leanToolchain}): $msg", t)
                Result.failure(t)
            }
        }
    }

    private suspend fun ensureToolchainBinaries(
        spec: RuntimeSourceSpec,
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
        val existingLake = File(binDir, "lake")
        val existingLean = File(binDir, "lean")
        if (existingLake.isFile && existingLean.isFile) {
            return ResolvedExecutables(existingLake.absolutePath, existingLean.absolutePath, targetDir.absolutePath)
        }

        if (!runtimeConfig.autoProvision) {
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
        val candidates = normalizedMirrors.flatMap { base ->
            listOf(
                "$base/$tag/lean-${tag.removePrefix("v")}-$platformSuffix.tar.zst",
                "$base/$tag/lean-${tag.removePrefix("v")}-$platformSuffix.tar.gz",
            )
        }

        val freeDisk = toolchainsRoot.usableSpace
        if (freeDisk < runtimeConfig.minFreeDiskBytesForProvision) {
            error("Insufficient disk space for toolchain download (free=$freeDisk bytes)")
        }

        val client = sharedHttpClient

        var downloadedFile: File? = null
        var lastError: String? = null
        for (url in candidates) {
            onProgress("downloading", "Trying $url")
            val ext = if (url.endsWith(".tar.zst")) ".tar.zst" else ".tar.gz"
            val tmp = File(toolchainsRoot, ".download-${sanitizedVersion(spec.leanToolchain)}$ext")
            try {
                val req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(runtimeConfig.packageDownloadTimeoutSeconds.coerceAtLeast(60)))
                    .GET()
                    .build()
                val resp = client.send(req, HttpResponse.BodyHandlers.ofFile(tmp.toPath()))
                val contentType = resp.headers().firstValue("content-type").orElse("").lowercase()
                val magicOk = tmp.length() > 1024 && isValidArchiveMagic(tmp, ext == ".tar.zst")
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
            val tarCmd = listOf("tar", "-xf", archive.absolutePath, "-C", extractStage.absolutePath, "--strip-components=1")
            runCommand(tarCmd, toolchainsRoot, null)
            FileUtils.deleteRecursivelySafe(targetDir)
            if (!extractStage.renameTo(targetDir)) {
                FileUtils.copyDirectory(extractStage, targetDir)
            }
        } finally {
            archive.delete()
            FileUtils.deleteRecursivelySafe(extractStage)
        }
        val finalLake = File(targetDir, "bin/lake")
        val finalLean = File(targetDir, "bin/lean")
        if (!finalLake.isFile || !finalLean.isFile) {
            error("Extracted toolchain missing bin/lake or bin/lean")
        }
        finalLake.setExecutable(true)
        finalLean.setExecutable(true)
        return ResolvedExecutables(finalLake.absolutePath, finalLean.absolutePath, targetDir.absolutePath)
    }

    private fun isValidArchiveMagic(file: File, isZst: Boolean): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        val b = ByteArray(4)
        file.inputStream().use { ins ->
            if (ins.read(b) < 4) return false
        }
        return if (isZst) {
            b[0] == 0x28.toByte() && b[1] == 0xB5.toByte() && b[2] == 0x2F.toByte() && b[3] == 0xFD.toByte()
        } else {
            b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte()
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
        val proc = ProcessBuilder(exe, arg).redirectErrorStream(true).start()
        val outBuf = StringBuilder()
        val reader = Thread {
            runCatching {
                proc.inputStream.bufferedReader().use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        if (outBuf.length < 4096) outBuf.append(line).append('\n')
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val finished = proc.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            runCatching { proc.descendants().forEach { runCatching { it.destroyForcibly() } } }
            runCatching { proc.destroyForcibly() }
            reader.join(1000)
            error("Executable probe timed out after 30s for $exe $arg")
        }
        reader.join(2000)
        if (proc.exitValue() != 0) {
            error("Executable probe failed for $exe $arg: $outBuf")
        }
    }

    private suspend fun runCommand(
        cmd: List<String>,
        dir: File,
        toolchainDir: String?,
        onOutputLine: (suspend (String) -> Unit)? = null,
    ) {
        val pb = ProcessBuilder(cmd).directory(dir).redirectErrorStream(true)
        pb.environment().remove("ELAN_HOME")
        pb.environment()["XDG_CACHE_HOME"] = File(packagesRoot, ".cache").apply { mkdirs() }.absolutePath
        if (!toolchainDir.isNullOrBlank()) {
            val oldPath = pb.environment()["PATH"] ?: System.getenv("PATH") ?: ""
            pb.environment()["PATH"] = "$toolchainDir/bin${File.pathSeparator}$oldPath"
        }
        val proc = pb.start()
        val tailLock = Any()
        val tail = StringBuilder()
        val readerThread = Thread {
            var lastEmitMs = 0L
            proc.inputStream.bufferedReader().use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    synchronized(tailLock) {
                        tail.append(line).append('\n')
                        if (tail.length > 4000) {
                            tail.delete(0, tail.length - 3000)
                        }
                    }
                    val trimmed = line.trim()
                    if (onOutputLine != null && trimmed.isNotEmpty()) {
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 3000L) {
                            lastEmitMs = now
                            runCatching { runBlocking { onOutputLine(trimmed.take(240)) } }
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val timeoutSec = runtimeConfig.packageDownloadTimeoutSeconds.coerceAtLeast(60)
        try {
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                runCatching { proc.descendants().forEach { runCatching { it.destroyForcibly() } } }
                runCatching { proc.destroyForcibly() }
                readerThread.join(2000)
                error("Command timed out after ${timeoutSec}s: ${cmd.joinToString(" ")}")
            }
            readerThread.join(5000)
            if (proc.exitValue() != 0) {
                val out = synchronized(tailLock) { tail.toString() }
                error("Command exited ${proc.exitValue()}: ${cmd.joinToString(" ")}\n${out.takeLast(1500)}")
            }
        } finally {
            if (proc.isAlive) {
                runCatching { proc.descendants().forEach { runCatching { it.destroyForcibly() } } }
                runCatching { proc.destroyForcibly() }
            }
        }
    }
}
