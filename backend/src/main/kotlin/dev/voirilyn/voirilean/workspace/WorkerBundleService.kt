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
import dev.voirilyn.voirilean.utils.ArchiveDownloader
import dev.voirilyn.voirilean.utils.ArchiveKind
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
import kotlinx.serialization.encodeToString
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.UnixStat
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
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
        fun fromId(raw: String?): WorkerBundlePlatform? {
            val norm = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.id == norm }
        }
    }
}

class WorkerBundleService(
    private val onStateChanged: () -> Unit = {},
) {
    private val logger = VoirileanLogger.getLogger<WorkerBundleService>()

    private data class PlatformState(
        val status: String, // READY, DOWNLOADING, PENDING, FAILED
        val jreVersion: String? = null,
        val jreSizeBytes: Long? = null,
        val error: String? = null,
    )

    data class WorkerJarInfo(
        val file: File,
        val sizeBytes: Long,
        val sha256: String,
        val crc32: Long,
    )

    private data class JarMetaCache(
        val info: WorkerJarInfo,
        val lastModified: Long,
    )

    private val platformStates = ConcurrentHashMap<String, PlatformState>()
    private val platformMutexes = ConcurrentHashMap<String, Mutex>()

    private fun setPlatformState(platformId: String, next: PlatformState) {
        val prev = platformStates.put(platformId, next)
        if (prev == null || prev.status != next.status || prev.error != next.error) {
            onStateChanged()
        }
    }
    private val downloadSemaphore = Semaphore(2)
    private var serviceScope: CoroutineScope? = null
    private var preloadJob: Job? = null

    @Volatile
    private var cachedJarMeta: JarMetaCache? = null

    private val jreCacheRoot: File
        get() = FileUtils.resolvePath(workDir, systemConfig.workerBundle.jreCacheDir).apply { mkdirs() }

    private fun cachedZipFile(platform: WorkerBundlePlatform): File =
        File(jreCacheRoot, "${platform.id}.zip")

    fun enabledPlatforms(): List<WorkerBundlePlatform> {
        val configured = systemConfig.workerBundle.platforms
            .mapNotNull { WorkerBundlePlatform.fromId(it) }
            .filter { it.includesJre }
            .distinct()
        return configured + WorkerBundlePlatform.JAR_ONLY
    }

    fun isPlatformEnabled(platform: WorkerBundlePlatform): Boolean =
        platform in enabledPlatforms()

    fun resolveWorkerJar(): File? {
        val explicit = systemConfig.workerBundle.workerJarPath?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) {
            val f = FileUtils.resolvePath(workDir, explicit)
            if (f.isFile) return f
        }
        WorkerSelfUpdate.resolveRunningWorkerJar()?.let { return it }
        for (rel in listOf("voirilean.jar", "build/libs/voirilean.jar")) {
            val candidate = File(workDir, rel)
            if (candidate.isFile) return candidate.canonicalFile
        }
        return null
    }

    private fun launchPrepare(scope: CoroutineScope, platform: WorkerBundlePlatform, allowNetwork: Boolean) {
        scope.launch(Dispatchers.IO) {
            downloadSemaphore.withPermit {
                ensurePlatformPrepared(platform, allowNetwork = allowNetwork)
            }
        }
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
                if (platformStates[platform.id]?.status == "READY") continue
                val hasLocal = !localOverrides[platform.id].isNullOrBlank()
                if (!hasLocal && !cfg.autoDownloadJreOnStartup) {
                    platformStates.putIfAbsent(platform.id, PlatformState("PENDING"))
                    continue
                }
                launchPrepare(this, platform, allowNetwork = cfg.autoDownloadJreOnStartup)
            }
        }
    }

    fun stop() {
        preloadJob?.cancel()
        preloadJob = null
        serviceScope = null
    }

    private fun scanCachedJres() {
        if (!jreCacheRoot.isDirectory) return
        for (platform in WorkerBundlePlatform.entries) {
            if (!platform.includesJre) continue
            val zipFile = cachedZipFile(platform)
            if (zipFile.isFile && zipFile.length() > 0L) {
                val ver = runCatching { readCachedJreVersion(zipFile) }.getOrNull()
                if (ver != null) {
                    platformStates[platform.id] = PlatformState("READY", jreVersion = ver.ifEmpty { null }, jreSizeBytes = zipFile.length())
                    continue
                }
            }
            platformStates.putIfAbsent(platform.id, PlatformState("PENDING"))
        }
    }

    private fun readCachedJreVersion(zipFile: File): String =
        ZipFile.builder().setFile(zipFile).get().use { jf ->
            val relEntry = jf.getEntry("jre/release") ?: jf.getEntry("jre/Contents/Home/release")
            val text = relEntry?.let { jf.getInputStream(it).use { ins -> ins.readBytes().toString(Charsets.UTF_8) } }
            parseAndValidateJava17Version(text) ?: ""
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
            if ((st == "READY" && cachedZipFile(target).isFile) || st == "DOWNLOADING") continue
            launchPrepare(scope, target, allowNetwork = true)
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
            val st = if (p.includesJre) platformStates[p.id] ?: PlatformState("PENDING") else null
            val jreSize = st?.jreSizeBytes
            WorkerBundlePlatformView(
                id = p.id,
                label = p.label,
                osFamily = p.osFamily,
                includesJre = p.includesJre,
                status = st?.status ?: if (jarFile != null) "READY" else "FAILED",
                jreVersion = st?.jreVersion,
                estimatedBundleBytes = if (!p.includesJre) jarSize else if (jarSize != null && jreSize != null) jarSize + jreSize else null,
                error = if (p.includesJre) st?.error else if (jarFile == null) "服务端未找到可打包的 voirilean.jar" else null,
            )
        }
        return WorkerBundleStatusResponse(
            enabled = cfg.enabled,
            jarAvailable = jarFile != null,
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
            if (platformStates[platform.id]?.status == "READY" && zipOut.isFile && zipOut.length() > 0L) {
                return
            }
            val cfg = systemConfig.workerBundle
            val localOverride = cfg.localJreOverrides[platform.id]?.trim()?.takeIf { it.isNotEmpty() }
            if (localOverride == null && !allowNetwork) {
                setPlatformState(platform.id, PlatformState("PENDING"))
                return
            }

            setPlatformState(platform.id, PlatformState("DOWNLOADING"))
            val stageZip = File(jreCacheRoot, ".${platform.id}.zip.tmp-${System.currentTimeMillis()}")
            var downloadedTmp: File? = null
            try {
                val sourceDesc: String
                val sourceFile: File
                if (localOverride != null) {
                    val f = FileUtils.resolvePath(workDir, localOverride)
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
                FileUtils.moveAtomically(stageZip, zipOut)
                setPlatformState(platform.id, PlatformState("READY", jreVersion = version, jreSizeBytes = zipOut.length()))
                logger.info(
                    "OpenJDK 17 JRE cached for ${platform.id} (version=${version ?: "17"}, size=${zipOut.length()} bytes)"
                )
            } catch (e: CancellationException) {
                setPlatformState(platform.id, PlatformState("PENDING"))
                throw e
            } catch (t: Throwable) {
                val msg = t.message?.take(240) ?: t.javaClass.simpleName
                logger.warning("Failed preparing OpenJDK 17 JRE for ${platform.id}: $msg", t)
                setPlatformState(platform.id, PlatformState("FAILED", error = msg))
            } finally {
                runCatching { stageZip.delete() }
                runCatching { downloadedTmp?.delete() }
            }
        }
    }

    private suspend fun downloadJreArchive(
        platform: WorkerBundlePlatform,
        cfg: dev.voirilyn.voirilean.config.WorkerBundleConfig,
    ): Pair<File, String> {
        val templates = cfg.jreDownloadUrls.ifEmpty {
            listOf("https://api.adoptium.net/v3/binary/latest/17/ga/{os}/{arch}/jre/hotspot/normal/eclipse")
        }
        val urls = templates.map { tpl ->
            tpl.trim()
                .replace("{os}", platform.adoptiumOs)
                .replace("{arch}", platform.adoptiumArch)
        }.filter { it.isNotEmpty() }
        return ArchiveDownloader.downloadFirstValid(
            urls = urls,
            destFileForUrl = { File(jreCacheRoot, ".download-${platform.id}-${System.currentTimeMillis()}.tmp") },
            timeoutSeconds = cfg.downloadTimeoutSeconds.coerceAtLeast(30),
            userAgent = "Voirilean-Central/0.1",
            validateArchive = { file, _ ->
                ArchiveDownloader.detectArchiveKind(file) in setOf(ArchiveKind.GZIP_TAR, ArchiveKind.ZIP)
            },
            onAttempt = { url -> logger.info("Downloading OpenJDK 17 JRE for ${platform.id} from $url") },
            errorPrefix = "Failed to download OpenJDK 17 JRE for ${platform.id}",
        )
    }

    fun resolveWorkerJarInfo(): WorkerJarInfo? = resolveWorkerJar()?.let(::computeOrGetJarMeta)

    @Synchronized
    private fun computeOrGetJarMeta(jarFile: File): WorkerJarInfo {
        val canonical = jarFile.canonicalFile
        val len = canonical.length()
        val mtime = canonical.lastModified()
        cachedJarMeta?.takeIf {
            it.info.file.path == canonical.path && it.info.sizeBytes == len && it.lastModified == mtime
        }?.let { return it.info }
        val crc = CRC32()
        val sha = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        canonical.inputStream().use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                crc.update(buf, 0, n)
                sha.update(buf, 0, n)
            }
        }
        val info = WorkerJarInfo(canonical, len, FileUtils.toHex(sha.digest()), crc.value)
        cachedJarMeta = JarMetaCache(info, mtime)
        return info
    }

    fun estimateBundleBytes(platform: WorkerBundlePlatform): Long? {
        val jarFile = resolveWorkerJar() ?: return null
        val jarSize = jarFile.length()
        val jreSize = if (platform.includesJre) cachedJreZip(platform)?.length() ?: return null else 0L
        return jarSize + jreSize + 8192L
    }

    fun streamWorkerBundleZip(
        user: AuthUser,
        platform: WorkerBundlePlatform,
        nodeName: String,
        outputStream: OutputStream,
    ) {
        val jarInfo = resolveWorkerJarInfo() ?: error("Cannot locate voirilean.jar for worker bundle")
        val cachedJre = if (platform.includesJre) {
            cachedJreZip(platform) ?: error("OpenJDK 17 JRE for ${platform.id} is not ready yet")
        } else null
        streamBundleDirect(
            jarFile = jarInfo.file,
            jarCrc = jarInfo.crc32,
            cachedJreZip = cachedJre,
            platform = platform,
            serverUrl = WorkerServerUrls.publicBaseUrlToWorkerWsUrl(systemConfig.publicBaseUrl),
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

        private fun stripLeadingPrefix(clean: String, stripPrefix: String?): String? {
            if (stripPrefix == null) return clean.ifEmpty { null }
            if (clean == stripPrefix.removeSuffix("/")) return null
            return (if (clean.startsWith(stripPrefix)) clean.removePrefix(stripPrefix) else clean).ifEmpty { null }
        }

        /**
         * Normalizes a downloaded or local OpenJDK 17 JRE (`.tar.gz`, `.zip`, or unpacked directory)
         * into a single standardized zip whose entries live under `jre/...`, preserving POSIX modes
         * and symlinks and verifying Java 17 + presence of the target platform's `java` binary.
         * Returns the parsed `JAVA_VERSION` (if a `release` file is present).
         */
        fun normalizeJreSourceToZip(source: File, platform: WorkerBundlePlatform, outputZip: File): String? {
            outputZip.parentFile?.mkdirs()
            var hasJavaBin = false
            var releaseText: String? = null

            ZipArchiveOutputStream(FileOutputStream(outputZip)).use { zos ->
                zos.setUseZip64(Zip64Mode.AsNeeded)
                zos.encoding = "UTF-8"

                fun emitSymlink(jreRel: String, copyTo: (OutputStream) -> Unit) {
                    zos.putArchiveEntry(ZipArchiveEntry(jreRel).apply { unixMode = UnixStat.LINK_FLAG or MODE_0777 })
                    copyTo(zos)
                    zos.closeArchiveEntry()
                }

                fun emitDir(jreRel: String, rawPerm: Int = 0) {
                    val perm = (rawPerm and 0x0FFF).takeIf { it != 0 } ?: MODE_0755
                    zos.putArchiveEntry(ZipArchiveEntry("$jreRel/").apply { unixMode = UnixStat.DIR_FLAG or perm })
                    zos.closeArchiveEntry()
                }

                fun emitFile(jreRel: String, rawPerm: Int = 0, copyTo: (OutputStream) -> Unit) {
                    var perm = (rawPerm and 0x0FFF).takeIf { it != 0 } ?: MODE_0644
                    if (shouldBeExecutable(jreRel)) perm = perm or MODE_0755
                    zos.putArchiveEntry(ZipArchiveEntry(jreRel).apply { unixMode = UnixStat.FILE_FLAG or perm })
                    if (jreRel == "jre/release" || jreRel == "jre/Contents/Home/release") {
                        val buf = ByteArrayOutputStream().also(copyTo).toByteArray()
                        releaseText = buf.toString(Charsets.UTF_8)
                        zos.write(buf)
                    } else {
                        copyTo(zos)
                    }
                    zos.closeArchiveEntry()
                    if (isExpectedJavaBinary(platform, jreRel)) hasJavaBin = true
                }

                if (source.isDirectory) {
                    val base = source.toPath().toAbsolutePath().normalize()
                    val topChildren = source.listFiles()?.filter { !it.name.startsWith(".") }.orEmpty()
                    val stripRoot = if (topChildren.size == 1 && topChildren[0].isDirectory && topChildren[0].name !in JRE_ROOT_NAMES) {
                        topChildren[0].toPath().toAbsolutePath().normalize()
                    } else base
                    Files.walk(stripRoot).use { stream ->
                        stream.forEach { p ->
                            if (p == stripRoot) return@forEach
                            val jreRel = "jre/${sanitizeArchivePath(stripRoot.relativize(p).toString()) ?: return@forEach}"
                            when {
                                Files.isSymbolicLink(p) -> emitSymlink(jreRel) { out ->
                                    out.write(Files.readSymbolicLink(p).toString().replace('\\', '/').toByteArray(Charsets.UTF_8))
                                }
                                Files.isDirectory(p) -> emitDir(jreRel)
                                Files.isRegularFile(p) -> emitFile(
                                    jreRel,
                                    if (Files.isExecutable(p)) MODE_0755 else MODE_0644,
                                ) { out -> Files.newInputStream(p).use { it.copyTo(out, 64 * 1024) } }
                            }
                        }
                    }
                } else when (ArchiveDownloader.detectArchiveKind(source)) {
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
                                    if (firstSeg !in JRE_ROOT_NAMES) stripPrefix = "$firstSeg/"
                                }
                                val jreRel = "jre/${stripLeadingPrefix(clean, stripPrefix) ?: continue}"
                                when {
                                    tarEntry.isSymbolicLink -> emitSymlink(jreRel) { it.write(tarEntry.linkName.toByteArray(Charsets.UTF_8)) }
                                    tarEntry.isDirectory -> emitDir(jreRel, tarEntry.mode)
                                    tarEntry.isFile -> emitFile(jreRel, tarEntry.mode) { tis.copyTo(it, 64 * 1024) }
                                }
                            }
                        }
                    }
                    ArchiveKind.ZIP -> {
                        ZipFile.builder().setFile(source).get().use { jf ->
                            val cleaned = jf.entries.toList().mapNotNull { e -> sanitizeArchivePath(e.name)?.let { e to it } }
                            val topSegs = cleaned.map { it.second.substringBefore('/') }.toSet()
                            val stripPrefix = if (topSegs.size == 1 && topSegs.first() !in JRE_ROOT_NAMES) "${topSegs.first()}/" else null
                            for ((srcEntry, clean) in cleaned) {
                                val jreRel = "jre/${stripLeadingPrefix(clean, stripPrefix) ?: continue}"
                                when {
                                    srcEntry.isUnixSymlink -> emitSymlink(jreRel) { out -> jf.getInputStream(srcEntry).use { it.copyTo(out) } }
                                    srcEntry.isDirectory -> emitDir(jreRel, srcEntry.unixMode)
                                    else -> emitFile(jreRel, srcEntry.unixMode) { out -> jf.getInputStream(srcEntry).use { it.copyTo(out, 64 * 1024) } }
                                }
                            }
                        }
                    }
                    else -> error("Unsupported JRE archive format (expected .tar.gz or .zip): ${source.name}")
                }
                zos.finish()
            }

            val parsedVersion = parseAndValidateJava17Version(releaseText)
            if (!hasJavaBin) error("Normalized JRE archive for ${platform.id} is missing expected Java binary")
            return parsedVersion
        }

        /**
         * Streams a ready-to-run worker bundle `.zip` containing `voirilean.jar`, prefilled `worker.yaml`,
         * OS-appropriate startup script(s), `README.txt`, and (when `cachedJreZip != null`) raw-copied
         * normalized OpenJDK 17 JRE entries without recompression.
         */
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
                if (platform.osFamily != "windows") {
                    writeDeflatedEntry(zos, "start.sh", renderLauncherScript("start.sh", crlf = false), MODE_0755)
                }
                if (platform.osFamily == "windows" || platform.osFamily == "any") {
                    // Prepend UTF-8 BOM so Windows PowerShell 5.1 renders Chinese output cleanly.
                    writeDeflatedEntry(zos, "start.ps1", renderLauncherScript("start.ps1", crlf = true, utf8Bom = true), MODE_0644)
                    writeDeflatedEntry(zos, "start.cmd", renderLauncherScript("start.cmd", crlf = true), MODE_0644)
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

        private fun renderLauncherScript(
            resourceName: String,
            crlf: Boolean,
            utf8Bom: Boolean = false,
        ): ByteArray {
            val template = WorkerBundleService::class.java
                .getResourceAsStream("/worker-bundle/$resourceName")
                ?.readBytes()
                ?.toString(Charsets.UTF_8)
                ?: error("Missing embedded worker-bundle resource: $resourceName")
            val rendered = template
                .replace("{{STAGED_JAR_NAME}}", WorkerSelfUpdate.STAGED_JAR_NAME)
                .replace("{{BACKUP_JAR_NAME}}", WorkerSelfUpdate.BACKUP_JAR_NAME)
                .replace("{{WORKER_LAUNCHER_ENV}}", WorkerSelfUpdate.WORKER_LAUNCHER_ENV)
                .replace("{{WORKER_JAR_ENV}}", WorkerSelfUpdate.WORKER_JAR_ENV)
                .replace("{{SELF_UPDATE_EXIT_CODE}}", WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE.toString())
                .replace("\r\n", "\n")
                .let { if (crlf) it.replace("\n", "\r\n") else it }
            val bytes = rendered.toByteArray(Charsets.UTF_8)
            return if (utf8Bom) byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + bytes else bytes
        }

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
