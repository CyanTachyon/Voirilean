package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.serialization.Serializable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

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
    ): String {
        val tc = manifest["lean-toolchain"]?.sha256.orEmpty()
        val lm = manifest["lake-manifest.json"]?.sha256.orEmpty()
        val lf = manifest["lakefile.toml"]?.sha256.orEmpty()
        return FileUtils.sha256Hex("portable-v2:${runtimeEnvHash.orEmpty()}:$tc:$lm:$lf:$depsFingerprint")
    }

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
 * Gzip-compressed binary framing for batched artifact blob uploads/downloads (`application/octet-stream`):
 * `magic ("VLAG", 4B) | gzip(count (int32 BE) | count * [sha256 (64 ASCII hex bytes) | length (int32 BE) | raw bytes])`
 */
object ArtifactBatchCodec {
    private val MAGIC = byteArrayOf('V'.code.toByte(), 'L'.code.toByte(), 'A'.code.toByte(), 'G'.code.toByte())
    const val DEFAULT_MAX_BATCH_BLOBS: Int = 256
    const val DEFAULT_MAX_BATCH_BYTES: Long = 8L * 1024 * 1024

    private class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var totalRead: Long = 0L

        private fun account(n: Int): Int {
            if (n > 0) {
                totalRead += n.toLong()
                if (totalRead > maxBytes) {
                    throw IllegalArgumentException("Decompressed artifact batch exceeds limit ($maxBytes bytes)")
                }
            }
            return n
        }

        override fun read(): Int {
            val b = delegate.read()
            if (b != -1) account(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val remaining = maxBytes - totalRead
            val allowed = minOf(len.toLong(), remaining + 1L).toInt().coerceAtLeast(1)
            return account(delegate.read(b, off, allowed))
        }

        override fun close() {
            delegate.close()
        }
    }

    @JvmStatic
    fun encode(blobs: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream(4096)
        baos.write(MAGIC)
        DataOutputStream(GZIPOutputStream(baos)).use { out ->
            out.writeInt(blobs.size)
            for ((rawSha, bytes) in blobs) {
                val sha = rawSha.lowercase()
                require(BuildArtifactLayout.isHexSha256(sha)) { "Invalid sha256 in artifact batch: $rawSha" }
                require(bytes.size.toLong() <= BuildArtifactLayout.MAX_SINGLE_ARTIFACT_BYTES) {
                    "Artifact blob exceeds max single size: ${bytes.size}"
                }
                out.write(sha.toByteArray(StandardCharsets.US_ASCII))
                out.writeInt(bytes.size)
                out.write(bytes)
            }
            out.flush()
        }
        return baos.toByteArray()
    }

    @JvmStatic
    @JvmOverloads
    fun decode(
        raw: ByteArray,
        maxBlobs: Int = 512,
        maxTotalPayloadBytes: Long = 64L * 1024 * 1024,
    ): List<Pair<String, ByteArray>> {
        require(raw.size >= 4) { "Artifact batch too short (${raw.size} bytes)" }
        for (i in 0 until 4) {
            require(raw[i] == MAGIC[i]) { "Invalid artifact batch magic header" }
        }
        val maxDecompressedBytes = maxTotalPayloadBytes + 8L + maxBlobs.toLong() * 68L + 64L
        try {
            GZIPInputStream(ByteArrayInputStream(raw, 4, raw.size - 4)).use { gzipIn ->
                val limitedIn = BoundedInputStream(gzipIn, maxDecompressedBytes)
                val dis = DataInputStream(limitedIn)
                val count = dis.readInt()
                require(count in 0..maxBlobs) { "Invalid artifact batch count: $count (max $maxBlobs)" }
                val result = ArrayList<Pair<String, ByteArray>>(count)
                var totalPayload = 0L
                val shaBuf = ByteArray(64)
                for (i in 0 until count) {
                    dis.readFully(shaBuf)
                    val sha = String(shaBuf, StandardCharsets.US_ASCII).lowercase()
                    require(BuildArtifactLayout.isHexSha256(sha)) { "Invalid sha256 at entry $i: $sha" }
                    val len = dis.readInt()
                    require(len >= 0 && len.toLong() <= BuildArtifactLayout.MAX_SINGLE_ARTIFACT_BYTES) {
                        "Invalid blob length $len at entry $i"
                    }
                    totalPayload += len.toLong()
                    require(totalPayload <= maxTotalPayloadBytes) {
                        "Artifact batch payload exceeds limit ($maxTotalPayloadBytes bytes)"
                    }
                    val bytes = ByteArray(len)
                    dis.readFully(bytes)
                    result.add(sha to bytes)
                }
                require(limitedIn.read() == -1) { "Trailing unexpected bytes in artifact batch" }
                return result
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: IOException) {
            throw IllegalArgumentException("Invalid or truncated gzip artifact batch: ${e.message}", e)
        }
    }

    @JvmStatic
    @JvmOverloads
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
