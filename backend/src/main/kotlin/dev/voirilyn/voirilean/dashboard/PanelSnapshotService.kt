package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.source.SourceStore
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class RevisionEvent(
    val projectId: String?,
    val revision: String,
    val eventType: String = "project_changed",
)

class PanelSnapshotService(
    private val projects: Projects,
    private val projectDependencies: ProjectDependencies,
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
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val revisionUpdates: SharedFlow<RevisionEvent> = _revisions.asSharedFlow()

    // Lightweight card-graph LRU cache (omitModules = true): keyed by (projectId, stateVersion, workerReadinessKey)
    private val cardGraphCache: MutableMap<String, Snapshot> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Snapshot>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Snapshot>?): Boolean = size > 24
        }
    )
    private val cardGraphFillLocks = ConcurrentHashMap<ProjectId, Mutex>()
    private val latestCachedGraphVersion = ConcurrentHashMap<ProjectId, Long>()

    // Full snapshot LRU cache (with indexed Lean modules): keyed by (projectId, stateVersion, workerReadinessKey)
    private val fullSnapshotCache: MutableMap<String, Snapshot> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Snapshot>(24, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Snapshot>?): Boolean = size > 16
        }
    )
    private val fullSnapshotFillLocks = ConcurrentHashMap<ProjectId, Mutex>()
    private val latestCachedFullVersion = ConcurrentHashMap<ProjectId, Long>()

    fun currentRevisionSeq(): String = revisionSeq.get().toString()

    fun notifyChanged(projectId: ProjectId? = null) {
        val rev = revisionSeq.incrementAndGet().toString()
        _revisions.tryEmit(RevisionEvent(projectId = projectId?.value, revision = rev, eventType = "project_changed"))
    }

    fun notifyJobsChanged() {
        val rev = revisionSeq.incrementAndGet().toString()
        _revisions.tryEmit(RevisionEvent(projectId = null, revision = rev, eventType = "jobs_changed"))
    }

    fun notifyWorkersChanged() {
        val rev = revisionSeq.incrementAndGet().toString()
        _revisions.tryEmit(RevisionEvent(projectId = null, revision = rev, eventType = "workers_changed"))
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
        overview: Boolean,
        omitModules: Boolean = false,
    ): String {
        if (omitModules) {
            if (projectId.isNullOrEmpty()) return "\"g-empty\""
            return "\"g-$projectId-v$stateVersion-$workerReadinessKey\""
        }
        val prefix = if (overview) "ov-" else "full-"
        if (projectId.isNullOrEmpty()) return "\"${prefix}empty\""
        return "\"$prefix$projectId-v$stateVersion-$workerReadinessKey\""
    }

    /**
     * Resolves the project and live worker readiness ONCE so ETag computation and snapshot building
     * share a single consistent view (zero duplicate DB queries or ETag/body races).
     */
    suspend fun resolveSnapshotContext(
        projectIdParam: String?,
        overview: Boolean,
        omitModules: Boolean = false,
    ): SnapshotContext {
        val project = resolveProject(projectIdParam)
        if (project == null || project.headRevisionSeq <= 0L) {
            val emptyTag = formatEtag(null, 0L, "empty", overview, omitModules)
            return SnapshotContext(null, "empty", 0, 0, emptyTag)
        }
        val (wKey, ready, prep) = workerReadiness(project.runtimeEnvHash)
        val tag = formatEtag(project.id.value, project.stateVersion, wKey, overview, omitModules)
        return SnapshotContext(project, wKey, ready, prep, tag)
    }

    /** Lightweight card list for AdminPanel and MissionControl ready-cards view (skips descriptions and Lean indexing). */
    suspend fun listProjectCards(projectId: ProjectId, statusFilter: CardStatus? = null): List<ProjectCardItem> =
        cards.listProjectCardItems(projectId, statusFilter)

    suspend fun resolveProject(requestedProjectId: String?): ProjectRecord? =
        projects.resolve(requestedProjectId, allowDefaultFallback = true)

    suspend fun getSnapshot(
        ctx: SnapshotContext,
        overview: Boolean = false,
        omitModules: Boolean = false,
    ): Snapshot {
        if (omitModules) {
            return buildOrCacheCardGraph(ctx)
        }
        val full = buildOrCacheFullSnapshot(ctx)
        if (!overview) return full
        return full.copy(
            modules = full.modules.map { m -> m.copy(declarations = emptyList()) },
        )
    }

    private fun storeInCache(
        cache: MutableMap<String, Snapshot>,
        latestMap: ConcurrentHashMap<ProjectId, Long>,
        projectId: ProjectId,
        workerReadinessKey: String,
        snapshot: Snapshot,
    ) {
        val actualKey = "${projectId.value}:${snapshot.stateVersion}:$workerReadinessKey"
        val prefix = "${projectId.value}:"
        synchronized(cache) {
            val prevVer = latestMap[projectId] ?: 0L
            if (snapshot.stateVersion >= prevVer) {
                latestMap[projectId] = snapshot.stateVersion
                cache.keys.removeIf { it.startsWith(prefix) && it != actualKey }
                cache[actualKey] = snapshot
            }
        }
    }

    private suspend fun buildOrCacheCardGraph(ctx: SnapshotContext): Snapshot {
        val project = ctx.project ?: return emptySnapshot()
        if (project.headRevisionSeq <= 0L) return emptySnapshot()
        val cacheKey = "${project.id.value}:${project.stateVersion}:${ctx.workerReadinessKey}"
        cardGraphCache[cacheKey]?.let { return it }
        val lock = cardGraphFillLocks.computeIfAbsent(project.id) { Mutex() }
        return lock.withLock {
            cardGraphCache[cacheKey]?.let { return@withLock it }
            val built = buildCardGraphSnapshot(project, ctx.readyWorkerCount, ctx.preparingWorkerCount)
            storeInCache(cardGraphCache, latestCachedGraphVersion, project.id, ctx.workerReadinessKey, built)
            built
        }
    }

    private suspend fun buildOrCacheFullSnapshot(ctx: SnapshotContext): Snapshot {
        val project = ctx.project ?: return emptySnapshot()
        if (project.headRevisionSeq <= 0L) return emptySnapshot()
        val cacheKey = "${project.id.value}:${project.stateVersion}:${ctx.workerReadinessKey}"
        fullSnapshotCache[cacheKey]?.let { return it }
        val lock = fullSnapshotFillLocks.computeIfAbsent(project.id) { Mutex() }
        return lock.withLock {
            fullSnapshotCache[cacheKey]?.let { return@withLock it }
            val built = buildFullSnapshot(project, ctx.readyWorkerCount, ctx.preparingWorkerCount)
            storeInCache(fullSnapshotCache, latestCachedFullVersion, project.id, ctx.workerReadinessKey, built)
            storeInCache(
                cardGraphCache,
                latestCachedGraphVersion,
                project.id,
                ctx.workerReadinessKey,
                built.copy(modules = emptyList()),
            )
            built
        }
    }

    private fun emptySnapshot(): Snapshot {
        val now = Clock.System.now().toString()
        return Snapshot(
            stateVersion = 0L,
            generatedAt = now,
            project = SnapshotProject(
                id = "",
                slug = "",
                title = "No Project Created",
                goal = "管理员或授权用户创建项目后即可开始形式化推进。",
                status = ProjectStatus.ACTIVE,
                leanToolchain = "lean4",
                headRevisionSeq = 0L,
            ),
            nodes = emptyList(),
            edges = emptyList(),
            modules = emptyList(),
            warnings = listOf("当前平台尚无项目，请先创建项目"),
        )
    }

    suspend fun getModuleDetail(projectIdParam: String?, moduleId: String): LeanModule? {
        val project = resolveProject(projectIdParam) ?: return null
        val files = sourceStore.currentManifestOrNull(project.id) ?: return null
        val match = files.entries.firstOrNull { (path, _) ->
            path.endsWith(".lean") && path.removeSuffix(".lean").replace('/', '.') == moduleId
        } ?: return null
        val (path, entry) = match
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
            val parsed = indexer.indexLeanCached(path, entry.sha256) {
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
            val parentCardCode = split?.parentCardId?.let { cardById[it]?.code }
            val splitRolledBack = split?.status == SplitStatus.ROLLED_BACK
            ProgressNode(
                id = row.code,
                title = row.title,
                cardKind = row.kind,
                status = row.status.name.lowercase(),
                priority = row.priority,
                splitDepth = row.splitDepth,
                parentCardCode = parentCardCode,
                splitRolledBack = splitRolledBack,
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

    private fun toSnapshotProject(
        freshProject: ProjectRecord,
        depBriefs: List<ProjectDependencyBrief>,
        pendingDepRequestCount: Int,
    ): SnapshotProject = SnapshotProject(
        id = freshProject.id.value,
        slug = freshProject.slug,
        moduleRoot = freshProject.moduleRoot,
        title = freshProject.title,
        goal = freshProject.goal,
        status = freshProject.status,
        leanToolchain = freshProject.leanToolchain,
        headRevisionSeq = freshProject.headRevisionSeq,
        dependencyCount = depBriefs.size,
        pendingDependencyRequests = pendingDepRequestCount,
        dependencies = depBriefs,
    )

    private suspend fun loadProjectDepsInTx(projectId: ProjectId): Pair<List<ProjectDependencyBrief>, Int> {
        val depRows = projectDependencies.listByProject(projectId)
        val depProjMap = projects.findByIds(depRows.map { it.dependsOnProjectId })
        val depBriefs = depRows.map { r ->
            ProjectDependencyBrief(
                dependsOnProjectId = r.dependsOnProjectId,
                dependsOnModuleRoot = depProjMap[r.dependsOnProjectId]?.moduleRoot
                    ?: dev.voirilyn.voirilean.source.LeanImportsGenerator.defaultModuleRootFromSlug(r.dependsOnProjectId.value),
                pinnedLeanRevisionSeq = r.pinnedLeanRevisionSeq,
            )
        }
        val pendingDepRequestCount = projectDependencyRequests
            .listByProject(projectId, DependencyRequestStatus.PENDING).size
        return depBriefs to pendingDepRequestCount
    }

    private suspend fun buildCardGraphSnapshot(
        project: ProjectRecord,
        readyWorkers: Int,
        preparingWorkers: Int,
    ): Snapshot {
        data class GraphReadSet(
            val freshProject: ProjectRecord,
            val graphRows: List<CardGraphRow>,
            val allSplits: List<CardSplitRecord>,
            val depBriefs: List<ProjectDependencyBrief>,
            val pendingDepRequestCount: Int,
        )
        val readSet = SqlDatabase.txRepeatableReadOnly {
            val freshProject = projects.findById(project.id) ?: project
            val graphRows = cards.listGraphNodesByProject(project.id)
            val allSplits = cardSplits.listByProject(project.id)
            val (depBriefs, pendingDepRequestCount) = loadProjectDepsInTx(project.id)
            GraphReadSet(freshProject, graphRows, allSplits, depBriefs, pendingDepRequestCount)
        }
        val (freshProject, graphRows, allSplits, depBriefs, pendingDepRequestCount) = readSet
        val parts = buildGraphParts(
            graphRows,
            allSplits,
            readyWorkers,
            preparingWorkers,
            freshProject.leanToolchain,
            pendingDepRequestCount,
        )
        val codeStats = codeStatsService.getProjectStats(freshProject)

        return Snapshot(
            stateVersion = freshProject.stateVersion,
            generatedAt = Clock.System.now().toString(),
            project = toSnapshotProject(freshProject, depBriefs, pendingDepRequestCount),
            nodes = parts.nodes,
            edges = parts.edges,
            modules = emptyList(),
            warnings = parts.warnings,
            codeStats = codeStats,
        )
    }

    private suspend fun buildFullSnapshot(
        project: ProjectRecord,
        readyWorkers: Int,
        preparingWorkers: Int,
    ): Snapshot {
        data class FullReadSet(
            val freshProject: ProjectRecord,
            val graphRows: List<CardGraphRow>,
            val allSplits: List<CardSplitRecord>,
            val ownedRows: List<CardOwnedPathsRow>,
            val headFiles: Map<String, FileEntry>,
            val depBriefs: List<ProjectDependencyBrief>,
            val pendingDepRequestCount: Int,
        )
        val readSet = SqlDatabase.txRepeatableReadOnly {
            val freshProject = projects.findById(project.id) ?: project
            val graphRows = cards.listGraphNodesByProject(project.id)
            val allSplits = cardSplits.listByProject(project.id)
            val ownedRows = cards.listOwnedPathsByProject(project.id)
            val headFiles = sourceStore.currentManifest(project.id)
            val (depBriefs, pendingDepRequestCount) = loadProjectDepsInTx(project.id)
            FullReadSet(freshProject, graphRows, allSplits, ownedRows, headFiles, depBriefs, pendingDepRequestCount)
        }
        val (freshProject, graphRows, allSplits, ownedRows, headFiles, depBriefs, pendingDepRequestCount) = readSet
        val parts = buildGraphParts(
            graphRows,
            allSplits,
            readyWorkers,
            preparingWorkers,
            freshProject.leanToolchain,
            pendingDepRequestCount,
        )

        val cardKindByCode = ownedRows.associate { it.code to it.kind }
        val exactOwners = hashMapOf<String, MutableList<String>>()
        val dirPrefixOwners = mutableListOf<Pair<String, String>>()
        for (c in ownedRows) {
            for (rawOwn in c.ownedPaths) {
                val normO = rawOwn.trimEnd('/')
                if (normO.endsWith(".lean")) {
                    exactOwners.getOrPut(normO) { mutableListOf() }.add(c.code)
                } else if (normO.isNotEmpty()) {
                    dirPrefixOwners.add("$normO/" to c.code)
                }
            }
        }

        val modulesList = mutableListOf<LeanModule>()
        for ((path, entry) in headFiles) {
            if (!path.endsWith(".lean")) continue
            val parsed = indexer.indexLeanCached(path, entry.sha256) {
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
            modulesList.add(parsed.copy(taskIds = owners.toList(), notePaths = notePaths))
        }

        val codeStats = codeStatsService.computeFromManifest(
            freshProject.id,
            freshProject.moduleRoot,
            freshProject.headRevisionSeq,
            headFiles,
        )

        return Snapshot(
            stateVersion = freshProject.stateVersion,
            generatedAt = Clock.System.now().toString(),
            project = toSnapshotProject(freshProject, depBriefs, pendingDepRequestCount),
            nodes = parts.nodes,
            edges = parts.edges,
            modules = modulesList,
            warnings = parts.warnings,
            codeStats = codeStats,
        )
    }
}
