package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.ProjectCodeStats
import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.dataClass.ProjectRecord
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceStore
import java.util.concurrent.ConcurrentHashMap

class ProjectCodeStatsService(
    private val sourceStore: SourceStore,
    private val indexer: LeanSourceIndexer,
) {
    private data class LeanBlobMetrics(
        val totalLines: Int,
        val codeLines: Int,
        val declarations: Int,
        val theorems: Int,
        val definitions: Int,
    )

    private val cacheLock = Any()
    private val maxBlobEntries = 2048
    private val leanBlobCache = object : LinkedHashMap<String, LeanBlobMetrics>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LeanBlobMetrics>?): Boolean =
            size > maxBlobEntries
    }
    private val textLineCache = object : LinkedHashMap<String, Int>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean =
            size > maxBlobEntries
    }
    private val projectCache = ConcurrentHashMap<ProjectId, Pair<Long, ProjectCodeStats>>()

    private fun leanMetricsFor(path: String, sha256: String): LeanBlobMetrics {
        synchronized(cacheLock) {
            leanBlobCache[sha256]?.let { return it }
        }
        val text = runCatching { sourceStore.readObjectBytes(sha256).toString(Charsets.UTF_8) }.getOrDefault("")
        val (totalLines, codeLines) = countLeanLines(text)
        val parsed = indexer.indexLeanCached(path, sha256) { text }
        val theorems = parsed.declarations.count { it.kind == "theorem" || it.kind == "lemma" }
        val declarations = parsed.declarations.size
        val metrics = LeanBlobMetrics(
            totalLines = totalLines,
            codeLines = codeLines,
            declarations = declarations,
            theorems = theorems,
            definitions = (declarations - theorems).coerceAtLeast(0),
        )
        synchronized(cacheLock) {
            leanBlobCache[sha256] = metrics
        }
        return metrics
    }

    private fun textLinesFor(sha256: String): Int {
        synchronized(cacheLock) {
            textLineCache[sha256]?.let { return it }
        }
        val text = runCatching { sourceStore.readObjectBytes(sha256).toString(Charsets.UTF_8) }.getOrDefault("")
        val lines = countTextLines(text)
        synchronized(cacheLock) {
            textLineCache[sha256] = lines
        }
        return lines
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
        val specsPfx = LeanImportsGenerator.specsPrefix(moduleRoot)
        val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)

        var leanFiles = 0
        var leanTotalLines = 0
        var leanCodeLines = 0
        var specLines = 0
        var implLines = 0
        var targetLines = 0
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
                    val m = leanMetricsFor(path, entry.sha256)
                    leanTotalLines += m.totalLines
                    leanCodeLines += m.codeLines
                    declarations += m.declarations
                    theorems += m.theorems
                    definitions += m.definitions
                    when {
                        path.startsWith(specsPfx) -> specLines += m.totalLines
                        path.startsWith(implPfx) -> implLines += m.totalLines
                        path.startsWith("src/Targets/") -> targetLines += m.totalLines
                    }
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
            specLines = specLines,
            implLines = implLines,
            targetLines = targetLines,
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
        val files = sourceStore.currentManifestOrNull(project.id) ?: return ProjectCodeStats()
        return computeFromManifest(project.id, project.moduleRoot, project.headRevisionSeq, files)
    }

    companion object {
        @JvmStatic
        fun countTextLines(source: String): Int {
            if (source.isEmpty()) return 0
            var count = 0
            for (ch in source) {
                if (ch == '\n') count++
            }
            if (!source.endsWith('\n')) count++
            return count
        }

        /**
         * Single-pass Lean 4 line counter returning `(totalLines, codeLines)`.
         * `codeLines` excludes blank lines and pure `--` / nested `/- ... -/` comment lines,
         * while respecting string literals `"..."` and raw strings `r#"..."#`.
         */
        @JvmStatic
        fun countLeanLines(source: String): Pair<Int, Int> {
            if (source.isEmpty()) return 0 to 0
            var totalLines = 0
            var codeLines = 0
            var lineHasCode = false
            var blockDepth = 0
            var inLineComment = false
            var inString = false
            var inRawString = false
            var rawStringHashes = 0
            var i = 0
            val n = source.length

            while (i < n) {
                val c = source[i]
                val next = if (i + 1 < n) source[i + 1] else '\u0000'
                when {
                    inLineComment -> {
                        if (c == '\n') {
                            inLineComment = false
                            totalLines++
                            if (lineHasCode) codeLines++
                            lineHasCode = false
                        }
                        i++
                    }
                    blockDepth > 0 -> {
                        when {
                            c == '/' && next == '-' -> {
                                blockDepth++
                                i += 2
                            }
                            c == '-' && next == '/' -> {
                                blockDepth--
                                i += 2
                            }
                            c == '\n' -> {
                                totalLines++
                                if (lineHasCode) codeLines++
                                lineHasCode = false
                                i++
                            }
                            else -> i++
                        }
                    }
                    inRawString -> {
                        if (c == '\n') {
                            totalLines++
                            if (lineHasCode) codeLines++
                            lineHasCode = false
                            i++
                        } else if (c == '"') {
                            var matches = i + rawStringHashes < n
                            if (matches) {
                                for (h in 1..rawStringHashes) {
                                    if (source[i + h] != '#') {
                                        matches = false
                                        break
                                    }
                                }
                            }
                            lineHasCode = true
                            if (matches) {
                                inRawString = false
                                i += 1 + rawStringHashes
                            } else {
                                i++
                            }
                        } else {
                            if (!c.isWhitespace()) lineHasCode = true
                            i++
                        }
                    }
                    inString -> {
                        when {
                            c == '\\' && i + 1 < n -> {
                                if (next == '\n') {
                                    totalLines++
                                    if (lineHasCode) codeLines++
                                    lineHasCode = false
                                } else {
                                    lineHasCode = true
                                }
                                i += 2
                            }
                            c == '"' -> {
                                inString = false
                                lineHasCode = true
                                i++
                            }
                            c == '\n' -> {
                                totalLines++
                                if (lineHasCode) codeLines++
                                lineHasCode = false
                                i++
                            }
                            else -> {
                                if (!c.isWhitespace()) lineHasCode = true
                                i++
                            }
                        }
                    }
                    c == '-' && next == '-' -> {
                        inLineComment = true
                        i += 2
                    }
                    c == '/' && next == '-' -> {
                        blockDepth = 1
                        i += 2
                    }
                    c == 'r' && (i == 0 || !(source[i - 1].isLetterOrDigit() || source[i - 1] == '_' || source[i - 1] == '\'')) && run {
                        var k = i + 1
                        while (k < n && source[k] == '#') k++
                        k < n && source[k] == '"'
                    } -> {
                        var k = i + 1
                        while (k < n && source[k] == '#') k++
                        rawStringHashes = k - (i + 1)
                        inRawString = true
                        lineHasCode = true
                        i = k + 1
                    }
                    c == '"' -> {
                        inString = true
                        lineHasCode = true
                        i++
                    }
                    c == '\n' -> {
                        totalLines++
                        if (lineHasCode) codeLines++
                        lineHasCode = false
                        i++
                    }
                    else -> {
                        if (!c.isWhitespace()) lineHasCode = true
                        i++
                    }
                }
            }
            if (!source.endsWith('\n')) {
                totalLines++
                if (lineHasCode) codeLines++
            }
            return totalLines to codeLines
        }
    }
}
