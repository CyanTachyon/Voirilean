package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.database.Revisions
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.ReentrantLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

class SourceStore : KoinComponent {
    private val logger = VoirileanLogger.getLogger<SourceStore>()
    private val revisions: Revisions by inject()

    private val integrationLocks = ConcurrentHashMap<String, ReentrantLock>()

    val storeDir: File get() = File(dataDir, "source-store")
    val objectsDir: File get() = File(storeDir, "objects")
    val projectsDir: File get() = File(dataDir, "projects")
    val workspacesDir: File get() = File(dataDir, "workspaces")
    val jobsDir: File get() = File(dataDir, "jobs")

    private val ignoredDirs = setOf(".git", ".lake", ".voirilean", ".agent-work", "__pycache__", "node_modules", "dist")

    fun integrationLock(projectId: ProjectId): ReentrantLock =
        integrationLocks.computeIfAbsent(projectId.value) { ReentrantLock() }

    fun projectRootDir(projectId: ProjectId): File = File(projectsDir, projectId.value)
    fun mainlineDir(projectId: ProjectId): File = File(projectRootDir(projectId), "mainline")
    fun revisionsDir(projectId: ProjectId): File = File(projectRootDir(projectId), "revisions")
    fun currentPointerFile(projectId: ProjectId): File = File(projectRootDir(projectId), "CURRENT.json")
    fun runtimeLockFile(projectId: ProjectId): File = File(projectRootDir(projectId), "runtime.lock")

    fun ensureBaseDirs() {
        storeDir.mkdirs()
        objectsDir.mkdirs()
        projectsDir.mkdirs()
        workspacesDir.mkdirs()
        jobsDir.mkdirs()
    }

    companion object {
        private fun stripTomlLineComment(line: String): String {
            var inDouble = false
            var inSingle = false
            var escaped = false
            for (i in line.indices) {
                val ch = line[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (inDouble) {
                    if (ch == '\\') escaped = true
                    else if (ch == '"') inDouble = false
                } else if (inSingle) {
                    if (ch == '\'') inSingle = false
                } else {
                    when (ch) {
                        '"' -> inDouble = true
                        '\'' -> inSingle = true
                        '#' -> return line.substring(0, i)
                    }
                }
            }
            return line
        }

        fun extractCanonicalLakeRequires(lakefileToml: String): String {
            val blocks = mutableListOf<String>()
            val current = mutableListOf<String>()
            var inRequire = false
            val headerRegex = Regex("""^\[{1,2}.*]{1,2}$""")

            fun flush() {
                if (current.isNotEmpty()) {
                    blocks.add(current.joinToString("\n"))
                    current.clear()
                }
            }

            for (rawLine in lakefileToml.lineSequence()) {
                val line = stripTomlLineComment(rawLine).trim()
                if (line.isEmpty()) continue
                if (headerRegex.matches(line)) {
                    flush()
                    val normHeader = line.replace(Regex("""\s+"""), "")
                    inRequire = (normHeader == "[[require]]" || normHeader == "[require]")
                } else if (inRequire) {
                    current.add(line)
                }
            }
            flush()
            return blocks.sorted().joinToString("\n---\n")
        }

        private fun canonicalizeJson(el: JsonElement): String = when (el) {
            is JsonObject -> el.entries
                .sortedBy { it.key }
                .joinToString(",", prefix = "{", postfix = "}") { (k, v) ->
                    "${Json.encodeToString(JsonPrimitive(k))}:${canonicalizeJson(v)}"
                }
            is JsonArray -> el.joinToString(",", prefix = "[", postfix = "]") { canonicalizeJson(it) }
            is JsonPrimitive -> el.toString()
        }

        fun extractCanonicalManifestPackages(lakeManifestJson: String?): String {
            if (lakeManifestJson.isNullOrBlank()) return ""
            return runCatching {
                val root = Json.parseToJsonElement(lakeManifestJson)
                if (root is JsonObject) {
                    val pkgs = root["packages"] as? JsonArray ?: return@runCatching ""
                    if (pkgs.isEmpty()) "" else pkgs.map { canonicalizeJson(it) }.sorted().joinToString("\n")
                } else {
                    lakeManifestJson.trim()
                }
            }.getOrElse { lakeManifestJson.trim() }
        }

        fun computeRuntimeLockSha256Canonical(
            leanToolchain: String,
            lakefileToml: String,
            lakeManifestJson: String?,
        ): String {
            val canonicalRequires = extractCanonicalLakeRequires(lakefileToml)
            val canonicalPackages = extractCanonicalManifestPackages(lakeManifestJson)
            val canonical = buildString {
                append("toolchain=")
                append(leanToolchain.trim())
                if (canonicalRequires.isNotEmpty()) {
                    append("\nrequires=\n")
                    append(canonicalRequires)
                }
                if (canonicalPackages.isNotEmpty()) {
                    append("\nmanifest_packages=\n")
                    append(canonicalPackages)
                }
            }
            return FileUtils.sha256Hex(canonical)
        }
    }

    fun computeRuntimeLockSha256(
        leanToolchain: String,
        lakefileToml: String,
        lakeManifestJson: String?,
    ): String = computeRuntimeLockSha256Canonical(leanToolchain, lakefileToml, lakeManifestJson)

    fun hasProjectMainline(projectId: ProjectId): Boolean = currentPointerFile(projectId).isFile

    suspend fun initializeProject(
        projectId: ProjectId,
        title: String,
        goal: String,
        leanToolchain: String,
        overviewMarkdown: String? = null,
        lakefileToml: String? = null,
        lakeManifestJson: String? = null,
        seedFiles: Map<String, String> = emptyMap(),
        docs: Map<String, String> = emptyMap(),
        createdByUserId: UserId? = null,
    ): Pair<RevisionRecord, String> {
        ensureBaseDirs()
        return integrationLock(projectId).withLock {
            val pDir = projectRootDir(projectId)
            val mDir = mainlineDir(projectId)
            val rDir = revisionsDir(projectId)
            pDir.mkdirs()
            mDir.mkdirs()
            rDir.mkdirs()

            val effectiveLakefile = lakefileToml?.takeIf { it.isNotBlank() } ?: LeanImportsGenerator.defaultLakefileToml(projectId)
            val effectiveToolchain = leanToolchain.trim().ifBlank { "leanprover/lean4:v4.16.0" }
            val runtimeSha = computeRuntimeLockSha256(effectiveToolchain, effectiveLakefile, lakeManifestJson)

            val files = sortedMapOf<String, FileEntry>()
            fun putText(rel: String, text: String) {
                val norm = FileUtils.normalizeRelativePath(rel)
                files[norm] = putObjectBytes(text.toByteArray(Charsets.UTF_8))
            }

            putText("lean-toolchain", "$effectiveToolchain\n")
            putText("lakefile.toml", effectiveLakefile)
            if (!lakeManifestJson.isNullOrBlank()) {
                putText("lake-manifest.json", lakeManifestJson)
            }
            putText("project.toml", LeanImportsGenerator.defaultProjectToml(projectId, title, effectiveToolchain))
            putText(
                "OVERVIEW.md",
                overviewMarkdown?.takeIf { it.isNotBlank() } ?: LeanImportsGenerator.defaultOverviewMarkdown(title, goal)
            )
            putText("notes/.keep", "")
            putText("docs/.keep", "")
            putText("src/Specs/.keep", "")
            putText("src/Impl/.keep", "")

            for ((rawPath, content) in docs) {
                val norm = FileUtils.normalizeRelativePath(rawPath)
                val targetPath = if (norm.startsWith("docs/")) norm else "docs/$norm"
                putText(targetPath, content)
            }
            for ((rawPath, content) in seedFiles) {
                val norm = FileUtils.normalizeRelativePath(rawPath)
                if (norm == "lean-toolchain" || norm == "lakefile.toml" || norm == "lake-manifest.json") continue
                putText(norm, content)
            }

            LeanImportsGenerator.regenerateImports(files, jobConfig.allowedAxioms, this)

            val manifest = buildManifest(files)
            val revId = RevisionId.random()
            val manifestRel = writeRevisionManifest(projectId, revId, manifest)
            val record = revisions.insertRevision(
                id = revId,
                projectId = projectId,
                parentId = null,
                cardId = null,
                sessionId = null,
                acceptanceId = null,
                authorUserId = createdByUserId,
                treeHash = manifest.treeHash,
                manifestPath = manifestRel,
                changedPaths = manifest.files.keys.sorted(),
                summary = "Initialize project ${projectId.value}",
            )
            syncMainline(projectId, manifest)
            FileUtils.atomicWriteText(
                runtimeLockFile(projectId),
                dataJson.encodeToString(
                    RuntimeSourceSpec(
                        runtimeLockSha256 = runtimeSha,
                        leanToolchain = effectiveToolchain,
                        lakefileToml = effectiveLakefile,
                        lakeManifestJson = lakeManifestJson,
                    )
                )
            )
            val ptr = CurrentRevisionPointer(projectId, revId, record.seq, manifest.treeHash)
            FileUtils.atomicWriteText(currentPointerFile(projectId), dataJson.encodeToString(ptr))
            logger.info("Initialized project '${projectId.value}' at revision=$revId (${manifest.files.size} files, runtimeLock=$runtimeSha)")
            record to runtimeSha
        }
    }

    fun buildRuntimeSourceSpec(projectId: ProjectId): RuntimeSourceSpec {
        val lockFile = runtimeLockFile(projectId)
        if (lockFile.isFile) {
            runCatching { return dataJson.decodeFromString<RuntimeSourceSpec>(lockFile.readText()) }
        }
        val manifest = currentManifest(projectId)
        val tc = manifest.files["lean-toolchain"]?.let { readObjectBytes(it.sha256).toString(Charsets.UTF_8).trim() }
            ?: "leanprover/lean4:v4.16.0"
        val lf = manifest.files["lakefile.toml"]?.let { readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
            ?: LeanImportsGenerator.defaultLakefileToml(projectId)
        val lm = manifest.files["lake-manifest.json"]?.let { readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
        val sha = computeRuntimeLockSha256(tc, lf, lm)
        return RuntimeSourceSpec(sha, tc, lf, lm)
    }

    fun currentPointer(projectId: ProjectId): CurrentRevisionPointer {
        val f = currentPointerFile(projectId)
        if (!f.exists()) error("Project '${projectId.value}' is not initialized")
        return dataJson.decodeFromString(f.readText())
    }

    fun currentManifest(projectId: ProjectId): TreeManifest {
        val ptr = currentPointer(projectId)
        return revisionManifest(projectId, ptr.revisionId)
    }

    fun revisionManifest(projectId: ProjectId, revisionId: RevisionId): TreeManifest =
        loadManifest("projects/${projectId.value}/revisions/${revisionId}.json")

    fun loadManifest(relativeToDataDir: String): TreeManifest {
        val file = FileUtils.resolveSafePath(dataDir, relativeToDataDir)
        if (!file.isFile) error("Manifest not found: $relativeToDataDir")
        return dataJson.decodeFromString(file.readText())
    }

    fun writeRevisionManifest(projectId: ProjectId, revisionId: RevisionId, manifest: TreeManifest): String {
        val rel = "projects/${projectId.value}/revisions/${revisionId}.json"
        val file = File(dataDir, rel)
        FileUtils.atomicWriteText(file, dataJson.encodeToString(manifest))
        return rel
    }

    fun writeJobManifest(relativeToDataDir: String, manifest: TreeManifest) {
        val file = FileUtils.resolveSafePath(dataDir, relativeToDataDir)
        FileUtils.atomicWriteText(file, dataJson.encodeToString(manifest))
    }

    fun blobFile(sha256: String): File {
        require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "Invalid sha256: $sha256"
        }
        val lower = sha256.lowercase()
        return File(File(objectsDir, lower.substring(0, 2)), lower)
    }

    fun putObjectBytes(bytes: ByteArray): FileEntry {
        val sha = FileUtils.sha256Hex(bytes)
        val dst = blobFile(sha)
        if (!dst.exists()) {
            FileUtils.atomicWriteBytes(dst, bytes)
        }
        return FileEntry(sha256 = sha, size = bytes.size.toLong())
    }

    fun putObjectFile(file: File): FileEntry = putObjectBytes(file.readBytes())

    fun readObjectBytes(sha256: String): ByteArray {
        val f = blobFile(sha256)
        if (!f.isFile) error("Object blob missing: $sha256")
        return f.readBytes()
    }

    fun computeTreeHash(files: Map<String, FileEntry>): String {
        val canonical = files.entries
            .sortedBy { it.key }
            .joinToString("\n") { (path, entry) -> "$path:${entry.sha256}:${entry.size}" }
        return FileUtils.sha256Hex(canonical)
    }

    fun buildManifest(files: Map<String, FileEntry>): TreeManifest {
        val sorted = files.toSortedMap()
        return TreeManifest(treeHash = computeTreeHash(sorted), files = sorted)
    }

    fun scanDirectoryHashes(dir: File): Map<String, FileEntry> {
        val map = sortedMapOf<String, FileEntry>()
        val scratchPrefix = dev.voirilyn.voirilean.config.fileConfig.scratchPrefix
        if (dir.exists()) {
            val base = dir.toPath()
            dir.walkTopDown()
                .onEnter { sub ->
                    !Files.isSymbolicLink(sub.toPath()) && sub.name !in ignoredDirs
                }
                .forEach { file ->
                    if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
                        val rel = base.relativize(file.toPath()).toString().replace('\\', '/')
                        if (!rel.startsWith(scratchPrefix)) {
                            map[rel] = FileEntry(sha256 = FileUtils.sha256File(file), size = file.length())
                        }
                    }
                }
        }
        return map
    }

    fun ingestDirectory(dir: File): TreeManifest {
        val map = sortedMapOf<String, FileEntry>()
        val scratchPrefix = dev.voirilyn.voirilean.config.fileConfig.scratchPrefix
        if (dir.exists()) {
            val base = dir.toPath()
            dir.walkTopDown()
                .onEnter { sub ->
                    !Files.isSymbolicLink(sub.toPath()) && sub.name !in ignoredDirs
                }
                .forEach { file ->
                    if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
                        val rel = base.relativize(file.toPath()).toString().replace('\\', '/')
                        if (!rel.startsWith(scratchPrefix)) {
                            map[rel] = putObjectFile(file)
                        }
                    }
                }
        }
        return buildManifest(map)
    }

    fun checkoutRevision(projectId: ProjectId, revisionId: RevisionId, targetDir: File) {
        val manifest = revisionManifest(projectId, revisionId)
        materializeTree(manifest, targetDir)
    }

    fun materializeTree(manifest: TreeManifest, targetDir: File) {
        if (targetDir.exists()) {
            FileUtils.deleteRecursivelySafe(targetDir)
        }
        targetDir.mkdirs()
        for ((relPath, entry) in manifest.files) {
            val dst = FileUtils.resolveSafePath(targetDir, relPath)
            dst.parentFile?.mkdirs()
            val src = blobFile(entry.sha256)
            if (!src.isFile) error("Missing object blob ${entry.sha256} for $relPath")
            Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun syncMainline(projectId: ProjectId, manifest: TreeManifest) {
        val mDir = mainlineDir(projectId)
        mDir.mkdirs()
        val desired = manifest.files
        val base = mDir.toPath()
        mDir.walkTopDown()
            .onEnter { !Files.isSymbolicLink(it.toPath()) && it.name !in ignoredDirs }
            .filter { it.isFile }
            .forEach { file ->
                val rel = base.relativize(file.toPath()).toString().replace('\\', '/')
                if (rel !in desired) {
                    file.delete()
                }
            }
        for ((rel, entry) in desired) {
            val dst = FileUtils.resolveSafePath(mDir, rel)
            if (!dst.isFile || FileUtils.sha256File(dst) != entry.sha256) {
                val src = blobFile(entry.sha256)
                dst.parentFile?.mkdirs()
                val tmp = Files.createTempFile(dst.parentFile!!.toPath(), ".sync-", ".tmp")
                try {
                    Files.copy(src.toPath(), tmp, StandardCopyOption.REPLACE_EXISTING)
                    Files.move(tmp, dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(tmp)
                }
            }
        }
        mDir.walkBottomUp()
            .filter { it.isDirectory && it != mDir && it.name !in ignoredDirs && !Files.isSymbolicLink(it.toPath()) }
            .forEach { dir ->
                val children = dir.listFiles()
                if (children != null && children.isEmpty()) {
                    dir.delete()
                }
            }
    }

    suspend fun commitDirectFiles(
        projectId: ProjectId,
        updatedTextFiles: Map<String, String>,
        updatedBinaryFiles: Map<String, ByteArray> = emptyMap(),
        copiedEntries: Map<String, FileEntry> = emptyMap(),
        deletedPaths: Set<String> = emptySet(),
        regenerateImports: Boolean = true,
        cardId: CardId? = null,
        sessionId: SessionId? = null,
        authorUserId: UserId? = null,
        summary: String,
    ): RevisionRecord = integrationLock(projectId).withLock {
        val ptr = currentPointer(projectId)
        val merged = currentManifest(projectId).files.toMutableMap()
        val normDeleted = mutableListOf<String>()
        for (del in deletedPaths) {
            val norm = FileUtils.normalizeRelativePath(del)
            if (merged.remove(norm) != null) {
                normDeleted.add(norm)
            }
        }
        val changed = mutableListOf<String>()
        for ((rawPath, text) in updatedTextFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            merged[norm] = putObjectBytes(text.toByteArray(Charsets.UTF_8))
            changed.add(norm)
        }
        for ((rawPath, bytes) in updatedBinaryFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            merged[norm] = putObjectBytes(bytes)
            changed.add(norm)
        }
        for ((rawPath, entry) in copiedEntries) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            merged[norm] = entry
            changed.add(norm)
        }
        if (regenerateImports) {
            LeanImportsGenerator.regenerateImports(merged, jobConfig.allowedAxioms, this)
        }
        val newManifest = buildManifest(merged)
        val revId = RevisionId.random()
        val manifestRel = writeRevisionManifest(projectId, revId, newManifest)
        val record = revisions.insertRevision(
            id = revId,
            projectId = projectId,
            parentId = ptr.revisionId,
            cardId = cardId,
            sessionId = sessionId,
            acceptanceId = null,
            authorUserId = authorUserId,
            treeHash = newManifest.treeHash,
            manifestPath = manifestRel,
            changedPaths = (changed + normDeleted).distinct().sorted(),
            summary = summary,
        )
        syncMainline(projectId, newManifest)
        FileUtils.atomicWriteText(
            currentPointerFile(projectId),
            dataJson.encodeToString(CurrentRevisionPointer(projectId, revId, record.seq, newManifest.treeHash))
        )
        record
    }

    suspend fun publishNewRevision(
        projectId: ProjectId,
        expectedParent: RevisionId,
        newManifest: TreeManifest,
        cardId: CardId,
        sessionId: SessionId,
        acceptanceId: AcceptanceId,
        authorUserId: UserId,
        changedPaths: List<String>,
        summary: String,
    ): RevisionRecord = integrationLock(projectId).withLock {
        val current = currentPointer(projectId)
        if (current.revisionId != expectedParent) {
            error("Mainline advanced concurrently (expected=$expectedParent, actual=${current.revisionId})")
        }
        val newRevId = RevisionId.random()
        val manifestRel = writeRevisionManifest(projectId, newRevId, newManifest)
        val record = revisions.insertRevision(
            id = newRevId,
            projectId = projectId,
            parentId = expectedParent,
            cardId = cardId,
            sessionId = sessionId,
            acceptanceId = acceptanceId,
            authorUserId = authorUserId,
            treeHash = newManifest.treeHash,
            manifestPath = manifestRel,
            changedPaths = changedPaths,
            summary = summary,
        )
        syncMainline(projectId, newManifest)
        val ptr = CurrentRevisionPointer(projectId, newRevId, record.seq, newManifest.treeHash)
        FileUtils.atomicWriteText(currentPointerFile(projectId), dataJson.encodeToString(ptr))
        record
    }
}
