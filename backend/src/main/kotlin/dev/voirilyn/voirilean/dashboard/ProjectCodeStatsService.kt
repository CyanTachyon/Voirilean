package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.ProjectCodeStats
import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.dataClass.ProjectRecord
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.LruCache
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class ProjectCodeStatsService(
    private val sourceStore: SourceStore,
    private val indexer: LeanSourceIndexer,
    private val customCacheFile: File? = null,
) {
    @Serializable
    private data class PersistedStats(val rev: Long, val stats: ProjectCodeStats)

    private data class LeanBlobMetrics(
        val totalLines: Int,
        val codeLines: Int,
        val declarations: Int,
        val theorems: Int,
        val definitions: Int,
    )

    private val leanBlobCache = LruCache<String, LeanBlobMetrics>(maxEntries = 16_384)
    private val textLineCache = LruCache<String, Int>(maxEntries = 16_384)
    private val projectCache = ConcurrentHashMap<ProjectId, Pair<Long, ProjectCodeStats>>()
    private val computeLocks = ConcurrentHashMap<ProjectId, Mutex>()
    private val persistLock = Any()
    @Volatile private var diskLoaded = false
    private val cacheFile: File get() = customCacheFile ?: File(dataDir, "code-stats.json")

    private fun ensureDiskLoaded() {
        if (diskLoaded) return
        synchronized(persistLock) {
            if (diskLoaded) return
            runCatching {
                val f = cacheFile
                if (f.isFile) dataJson.decodeFromString<Map<String, PersistedStats>>(f.readText()).forEach { (pid, e) ->
                    projectCache.putIfAbsent(ProjectId(pid), e.rev to e.stats)
                }
            }
            diskLoaded = true
        }
    }

    private fun persistCache() = synchronized(persistLock) {
        runCatching {
            val snap = projectCache.entries.associate { (k, v) -> k.value to PersistedStats(v.first, v.second) }
            FileUtils.atomicWriteBytes(cacheFile, dataJson.encodeToString(snap).toByteArray())
        }
    }

    private fun leanMetricsFor(path: String, sha256: String): LeanBlobMetrics =
        leanBlobCache.getOrPut(sha256) {
            val text = runCatching { sourceStore.readObjectBytes(sha256).toString(Charsets.UTF_8) }.getOrDefault("")
            val (totalLines, codeLines) = countLeanLines(text)
            val parsed = indexer.indexLeanCached(path, sha256) { text }
            val theorems = parsed.declarations.count { it.kind == "theorem" || it.kind == "lemma" }
            val declarations = parsed.declarations.size
            LeanBlobMetrics(
                totalLines = totalLines,
                codeLines = codeLines,
                declarations = declarations,
                theorems = theorems,
                definitions = (declarations - theorems).coerceAtLeast(0),
            )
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
        ensureDiskLoaded()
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
                    val m = leanMetricsFor(path, entry.sha256)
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
        persistCache()
        return stats
    }

    suspend fun getProjectStats(project: ProjectRecord): ProjectCodeStats {
        if (project.headRevisionSeq <= 0L) return ProjectCodeStats()
        ensureDiskLoaded()
        projectCache[project.id]?.takeIf { it.first == project.headRevisionSeq }?.second?.let { return it }
        return computeLocks.computeIfAbsent(project.id) { Mutex() }.withLock {
            projectCache[project.id]?.takeIf { it.first == project.headRevisionSeq }?.second?.let { return@withLock it }
            val files = sourceStore.currentManifestOrNull(project.id) ?: return@withLock ProjectCodeStats()
            computeFromManifest(project.id, project.moduleRoot, project.headRevisionSeq, files)
        }
    }

    companion object {
        /**
         * Lean 4 line counter returning `(totalLines, codeLines)`.
         * `codeLines` excludes blank lines and pure `--` / nested `/- ... -/` comment lines,
         * while respecting string literals `"..."` and raw strings `r#"..."#`.
         */
        fun countLeanLines(source: String): Pair<Int, Int> {
            if (source.isEmpty()) return 0 to 0
            val stripped = SourceChecks.stripLeanCommentsAndStrings(source, preserveStringPlaceholders = true)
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
    }
}
