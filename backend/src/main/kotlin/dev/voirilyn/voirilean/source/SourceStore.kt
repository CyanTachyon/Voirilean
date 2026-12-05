package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.Revisions
import dev.voirilyn.voirilean.database.SqlDatabase
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File

/**
 * Content-addressed blob store (`dataDir/source-store/objects/<2hex>/<sha256>`)
 * paired with PostgreSQL-resident revision manifests (`revisions.manifest_json`).
 *
 * Central server NEVER maintains physical mainline/ or workspaces/ checkouts on disk.
 * All project mainline updates are serialized via PostgreSQL row locks (`SELECT ... FOR UPDATE`)
 * inside `SqlDatabase.tx { ... }`.
 */
class SourceStore : KoinComponent {
    private val logger = VoirileanLogger.getLogger<SourceStore>()
    private val projects: Projects by inject()
    private val revisions: Revisions by inject()

    val storeDir: File get() = File(dataDir, "source-store")
    val objectsDir: File get() = File(storeDir, "objects")
    val jobsDir: File get() = File(dataDir, "jobs")

    fun ensureBaseDirs() {
        storeDir.mkdirs()
        objectsDir.mkdirs()
        jobsDir.mkdirs()
    }

    companion object {
        /**
         * Returns true iff [path] is part of the Lean compilation tree sent to workers.
         * Reference papers (`docs/`), `OVERVIEW.md`, and `notes/` are strictly excluded
         * so workers never download 32 MiB PDFs and doc edits never trigger Lean acceptance rebases.
         */
        fun isLeanBuildPath(path: String): Boolean =
            path == "lean-toolchain" ||
                path == "lakefile.toml" ||
                path == "lakefile.lean" ||
                path == "lake-manifest.json" ||
                path.startsWith("src/") ||
                path.startsWith("test/")

        fun filterLeanBuildFiles(files: Map<String, FileEntry>): Map<String, FileEntry> =
            files.filterKeys(::isLeanBuildPath).toSortedMap()

        fun stripTomlLineComment(line: String): String {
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

        fun computeRuntimeEnvHashCanonical(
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

    fun computeRuntimeEnvHash(
        leanToolchain: String,
        lakefileToml: String,
        lakeManifestJson: String?,
    ): String = computeRuntimeEnvHashCanonical(leanToolchain, lakefileToml, lakeManifestJson)

    suspend fun hasProjectMainline(projectId: ProjectId): Boolean {
        val project = projects.findById(projectId)
        if (project?.headRevisionId != null) return true
        return revisions.findLatest(projectId) != null
    }

    suspend fun currentRevision(projectId: ProjectId): RevisionRecord {
        val project = projects.findById(projectId)
        val rev = project?.headRevisionId?.let { revisions.findById(it) }
            ?: revisions.findLatest(projectId)
            ?: error("Project '${projectId.value}' is not initialized")
        return rev
    }

    suspend fun currentManifest(projectId: ProjectId): Map<String, FileEntry> =
        currentRevision(projectId).files

    suspend fun revisionManifest(revisionId: RevisionId): Map<String, FileEntry> =
        (revisions.findById(revisionId) ?: error("Revision not found: ${revisionId.value}")).files

    suspend fun buildRuntimeSourceSpec(projectId: ProjectId): RuntimeSourceSpec {
        val files = currentRevision(projectId).files
        val tc = files["lean-toolchain"]?.let { readObjectBytes(it.sha256).toString(Charsets.UTF_8).trim() }
            ?: "leanprover/lean4:v4.16.0"
        val lf = files["lakefile.toml"]?.let { readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
            ?: LeanImportsGenerator.defaultLakefileToml(projectId)
        val lm = files["lake-manifest.json"]?.let { readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
        val sha = computeRuntimeEnvHash(tc, lf, lm)
        return RuntimeSourceSpec(sha, tc, lf, lm)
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
        } else {
            runCatching { dst.setLastModified(System.currentTimeMillis()) }
        }
        return FileEntry(sha256 = sha, size = bytes.size.toLong())
    }

    fun readObjectBytes(sha256: String): ByteArray {
        val f = blobFile(sha256)
        if (!f.isFile) error("Object blob missing: $sha256")
        return f.readBytes()
    }

    fun prepareInitialProjectFiles(
        projectId: ProjectId,
        title: String,
        goal: String,
        leanToolchain: String,
        overviewMarkdown: String? = null,
        lakefileToml: String? = null,
        lakeManifestJson: String? = null,
        seedFiles: Map<String, String> = emptyMap(),
        docs: Map<String, String> = emptyMap(),
    ): Pair<Map<String, FileEntry>, String> {
        ensureBaseDirs()
        val effectiveLakefile = lakefileToml?.takeIf { it.isNotBlank() } ?: LeanImportsGenerator.defaultLakefileToml(projectId)
        val effectiveToolchain = leanToolchain.trim().ifBlank { "leanprover/lean4:v4.16.0" }
        val runtimeSha = computeRuntimeEnvHash(effectiveToolchain, effectiveLakefile, lakeManifestJson)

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
        return files to runtimeSha
    }

    suspend fun insertInitialRevision(
        projectId: ProjectId,
        files: Map<String, FileEntry>,
        runtimeSha: String,
        createdByUserId: UserId? = null,
    ): RevisionRecord = SqlDatabase.tx {
        val revId = RevisionId.random()
        val record = revisions.insertRevision(
            id = revId,
            projectId = projectId,
            parentId = null,
            cardId = null,
            sessionId = null,
            jobId = null,
            authorUserId = createdByUserId,
            leanChanged = true,
            files = files,
            changedPaths = files.keys.sorted(),
            summary = "Initialize project ${projectId.value}",
        )
        projects.updateHeadRevision(projectId, revId, record.seq, leanChanged = true)
        logger.info("Initialized project '${projectId.value}' at revision=$revId (${files.size} files, envHash=${runtimeSha.take(12)})")
        record
    }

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
        val (files, runtimeSha) = prepareInitialProjectFiles(
            projectId = projectId,
            title = title,
            goal = goal,
            leanToolchain = leanToolchain,
            overviewMarkdown = overviewMarkdown,
            lakefileToml = lakefileToml,
            lakeManifestJson = lakeManifestJson,
            seedFiles = seedFiles,
            docs = docs,
        )
        val record = insertInitialRevision(projectId, files, runtimeSha, createdByUserId)
        return record to runtimeSha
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
    ): RevisionRecord {
        // Persist content-addressed blobs to disk BEFORE acquiring the PostgreSQL project row lock.
        val normalizedDeleted = deletedPaths.map { FileUtils.normalizeRelativePath(it) }
        val preWrittenEntries = linkedMapOf<String, FileEntry>()
        for ((rawPath, text) in updatedTextFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            preWrittenEntries[norm] = putObjectBytes(text.toByteArray(Charsets.UTF_8))
        }
        for ((rawPath, bytes) in updatedBinaryFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            preWrittenEntries[norm] = putObjectBytes(bytes)
        }
        for ((rawPath, entry) in copiedEntries) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            preWrittenEntries[norm] = entry
        }

        return SqlDatabase.tx {
            projects.lockForUpdate(projectId) ?: error("Project not found: ${projectId.value}")
            val headRev = currentRevision(projectId)
            val merged = headRev.files.toMutableMap()
            val normDeleted = mutableListOf<String>()
            for (norm in normalizedDeleted) {
                if (merged.remove(norm) != null) {
                    normDeleted.add(norm)
                }
            }
            val changed = mutableListOf<String>()
            for ((norm, entry) in preWrittenEntries) {
                merged[norm] = entry
                changed.add(norm)
            }
            val allChanged = (changed + normDeleted).distinct().sorted()
            val leanChanged = allChanged.any(::isLeanBuildPath)
            if (regenerateImports && leanChanged) {
                LeanImportsGenerator.regenerateImports(merged, jobConfig.allowedAxioms, this@SourceStore)
            }
            val revId = RevisionId.random()
            val record = revisions.insertRevision(
                id = revId,
                projectId = projectId,
                parentId = headRev.id,
                cardId = cardId,
                sessionId = sessionId,
                jobId = null,
                authorUserId = authorUserId,
                leanChanged = leanChanged,
                files = merged,
                changedPaths = allChanged,
                summary = summary,
            )
            projects.updateHeadRevision(projectId, revId, record.seq, leanChanged = leanChanged)
            record
        }
    }

    /**
     * Publishes a verified card's changes onto the latest mainline inside the caller's PostgreSQL transaction
     * (caller must hold `projects.lockForUpdate(projectId)`).
     * Concurrent doc-only revisions (`headLeanRevisionSeq` unchanged) are preserved automatically without rebase!
     */
    suspend fun publishNewRevision(
        projectId: ProjectId,
        expectedLeanRevisionSeq: Long,
        overlayChanges: Map<String, FileEntry?>,
        card: CardRecord,
        sessionId: SessionId,
        jobId: JobId,
        authorUserId: UserId,
        changedPaths: List<String>,
        summary: String,
    ): RevisionRecord = SqlDatabase.tx {
        val project = projects.lockForUpdate(projectId) ?: error("Project not found: ${projectId.value}")
        if (project.headLeanRevisionSeq != expectedLeanRevisionSeq) {
            error("Mainline Lean tree advanced concurrently (expectedLeanSeq=$expectedLeanRevisionSeq, actual=${project.headLeanRevisionSeq})")
        }
        val headRev = currentRevision(projectId)
        val merged = headRev.files.toMutableMap()
        for ((path, entry) in overlayChanges) {
            if (entry == null) merged.remove(path) else merged[path] = entry
        }
        if (!card.targetPath.isNullOrBlank() && card.targetCode != null) {
            merged[card.targetPath] = putObjectBytes(card.targetCode.toByteArray(Charsets.UTF_8))
        }
        LeanImportsGenerator.regenerateImports(merged, jobConfig.allowedAxioms, this@SourceStore)

        val newRevId = RevisionId.random()
        val record = revisions.insertRevision(
            id = newRevId,
            projectId = projectId,
            parentId = headRev.id,
            cardId = card.id,
            sessionId = sessionId,
            jobId = jobId,
            authorUserId = authorUserId,
            leanChanged = true,
            files = merged,
            changedPaths = changedPaths,
            summary = summary,
        )
        projects.updateHeadRevision(projectId, newRevId, record.seq, leanChanged = true)
        record
    }
}
