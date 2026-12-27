package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.ProjectCodeStats
import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.dataClass.ProjectRecord
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.LruCache
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

class ProjectCodeStatsService(
    private val sourceStore: SourceStore,
) {
    // Tiny scalar metrics (20B / 4B per blob): large enough to cover all active projects without LRU thrashing
    private val leanBlobCache = LruCache<String, LeanMetrics>(maxEntries = 32_768)
    private val textLineCache = LruCache<String, Int>(maxEntries = 16_384)
    private val projectCache = ConcurrentHashMap<ProjectId, Pair<Long, ProjectCodeStats>>()
    private val computeLocks = ConcurrentHashMap<ProjectId, Mutex>()

    private fun leanMetricsFor(sha256: String): LeanMetrics =
        leanBlobCache.getOrPut(sha256) {
            val text = runCatching { sourceStore.readObjectBytes(sha256).toString(Charsets.UTF_8) }.getOrDefault("")
            countLeanMetrics(text)
        }

    private fun textLinesFor(sha256: String): Int =
        textLineCache.getOrPut(sha256) {
            val text = runCatching { sourceStore.readObjectBytes(sha256).toString(Charsets.UTF_8) }.getOrDefault("")
            FileUtils.countLines(text)
        }

    fun computeFromManifest(
        projectId: ProjectId,
        moduleRoot: String,
        headRevisionSeq: Long,
        files: Map<String, FileEntry>,
    ): ProjectCodeStats {
        if (headRevisionSeq <= 0L || files.isEmpty()) return ProjectCodeStats()
        projectCache[projectId]?.takeIf { it.first == headRevisionSeq }?.second?.let { return it }

        val generatedPaths = LeanImportsGenerator.generatedPaths(moduleRoot)
        var leanFiles = 0
        var leanTotalLines = 0
        var leanCodeLines = 0
        var declarations = 0
        var theorems = 0
        var definitions = 0
        var noteFiles = 0
        var noteLines = 0
        var docFiles = 0
        var docBytes = 0L

        for ((path, entry) in files) {
            if (path in generatedPaths) continue
            when {
                path.endsWith(".lean") -> {
                    leanFiles++
                    val m = leanMetricsFor(entry.sha256)
                    leanTotalLines += m.totalLines
                    leanCodeLines += m.codeLines
                    declarations += m.declarations
                    theorems += m.theorems
                    definitions += m.definitions
                }
                path.startsWith("notes/") && path.endsWith(".tex") -> {
                    noteFiles++
                    noteLines += textLinesFor(entry.sha256)
                }
                path == "OVERVIEW.md" || path.startsWith("docs/") -> {
                    docFiles++
                    docBytes += entry.size
                }
            }
        }

        val stats = ProjectCodeStats(
            leanFiles = leanFiles,
            leanTotalLines = leanTotalLines,
            leanCodeLines = leanCodeLines,
            declarations = declarations,
            theorems = theorems,
            definitions = definitions,
            noteFiles = noteFiles,
            noteLines = noteLines,
            docFiles = docFiles,
            docBytes = docBytes,
        )
        projectCache[projectId] = headRevisionSeq to stats
        return stats
    }

    suspend fun getProjectStats(project: ProjectRecord): ProjectCodeStats {
        if (project.headRevisionSeq <= 0L) return ProjectCodeStats()
        projectCache[project.id]?.takeIf { it.first == project.headRevisionSeq }?.second?.let { return it }
        return computeLocks.computeIfAbsent(project.id) { Mutex() }.withLock {
            projectCache[project.id]?.takeIf { it.first == project.headRevisionSeq }?.second?.let { return@withLock it }
            val files = sourceStore.currentManifestOrNull(project.id) ?: return@withLock ProjectCodeStats()
            computeFromManifest(project.id, project.moduleRoot, project.headRevisionSeq, files)
        }
    }

    companion object {
        private val DECL_KIND_REGEX = Regex(
            """^[ \t]*(?:@\[[^\]]*\]\s*)*(?:(?:private|protected|noncomputable|unsafe|partial)\s+)*(theorem|lemma|def|abbrev|structure|class|inductive|instance|opaque|constant)\b""",
            RegexOption.MULTILINE,
        )

        internal data class LeanMetrics(
            val totalLines: Int,
            val codeLines: Int,
            val declarations: Int,
            val theorems: Int,
            val definitions: Int,
        )

        internal fun countLeanMetrics(source: String): LeanMetrics {
            if (source.isEmpty()) return LeanMetrics(0, 0, 0, 0, 0)
            val stripped = SourceChecks.stripLeanCommentsAndStrings(source, preserveStringPlaceholders = true)
            val (totalLines, codeLines) = countLinesFromStripped(stripped)
            var declarations = 0
            var theorems = 0
            for (m in DECL_KIND_REGEX.findAll(stripped)) {
                declarations++
                val k = m.groupValues[1]
                if (k == "theorem" || k == "lemma") theorems++
            }
            return LeanMetrics(totalLines, codeLines, declarations, theorems, (declarations - theorems).coerceAtLeast(0))
        }

        private fun countLinesFromStripped(stripped: String): Pair<Int, Int> {
            var totalLines = 0
            var codeLines = 0
            var lineHasCode = false
            for (c in stripped) {
                if (c == '\n') {
                    totalLines++
                    if (lineHasCode) codeLines++
                    lineHasCode = false
                } else if (!c.isWhitespace()) {
                    lineHasCode = true
                }
            }
            if (!stripped.endsWith('\n')) {
                totalLines++
                if (lineHasCode) codeLines++
            }
            return totalLines to codeLines
        }

        /**
         * Lean 4 line counter returning `(totalLines, codeLines)`.
         * `codeLines` excludes blank lines and pure `--` / nested `/- ... -/` comment lines,
         * while respecting string literals `"..."` and raw strings `r#"..."#`.
         */
        fun countLeanLines(source: String): Pair<Int, Int> =
            if (source.isEmpty()) 0 to 0
            else countLinesFromStripped(SourceChecks.stripLeanCommentsAndStrings(source, preserveStringPlaceholders = true))
    }
}
