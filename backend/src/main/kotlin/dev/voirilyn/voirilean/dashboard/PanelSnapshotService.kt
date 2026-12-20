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
    private val cardFeedbacks: CardFeedbacks,
    private val sessions: Sessions,
    private val users: Users,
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

    // Bounded in-memory LRU cache keyed by (projectId, stateVersion, workerReadinessKey)
    private val snapshotCache: MutableMap<String, Snapshot> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Snapshot>(24, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Snapshot>?): Boolean = size > 16
        }
    )
    private val snapshotFillLocks = ConcurrentHashMap<ProjectId, Mutex>()
    private val latestCachedVersionByProject = ConcurrentHashMap<ProjectId, Long>()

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
        includePrivateUserInfo: Boolean,
        omitModules: Boolean = false,
    ): String {
        val vis = if (includePrivateUserInfo) "auth" else "pub"
        val modPrefix = if (omitModules) "nm-" else ""
        if (projectId.isNullOrEmpty()) return "\"$modPrefix${if (overview) "ov-" else ""}$vis-empty\""
        return "\"$modPrefix${if (overview) "ov-" else ""}$vis-$projectId-v$stateVersion-$workerReadinessKey\""
    }

    /**
     * Resolves the project and live worker readiness ONCE so ETag computation and snapshot building
     * share a single consistent view (zero duplicate DB queries or ETag/body races).
     */
    suspend fun resolveSnapshotContext(
        projectIdParam: String?,
        overview: Boolean,
        includePrivateUserInfo: Boolean = false,
        omitModules: Boolean = false,
    ): SnapshotContext {
        val project = resolveProject(projectIdParam)
        if (project == null || project.headRevisionSeq <= 0L) {
            val emptyTag = formatEtag(null, 0L, "empty", overview, includePrivateUserInfo, omitModules)
            return SnapshotContext(null, "empty", 0, 0, emptyTag)
        }
        val (wKey, ready, prep) = workerReadiness(project.runtimeEnvHash)
        val tag = formatEtag(project.id.value, project.stateVersion, wKey, overview, includePrivateUserInfo, omitModules)
        return SnapshotContext(project, wKey, ready, prep, tag)
    }

    /** Lightweight card list for AdminPanel (skips Lean module indexing, sessions, and graph layout data). */
    suspend fun listProjectCards(projectId: ProjectId): List<ProjectCardItem> {
        return cards.listByProject(projectId).map { c ->
            ProjectCardItem(
                code = c.code,
                title = c.title,
                cardKind = c.kind,
                status = c.status.name.lowercase(),
                description = c.description,
                dependsOn = c.dependsOn,
                ownedPaths = c.ownedPaths,
                targetPath = c.targetPath,
                updatedAt = c.updatedAt.epochSeconds,
            )
        }
    }

    suspend fun resolveProject(requestedProjectId: String?): ProjectRecord? =
        projects.resolve(requestedProjectId, allowDefaultFallback = true)

    suspend fun getSnapshot(
        ctx: SnapshotContext,
        overview: Boolean = false,
        includePrivateUserInfo: Boolean = false,
        omitModules: Boolean = false,
    ): Snapshot {
        val full = buildOrCacheSnapshot(ctx)
        val sanitized = if (includePrivateUserInfo || full.sessions.isEmpty()) {
            full
        } else {
            full.copy(sessions = full.sessions.map { it.copy(email = null) })
        }
        if (omitModules) {
            return sanitized.copy(modules = emptyList(), sessions = emptyList())
        }
        if (!overview) return sanitized
        return sanitized.copy(
            modules = sanitized.modules.map { m -> m.copy(declarations = emptyList()) },
        )
    }

    private suspend fun buildOrCacheSnapshot(ctx: SnapshotContext): Snapshot {
        val project = ctx.project ?: return emptySnapshot()
        if (project.headRevisionSeq <= 0L) return emptySnapshot()
        val cacheKey = "${project.id.value}:${project.stateVersion}:${ctx.workerReadinessKey}"
        snapshotCache[cacheKey]?.let { return it }
        val lock = snapshotFillLocks.computeIfAbsent(project.id) { Mutex() }
        return lock.withLock {
            snapshotCache[cacheKey]?.let { return@withLock it }
            val built = buildSnapshot(project, ctx.readyWorkerCount, ctx.preparingWorkerCount)
            val actualCacheKey = "${project.id.value}:${built.stateVersion}:${ctx.workerReadinessKey}"
            val prefix = "${project.id.value}:"
            synchronized(snapshotCache) {
                val prevVer = latestCachedVersionByProject[project.id] ?: 0L
                if (built.stateVersion >= prevVer) {
                    latestCachedVersionByProject[project.id] = built.stateVersion
                    snapshotCache.keys.removeIf { it.startsWith(prefix) && it != actualCacheKey }
                    snapshotCache[actualCacheKey] = built
                }
            }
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
            sessions = emptyList(),
            warnings = listOf("当前平台尚无项目，请先创建项目"),
        )
    }

    private fun toProgressNode(
        card: CardRecord,
        headFiles: Map<String, FileEntry>,
        ownedModIds: List<String>,
        cardSessions: List<SessionRecord>,
        cardFbs: List<CardFeedbackRecord>,
        fbUsers: Map<UserId, UserRecord>,
        deduplicateInvalidBySameUser: Boolean,
        parentCardCode: String?,
        splitRolledBack: Boolean,
    ): ProgressNode {
        val mappedStatus = card.status.name.lowercase()
        val existingNotes = card.notesPaths.filter { headFiles.containsKey(it) }
        val unresolvedInvalid = cardFbs.filter { it.kind == FeedbackKind.INVALID_STATEMENT && !it.resolvedByRollback }
        val invalidStreak = if (deduplicateInvalidBySameUser) {
            unresolvedInvalid.mapNotNull { it.byUserId }.distinct().size
        } else {
            unresolvedInvalid.size
        }
        val fbViews = cardFbs.map { it.toView(fbUsers) }
        val completedByUser = card.completedByUserId?.let { fbUsers[it] }
        return ProgressNode(
            id = card.code,
            title = card.title,
            cardKind = card.kind,
            status = mappedStatus,
            dependsOn = card.dependsOn,
            notes = existingNotes,
            review = card.reviewSummary,
            description = card.description,
            modules = ownedModIds,
            sessionIds = cardSessions.map { it.id.value },
            priority = card.priority,
            targetPath = card.targetPath,
            splitDepth = card.splitDepth,
            invalidStatementStreak = invalidStreak,
            feedbacks = fbViews,
            parentCardCode = parentCardCode,
            createdBySplitId = card.createdBySplitId?.value,
            splitRolledBack = splitRolledBack,
            completedByUsername = completedByUser?.username,
            completionDurationMs = card.completionDurationMs,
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

    private suspend fun buildSnapshot(project: ProjectRecord, readyWorkers: Int, preparingWorkers: Int): Snapshot {
        data class SnapshotReadSet(
            val freshProject: ProjectRecord,
            val headFiles: Map<String, FileEntry>,
            val allCards: List<CardRecord>,
            val allSplits: List<CardSplitRecord>,
            val activeSessions: List<SessionRecord>,
            val allFeedbacks: List<CardFeedbackRecord>,
            val fbUsers: Map<UserId, UserRecord>,
            val depBriefs: List<ProjectDependencyBrief>,
            val pendingDepRequestCount: Int,
        )
        val readSet = SqlDatabase.txRepeatableReadOnly {
            val freshProject = projects.findById(project.id) ?: project
            val headFiles = sourceStore.currentManifest(project.id)
            val allCards = cards.listByProject(project.id)
            val allSplits = cardSplits.listByProject(project.id)
            val activeSessions = sessions.listActiveByProject(project.id)
            val allFeedbacks = cardFeedbacks.listByProject(project.id)
            val depRows = projectDependencies.listByProject(project.id)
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
                .listByProject(project.id, DependencyRequestStatus.PENDING).size
            val userIds = (
                activeSessions.map { it.userId } +
                    allFeedbacks.mapNotNull { it.byUserId } +
                    allCards.mapNotNull { it.completedByUserId }
                ).distinct()
            val fbUsers = users.findByIds(userIds)
            SnapshotReadSet(
                freshProject,
                headFiles,
                allCards,
                allSplits,
                activeSessions,
                allFeedbacks,
                fbUsers,
                depBriefs,
                pendingDepRequestCount,
            )
        }
        val (freshProject, headFiles, allCards, allSplits, activeSessions, allFeedbacks, fbUsers, depBriefs, pendingDepRequestCount) = readSet
        val fbByCard = allFeedbacks.groupBy { it.cardId.value }
        val activeByCard = activeSessions.groupBy { it.cardId.value }
        val splitById = allSplits.associateBy { it.id }
        val cardById = allCards.associateBy { it.id }

        // Pre-index card ownedPaths into exact-file map and directory-prefix map for O(F + C) module owner lookup
        val exactOwners = hashMapOf<String, MutableList<String>>()
        val dirPrefixOwners = mutableListOf<Pair<String, String>>()
        for (c in allCards) {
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
        val moduleIdsByCardCode = hashMapOf<String, MutableList<String>>()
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
            for (code in owners) {
                moduleIdsByCardCode.getOrPut(code) { mutableListOf() }.add(parsed.id)
            }
            modulesList.add(parsed.copy(taskIds = owners.toList()))
        }

        val nodes = allCards.map { card ->
            val split = card.createdBySplitId?.let { splitById[it] }
            val parentCardCode = split?.parentCardId?.let { cardById[it]?.code }
            val splitRolledBack = split?.status == SplitStatus.ROLLED_BACK
            toProgressNode(
                card = card,
                headFiles = headFiles,
                ownedModIds = moduleIdsByCardCode[card.code].orEmpty(),
                cardSessions = activeByCard[card.id.value].orEmpty(),
                cardFbs = fbByCard[card.id.value].orEmpty(),
                fbUsers = fbUsers,
                deduplicateInvalidBySameUser = freshProject.config.deduplicateInvalidBySameUser,
                parentCardCode = parentCardCode,
                splitRolledBack = splitRolledBack,
            )
        }

        val activeCardCodes = allCards.map { it.code }.toSet()
        val edges = allCards.flatMap { card ->
            card.dependsOn.mapNotNull { srcCode ->
                if (srcCode in activeCardCodes) SnapshotEdge(source = srcCode, target = card.code) else null
            }
        }

        val sessionSummaries = activeSessions.map { s ->
            val u = fbUsers[s.userId]
            val c = cardById[s.cardId]
            SessionSummary(
                id = s.id.value,
                task = c?.code ?: s.cardId.value,
                state = s.state.name.lowercase(),
                username = u?.username,
                displayName = u?.displayName,
                email = u?.email,
                expiresAt = s.expiresAt.toString(),
            )
        }

        val nonVoidCards = allCards.filter { !it.status.isVoided() }
        val warnings = mutableListOf<String>()
        if (readyWorkers == 0) {
            if (preparingWorkers > 0) {
                warnings.add("有 $preparingWorkers 个 Worker 正在下载/编译项目工具链 (${freshProject.leanToolchain})")
            } else {
                warnings.add("当前无匹配项目工具链 (${freshProject.leanToolchain}) 的在线 Worker")
            }
        }
        if (nonVoidCards.any { it.status == CardStatus.PENDING_APPROVAL }) {
            warnings.add("TERMINAL 卡片正在等待管理员人工审批 (PENDING_APPROVAL)")
        }
        if (nonVoidCards.any { it.status == CardStatus.NEEDS_HUMAN_REVIEW }) {
            warnings.add("存在需要人工介入复核的卡片 (NEEDS_HUMAN_REVIEW)")
        }
        if (pendingDepRequestCount > 0) {
            warnings.add("有 $pendingDepRequestCount 条 Agent 项目依赖变更申请待管理员审批")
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
            project = SnapshotProject(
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
            ),
            nodes = nodes,
            edges = edges,
            modules = modulesList,
            sessions = sessionSummaries,
            warnings = warnings,
            codeStats = codeStats,
        )
    }
}
