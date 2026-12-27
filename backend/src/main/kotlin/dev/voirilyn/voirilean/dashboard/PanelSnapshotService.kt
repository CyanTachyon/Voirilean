package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.LruCache
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class RevisionEvent(
    val projectId: String?,
    val revision: String?,
    val eventType: String = "project_changed",
    val rawJson: String? = null,
)

class PanelSnapshotService(
    private val projects: Projects,
    private val projectDependencyRequests: ProjectDependencyRequests,
    private val cards: Cards,
    private val cardSplits: CardSplits,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val indexer: LeanSourceIndexer,
    private val codeStatsService: ProjectCodeStatsService,
) {
    private val revisionSeq = AtomicLong(0)
    private val _revisions = MutableSharedFlow<RevisionEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val revisionUpdates: SharedFlow<RevisionEvent> = _revisions.asSharedFlow()

    private data class CachedSnapshot(
        val stateVersion: Long,
        val workerReadinessKey: String,
        val snapshot: Snapshot,
    )

    private class VersionedSnapshotCache(maxEntries: Int) {
        private val cache = LruCache<ProjectId, CachedSnapshot>(maxEntries = maxEntries, initialCapacity = maxEntries + 8)
        private val fillLocks = ConcurrentHashMap<ProjectId, Mutex>()

        fun store(projectId: ProjectId, workerReadinessKey: String, snapshot: Snapshot) {
            cache.withLock { m ->
                val prev = m[projectId]
                if (prev == null || snapshot.stateVersion >= prev.stateVersion) {
                    m[projectId] = CachedSnapshot(snapshot.stateVersion, workerReadinessKey, snapshot)
                }
            }
        }

        private fun lookup(project: ProjectRecord, workerReadinessKey: String): Snapshot? =
            cache[project.id]
                ?.takeIf { it.stateVersion == project.stateVersion && it.workerReadinessKey == workerReadinessKey }
                ?.snapshot

        suspend fun getOrFill(
            project: ProjectRecord,
            workerReadinessKey: String,
            onBuilt: ((Snapshot) -> Unit)? = null,
            build: suspend () -> Snapshot,
        ): Snapshot {
            lookup(project, workerReadinessKey)?.let { return it }
            val lock = fillLocks.computeIfAbsent(project.id) { Mutex() }
            return lock.withLock {
                lookup(project, workerReadinessKey)?.let { return@withLock it }
                val built = build()
                store(project.id, workerReadinessKey, built)
                onBuilt?.invoke(built)
                built
            }
        }
    }

    // Lightweight card-graph LRU cache (omitModules = true) & full snapshot LRU cache (with indexed Lean modules)
    private val cardGraphCache = VersionedSnapshotCache(maxEntries = 24)
    private val fullSnapshotCache = VersionedSnapshotCache(maxEntries = 16)

    fun currentRevisionSeq(): String = revisionSeq.get().toString()

    private fun emitEvent(eventType: String, projectId: ProjectId? = null) {
        _revisions.tryEmit(RevisionEvent(projectId?.value, revisionSeq.incrementAndGet().toString(), eventType))
    }

    fun notifyChanged(projectId: ProjectId? = null) = emitEvent("project_changed", projectId)
    fun notifyJobsChanged() = emitEvent("jobs_changed")
    fun notifyWorkersChanged() = emitEvent("workers_changed")

    fun notifyJobProgress(event: JobProgressSseEvent) {
        _revisions.tryEmit(
            RevisionEvent(null, null, "job_progress", dataJson.encodeToString(event))
        )
    }

    fun notifyAgentRunsChanged() = emitEvent("agent_runs_changed")

    fun notifyAgentRunStep(event: AgentRunStepSseEvent) {
        _revisions.tryEmit(RevisionEvent(null, null, "agent_run_step", dataJson.encodeToString(event)))
    }

    data class SnapshotContext(
        val project: ProjectRecord?,
        val workerReadinessKey: String,
        val readyWorkerCount: Int,
        val preparingWorkerCount: Int,
        val etag: String,
    )

    private fun workerReadiness(runtimeEnvHash: String): Triple<String, Int, Int> {
        val liveNodes = workerRegistry.listOnlineEnabledWorkers()
        val ready = liveNodes.count { runtimeEnvHash in it.readyEnvs }
        val prep = liveNodes.count { runtimeEnvHash in it.preparingEnvs }
        val key = if (ready > 0) "r1" else "r0p$prep"
        return Triple(key, ready, prep)
    }

    fun formatEtag(
        projectId: String?,
        stateVersion: Long,
        workerReadinessKey: String,
        omitModules: Boolean = false,
    ): String {
        val prefix = if (omitModules) "g-" else "full-"
        return if (projectId.isNullOrEmpty()) "\"${prefix}empty\""
        else "\"$prefix$projectId-v$stateVersion-$workerReadinessKey\""
    }

    /**
     * Resolves the project and live worker readiness ONCE so ETag computation and snapshot building
     * share a single consistent view (zero duplicate DB queries or ETag/body races).
     */
    suspend fun resolveSnapshotContext(
        projectIdParam: String?,
        omitModules: Boolean = false,
    ): SnapshotContext {
        val project = resolveProject(projectIdParam)
        if (project == null || project.headRevisionSeq <= 0L) {
            return SnapshotContext(null, "empty", 0, 0, formatEtag(null, 0L, "empty", omitModules))
        }
        val (wKey, ready, prep) = workerReadiness(project.runtimeEnvHash)
        return SnapshotContext(project, wKey, ready, prep, formatEtag(project.id.value, project.stateVersion, wKey, omitModules))
    }

    suspend fun resolveProject(requestedProjectId: String?): ProjectRecord? =
        projects.resolve(requestedProjectId, allowDefaultFallback = true)

    suspend fun getSnapshot(
        ctx: SnapshotContext,
        omitModules: Boolean = false,
    ): Snapshot {
        val project = ctx.project ?: return emptySnapshot()
        if (omitModules) {
            return cardGraphCache.getOrFill(project, ctx.workerReadinessKey) {
                buildSnapshot(project, ctx.readyWorkerCount, ctx.preparingWorkerCount, includeModules = false)
            }
        }
        return fullSnapshotCache.getOrFill(
            project = project,
            workerReadinessKey = ctx.workerReadinessKey,
            onBuilt = { built ->
                cardGraphCache.store(project.id, ctx.workerReadinessKey, built.copy(modules = emptyList()))
            },
        ) {
            buildSnapshot(project, ctx.readyWorkerCount, ctx.preparingWorkerCount, includeModules = true)
        }
    }

    private fun emptySnapshot(): Snapshot = Snapshot(
        stateVersion = 0L,
        project = SnapshotProject(id = "", title = "No Project Created"),
        nodes = emptyList(),
        edges = emptyList(),
        modules = emptyList(),
        warnings = listOf("当前平台尚无项目，请先创建项目"),
    )

    suspend fun getModuleDetail(projectIdParam: String?, moduleId: String): LeanModule? {
        val project = resolveProject(projectIdParam) ?: return null
        val files = sourceStore.currentManifestOrNull(project.id) ?: return null
        val (path, entry) = files.entries.firstOrNull { (path, _) ->
            path.endsWith(".lean") && path.removeSuffix(".lean").replace('/', '.') == moduleId
        } ?: return null
        return indexer.indexLeanCached(path, entry.sha256) {
            sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
        }
    }

    suspend fun searchModules(projectIdParam: String?, rawQuery: String): ModuleSearchResponse {
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return ModuleSearchResponse(ids = emptyList())
        val project = resolveProject(projectIdParam)
        val files = project?.let { sourceStore.currentManifestOrNull(it.id) }
            ?: return ModuleSearchResponse(ids = emptyList())
        val ids = files.entries.mapNotNull { (path, entry) ->
            if (!path.endsWith(".lean")) return@mapNotNull null
            val parsed = indexer.indexCompactCached(path, entry.sha256) {
                sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
            }
            val matched = parsed.declarations.any { d ->
                (d.name + " " + d.signature).lowercase().contains(q)
            }
            if (matched) parsed.id else null
        }
        return ModuleSearchResponse(ids = ids)
    }

    private data class GraphParts(
        val nodes: List<ProgressNode>,
        val edges: List<SnapshotEdge>,
        val warnings: List<String>,
    )

    private fun buildGraphParts(
        graphRows: List<CardGraphRow>,
        allSplits: List<CardSplitRecord>,
        readyWorkers: Int,
        preparingWorkers: Int,
        leanToolchain: String,
        pendingDepRequestCount: Int = 0,
    ): GraphParts {
        val splitById = allSplits.associateBy { it.id }
        val cardById = graphRows.associateBy { it.id }

        val nodes = graphRows.map { row ->
            val split = row.createdBySplitId?.let { splitById[it] }
            ProgressNode(
                id = row.code,
                title = row.title,
                cardKind = row.kind,
                status = row.status.name.lowercase(),
                priority = row.priority,
                splitDepth = row.splitDepth,
                parentCardCode = split?.parentCardId?.let { cardById[it]?.code },
                splitRolledBack = split?.status == SplitStatus.ROLLED_BACK,
            )
        }

        val cardCodes = graphRows.mapTo(HashSet(graphRows.size * 2)) { it.code }
        val edges = ArrayList<SnapshotEdge>(graphRows.size)
        for (row in graphRows) {
            for (srcCode in row.dependsOn) {
                if (srcCode in cardCodes) {
                    edges.add(SnapshotEdge(source = srcCode, target = row.code))
                }
            }
        }

        val warnings = mutableListOf<String>()
        if (readyWorkers == 0) {
            if (preparingWorkers > 0) {
                warnings.add("有 $preparingWorkers 个 Worker 正在下载/编译项目工具链 ($leanToolchain)")
            } else {
                warnings.add("当前无匹配项目工具链 ($leanToolchain) 的在线 Worker")
            }
        }
        var hasPendingApproval = false
        var hasNeedsHumanReview = false
        for (row in graphRows) {
            if (row.status.isVoided()) continue
            if (row.status == CardStatus.PENDING_APPROVAL) hasPendingApproval = true
            if (row.status == CardStatus.NEEDS_HUMAN_REVIEW) hasNeedsHumanReview = true
        }
        if (hasPendingApproval) {
            warnings.add("TERMINAL 卡片正在等待管理员人工审批 (PENDING_APPROVAL)")
        }
        if (hasNeedsHumanReview) {
            warnings.add("存在需要人工介入复核的卡片 (NEEDS_HUMAN_REVIEW)")
        }
        if (pendingDepRequestCount > 0) {
            warnings.add("有 $pendingDepRequestCount 条 Agent 项目依赖变更申请待管理员审批")
        }

        return GraphParts(nodes = nodes, edges = edges, warnings = warnings)
    }

    private suspend fun buildSnapshot(
        project: ProjectRecord,
        readyWorkers: Int,
        preparingWorkers: Int,
        includeModules: Boolean,
    ): Snapshot {
        data class ReadSet(
            val freshProject: ProjectRecord,
            val graphRows: List<CardGraphRow>,
            val allSplits: List<CardSplitRecord>,
            val headFiles: Map<String, FileEntry>?,
            val pendingDepRequestCount: Int,
        )
        val readSet = SqlDatabase.txRepeatableReadOnly {
            val freshProject = projects.findById(project.id) ?: project
            val graphRows = cards.listGraphNodesByProject(project.id)
            val allSplits = cardSplits.listByProject(project.id)
            val headFiles = if (includeModules) sourceStore.currentManifest(project.id) else null
            val pendingDepRequestCount = projectDependencyRequests.countPendingByProject(project.id)[project.id] ?: 0
            ReadSet(freshProject, graphRows, allSplits, headFiles, pendingDepRequestCount)
        }
        val (freshProject, graphRows, allSplits, headFiles, pendingDepRequestCount) = readSet
        val parts = buildGraphParts(
            graphRows,
            allSplits,
            readyWorkers,
            preparingWorkers,
            freshProject.leanToolchain,
            pendingDepRequestCount,
        )

        val modulesList: List<LeanModule>
        val codeStats: ProjectCodeStats
        if (includeModules && headFiles != null) {
            val cardKindByCode = graphRows.associate { it.code to it.kind }
            val exactOwners = hashMapOf<String, MutableList<String>>()
            val dirPrefixOwners = mutableListOf<Pair<String, String>>()
            for (c in graphRows) {
                for (rawOwn in c.ownedPaths) {
                    val normO = rawOwn.trimEnd('/')
                    if (normO.endsWith(".lean")) {
                        exactOwners.getOrPut(normO) { mutableListOf() }.add(c.code)
                    } else if (normO.isNotEmpty()) {
                        dirPrefixOwners.add("$normO/" to c.code)
                    }
                }
            }

            modulesList = mutableListOf()
            for ((path, entry) in headFiles) {
                if (!path.endsWith(".lean")) continue
                val parsed = indexer.indexCompactCached(path, entry.sha256) {
                    sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
                }
                val owners = linkedSetOf<String>()
                exactOwners[path]?.let { owners.addAll(it) }
                for ((prefix, code) in dirPrefixOwners) {
                    if (path.startsWith(prefix)) owners.add(code)
                }
                val notePaths = owners.mapNotNull { code ->
                    if (cardKindByCode[code] == CardKind.GENESIS) null
                    else "notes/$code.tex".takeIf { headFiles.containsKey(it) }
                }.distinct()
                modulesList.add(
                    LeanModule(
                        id = parsed.id,
                        path = parsed.path,
                        imports = parsed.imports,
                        declarations = emptyList(),
                        taskIds = owners.toList(),
                        notePaths = notePaths,
                        blobHash = parsed.blobHash,
                        declarationCount = parsed.declarations.size,
                        declarationIndex = parsed.declarations.map { DeclarationIndexEntry(it.name, it.line) },
                    )
                )
            }
            codeStats = codeStatsService.computeFromManifest(
                freshProject.id,
                freshProject.moduleRoot,
                freshProject.headRevisionSeq,
                headFiles,
            )
        } else {
            modulesList = emptyList()
            codeStats = codeStatsService.getProjectStats(freshProject)
        }

        return Snapshot(
            stateVersion = freshProject.stateVersion,
            project = SnapshotProject(
                id = freshProject.id.value,
                title = freshProject.title,
                pendingDependencyRequests = pendingDepRequestCount,
            ),
            nodes = parts.nodes,
            edges = parts.edges,
            modules = modulesList,
            warnings = parts.warnings,
            codeStats = codeStats,
        )
    }
}
