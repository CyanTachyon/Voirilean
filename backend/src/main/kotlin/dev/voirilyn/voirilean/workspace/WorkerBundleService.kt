package dev.voirilyn.voirilean.workspace

import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.config.WorkerConfig
import dev.voirilyn.voirilean.config.WorkerServerUrls
import dev.voirilyn.voirilean.config.WorkerYamlConfig
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.AuthUser
import dev.voirilyn.voirilean.dataClass.WorkerBundlePlatformView
import dev.voirilyn.voirilean.dataClass.WorkerBundleStatusResponse
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.workDir
import dev.voirilyn.voirilean.worker.WorkerSelfUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.UnixStat
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry

enum class WorkerBundlePlatform(
    val id: String,
    val label: String,
    val adoptiumOs: String,
    val adoptiumArch: String,
    val osFamily: String,
    val includesJre: Boolean,
) {
    LINUX_X64("linux-x64", "Linux (x86_64)", "linux", "x64", "linux", true),
    LINUX_ARM64("linux-arm64", "Linux (ARM64)", "linux", "aarch64", "linux", true),
    MACOS_ARM64("macos-arm64", "macOS (Apple Silicon / ARM64)", "mac", "aarch64", "macos", true),
    MACOS_X64("macos-x64", "macOS (Intel / x86_64)", "mac", "x64", "macos", true),
    WINDOWS_X64("windows-x64", "Windows (x64)", "windows", "x64", "windows", true),
    JAR_ONLY("jar-only", "通用精简版（仅 JAR，需本机已有 Java 17）", "", "", "any", false),
    ;

    companion object {
        @JvmStatic
        fun fromId(raw: String?): WorkerBundlePlatform? {
            val norm = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.id == norm }
        }
    }
}

class WorkerBundleService {
    private val logger = VoirileanLogger.getLogger<WorkerBundleService>()

    @Serializable
    data class JreCacheMarker(
        val platform: String,
        val version: String? = null,
        val sourceUrl: String,
        val sizeBytes: Long,
        val preparedAt: String,
    )

    private data class PlatformState(
        val status: String, // READY, DOWNLOADING, PENDING, FAILED
        val marker: JreCacheMarker? = null,
        val error: String? = null,
    )

    data class WorkerJarInfo(
        val file: File,
        val sizeBytes: Long,
        val sha256: String,
        val crc32: Long,
    )

    private data class JarMetaCache(
        val canonicalPath: String,
        val length: Long,
        val lastModified: Long,
        val crc32: Long,
        val sha256: String,
    )

    private val platformStates = ConcurrentHashMap<String, PlatformState>()
    private val platformMutexes = ConcurrentHashMap<String, Mutex>()
    private val downloadSemaphore = Semaphore(2)
    private var serviceScope: CoroutineScope? = null
    private var preloadJob: Job? = null

    @Volatile
    private var cachedJarMeta: JarMetaCache? = null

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

    private val jreCacheRoot: File
        get() = resolvePath(systemConfig.workerBundle.jreCacheDir).apply { mkdirs() }

    private fun cachedZipFile(platform: WorkerBundlePlatform): File =
        File(jreCacheRoot, "${platform.id}.zip")

    private fun cachedMarkerFile(platform: WorkerBundlePlatform): File =
        File(jreCacheRoot, "${platform.id}.ready.json")

    fun enabledPlatforms(): List<WorkerBundlePlatform> {
        val configured = systemConfig.workerBundle.platforms
            .mapNotNull { WorkerBundlePlatform.fromId(it) }
            .filter { it.includesJre }
            .distinct()
        return configured + WorkerBundlePlatform.JAR_ONLY
    }

    fun isPlatformEnabled(platform: WorkerBundlePlatform): Boolean {
        if (!platform.includesJre) return true
        return systemConfig.workerBundle.platforms.any { it.trim().equals(platform.id, ignoreCase = true) }
    }

    fun resolveWorkerJar(): File? {
        val explicit = systemConfig.workerBundle.workerJarPath?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) {
            val f = resolvePath(explicit)
            if (f.isFile) return f
        }
        val codeSourceFile = runCatching {
            val loc = WorkerBundleService::class.java.protectionDomain?.codeSource?.location
            loc?.toURI()?.let(::File)
        }.getOrNull()
        if (codeSourceFile != null && codeSourceFile.isFile && codeSourceFile.name.endsWith(".jar", ignoreCase = true)) {
            return codeSourceFile.canonicalFile
        }
        for (rel in listOf("voirilean.jar", "build/libs/voirilean.jar")) {
            val candidate = File(workDir, rel)
            if (candidate.isFile) return candidate.canonicalFile
        }
        return null
    }

    fun start(scope: CoroutineScope) {
        serviceScope = scope
        scanCachedJres()
        val cfg = systemConfig.workerBundle
        if (!cfg.enabled) return
        val targets = enabledPlatforms().filter { it.includesJre }
        val localOverrides = cfg.localJreOverrides
        preloadJob?.cancel()
        preloadJob = scope.launch(Dispatchers.IO) {
            for (platform in targets) {
                val hasLocal = !localOverrides[platform.id].isNullOrBlank()
                if (platformStates[platform.id]?.status == "READY") continue
                if (!hasLocal && !cfg.autoDownloadJreOnStartup) {
                    platformStates.putIfAbsent(platform.id, PlatformState("PENDING"))
                    continue
                }
                launch {
                    downloadSemaphore.withPermit {
                        ensurePlatformPrepared(platform, allowNetwork = cfg.autoDownloadJreOnStartup)
                    }
                }
            }
        }
    }

    fun stop() {
        preloadJob?.cancel()
        preloadJob = null
        serviceScope = null
    }

    private fun scanCachedJres() {
        val root = jreCacheRoot
        if (!root.isDirectory) return
        for (platform in WorkerBundlePlatform.entries) {
            if (!platform.includesJre) continue
            val zipFile = File(root, "${platform.id}.zip")
            val markerFile = File(root, "${platform.id}.ready.json")
            if (zipFile.isFile && markerFile.isFile) {
                val marker = runCatching {
                    dataJson.decodeFromString<JreCacheMarker>(markerFile.readText())
                }.getOrNull()
                if (marker != null && marker.platform == platform.id && zipFile.length() == marker.sizeBytes && zipFile.length() > 0L) {
                    platformStates[platform.id] = PlatformState("READY", marker)
                    continue
                }
            }
            platformStates.putIfAbsent(platform.id, PlatformState("PENDING"))
        }
    }

    fun triggerPrepare(platform: WorkerBundlePlatform? = null) {
        val scope = serviceScope ?: return
        val targets = if (platform != null) {
            listOf(platform).filter { it.includesJre && isPlatformEnabled(it) }
        } else {
            enabledPlatforms().filter { it.includesJre }
        }
        for (target in targets) {
            val st = platformStates[target.id]?.status
            if (st == "READY" && cachedZipFile(target).isFile) continue
            if (st == "DOWNLOADING") continue
            scope.launch(Dispatchers.IO) {
                downloadSemaphore.withPermit {
                    ensurePlatformPrepared(target, allowNetwork = true)
                }
            }
        }
    }

    fun cachedJreZip(platform: WorkerBundlePlatform): File? {
        if (!platform.includesJre) return null
        val f = cachedZipFile(platform)
        val st = platformStates[platform.id]
        if (st?.status == "READY" && f.isFile && f.length() > 0L) return f
        return null
    }

    fun statusForUser(suggestedNodeName: String): WorkerBundleStatusResponse {
        val cfg = systemConfig.workerBundle
        val jarFile = resolveWorkerJar()
        val jarSize = jarFile?.length()
        val wsUrl = runCatching { WorkerServerUrls.publicBaseUrlToWorkerWsUrl(systemConfig.publicBaseUrl) }
            .getOrElse { systemConfig.publicBaseUrl }
        val views = enabledPlatforms().map { p ->
            if (!p.includesJre) {
                WorkerBundlePlatformView(
                    id = p.id,
                    label = p.label,
                    osFamily = p.osFamily,
                    includesJre = false,
                    status = if (jarFile != null) "READY" else "FAILED",
                    jreVersion = null,
                    jreSizeBytes = null,
                    estimatedBundleBytes = jarSize,
                    error = if (jarFile == null) "服务端未找到可打包的 voirilean.jar" else null,
                )
            } else {
                val st = platformStates[p.id] ?: PlatformState("PENDING")
                val jreSize = st.marker?.sizeBytes
                val est = if (jarSize != null && jreSize != null) jarSize + jreSize else null
                WorkerBundlePlatformView(
                    id = p.id,
                    label = p.label,
                    osFamily = p.osFamily,
                    includesJre = true,
                    status = st.status,
                    jreVersion = st.marker?.version,
                    jreSizeBytes = jreSize,
                    estimatedBundleBytes = est,
                    error = st.error,
                )
            }
        }
        return WorkerBundleStatusResponse(
            enabled = cfg.enabled,
            jarAvailable = jarFile != null,
            jarSizeBytes = jarSize,
            serverUrl = wsUrl,
            suggestedNodeName = suggestedNodeName,
            platforms = views,
        )
    }

    private suspend fun ensurePlatformPrepared(platform: WorkerBundlePlatform, allowNetwork: Boolean) {
        if (!platform.includesJre) return
        val mutex = platformMutexes.computeIfAbsent(platform.id) { Mutex() }
        mutex.withLock {
            val zipOut = cachedZipFile(platform)
            val markerOut = cachedMarkerFile(platform)
            if (platformStates[platform.id]?.status == "READY" && zipOut.isFile && zipOut.length() > 0L) {
                return
            }
            val cfg = systemConfig.workerBundle
            val localOverride = cfg.localJreOverrides[platform.id]?.trim()?.takeIf { it.isNotEmpty() }
            if (localOverride == null && !allowNetwork) {
                platformStates[platform.id] = PlatformState("PENDING")
                return
            }

            platformStates[platform.id] = PlatformState("DOWNLOADING")
            val stageZip = File(jreCacheRoot, ".${platform.id}.zip.tmp-${System.currentTimeMillis()}")
            var downloadedTmp: File? = null
            try {
                val sourceDesc: String
                val sourceFile: File
                if (localOverride != null) {
                    val f = resolvePath(localOverride)
                    require(f.exists()) { "Configured localJreOverrides[${platform.id}] does not exist: ${f.absolutePath}" }
                    sourceFile = f
                    sourceDesc = "local:${f.absolutePath}"
                } else {
                    val (dlFile, dlUrl) = downloadJreArchive(platform, cfg)
                    downloadedTmp = dlFile
                    sourceFile = dlFile
                    sourceDesc = dlUrl
                }

                logger.info("Normalizing OpenJDK 17 JRE for ${platform.id} from $sourceDesc")
                val version = normalizeJreSourceToZip(sourceFile, platform, stageZip)
                moveAtomically(stageZip, zipOut)
                val marker = JreCacheMarker(
                    platform = platform.id,
                    version = version,
                    sourceUrl = sourceDesc,
                    sizeBytes = zipOut.length(),
                    preparedAt = Clock.System.now().toString(),
                )
                FileUtils.atomicWriteText(markerOut, dataJson.encodeToString(marker))
                platformStates[platform.id] = PlatformState("READY", marker)
                logger.info(
                    "OpenJDK 17 JRE cached for ${platform.id} (version=${version ?: "17"}, size=${zipOut.length()} bytes)"
                )
            } catch (e: CancellationException) {
                platformStates[platform.id] = PlatformState("PENDING")
                throw e
            } catch (t: Throwable) {
                val msg = t.message?.take(240) ?: t.javaClass.simpleName
                logger.warning("Failed preparing OpenJDK 17 JRE for ${platform.id}: $msg", t)
                platformStates[platform.id] = PlatformState("FAILED", error = msg)
            } finally {
                runCatching { stageZip.delete() }
                runCatching { downloadedTmp?.delete() }
            }
        }
    }

    private fun downloadJreArchive(
        platform: WorkerBundlePlatform,
        cfg: dev.voirilyn.voirilean.config.WorkerBundleConfig,
    ): Pair<File, String> {
        val templates = cfg.jreDownloadUrls.ifEmpty {
            listOf("https://api.adoptium.net/v3/binary/latest/17/ga/{os}/{arch}/jre/hotspot/normal/eclipse")
        }
        val timeoutSec = cfg.downloadTimeoutSeconds.coerceAtLeast(30)
        var lastErr: String? = null
        for (tpl in templates) {
            val url = tpl.trim()
                .replace("{os}", platform.adoptiumOs)
                .replace("{arch}", platform.adoptiumArch)
            if (url.isEmpty()) continue
            val tmp = File(jreCacheRoot, ".download-${platform.id}-${System.currentTimeMillis()}.tmp")
            try {
                logger.info("Downloading OpenJDK 17 JRE for ${platform.id} from $url")
                val req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("User-Agent", "Voirilean-Central/0.1")
                    .GET()
                    .build()
                val resp = sharedHttpClient.send(req, HttpResponse.BodyHandlers.ofFile(tmp.toPath()))
                val contentType = resp.headers().firstValue("content-type").orElse("").lowercase()
                val magic = detectArchiveKind(tmp)
                if (resp.statusCode() in 200..299 && !contentType.startsWith("text/") && tmp.length() > 1024 && magic != null) {
                    return tmp to url
                }
                val sz = tmp.length()
                tmp.delete()
                lastErr = "Invalid archive or HTTP ${resp.statusCode()} (content-type=${contentType.ifBlank { "unknown" }}, size=$sz) from $url"
            } catch (e: Throwable) {
                tmp.delete()
                lastErr = "${e.message ?: e.javaClass.simpleName} ($url)"
            }
        }
        error("Failed to download OpenJDK 17 JRE for ${platform.id}: ${lastErr ?: "no download URLs configured"}")
    }

    fun resolveWorkerJarInfo(): WorkerJarInfo? {
        val jarFile = resolveWorkerJar() ?: return null
        val meta = computeOrGetJarMeta(jarFile)
        return WorkerJarInfo(
            file = jarFile,
            sizeBytes = meta.length,
            sha256 = meta.sha256,
            crc32 = meta.crc32,
        )
    }

    @Synchronized
    private fun computeOrGetJarMeta(jarFile: File): JarMetaCache {
        val path = jarFile.canonicalPath
        val len = jarFile.length()
        val mtime = jarFile.lastModified()
        val existing = cachedJarMeta
        if (existing != null && existing.canonicalPath == path && existing.length == len && existing.lastModified == mtime) {
            return existing
        }
        val crc = CRC32()
        val sha = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        jarFile.inputStream().use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                crc.update(buf, 0, n)
                sha.update(buf, 0, n)
            }
        }
        val meta = JarMetaCache(path, len, mtime, crc.value, FileUtils.toHex(sha.digest()))
        cachedJarMeta = meta
        return meta
    }

    private fun jarCrcFor(jarFile: File): Long = computeOrGetJarMeta(jarFile).crc32

    fun estimateBundleBytes(platform: WorkerBundlePlatform): Long? {
        val jarFile = resolveWorkerJar() ?: return null
        val jarSize = jarFile.length()
        val jreSize = if (platform.includesJre) {
            cachedJreZip(platform)?.length() ?: return null
        } else {
            0L
        }
        // Account for STORED voirilean.jar + raw-copied JRE entries + small compressed config/scripts & ZIP directory
        return jarSize + jreSize + 8192L
    }

    fun streamWorkerBundleZip(
        user: AuthUser,
        platform: WorkerBundlePlatform,
        nodeName: String,
        outputStream: OutputStream,
    ) {
        val jarFile = resolveWorkerJar() ?: error("Cannot locate voirilean.jar for worker bundle")
        val cachedJre = if (platform.includesJre) {
            cachedJreZip(platform) ?: error("OpenJDK 17 JRE for ${platform.id} is not ready yet")
        } else {
            null
        }
        val wsUrl = WorkerServerUrls.publicBaseUrlToWorkerWsUrl(systemConfig.publicBaseUrl)
        val jarCrc = jarCrcFor(jarFile)
        streamBundleDirect(
            jarFile = jarFile,
            jarCrc = jarCrc,
            cachedJreZip = cachedJre,
            platform = platform,
            serverUrl = wsUrl,
            userUuid = user.workUuid,
            nodeName = nodeName,
            outputStream = outputStream,
        )
    }

    companion object {
        private const val MODE_0755 = 0x1ED
        private const val MODE_0644 = 0x1A4
        private const val MODE_0777 = 0x1FF
        private val JRE_ROOT_NAMES = setOf("bin", "lib", "conf", "legal", "Contents", "release", "man", "include")
        private val JAVA_VERSION_REGEX = Regex("""(?m)^JAVA_VERSION="([^"]+)"""")

        private enum class ArchiveKind { GZIP_TAR, ZIP }

        private fun detectArchiveKind(file: File): ArchiveKind? {
            if (!file.isFile || file.length() < 4L) return null
            val b = ByteArray(4)
            file.inputStream().use { ins ->
                if (ins.read(b) < 4) return null
            }
            return when {
                b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte() -> ArchiveKind.GZIP_TAR
                b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() && b[2] == 0x03.toByte() && b[3] == 0x04.toByte() -> ArchiveKind.ZIP
                else -> null
            }
        }

        private fun sanitizeArchivePath(raw: String): String? {
            var norm = raw.replace('\\', '/').trim()
            while (norm.startsWith("./")) norm = norm.removePrefix("./")
            norm = norm.trimStart('/').trimEnd('/')
            if (norm.isEmpty() || norm == ".") return null
            val parts = norm.split('/')
            for (part in parts) {
                if (part.isEmpty() || part == "." || part == "..") {
                    throw SecurityException("Unsafe archive entry path: $raw")
                }
            }
            return parts.joinToString("/")
        }

        private fun shouldBeExecutable(relUnderJre: String): Boolean {
            return relUnderJre.startsWith("jre/bin/") ||
                relUnderJre.startsWith("jre/Contents/Home/bin/") ||
                relUnderJre == "jre/lib/jspawnhelper" ||
                relUnderJre == "jre/Contents/Home/lib/jspawnhelper"
        }

        private fun isExpectedJavaBinary(platform: WorkerBundlePlatform, relUnderJre: String): Boolean =
            when (platform.osFamily) {
                "windows" -> relUnderJre.equals("jre/bin/java.exe", ignoreCase = true)
                "macos" -> relUnderJre == "jre/Contents/Home/bin/java" || relUnderJre == "jre/bin/java"
                else -> relUnderJre == "jre/bin/java"
            }

        private fun parseAndValidateJava17Version(releaseText: String?): String? {
            if (releaseText.isNullOrBlank()) return null
            val ver = JAVA_VERSION_REGEX.find(releaseText)?.groupValues?.get(1)?.trim() ?: return null
            if (ver != "17" && !ver.startsWith("17.")) {
                error("Expected OpenJDK 17 JRE, but archive contains JAVA_VERSION=$ver")
            }
            return ver
        }

        private fun moveAtomically(src: File, dst: File) {
            dst.parentFile?.mkdirs()
            try {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }

        /**
         * Normalizes a downloaded or local OpenJDK 17 JRE (`.tar.gz`, `.zip`, or unpacked directory)
         * into a single standardized zip whose entries live under `jre/...`, preserving POSIX modes
         * and symlinks and verifying Java 17 + presence of the target platform's `java` binary.
         * Returns the parsed `JAVA_VERSION` (if a `release` file is present).
         */
        @JvmStatic
        fun normalizeJreSourceToZip(source: File, platform: WorkerBundlePlatform, outputZip: File): String? {
            outputZip.parentFile?.mkdirs()
            var hasJavaBin = false
            var releaseText: String? = null

            ZipArchiveOutputStream(FileOutputStream(outputZip)).use { zos ->
                zos.setUseZip64(Zip64Mode.AsNeeded)
                zos.encoding = "UTF-8"

                if (source.isDirectory) {
                    val base = source.toPath().toAbsolutePath().normalize()
                    val topChildren = source.listFiles()?.filter { !it.name.startsWith(".") }.orEmpty()
                    val stripRoot = if (topChildren.size == 1 && topChildren[0].isDirectory && topChildren[0].name !in JRE_ROOT_NAMES) {
                        topChildren[0].toPath().toAbsolutePath().normalize()
                    } else {
                        base
                    }
                    Files.walk(stripRoot).use { stream ->
                        stream.forEach { p ->
                            if (p == stripRoot) return@forEach
                            val rel = sanitizeArchivePath(stripRoot.relativize(p).toString()) ?: return@forEach
                            val jreRel = "jre/$rel"
                            if (Files.isSymbolicLink(p)) {
                                val target = Files.readSymbolicLink(p).toString().replace('\\', '/')
                                val entry = ZipArchiveEntry(jreRel)
                                entry.unixMode = UnixStat.LINK_FLAG or MODE_0777
                                zos.putArchiveEntry(entry)
                                zos.write(target.toByteArray(Charsets.UTF_8))
                                zos.closeArchiveEntry()
                            } else if (Files.isDirectory(p)) {
                                val entry = ZipArchiveEntry("$jreRel/")
                                entry.unixMode = UnixStat.DIR_FLAG or MODE_0755
                                zos.putArchiveEntry(entry)
                                zos.closeArchiveEntry()
                            } else if (Files.isRegularFile(p)) {
                                val entry = ZipArchiveEntry(jreRel)
                                val exec = Files.isExecutable(p) || shouldBeExecutable(jreRel)
                                entry.unixMode = UnixStat.FILE_FLAG or (if (exec) MODE_0755 else MODE_0644)
                                zos.putArchiveEntry(entry)
                                if (jreRel == "jre/release" || jreRel == "jre/Contents/Home/release") {
                                    val bytes = Files.readAllBytes(p)
                                    releaseText = bytes.toString(Charsets.UTF_8)
                                    zos.write(bytes)
                                } else {
                                    Files.newInputStream(p).use { it.copyTo(zos, 64 * 1024) }
                                }
                                zos.closeArchiveEntry()
                                if (isExpectedJavaBinary(platform, jreRel)) hasJavaBin = true
                            }
                        }
                    }
                } else {
                    val kind = detectArchiveKind(source)
                        ?: error("Unsupported JRE archive format (expected .tar.gz or .zip): ${source.name}")
                    when (kind) {
                        ArchiveKind.GZIP_TAR -> {
                            var stripPrefix: String? = null
                            var stripDecided = false
                            TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(source.inputStream(), 64 * 1024))).use { tis ->
                                while (true) {
                                    val tarEntry = tis.nextEntry ?: break
                                    val clean = sanitizeArchivePath(tarEntry.name) ?: continue
                                    if (!stripDecided) {
                                        stripDecided = true
                                        val firstSeg = clean.substringBefore('/')
                                        if (firstSeg !in JRE_ROOT_NAMES) {
                                            stripPrefix = "$firstSeg/"
                                        }
                                    }
                                    val stripped = if (stripPrefix != null) {
                                        if (clean == stripPrefix!!.removeSuffix("/")) continue
                                        if (clean.startsWith(stripPrefix!!)) clean.removePrefix(stripPrefix!!) else clean
                                    } else {
                                        clean
                                    }
                                    if (stripped.isEmpty()) continue
                                    val jreRel = "jre/$stripped"
                                    when {
                                        tarEntry.isSymbolicLink -> {
                                            val entry = ZipArchiveEntry(jreRel)
                                            entry.unixMode = UnixStat.LINK_FLAG or MODE_0777
                                            zos.putArchiveEntry(entry)
                                            zos.write(tarEntry.linkName.toByteArray(Charsets.UTF_8))
                                            zos.closeArchiveEntry()
                                        }
                                        tarEntry.isDirectory -> {
                                            val entry = ZipArchiveEntry("$jreRel/")
                                            val perm = (tarEntry.mode and 0x0FFF).takeIf { it != 0 } ?: MODE_0755
                                            entry.unixMode = UnixStat.DIR_FLAG or perm
                                            zos.putArchiveEntry(entry)
                                            zos.closeArchiveEntry()
                                        }
                                        tarEntry.isFile -> {
                                            val entry = ZipArchiveEntry(jreRel)
                                            var perm = (tarEntry.mode and 0x0FFF).takeIf { it != 0 } ?: MODE_0644
                                            if (shouldBeExecutable(jreRel)) perm = perm or MODE_0755
                                            entry.unixMode = UnixStat.FILE_FLAG or perm
                                            zos.putArchiveEntry(entry)
                                            if (jreRel == "jre/release" || jreRel == "jre/Contents/Home/release") {
                                                val bytes = tis.readBytes()
                                                releaseText = bytes.toString(Charsets.UTF_8)
                                                zos.write(bytes)
                                            } else {
                                                tis.copyTo(zos, 64 * 1024)
                                            }
                                            zos.closeArchiveEntry()
                                            if (isExpectedJavaBinary(platform, jreRel)) hasJavaBin = true
                                        }
                                    }
                                }
                            }
                        }
                        ArchiveKind.ZIP -> {
                            ZipFile.builder().setFile(source).get().use { jf ->
                                val allEntries = jf.entries.toList()
                                val cleaned = allEntries.mapNotNull { e ->
                                    sanitizeArchivePath(e.name)?.let { e to it }
                                }
                                val topSegs = cleaned.map { it.second.substringBefore('/') }.toSet()
                                val stripPrefix = if (topSegs.size == 1 && topSegs.first() !in JRE_ROOT_NAMES) {
                                    "${topSegs.first()}/"
                                } else {
                                    null
                                }
                                for ((srcEntry, clean) in cleaned) {
                                    val stripped = if (stripPrefix != null) {
                                        if (clean == stripPrefix.removeSuffix("/")) continue
                                        clean.removePrefix(stripPrefix)
                                    } else {
                                        clean
                                    }
                                    if (stripped.isEmpty()) continue
                                    val jreRel = "jre/$stripped"
                                    val isSymlink = srcEntry.isUnixSymlink
                                    if (isSymlink) {
                                        val entry = ZipArchiveEntry(jreRel)
                                        entry.unixMode = UnixStat.LINK_FLAG or MODE_0777
                                        zos.putArchiveEntry(entry)
                                        jf.getInputStream(srcEntry).use { it.copyTo(zos) }
                                        zos.closeArchiveEntry()
                                    } else if (srcEntry.isDirectory) {
                                        val entry = ZipArchiveEntry("$jreRel/")
                                        val perm = (srcEntry.unixMode and 0x0FFF).takeIf { it != 0 } ?: MODE_0755
                                        entry.unixMode = UnixStat.DIR_FLAG or perm
                                        zos.putArchiveEntry(entry)
                                        zos.closeArchiveEntry()
                                    } else {
                                        val entry = ZipArchiveEntry(jreRel)
                                        var perm = (srcEntry.unixMode and 0x0FFF).takeIf { it != 0 } ?: MODE_0644
                                        if (shouldBeExecutable(jreRel)) perm = perm or MODE_0755
                                        entry.unixMode = UnixStat.FILE_FLAG or perm
                                        zos.putArchiveEntry(entry)
                                        if (jreRel == "jre/release" || jreRel == "jre/Contents/Home/release") {
                                            val bytes = jf.getInputStream(srcEntry).use { it.readBytes() }
                                            releaseText = bytes.toString(Charsets.UTF_8)
                                            zos.write(bytes)
                                        } else {
                                            jf.getInputStream(srcEntry).use { it.copyTo(zos, 64 * 1024) }
                                        }
                                        zos.closeArchiveEntry()
                                        if (isExpectedJavaBinary(platform, jreRel)) hasJavaBin = true
                                    }
                                }
                            }
                        }
                    }
                }
                zos.finish()
            }

            val parsedVersion = parseAndValidateJava17Version(releaseText)
            if (!hasJavaBin) {
                error("Normalized JRE archive for ${platform.id} is missing expected Java binary")
            }
            return parsedVersion
        }

        /**
         * Streams a ready-to-run worker bundle `.zip` containing `voirilean.jar`, prefilled `worker.yaml`,
         * OS-appropriate startup script(s), `README.txt`, and (when `cachedJreZip != null`) raw-copied
         * normalized OpenJDK 17 JRE entries without recompression.
         */
        @JvmStatic
        fun streamBundleDirect(
            jarFile: File,
            jarCrc: Long,
            cachedJreZip: File?,
            platform: WorkerBundlePlatform,
            serverUrl: String,
            userUuid: String,
            nodeName: String,
            outputStream: OutputStream,
        ) {
            val workerYaml = ConfigLoader.configSerializer.encodeToString(
                WorkerYamlConfig(
                    configVersion = ConfigLoader.CURRENT_CONFIG_VERSION,
                    worker = WorkerConfig(
                        serverUrl = serverUrl,
                        userUuid = userUuid,
                        nodeName = nodeName,
                    )
                )
            ) + "\n"

            ZipArchiveOutputStream(outputStream).use { zos ->
                zos.setUseZip64(Zip64Mode.AsNeeded)
                zos.encoding = "UTF-8"

                // 1. voirilean.jar (STORED: zero recompression CPU)
                val jarSize = jarFile.length()
                val jarEntry = ZipArchiveEntry("voirilean.jar").apply {
                    method = ZipEntry.STORED
                    size = jarSize
                    compressedSize = jarSize
                    crc = jarCrc
                    unixMode = UnixStat.FILE_FLAG or MODE_0644
                }
                zos.putArchiveEntry(jarEntry)
                jarFile.inputStream().use { it.copyTo(zos, 64 * 1024) }
                zos.closeArchiveEntry()

                // 2. worker.yaml
                writeDeflatedEntry(zos, "worker.yaml", workerYaml.toByteArray(Charsets.UTF_8), MODE_0644)

                // 3. OS-specific startup script(s)
                when (platform.osFamily) {
                    "windows" -> {
                        writeDeflatedEntry(zos, "start.ps1", buildStartPs1Bytes(), MODE_0644)
                        writeDeflatedEntry(zos, "start.cmd", buildStartCmdBytes(), MODE_0644)
                    }
                    "linux", "macos" -> {
                        writeDeflatedEntry(zos, "start.sh", buildStartShBytes(), MODE_0755)
                    }
                    else -> {
                        writeDeflatedEntry(zos, "start.sh", buildStartShBytes(), MODE_0755)
                        writeDeflatedEntry(zos, "start.ps1", buildStartPs1Bytes(), MODE_0644)
                        writeDeflatedEntry(zos, "start.cmd", buildStartCmdBytes(), MODE_0644)
                    }
                }

                // 4. Platform-tailored README.txt
                writeDeflatedEntry(zos, "README.txt", buildReadmeText(platform, serverUrl, nodeName).toByteArray(Charsets.UTF_8), MODE_0644)

                // 5. Raw-copied pre-normalized JRE entries (zero recompression, preserves POSIX modes & symlinks)
                if (cachedJreZip != null && cachedJreZip.isFile) {
                    ZipFile.builder().setFile(cachedJreZip).get().use { jf ->
                        val entries = jf.entries
                        while (entries.hasMoreElements()) {
                            val srcEntry = entries.nextElement()
                            jf.getRawInputStream(srcEntry).use { raw ->
                                zos.addRawArchiveEntry(srcEntry, raw)
                            }
                        }
                    }
                }

                zos.finish()
            }
        }

        private fun writeDeflatedEntry(zos: ZipArchiveOutputStream, name: String, bytes: ByteArray, perm: Int) {
            val entry = ZipArchiveEntry(name).apply {
                method = ZipEntry.DEFLATED
                unixMode = UnixStat.FILE_FLAG or perm
            }
            zos.putArchiveEntry(entry)
            zos.write(bytes)
            zos.closeArchiveEntry()
        }

        private fun buildStartShBytes(): ByteArray = (
            "#!/usr/bin/env bash\n" +
                "set -euo pipefail\n" +
                "SCRIPT_DIR=\"\$(cd \"\$(dirname \"\${BASH_SOURCE[0]}\")\" && pwd)\"\n" +
                "cd \"\$SCRIPT_DIR\"\n\n" +
                "JAVA_BIN=\"\"\n" +
                "if [ -f \"\$SCRIPT_DIR/jre/bin/java\" ]; then\n" +
                "  JAVA_BIN=\"\$SCRIPT_DIR/jre/bin/java\"\n" +
                "elif [ -f \"\$SCRIPT_DIR/jre/Contents/Home/bin/java\" ]; then\n" +
                "  JAVA_BIN=\"\$SCRIPT_DIR/jre/Contents/Home/bin/java\"\n" +
                "elif [ -n \"\${JAVA_HOME:-}\" ] && [ -x \"\$JAVA_HOME/bin/java\" ]; then\n" +
                "  JAVA_BIN=\"\$JAVA_HOME/bin/java\"\n" +
                "elif command -v java >/dev/null 2>&1; then\n" +
                "  JAVA_BIN=\"\$(command -v java)\"\n" +
                "fi\n\n" +
                "if [ -z \"\$JAVA_BIN\" ]; then\n" +
                "  echo \"[Voirilean] 未找到 Java 17 运行时。请使用内置 OpenJDK 17 JRE 的完整包，或先安装 OpenJDK 17。\" >&2\n" +
                "  exit 1\n" +
                "fi\n\n" +
                "if [ ! -x \"\$JAVA_BIN\" ]; then\n" +
                "  chmod +x \"\$JAVA_BIN\" 2>/dev/null || true\n" +
                "fi\n" +
                "for helper in \"\$SCRIPT_DIR/jre/lib/jspawnhelper\" \"\$SCRIPT_DIR/jre/Contents/Home/lib/jspawnhelper\"; do\n" +
                "  if [ -f \"\$helper\" ] && [ ! -x \"\$helper\" ]; then\n" +
                "    chmod +x \"\$helper\" 2>/dev/null || true\n" +
                "  fi\n" +
                "done\n\n" +
                "if [ \"\$(uname -s 2>/dev/null)\" = \"Darwin\" ] && [ -z \"\${MACOSX_DEPLOYMENT_TARGET:-}\" ]; then\n" +
                "  export MACOSX_DEPLOYMENT_TARGET=\"14.0\"\n" +
                "fi\n\n" +
                "JAR_FILE=\"\$SCRIPT_DIR/voirilean.jar\"\n" +
                "NEW_JAR_FILE=\"\$SCRIPT_DIR/${WorkerSelfUpdate.STAGED_JAR_NAME}\"\n" +
                "BAK_JAR_FILE=\"\$SCRIPT_DIR/${WorkerSelfUpdate.BACKUP_JAR_NAME}\"\n" +
                "export ${WorkerSelfUpdate.WORKER_LAUNCHER_ENV}=\"1\"\n" +
                "export ${WorkerSelfUpdate.WORKER_JAR_ENV}=\"\$JAR_FILE\"\n\n" +
                "apply_staged_jar() {\n" +
                "  if [ -f \"\$JAR_FILE\" ]; then\n" +
                "    cp -f \"\$JAR_FILE\" \"\$BAK_JAR_FILE\" 2>/dev/null || true\n" +
                "  fi\n" +
                "  mv -f \"\$NEW_JAR_FILE\" \"\$JAR_FILE\"\n" +
                "}\n\n" +
                "while true; do\n" +
                "  if [ -f \"\$NEW_JAR_FILE\" ]; then\n" +
                "    echo \"[Voirilean] Applying staged worker update (${WorkerSelfUpdate.STAGED_JAR_NAME} -> voirilean.jar)...\"\n" +
                "    apply_staged_jar\n" +
                "  fi\n\n" +
                "  set +e\n" +
                "  \"\$JAVA_BIN\" -jar \"\$JAR_FILE\" worker -config \"\$SCRIPT_DIR/worker.yaml\" -workDir \"\$SCRIPT_DIR\" \"\$@\"\n" +
                "  EXIT_CODE=\$?\n" +
                "  set -e\n\n" +
                "  if [ \"\$EXIT_CODE\" -eq ${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE} ]; then\n" +
                "    if [ ! -f \"\$NEW_JAR_FILE\" ]; then\n" +
                "      echo \"[Voirilean] 节点请求自动更新重启 (exit ${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE})，但未找到 ${WorkerSelfUpdate.STAGED_JAR_NAME}，已停止。\" >&2\n" +
                "      exit 1\n" +
                "    fi\n" +
                "    echo \"[Voirilean] 检测到节点自动更新 (exit ${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE})，正在替换 voirilean.jar 并重启...\"\n" +
                "    apply_staged_jar\n" +
                "    continue\n" +
                "  fi\n\n" +
                "  exit \"\$EXIT_CODE\"\n" +
                "done\n"
            ).toByteArray(Charsets.UTF_8)

        private fun buildStartPs1Bytes(): ByteArray {
            val content = (
                "\$ErrorActionPreference = \"Stop\"\r\n" +
                    "\$ScriptDir = Split-Path -Parent \$MyInvocation.MyCommand.Path\r\n" +
                    "Set-Location \$ScriptDir\r\n" +
                    "\$BundledJava = Join-Path \$ScriptDir \"jre\\bin\\java.exe\"\r\n" +
                    "if (Test-Path \$BundledJava) {\r\n" +
                    "    \$JavaBin = \$BundledJava\r\n" +
                    "} elseif (\$env:JAVA_HOME -and (Test-Path (Join-Path \$env:JAVA_HOME \"bin\\java.exe\"))) {\r\n" +
                    "    \$JavaBin = Join-Path \$env:JAVA_HOME \"bin\\java.exe\"\r\n" +
                    "} else {\r\n" +
                    "    \$cmd = Get-Command java -ErrorAction SilentlyContinue\r\n" +
                    "    if (-not \$cmd) {\r\n" +
                    "        Write-Error \"[Voirilean] 未找到 Java 17 运行时。请使用内置 OpenJDK 17 JRE 的完整包，或安装 OpenJDK 17。\"\r\n" +
                    "        exit 1\r\n" +
                    "    }\r\n" +
                    "    \$JavaBin = \$cmd.Source\r\n" +
                    "}\r\n" +
                    "\$JarFile = Join-Path \$ScriptDir \"voirilean.jar\"\r\n" +
                    "\$NewJarFile = Join-Path \$ScriptDir \"${WorkerSelfUpdate.STAGED_JAR_NAME}\"\r\n" +
                    "\$BakJarFile = Join-Path \$ScriptDir \"${WorkerSelfUpdate.BACKUP_JAR_NAME}\"\r\n" +
                    "\$env:${WorkerSelfUpdate.WORKER_LAUNCHER_ENV} = \"1\"\r\n" +
                    "\$env:${WorkerSelfUpdate.WORKER_JAR_ENV} = \$JarFile\r\n" +
                    "\r\n" +
                    "function Apply-StagedJar {\r\n" +
                    "    if (Test-Path \$JarFile) {\r\n" +
                    "        Copy-Item -Path \$JarFile -Destination \$BakJarFile -Force -ErrorAction SilentlyContinue\r\n" +
                    "    }\r\n" +
                    "    for (\$i = 0; \$i -lt 20; \$i++) {\r\n" +
                    "        try {\r\n" +
                    "            Move-Item -Path \$NewJarFile -Destination \$JarFile -Force -ErrorAction Stop\r\n" +
                    "            return\r\n" +
                    "        } catch {\r\n" +
                    "            if (\$i -eq 19) { throw }\r\n" +
                    "            Start-Sleep -Milliseconds 300\r\n" +
                    "        }\r\n" +
                    "    }\r\n" +
                    "}\r\n" +
                    "\r\n" +
                    "while (\$true) {\r\n" +
                    "    if (Test-Path \$NewJarFile) {\r\n" +
                    "        Write-Host \"[Voirilean] Applying staged worker update (${WorkerSelfUpdate.STAGED_JAR_NAME} -> voirilean.jar)...\"\r\n" +
                    "        Apply-StagedJar\r\n" +
                    "    }\r\n" +
                    "\r\n" +
                    "    \$prevNativePref = \$PSNativeCommandUseErrorActionPreference\r\n" +
                    "    \$PSNativeCommandUseErrorActionPreference = \$false\r\n" +
                    "    try {\r\n" +
                    "        & \$JavaBin -jar \$JarFile worker -config (Join-Path \$ScriptDir \"worker.yaml\") -workDir (Join-Path \$ScriptDir \".\") @args\r\n" +
                    "        \$ExitCode = \$LASTEXITCODE\r\n" +
                    "    } finally {\r\n" +
                    "        \$PSNativeCommandUseErrorActionPreference = \$prevNativePref\r\n" +
                    "    }\r\n" +
                    "\r\n" +
                    "    if (\$ExitCode -eq ${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE}) {\r\n" +
                    "        if (-not (Test-Path \$NewJarFile)) {\r\n" +
                    "            Write-Error \"[Voirilean] 节点请求自动更新重启 (exit ${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE})，但未找到 ${WorkerSelfUpdate.STAGED_JAR_NAME}，已停止。\"\r\n" +
                    "            exit 1\r\n" +
                    "        }\r\n" +
                    "        Write-Host \"[Voirilean] 检测到节点自动更新 (exit ${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE})，正在替换 voirilean.jar 并重启...\"\r\n" +
                    "        Apply-StagedJar\r\n" +
                    "        continue\r\n" +
                    "    }\r\n" +
                    "\r\n" +
                    "    exit \$ExitCode\r\n" +
                    "}\r\n"
                )
            // Prepend UTF-8 BOM so Windows PowerShell 5.1 renders Chinese output cleanly.
            val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
            return bom + content.toByteArray(Charsets.UTF_8)
        }

        private fun buildStartCmdBytes(): ByteArray = (
            "@echo off\r\n" +
                "setlocal\r\n" +
                "chcp 65001 >nul\r\n" +
                "set \"SCRIPT_DIR=%~dp0\"\r\n" +
                "cd /d \"%SCRIPT_DIR%\"\r\n" +
                "if exist \"%SCRIPT_DIR%jre\\bin\\java.exe\" (\r\n" +
                "    set \"JAVA_BIN=%SCRIPT_DIR%jre\\bin\\java.exe\"\r\n" +
                ") else if defined JAVA_HOME if exist \"%JAVA_HOME%\\bin\\java.exe\" (\r\n" +
                "    set \"JAVA_BIN=%JAVA_HOME%\\bin\\java.exe\"\r\n" +
                ") else (\r\n" +
                "    where java >nul 2>&1\r\n" +
                "    if errorlevel 1 (\r\n" +
                "        echo [Voirilean] 未找到 Java 17 运行时。请使用内置 OpenJDK 17 JRE 的完整包，或安装 OpenJDK 17。\r\n" +
                "        exit /b 1\r\n" +
                "    )\r\n" +
                "    set \"JAVA_BIN=java\"\r\n" +
                ")\r\n" +
                "set \"JAR_FILE=%SCRIPT_DIR%voirilean.jar\"\r\n" +
                "set \"NEW_JAR_FILE=%SCRIPT_DIR%${WorkerSelfUpdate.STAGED_JAR_NAME}\"\r\n" +
                "set \"BAK_JAR_FILE=%SCRIPT_DIR%${WorkerSelfUpdate.BACKUP_JAR_NAME}\"\r\n" +
                "set \"${WorkerSelfUpdate.WORKER_LAUNCHER_ENV}=1\"\r\n" +
                "set \"${WorkerSelfUpdate.WORKER_JAR_ENV}=%JAR_FILE%\"\r\n" +
                "\r\n" +
                ":run_loop\r\n" +
                "if exist \"%NEW_JAR_FILE%\" (\r\n" +
                "    echo [Voirilean] Applying staged worker update ^(${WorkerSelfUpdate.STAGED_JAR_NAME} -^> voirilean.jar^)...\r\n" +
                "    call :apply_update\r\n" +
                "    if errorlevel 1 exit /b 1\r\n" +
                ")\r\n" +
                "\r\n" +
                "\"%JAVA_BIN%\" -jar \"%JAR_FILE%\" worker -config \"%SCRIPT_DIR%worker.yaml\" -workDir \"%SCRIPT_DIR%.\" %*\r\n" +
                "set \"EXIT_CODE=%ERRORLEVEL%\"\r\n" +
                "\r\n" +
                "if \"%EXIT_CODE%\"==\"${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE}\" (\r\n" +
                "    if not exist \"%NEW_JAR_FILE%\" (\r\n" +
                "        echo [Voirilean] 节点请求自动更新重启 ^(exit ${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE}^)，但未找到 ${WorkerSelfUpdate.STAGED_JAR_NAME}，已停止。\r\n" +
                "        exit /b 1\r\n" +
                "    )\r\n" +
                "    echo [Voirilean] 检测到节点自动更新 ^(exit ${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE}^)，正在替换 voirilean.jar 并重启...\r\n" +
                "    call :apply_update\r\n" +
                "    if errorlevel 1 exit /b 1\r\n" +
                "    goto :run_loop\r\n" +
                ")\r\n" +
                "\r\n" +
                "exit /b %EXIT_CODE%\r\n" +
                "\r\n" +
                ":apply_update\r\n" +
                "if exist \"%JAR_FILE%\" copy /Y \"%JAR_FILE%\" \"%BAK_JAR_FILE%\" >nul 2>&1\r\n" +
                "for /L %%I in (1,1,10) do (\r\n" +
                "    move /Y \"%NEW_JAR_FILE%\" \"%JAR_FILE%\" >nul 2>&1\r\n" +
                "    if not exist \"%NEW_JAR_FILE%\" exit /b 0\r\n" +
                "    ping -n 2 127.0.0.1 >nul 2>&1\r\n" +
                ")\r\n" +
                "echo [Voirilean] 无法覆盖 voirilean.jar（文件可能仍被占用），自动更新失败。\r\n" +
                "exit /b 1\r\n"
            ).toByteArray(Charsets.UTF_8)

        private fun buildReadmeText(platform: WorkerBundlePlatform, serverUrl: String, nodeName: String): String = buildString {
            appendLine("Voirilean 算力节点部署包 (${platform.label})")
            appendLine("============================================")
            appendLine("节点名称: $nodeName")
            appendLine("中央地址: $serverUrl")
            appendLine()
            appendLine("快速启动:")
            when (platform.osFamily) {
                "windows" -> {
                    appendLine("  PowerShell:  .\\start.ps1")
                    appendLine("  命令提示符:  start.cmd")
                }
                "macos" -> {
                    appendLine("  终端执行:    bash start.sh  （或 ./start.sh）")
                    appendLine("  若 macOS Gatekeeper 阻止运行内置 JRE，请先在解压目录执行:")
                    appendLine("               xattr -dr com.apple.quarantine .")
                }
                "linux" -> {
                    appendLine("  终端执行:    bash start.sh  （或 ./start.sh）")
                    appendLine("  安全隔离:    runtime.isolationMode 默认已设为 AUTO，在 Linux 上自动启用 bubblewrap (bwrap) / systemd-run 隔离（建议预先安装 bubblewrap）。")
                }
                else -> {
                    appendLine("  Linux/macOS: bash start.sh")
                    appendLine("  Windows:     .\\start.ps1 或 start.cmd")
                    appendLine("  注意:        本精简包未内置 Java，请确保本机已安装 OpenJDK 17（严格要求 Java 17）。")
                }
            }
            appendLine()
            appendLine("提示:")
            appendLine("  - 必须通过上述启动脚本运行算力节点（直接裸跑 java -jar voirilean.jar worker 会被拒绝）；当中央服务端 JAR 更新时，节点会自动下载校验新包、退出（code 75）并由脚本完成替换与自动重启。")
            appendLine("  - 请勿在多台机器共用同一个 worker.nodeName，否则后连接节点会顶替前者。")
            appendLine("  - 首次接入后，中央服务器将按需自动向本节点下发对应项目的 Lean 4 工具链与依赖缓存。")
        }
    }
}
