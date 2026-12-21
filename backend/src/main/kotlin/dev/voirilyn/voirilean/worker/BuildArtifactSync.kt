package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import org.apache.commons.io.input.BoundedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Serializable
data class ArtifactFileRef(
    val relBuildPath: String,
    val sha256: String,
    val size: Long,
)

@Serializable
data class ModuleArtifactBundle(
    val srcPath: String,
    val sourceSha256: String,
    val bundleHash: String,
    val files: List<ArtifactFileRef>,
)

@Serializable
data class VerifiedArtifactManifestDto(
    val projectId: ProjectId,
    val portableCompatKey: String,
    val leanRevisionSeq: Long,
    val modules: Map<String, ModuleArtifactBundle>,
)

@Serializable
data class VerifiedArtifactStageRequest(
    val attempt: Int,
    val portableCompatKey: String,
    val modules: Map<String, ModuleArtifactBundle>,
)

@Serializable
data class ArtifactBlobBatchRequest(
    val sha256s: List<String>,
)

/**
 * Portable Lake 5 / Lean 4 module build artifact mapping (`lib/` and `ir/`).
 *
 * Strictly includes cross-platform portable Lean artifacts (`.olean`, `.ilean`, `.trace`, `.c`, `.bc`
 * and their `.hash` companions) across both Lean <= 4.16 (`lib/`) and Lean 4.17+ (`lib/lean/`)
 * layouts, while excluding native object/archive/binary outputs (`.c.o`, `.a`, `.so`, `.dylib`, `.dll`, `bin/`).
 */
object BuildArtifactLayout {
    const val MAX_SINGLE_ARTIFACT_BYTES: Long = 64L * 1024 * 1024
    const val MAX_FILES_PER_MODULE: Int = 16

    val LIB_PORTABLE_SUFFIXES: Set<String> = setOf(
        ".olean",
        ".olean.hash",
        ".olean.private",
        ".olean.private.hash",
        ".olean.server",
        ".olean.server.hash",
        ".ilean",
        ".ilean.hash",
        ".trace",
    )

    val IR_PORTABLE_SUFFIXES: Set<String> = setOf(
        ".c",
        ".c.hash",
        ".bc",
        ".bc.hash",
    )

    val ARTIFACT_SUFFIXES: List<String> = listOf(
        ".hash", ".trace", ".o", ".c", ".ir", ".olean", ".ilean", ".arts", ".private", ".server",
    )

    data class LocalModuleScan(
        val bundle: ModuleArtifactBundle,
        val filesByRelPath: Map<String, File>,
    )

    @JvmStatic
    fun isHexSha256(sha: String): Boolean =
        sha.length == 64 && sha.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    @JvmStatic
    fun isCompilableSrcModule(path: String): Boolean =
        path.startsWith("src/") && path.endsWith(".lean") && path.length > "src/.lean".length

    @JvmStatic
    @JvmOverloads
    fun hasCompiledOlean(buildDir: File, srcPath: String, requireTrace: Boolean = false): Boolean {
        if (!isCompilableSrcModule(srcPath)) return false
        val relBase = srcPath.removePrefix("src/").removeSuffix(".lean")
        fun presentIn(sub: String): Boolean =
            File(buildDir, "$sub/$relBase.olean").isFile &&
                (!requireTrace || File(buildDir, "$sub/$relBase.trace").isFile)
        return presentIn("lib") || presentIn("lib/lean")
    }

    fun stripArtifactExtensions(rel: String): String {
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

    internal fun envFingerprintParts(
        manifest: Map<String, FileEntry>,
        runtimeEnvHash: String?,
        depsFingerprint: String = "",
    ): String {
        val tc = manifest["lean-toolchain"]?.sha256.orEmpty()
        val lm = manifest["lake-manifest.json"]?.sha256.orEmpty()
        val lf = manifest["lakefile.toml"]?.sha256.orEmpty()
        return "${runtimeEnvHash.orEmpty()}:$tc:$lm:$lf:$depsFingerprint"
    }

    /**
     * OS/architecture-independent compatibility key for sharing portable Lean 4 `leanArts`
     * across 64-bit little-endian workers (`linux-x64`, `macos-arm64`, `windows-x64`).
     */
    @JvmStatic
    @JvmOverloads
    fun portableCompatibilityKey(
        manifest: Map<String, FileEntry>,
        runtimeEnvHash: String?,
        depsFingerprint: String = "",
    ): String = FileUtils.sha256Hex("portable-v2:${envFingerprintParts(manifest, runtimeEnvHash, depsFingerprint)}")

    @JvmStatic
    fun isValidPortableArtifactPath(srcPath: String, relBuildPath: String): Boolean {
        if (!isCompilableSrcModule(srcPath)) return false
        val normSrc = runCatching { FileUtils.normalizeRelativePath(srcPath, allowEmpty = false) }.getOrNull() ?: return false
        if (normSrc != srcPath) return false
        val normRel = runCatching { FileUtils.normalizeRelativePath(relBuildPath, allowEmpty = false) }.getOrNull() ?: return false
        if (normRel != relBuildPath) return false

        val modBase = srcPath.removePrefix("src/").removeSuffix(".lean")
        val (sub, allowed) = when {
            relBuildPath.startsWith("lib/lean/") -> relBuildPath.removePrefix("lib/lean/") to LIB_PORTABLE_SUFFIXES
            relBuildPath.startsWith("lib/") -> relBuildPath.removePrefix("lib/") to LIB_PORTABLE_SUFFIXES
            relBuildPath.startsWith("ir/") -> relBuildPath.removePrefix("ir/") to IR_PORTABLE_SUFFIXES
            else -> return false
        }
        if (!sub.startsWith("$modBase.")) return false
        val ext = sub.substring(modBase.length)
        return '/' !in ext && ext in allowed
    }

    @JvmStatic
    fun computeBundleHash(sourceSha256: String, files: List<ArtifactFileRef>): String {
        val sorted = files.sortedBy { it.relBuildPath }
        val payload = buildString {
            append("source:").append(sourceSha256.lowercase()).append('\n')
            for (f in sorted) {
                append(f.relBuildPath).append(':')
                    .append(f.sha256.lowercase()).append(':')
                    .append(f.size).append('\n')
            }
        }
        return FileUtils.sha256Hex(payload)
    }

    @JvmStatic
    fun isBundleComplete(srcPath: String, files: List<ArtifactFileRef>): Boolean {
        if (files.isEmpty() || files.size > MAX_FILES_PER_MODULE) return false
        val seenPaths = hashSetOf<String>()
        var hasOlean = false
        var hasTrace = false
        for (ref in files) {
            if (!seenPaths.add(ref.relBuildPath)) return false
            if (!isValidPortableArtifactPath(srcPath, ref.relBuildPath)) return false
            if (!isHexSha256(ref.sha256)) return false
            if (ref.size < 0L || ref.size > MAX_SINGLE_ARTIFACT_BYTES) return false
            if (ref.relBuildPath.endsWith(".olean")) hasOlean = true
            if (ref.relBuildPath.endsWith(".trace")) hasTrace = true
        }
        return hasOlean && hasTrace
    }

    /**
     * Single-pass `O(total_files)` scan of `.lake/build` collecting complete portable artifact bundles
     * for compilable `src/` `.lean` modules present in [inputs] (`srcPath -> sourceSha256`).
     */
    @JvmStatic
    fun scanBuildDir(buildDir: File, inputs: Map<String, String>): Map<String, LocalModuleScan> {
        if (!buildDir.isDirectory) return emptyMap()
        val modBaseMap = hashMapOf<String, Pair<String, String>>()
        for ((srcPath, sha) in inputs) {
            if (!isCompilableSrcModule(srcPath)) continue
            val modBase = srcPath.removePrefix("src/").removeSuffix(".lean")
            modBaseMap[modBase] = srcPath to sha.lowercase()
        }
        if (modBaseMap.isEmpty()) return emptyMap()

        val refsBySrc = hashMapOf<String, MutableList<ArtifactFileRef>>()
        val filesBySrc = hashMapOf<String, MutableMap<String, File>>()

        fun scanRoot(rootDir: File, prefix: String, skipSubdirName: String? = null) {
            if (!rootDir.isDirectory) return
            val rootPath = rootDir.toPath().toAbsolutePath().normalize()
            rootDir.walkTopDown()
                .onEnter { dir ->
                    !(skipSubdirName != null && dir.parentFile == rootDir && dir.name == skipSubdirName)
                }
                .filter { it.isFile }
                .forEach { f ->
                    val len = f.length()
                    if (len < 0L || len > MAX_SINGLE_ARTIFACT_BYTES) return@forEach
                    val sub = rootPath.relativize(f.toPath().toAbsolutePath().normalize())
                        .toString()
                        .replace('\\', '/')
                    val slashIdx = sub.lastIndexOf('/')
                    val dotIdx = sub.indexOf('.', slashIdx + 1)
                    if (dotIdx <= 0) return@forEach
                    val modBase = sub.substring(0, dotIdx)
                    val (srcPath, _) = modBaseMap[modBase] ?: return@forEach
                    val relBuildPath = prefix + sub
                    if (!isValidPortableArtifactPath(srcPath, relBuildPath)) return@forEach
                    val sha = FileUtils.sha256Hex(f.readBytes())
                    refsBySrc.computeIfAbsent(srcPath) { mutableListOf() }
                        .add(ArtifactFileRef(relBuildPath = relBuildPath, sha256 = sha, size = len))
                    filesBySrc.computeIfAbsent(srcPath) { linkedMapOf() }[relBuildPath] = f
                }
        }

        val libDir = File(buildDir, "lib")
        scanRoot(File(libDir, "lean"), "lib/lean/")
        scanRoot(libDir, "lib/", skipSubdirName = "lean")
        scanRoot(File(buildDir, "ir"), "ir/")

        val out = sortedMapOf<String, LocalModuleScan>()
        for ((_, pair) in modBaseMap) {
            val (srcPath, sourceSha) = pair
            val rawRefs = refsBySrc[srcPath] ?: continue
            val sortedRefs = rawRefs.sortedBy { it.relBuildPath }
            if (!isBundleComplete(srcPath, sortedRefs)) continue
            val bundleHash = computeBundleHash(sourceSha, sortedRefs)
            val bundle = ModuleArtifactBundle(
                srcPath = srcPath,
                sourceSha256 = sourceSha,
                bundleHash = bundleHash,
                files = sortedRefs,
            )
            out[srcPath] = LocalModuleScan(
                bundle = bundle,
                filesByRelPath = filesBySrc[srcPath].orEmpty().toMap(),
            )
        }
        return out
    }

    @JvmStatic
    fun isBundleAlreadyMaterialized(buildDir: File, bundle: ModuleArtifactBundle): Boolean {
        for (ref in bundle.files) {
            val f = runCatching { FileUtils.resolveSafePath(buildDir, ref.relBuildPath) }.getOrNull() ?: return false
            if (!f.isFile || f.length() != ref.size) return false
            val actualSha = runCatching { FileUtils.sha256Hex(f.readBytes()) }.getOrNull() ?: return false
            if (!actualSha.equals(ref.sha256, ignoreCase = true)) return false
        }
        return true
    }

    /**
     * Deletes any existing compiled artifacts (including stale native `.c.o`) for [srcPath]
     * under `lib/`, `lib/lean/`, and `ir/` before materializing a freshly synced bundle.
     */
    @JvmStatic
    fun cleanModuleArtifactsInBuildDir(buildDir: File, srcPath: String) {
        if (!isCompilableSrcModule(srcPath)) return
        val modBase = srcPath.removePrefix("src/").removeSuffix(".lean")
        val parentRel = if ('/' in modBase) modBase.substringBeforeLast('/') else ""
        val filePrefix = modBase.substringAfterLast('/') + "."
        for (root in listOf("lib", "lib/lean", "ir")) {
            val dir = if (parentRel.isEmpty()) File(buildDir, root) else File(buildDir, "$root/$parentRel")
            if (!dir.isDirectory) continue
            dir.listFiles()?.forEach { child ->
                if (child.isFile && child.name.startsWith(filePrefix)) {
                    child.delete()
                }
            }
        }
    }
}

/**
 * Standard ZIP archive framing for batched artifact blob uploads/downloads (`application/octet-stream`),
 * with one entry per blob named by its lowercase 64-char SHA-256 hex digest.
 */
object ArtifactBatchCodec {
    const val DEFAULT_MAX_BATCH_BLOBS: Int = 256
    const val DEFAULT_MAX_BATCH_BYTES: Long = 8L * 1024 * 1024

    fun encode(blobs: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream(4096)
        val seen = hashSetOf<String>()
        ZipOutputStream(baos).use { zos ->
            for ((rawSha, bytes) in blobs) {
                val sha = rawSha.lowercase()
                require(BuildArtifactLayout.isHexSha256(sha)) { "Invalid sha256 in artifact batch: $rawSha" }
                require(seen.add(sha)) { "Duplicate sha256 in artifact batch: $sha" }
                require(bytes.size.toLong() <= BuildArtifactLayout.MAX_SINGLE_ARTIFACT_BYTES) {
                    "Artifact blob exceeds max single size: ${bytes.size}"
                }
                val entry = ZipEntry(sha)
                entry.size = bytes.size.toLong()
                zos.putNextEntry(entry)
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun hasValidZipHeaderAndEocd(raw: ByteArray): Boolean {
        if (raw.size < 22) return false
        val isLocal = raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte() &&
            ((raw[2] == 0x03.toByte() && raw[3] == 0x04.toByte()) ||
                (raw[2] == 0x05.toByte() && raw[3] == 0x06.toByte()))
        if (!isLocal) return false
        val minOffset = (raw.size - 22 - 65535).coerceAtLeast(0)
        for (i in raw.size - 22 downTo minOffset) {
            if (raw[i] == 0x50.toByte() && raw[i + 1] == 0x4B.toByte() &&
                raw[i + 2] == 0x05.toByte() && raw[i + 3] == 0x06.toByte()
            ) {
                val commentLen = (raw[i + 20].toInt() and 0xFF) or ((raw[i + 21].toInt() and 0xFF) shl 8)
                if (i + 22 + commentLen == raw.size) return true
            }
        }
        return false
    }

    fun decode(
        raw: ByteArray,
        maxBlobs: Int = 512,
        maxTotalPayloadBytes: Long = 64L * 1024 * 1024,
    ): List<Pair<String, ByteArray>> {
        require(hasValidZipHeaderAndEocd(raw)) {
            "Invalid or truncated ZIP artifact batch (${raw.size} bytes)"
        }
        try {
            val result = ArrayList<Pair<String, ByteArray>>()
            val seen = hashSetOf<String>()
            var totalPayload = 0L
            ZipInputStream(ByteArrayInputStream(raw)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    require(!entry.isDirectory) { "Directory entry not allowed in artifact batch: ${entry.name}" }
                    val name = entry.name
                    require('/' !in name && '\\' !in name && BuildArtifactLayout.isHexSha256(name) && name == name.lowercase()) {
                        "Invalid sha256 entry name in artifact batch: $name"
                    }
                    require(seen.add(name)) { "Duplicate sha256 entry in artifact batch: $name" }
                    require(result.size < maxBlobs) { "Artifact batch count exceeds max ($maxBlobs)" }

                    val remainingBudget = (maxTotalPayloadBytes - totalPayload).coerceAtLeast(0L)
                    val entryMax = minOf(BuildArtifactLayout.MAX_SINGLE_ARTIFACT_BYTES, remainingBudget)
                    val limited = BoundedInputStream.builder()
                        .setInputStream(zis)
                        .setMaxCount(entryMax + 1L)
                        .setPropagateClose(false)
                        .get()
                    val bytes = limited.readBytes()
                    require(bytes.size.toLong() <= entryMax) {
                        "Artifact batch payload exceeds limit (maxSingle=${BuildArtifactLayout.MAX_SINGLE_ARTIFACT_BYTES}, maxTotal=$maxTotalPayloadBytes)"
                    }
                    totalPayload += bytes.size.toLong()
                    result.add(name to bytes)
                    zis.closeEntry()
                }
            }
            return result
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: IOException) {
            throw IllegalArgumentException("Invalid or truncated ZIP artifact batch: ${e.message}", e)
        }
    }

    fun chunkHashesBySize(
        shasWithSizes: List<Pair<String, Long>>,
        maxBatchBlobs: Int = DEFAULT_MAX_BATCH_BLOBS,
        maxBatchBytes: Long = DEFAULT_MAX_BATCH_BYTES,
    ): List<List<String>> {
        if (shasWithSizes.isEmpty()) return emptyList()
        val seen = hashSetOf<String>()
        val batches = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        var currentBytes = 0L
        for ((rawSha, rawSize) in shasWithSizes) {
            val sha = rawSha.lowercase()
            if (!seen.add(sha)) continue
            val size = rawSize.coerceAtLeast(0L)
            if (current.isNotEmpty() && (current.size >= maxBatchBlobs || currentBytes + size > maxBatchBytes)) {
                batches.add(current)
                current = mutableListOf()
                currentBytes = 0L
            }
            current.add(sha)
            currentBytes += size
            if (currentBytes >= maxBatchBytes || current.size >= maxBatchBlobs) {
                batches.add(current)
                current = mutableListOf()
                currentBytes = 0L
            }
        }
        if (current.isNotEmpty()) {
            batches.add(current)
        }
        return batches
    }
}

/**
 * Shared remote artifact bundle pull & materialization helper used by both
 * `LeanExecutor.pullRemoteVerifiedArtifacts` and `ProjectDependencyCache.pullPinnedDepArtifacts`.
 */
object BuildArtifactSync {
    data class SyncResult(
        val appliedModules: Int,
        val missingBlobs: Int,
        val fetchedBytes: Long,
    )

    suspend fun syncRemoteBundles(
        jobId: String,
        remoteManifest: VerifiedArtifactManifestDto,
        expectedPortableCompatKey: String,
        srcModuleShas: Map<String, String>,
        buildDir: File,
        artifactBlobCache: BlobCache,
        artifactTransport: WorkerTransport,
        skipAlreadyMaterialized: Boolean,
        cleanBeforeWrite: Boolean,
        verifyBatchCompleteness: Boolean,
        isCancelled: () -> Boolean,
        onBatchProgress: (suspend (batchIndex: Int, batchCount: Int, downloadedBlobs: Int, totalMissing: Int, fetchedBytes: Long) -> Unit)? = null,
    ): SyncResult? {
        if (remoteManifest.portableCompatKey != expectedPortableCompatKey) return null
        buildDir.mkdirs()

        val bundlesToApply = mutableListOf<ModuleArtifactBundle>()
        for ((srcPath, expectedSrcSha) in srcModuleShas) {
            val bundle = remoteManifest.modules[srcPath] ?: continue
            if (!bundle.sourceSha256.equals(expectedSrcSha, ignoreCase = true)) continue
            if (!BuildArtifactLayout.isBundleComplete(srcPath, bundle.files)) continue
            if (skipAlreadyMaterialized && BuildArtifactLayout.isBundleAlreadyMaterialized(buildDir, bundle)) continue
            bundlesToApply.add(bundle)
        }
        if (bundlesToApply.isEmpty()) return SyncResult(0, 0, 0L)

        val missingMap = linkedMapOf<String, Long>()
        for (bundle in bundlesToApply) {
            for (ref in bundle.files) {
                val sha = ref.sha256.lowercase()
                if (!artifactBlobCache.hasBlob(sha)) {
                    missingMap[sha] = ref.size
                }
            }
        }

        var fetchedBytes = 0L
        var downloadedBlobs = 0
        var lastSyncProgressMs = System.currentTimeMillis()
        val batches = ArtifactBatchCodec.chunkHashesBySize(missingMap.entries.map { it.key to it.value })
        for ((idx, batchShas) in batches.withIndex()) {
            if (isCancelled()) throw CancellationException("Cancelled")
            val fetched = artifactTransport.fetchArtifactBlobs(jobId, batchShas)
                ?: if (verifyBatchCompleteness) error("Central rejected artifact blob batch") else return null
            val fetchedShas = hashSetOf<String>()
            for ((sha, bytes) in fetched) {
                artifactBlobCache.putVerified(sha, bytes)
                fetchedShas.add(sha.lowercase())
                fetchedBytes += bytes.size.toLong()
            }
            if (verifyBatchCompleteness) {
                require(fetchedShas == batchShas.toSet()) {
                    "Incomplete artifact blob batch from central (expected=${batchShas.size}, got=${fetchedShas.size})"
                }
            }
            downloadedBlobs += fetched.size
            if (onBatchProgress != null && batches.isNotEmpty()) {
                val nowMs = System.currentTimeMillis()
                if (idx == batches.lastIndex || nowMs - lastSyncProgressMs >= 2000L) {
                    lastSyncProgressMs = nowMs
                    onBatchProgress(idx + 1, batches.size, downloadedBlobs, missingMap.size, fetchedBytes)
                }
            }
        }

        for (bundle in bundlesToApply) {
            if (isCancelled()) throw CancellationException("Cancelled")
            try {
                if (cleanBeforeWrite) {
                    BuildArtifactLayout.cleanModuleArtifactsInBuildDir(buildDir, bundle.srcPath)
                }
                for (ref in bundle.files) {
                    val dst = FileUtils.resolveSafePath(buildDir, ref.relBuildPath)
                    dst.parentFile?.mkdirs()
                    dst.writeBytes(artifactBlobCache.readBlob(ref.sha256))
                }
            } catch (e: Throwable) {
                if (cleanBeforeWrite) {
                    BuildArtifactLayout.cleanModuleArtifactsInBuildDir(buildDir, bundle.srcPath)
                }
                throw e
            }
        }
        return SyncResult(bundlesToApply.size, missingMap.size, fetchedBytes)
    }
}

/**
 * Shared directory-cache lifecycle helper (one-time orphan cleanup, active refcount tracking,
 * and atomic tombstone rename for deferred deletion) used by `BuildSeedCache` and `ProjectDependencyCache`.
 */
internal class ManagedDirCacheSupport(
    private val rootProvider: () -> File,
    private val orphanPrefixes: List<String> = listOf(".staging-", ".tmp-", ".evict-"),
) {
    val lock = Any()
    private val activeUses = hashMapOf<String, Int>()

    @Volatile
    private var cleanedOrphans = false

    fun ensureRootDir(): File = rootProvider().apply {
        mkdirs()
        if (!cleanedOrphans) {
            synchronized(lock) {
                if (!cleanedOrphans) {
                    cleanedOrphans = true
                    listFiles()?.forEach { child ->
                        if (orphanPrefixes.any { child.name.startsWith(it) }) {
                            FileUtils.deleteRecursivelySafe(child)
                        }
                    }
                }
            }
        }
    }

    fun listActiveDirs(root: File): List<File> =
        root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()

    fun acquireRefLocked(key: String) {
        activeUses[key] = (activeUses[key] ?: 0) + 1
    }

    fun releaseRef(key: String) {
        synchronized(lock) {
            val left = (activeUses[key] ?: 1) - 1
            if (left <= 0) activeUses.remove(key) else activeUses[key] = left
        }
    }

    fun isInUseLocked(key: String): Boolean = (activeUses[key] ?: 0) > 0

    fun tombstoneLocked(root: File, dir: File): File? {
        val tomb = File(root, ".evict-${dir.name.take(12)}-${UUID.randomUUID().toString().take(8)}")
        return if (dir.renameTo(tomb)) tomb else null
    }

    fun deleteTombstones(tombstones: Collection<File>) {
        for (d in tombstones) {
            FileUtils.deleteRecursivelySafe(d)
        }
    }
}
