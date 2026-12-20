package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.database.ProjectManifests
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.SqlDatabase
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * Content-addressed blob store (`dataDir/source-store/objects/<2hex>/<sha256>`)
 * paired with PostgreSQL-resident current project manifests (`project_manifests.manifest_json`).
 *
 * Central server NEVER maintains physical mainline/ or workspaces/ checkouts on disk.
 * All project mainline updates are serialized via PostgreSQL row locks (`SELECT ... FOR UPDATE`)
 * inside `SqlDatabase.tx { ... }`.
 */
class SourceStore(
    private val projects: Projects,
    private val projectManifests: ProjectManifests,
) {
    private val logger = VoirileanLogger.getLogger<SourceStore>()

    val storeDir: File get() = File(dataDir, "source-store")
    val objectsDir: File get() = File(storeDir, "objects")
    private val cas = ContentAddressedStore { objectsDir }

    fun ensureBaseDirs() {
        storeDir.mkdirs()
        cas.ensureDir()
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

        fun filterExportedUpstreamLeanFiles(
            moduleRoot: String,
            files: Map<String, FileEntry>,
            cleanExportedLakefileEntry: FileEntry,
        ): Map<String, FileEntry> {
            val umbrella = LeanImportsGenerator.umbrellaPath(moduleRoot)
            val specsPfx = LeanImportsGenerator.specsPrefix(moduleRoot)
            val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
            val out = sortedMapOf<String, FileEntry>()
            for ((path, entry) in files) {
                when {
                    path == "lean-toolchain" -> out[path] = entry
                    path == "lake-manifest.json" -> out[path] = entry
                    path == umbrella -> out[path] = entry
                    path.startsWith(specsPfx) -> out[path] = entry
                    path.startsWith(implPfx) -> out[path] = entry
                }
            }
            out["lakefile.toml"] = cleanExportedLakefileEntry
            return out
        }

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

        private val tomlHeaderRegex = Regex("""^(?:\[\[\s*[A-Za-z0-9_.-]+(?:\s*\.\s*[A-Za-z0-9_.-]+)*\s*]]|\[\s*[A-Za-z0-9_.-]+(?:\s*\.\s*[A-Za-z0-9_.-]+)*\s*])$""")

        fun parseTomlTables(toml: String): List<Pair<String, List<String>>> {
            val sections = mutableListOf<Pair<String, MutableList<String>>>()
            var currentHeader: String? = null
            var currentLines = mutableListOf<String>()
            fun flush() {
                currentHeader?.let { sections.add(it to currentLines) }
                currentLines = mutableListOf()
            }
            for (rawLine in toml.lineSequence()) {
                val line = stripTomlLineComment(rawLine).trim()
                if (line.isEmpty()) continue
                if (tomlHeaderRegex.matches(line)) {
                    flush()
                    currentHeader = line.replace(Regex("""\s+"""), "")
                } else if (currentHeader != null) {
                    currentLines.add(line)
                }
            }
            flush()
            return sections
        }

        private val tomlPathLineRegex = Regex("""^path\s*=\s*(?:"([^"]+)"|'([^']+)')\s*$""")

        private fun isInternalRequireTable(lines: List<String>): Boolean =
            lines.any { line ->
                val m = tomlPathLineRegex.matchEntire(line) ?: return@any false
                val p = (m.groupValues[1].ifBlank { m.groupValues[2] }).trim()
                LeanImportsGenerator.isInternalDepPath(p)
            }

        fun extractCanonicalLakeRequires(lakefileToml: String): String =
            parseTomlTables(lakefileToml)
                .filter { (header, lines) ->
                    (header == "[[require]]" || header == "[require]") &&
                        lines.isNotEmpty() &&
                        !isInternalRequireTable(lines)
                }
                .map { (_, lines) -> lines.joinToString("\n") }
                .sorted()
                .joinToString("\n---\n")

        /**
         * Extracts `[leanOptions]` and external `[[require]]` tables from a `lakefile.toml`,
         * stripping any platform-managed `.voirilean-deps/` requires.
         */
        fun extractExternalEnvFromLakefile(lakefileToml: String): String {
            val clean = LeanImportsGenerator.stripInternalRequires(lakefileToml)
            val tables = parseTomlTables(clean)
            val sections = mutableListOf<String>()
            for ((header, lines) in tables) {
                if (lines.isEmpty()) continue
                when (header) {
                    "[leanOptions]", "[[require]]", "[require]" -> {
                        if ((header == "[[require]]" || header == "[require]") && isInternalRequireTable(lines)) continue
                        sections.add("$header\n${lines.joinToString("\n")}")
                    }
                }
            }
            return sections.joinToString("\n\n")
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

        private fun isInternalManifestPathPackage(el: JsonElement): Boolean {
            val obj = el as? JsonObject ?: return false
            val type = (obj["type"] as? JsonPrimitive)?.content ?: return false
            if (type != "path") return false
            val dir = (obj["dir"] as? JsonPrimitive)?.content ?: return false
            return LeanImportsGenerator.isInternalDepPath(dir)
        }

        fun extractCanonicalManifestPackages(lakeManifestJson: String?): String {
            if (lakeManifestJson.isNullOrBlank()) return ""
            return runCatching {
                val root = Json.parseToJsonElement(lakeManifestJson)
                if (root is JsonObject) {
                    val pkgs = (root["packages"] as? JsonArray ?: return@runCatching "")
                        .filterNot(::isInternalManifestPathPackage)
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

    suspend fun currentManifestOrNull(projectId: ProjectId): Map<String, FileEntry>? =
        projectManifests.findFiles(projectId)

    suspend fun currentManifest(projectId: ProjectId): Map<String, FileEntry> =
        currentManifestOrNull(projectId)
            ?: error("Project '${projectId.value}' is not initialized")

    suspend fun findMainlineFile(projectId: ProjectId, path: String): FileEntry? =
        projectManifests.findFileEntry(projectId, path)

    suspend fun buildRuntimeSourceSpec(projectId: ProjectId): RuntimeSourceSpec {
        val project = projects.findById(projectId)
        val moduleRoot = project?.moduleRoot ?: LeanImportsGenerator.defaultModuleRootFromSlug(projectId.value)
        val files = projectManifests.findFileEntries(
            projectId,
            listOf("lean-toolchain", "lakefile.toml", "lake-manifest.json"),
        )
        val tc = files["lean-toolchain"]?.let { readObjectBytes(it.sha256).toString(Charsets.UTF_8).trim() }
            ?: "leanprover/lean4:v4.16.0"
        val rawLf = files["lakefile.toml"]?.let { readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
            ?: LeanImportsGenerator.defaultLakefileToml(projectId, moduleRoot)
        val lf = LeanImportsGenerator.stripInternalRequires(rawLf)
        val lm = files["lake-manifest.json"]?.let { readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
        val sha = computeRuntimeEnvHash(tc, lf, lm)
        return RuntimeSourceSpec(sha, tc, lf, lm)
    }

    fun putObjectBytes(bytes: ByteArray): FileEntry = cas.put(bytes)

    fun readObjectBytes(sha256: String): ByteArray = cas.readBytes(sha256)

    fun deleteUnreferencedBlobIfOlderThan(sha256: String, cutoffMs: Long): Boolean =
        cas.deleteIfOlderThan(sha256, cutoffMs)

    fun prepareInitialProjectFiles(
        projectId: ProjectId,
        moduleRoot: String,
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
        val effectiveLakefile = lakefileToml?.takeIf { it.isNotBlank() }
            ?: LeanImportsGenerator.defaultLakefileToml(projectId, moduleRoot)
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
            overviewMarkdown?.takeIf { it.isNotBlank() }
                ?: LeanImportsGenerator.defaultOverviewMarkdown(title, goal, moduleRoot)
        )
        putText("notes/.keep", "")
        putText("docs/.keep", "")
        putText("docs/shared/.keep", "")
        putText("${LeanImportsGenerator.specsPrefix(moduleRoot)}.keep", "")
        putText("${LeanImportsGenerator.implPrefix(moduleRoot)}.keep", "")

        for ((rawPath, content) in docs) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            val targetPath = if (norm.startsWith("docs/")) norm else "docs/$norm"
            putText(targetPath, content)
        }
        for ((rawPath, content) in seedFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            if (norm == "lean-toolchain" || norm == "lakefile.toml" || norm == "lakefile.lean" || norm == "lake-manifest.json") continue
            putText(norm, content)
        }

        LeanImportsGenerator.regenerateImports(moduleRoot, files, jobConfig.allowedAxioms, this)
        return files to runtimeSha
    }

    suspend fun insertInitialManifest(
        projectId: ProjectId,
        files: Map<String, FileEntry>,
        runtimeSha: String,
    ): MainlineCommit = SqlDatabase.tx {
        projectManifests.upsertManifest(projectId, files)
        val seq = projects.advanceRevision(projectId, leanChanged = true)
        logger.info("Initialized project '${projectId.value}' at rev=#$seq (${files.size} files, envHash=${runtimeSha.take(12)})")
        MainlineCommit(seq = seq)
    }

    suspend fun commitDirectFiles(
        projectId: ProjectId,
        updatedTextFiles: Map<String, String>,
        copiedEntries: Map<String, FileEntry> = emptyMap(),
        deletedPaths: Set<String> = emptySet(),
        regenerateImports: Boolean = true,
        lockedProject: ProjectRecord? = null,
        currentFiles: Map<String, FileEntry>? = null,
    ): MainlineCommit {
        // Persist content-addressed blobs to disk BEFORE acquiring the PostgreSQL project row lock.
        val normalizedDeleted = deletedPaths.map { FileUtils.normalizeRelativePath(it) }
        val preWrittenEntries = linkedMapOf<String, FileEntry>()
        for ((rawPath, text) in updatedTextFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            preWrittenEntries[norm] = putObjectBytes(text.toByteArray(Charsets.UTF_8))
        }
        for ((rawPath, entry) in copiedEntries) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            preWrittenEntries[norm] = entry
        }

        return SqlDatabase.tx {
            val project = lockedProject ?: projects.lockForUpdate(projectId) ?: error("Project not found: ${projectId.value}")
            val merged = (currentFiles ?: currentManifest(projectId)).toMutableMap()
            val normDeleted = mutableListOf<String>()
            for (norm in normalizedDeleted) {
                if (merged.remove(norm) != null) {
                    normDeleted.add(norm)
                }
            }
            val changed = mutableListOf<String>()
            for ((norm, entry) in preWrittenEntries) {
                if (merged[norm]?.sha256 != entry.sha256) {
                    merged[norm] = entry
                    changed.add(norm)
                }
            }
            val allChanged = (changed + normDeleted).distinct().sorted()
            if (allChanged.isEmpty()) {
                return@tx MainlineCommit(seq = project.headRevisionSeq)
            }
            val leanChanged = allChanged.any(::isLeanBuildPath)
            if (regenerateImports && leanChanged) {
                LeanImportsGenerator.regenerateImports(project.moduleRoot, merged, jobConfig.allowedAxioms, this@SourceStore)
            }
            projectManifests.upsertManifest(projectId, merged)
            val seq = projects.advanceRevision(projectId, leanChanged = leanChanged)
            MainlineCommit(seq = seq)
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
        lockedProject: ProjectRecord? = null,
        currentFiles: Map<String, FileEntry>? = null,
        preWrittenTargetEntry: FileEntry? = null,
    ): MainlineCommit = SqlDatabase.tx {
        val project = lockedProject ?: projects.lockForUpdate(projectId) ?: error("Project not found: ${projectId.value}")
        if (project.headLeanRevisionSeq != expectedLeanRevisionSeq) {
            error("Mainline Lean tree advanced concurrently (expectedLeanSeq=$expectedLeanRevisionSeq, actual=${project.headLeanRevisionSeq})")
        }
        val merged = (currentFiles ?: currentManifest(projectId)).toMutableMap()
        for ((path, entry) in overlayChanges) {
            if (entry == null) merged.remove(path) else merged[path] = entry
        }
        val ownTargetPath = card.targetPath
        val ownTargetCode = card.targetCode
        val hasOwnTarget = !ownTargetPath.isNullOrBlank() && ownTargetCode != null
        if (!ownTargetPath.isNullOrBlank() && ownTargetCode != null) {
            merged[ownTargetPath] = preWrittenTargetEntry ?: putObjectBytes(ownTargetCode.toByteArray(Charsets.UTF_8))
        }
        val leanChanged = overlayChanges.keys.any(::isLeanBuildPath) || hasOwnTarget
        if (leanChanged) {
            LeanImportsGenerator.regenerateImports(project.moduleRoot, merged, jobConfig.allowedAxioms, this@SourceStore)
        }

        projectManifests.upsertManifest(projectId, merged)
        val seq = projects.advanceRevision(projectId, leanChanged = leanChanged)
        MainlineCommit(seq = seq)
    }
}
