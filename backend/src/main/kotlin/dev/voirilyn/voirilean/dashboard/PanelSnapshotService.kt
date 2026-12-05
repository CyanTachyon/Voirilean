package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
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
    private val cards: Cards,
    private val cardFeedbacks: CardFeedbacks,
    private val sessions: Sessions,
    private val users: Users,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val indexer: LeanSourceIndexer,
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

    private fun workerReadinessKey(runtimeEnvHash: String): String {
        val nowSec = Clock.System.now().epochSeconds
        val liveNodes = workerRegistry.listLive().filter {
            it.enabled && (nowSec - it.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds
        }
        val ready = liveNodes.count { runtimeEnvHash in it.readyEnvs }
        val prep = liveNodes.count { runtimeEnvHash in it.preparingEnvs }
        return if (ready > 0) "r1" else "r0p$prep"
    }

    /**
     * Computes a cheap ETag directly from `projects.state_version` and live worker readiness
     * WITHOUT loading cards, revisions, or Lean modules — enabling instant 304 Not Modified!
     */
    suspend fun computeSnapshotEtag(
        projectIdParam: String?,
        overview: Boolean,
        includePrivateUserInfo: Boolean = false,
    ): Pair<ProjectRecord?, String> {
        val project = resolveProject(projectIdParam)
        val vis = if (includePrivateUserInfo) "auth" else "pub"
        if (project == null || !sourceStore.hasProjectMainline(project.id)) {
            return null to "\"${if (overview) "ov-" else ""}$vis-empty\""
        }
        val wKey = workerReadinessKey(project.runtimeEnvHash)
        val tag = "\"${if (overview) "ov-" else ""}$vis-${project.id.value}-v${project.stateVersion}-$wKey\""
        return project to tag
    }

    suspend fun listProjectSummaries(): List<ProjectSummary> {
        val allProjects = projects.listAll()
        val cardCounts = cards.countSummaryByProject()
        val activeSessionCounts = sessions.countActiveByProject()
        val nowSec = Clock.System.now().epochSeconds
        val liveWorkers = workerRegistry.listLive().filter {
            it.enabled && (nowSec - it.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds
        }
        return allProjects.map { p ->
            val (totalCnt, completedCnt) = cardCounts[p.id] ?: (0 to 0)
            val activeCnt = activeSessionCounts[p.id] ?: 0
            val readyCount = liveWorkers.count { p.runtimeEnvHash in it.readyEnvs }
            ProjectSummary(
                id = p.id,
                slug = p.slug,
                title = p.title,
                goal = p.goal,
                overviewPath = p.overviewPath,
                status = p.status,
                leanToolchain = p.leanToolchain,
                runtimeEnvHash = p.runtimeEnvHash,
                config = p.config,
                genesisCardId = p.genesisCardId,
                terminalCardId = p.terminalCardId,
                headRevisionSeq = p.headRevisionSeq,
                completedCards = completedCnt,
                totalCards = totalCnt,
                activeSessions = activeCnt,
                readyWorkers = readyCount,
                createdAt = p.createdAt,
                updatedAt = p.updatedAt,
            )
        }
    }

    /** Lightweight card list for AdminPanel (skips Lean module indexing, sessions, and graph layout data). */
    suspend fun listProjectCards(projectId: ProjectId): List<ProjectCardItem> {
        return cards.listByProject(projectId).map { c ->
            ProjectCardItem(
                code = c.code,
                title = c.title,
                cardKind = c.kind,
                group = c.groupCode,
                status = c.status.name.lowercase(),
                scope = c.scope,
                priority = c.priority,
                dependsOn = c.dependsOn.map { CardId(it).cardCode() },
                ownedPaths = c.ownedPaths,
                targetPath = c.targetPath,
                splitDepth = c.splitDepth,
                invalidStatementStreak = c.invalidStatementStreak,
            )
        }
    }

    suspend fun resolveProject(requestedProjectId: String?): ProjectRecord? {
        if (!requestedProjectId.isNullOrBlank()) {
            requestedProjectId.trim().toProjectIdOrNull()?.let { pid ->
                return projects.findById(pid)
            }
        }
        return projects.listAll().firstOrNull()
    }

    suspend fun getSnapshot(
        projectIdParam: String? = null,
        overview: Boolean = false,
        preResolved: ProjectRecord? = null,
        includePrivateUserInfo: Boolean = false,
    ): Snapshot {
        val project = preResolved ?: resolveProject(projectIdParam)
        val full = buildOrCacheSnapshot(project)
        val sanitized = if (includePrivateUserInfo || full.sessions.isEmpty()) {
            full
        } else {
            full.copy(sessions = full.sessions.map { it.copy(email = null) })
        }
        if (!overview) return sanitized
        return sanitized.copy(
            modules = sanitized.modules.map { m ->
                m.copy(
                    declarations = emptyList(),
                    declarationCount = m.declarationCount,
                    declarationIndex = m.declarationIndex,
                )
            },
        )
    }

    private suspend fun buildOrCacheSnapshot(project: ProjectRecord?): Snapshot {
        if (project == null || !sourceStore.hasProjectMainline(project.id)) {
            return emptySnapshot()
        }
        val wKey = workerReadinessKey(project.runtimeEnvHash)
        val cacheKey = "${project.id.value}:${project.stateVersion}:$wKey"
        snapshotCache[cacheKey]?.let { return it }
        val lock = snapshotFillLocks.computeIfAbsent(project.id) { Mutex() }
        return lock.withLock {
            snapshotCache[cacheKey]?.let { return@withLock it }
            val built = buildSnapshot(project)
            snapshotCache[cacheKey] = built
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
                status = ProjectStatus.INITIALIZING,
                leanToolchain = "lean4",
                runtimeEnvHash = "",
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
        moduleIdByPath: Map<String, String>,
        cardSessions: List<SessionRecord>,
        cardFbs: List<CardFeedbackRecord>,
        fbUsers: Map<UserId, UserRecord>,
    ): ProgressNode {
        val mappedStatus = card.status.name.lowercase()
        val ownedModIds = card.ownedPaths.mapNotNull { moduleIdByPath[it] }
        val fbViews = cardFbs.map { fb ->
            CardFeedbackView(
                id = fb.id,
                kind = fb.kind,
                reason = fb.reason,
                message = fb.message,
                byUsername = fb.byUserId?.let { fbUsers[it]?.username },
                resolvedByRollback = fb.resolvedByRollback,
                createdAt = fb.createdAt,
            )
        }
        return ProgressNode(
            id = card.code,
            title = card.title,
            cardKind = card.kind,
            group = card.groupCode,
            status = mappedStatus,
            dependsOn = card.dependsOn.map { CardId(it).cardCode() },
            paths = card.ownedPaths,
            notes = card.notesPaths,
            review = card.reviewSummary,
            validation = if (card.status.isTerminalComplete()) ValidationSummary(0, card.updatedAt.toString()) else null,
            scope = card.scope,
            modules = ownedModIds,
            sessionIds = cardSessions.map { it.id.value },
            priority = card.priority,
            targetPath = card.targetPath,
            splitDepth = card.splitDepth,
            invalidStatementStreak = card.invalidStatementStreak,
            feedbackCount = fbViews.size,
            feedbacks = fbViews,
        )
    }

    suspend fun getTaskDetail(projectIdParam: String?, cardIdOrCode: String): TaskDetailResponse? {
        val project = resolveProject(projectIdParam) ?: return null
        if (!sourceStore.hasProjectMainline(project.id)) return null
        val card = cards.resolveCard(project.id, cardIdOrCode) ?: return null
        val headRev = sourceStore.currentRevision(project.id)
        val cardFbs = cardFeedbacks.listByCard(card.id)
        val activeSess = sessions.findActiveByCard(card.id)?.let { listOf(it) } ?: emptyList()
        val fbUsers = users.findByIds(cardFbs.mapNotNull { it.byUserId }.distinct())
        val modIds = buildMap {
            for (path in card.ownedPaths) {
                if (path.endsWith(".lean") && headRev.files.containsKey(path)) {
                    put(path, path.removeSuffix(".lean").replace('/', '.'))
                }
            }
        }
        val node = toProgressNode(card, modIds, activeSess, cardFbs, fbUsers)
        return TaskDetailResponse(revision = headRev.id.value, node = node)
    }

    suspend fun getModuleDetail(projectIdParam: String?, moduleId: String): LeanModule? {
        val project = resolveProject(projectIdParam) ?: return null
        if (!sourceStore.hasProjectMainline(project.id)) return null
        val files = sourceStore.currentManifest(project.id)
        val match = files.entries.firstOrNull { (path, _) ->
            path.endsWith(".lean") && path.removeSuffix(".lean").replace('/', '.') == moduleId
        } ?: return null
        val (path, entry) = match
        val parsed = indexer.indexLeanCached(path, entry.sha256) {
            sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
        }
        val owners = cards.listByProject(project.id).filter { c ->
            c.ownedPaths.any { o ->
                val normO = o.trimEnd('/')
                path == normO || path.startsWith("$normO/")
            }
        }.map { it.code }
        return parsed.copy(taskIds = owners, blobHash = entry.sha256)
    }

    suspend fun searchModules(projectIdParam: String?, rawQuery: String): ModuleSearchResponse {
        val q = rawQuery.trim().lowercase()
        val project = resolveProject(projectIdParam)
        if (project == null || !sourceStore.hasProjectMainline(project.id)) {
            return ModuleSearchResponse(revision = "", query = q, ids = emptyList())
        }
        val headRev = sourceStore.currentRevision(project.id)
        if (q.isEmpty()) return ModuleSearchResponse(revision = headRev.id.value, query = q, ids = emptyList())
        val ids = headRev.files.entries.mapNotNull { (path, entry) ->
            if (!path.endsWith(".lean")) return@mapNotNull null
            val parsed = indexer.indexLeanCached(path, entry.sha256) {
                sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
            }
            val matched = parsed.declarations.any { d ->
                (d.name + " " + d.signature).lowercase().contains(q)
            }
            if (matched) parsed.id else null
        }
        return ModuleSearchResponse(revision = headRev.id.value, query = q, ids = ids)
    }

    private suspend fun buildSnapshot(project: ProjectRecord): Snapshot {
        val headRev = sourceStore.currentRevision(project.id)
        val allCards = cards.listByProject(project.id)
        val activeSessions = sessions.listActiveByProject(project.id)
        val allFeedbacks = cardFeedbacks.listByProject(project.id)
        val fbUsers = users.findByIds((activeSessions.map { it.userId } + allFeedbacks.mapNotNull { it.byUserId }).distinct())
        val fbByCard = allFeedbacks.groupBy { it.cardId.value }
        val activeByCard = activeSessions.groupBy { it.cardId.value }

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
        for ((path, entry) in headRev.files) {
            if (!path.endsWith(".lean")) continue
            val parsed = indexer.indexLeanCached(path, entry.sha256) {
                sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
            }
            val owners = linkedSetOf<String>()
            exactOwners[path]?.let { owners.addAll(it) }
            for ((prefix, code) in dirPrefixOwners) {
                if (path.startsWith(prefix)) owners.add(code)
            }
            modulesList.add(parsed.copy(taskIds = owners.toList(), blobHash = entry.sha256))
        }

        val moduleIdByPath = modulesList.associate { it.path to it.id }
        val nodes = allCards.map { card ->
            toProgressNode(
                card = card,
                moduleIdByPath = moduleIdByPath,
                cardSessions = activeByCard[card.id.value].orEmpty(),
                cardFbs = fbByCard[card.id.value].orEmpty(),
                fbUsers = fbUsers,
            )
        }

        val activeCardCodes = allCards.map { it.code }.toSet()
        val edges = allCards.flatMap { card ->
            card.dependsOn.mapNotNull { dep ->
                val srcCode = CardId(dep).cardCode()
                if (srcCode in activeCardCodes) SnapshotEdge(source = srcCode, target = card.code, kind = "dependency") else null
            }
        }

        val cardById = allCards.associateBy { it.id }
        val sessionSummaries = activeSessions.map { s ->
            val u = fbUsers[s.userId]
            val c = cardById[s.cardId]
            SessionSummary(
                id = s.id.value,
                task = c?.code ?: s.cardId.value,
                title = c?.title ?: s.cardId.value,
                state = s.state.name.lowercase(),
                participantId = s.userId.toString(),
                username = u?.username,
                displayName = u?.displayName,
                email = u?.email,
                projectId = project.id.value,
                createdAt = s.createdAt.toString(),
                updatedAt = s.updatedAt.toString(),
                lastActivityAt = s.lastActivityAt.toString(),
                expiresAt = s.expiresAt.toString(),
            )
        }

        val nonVoidCards = allCards.filter { !it.status.isVoided() }
        val nowSec = Clock.System.now().epochSeconds
        val liveNodes = workerRegistry.listLive().filter {
            it.enabled && (nowSec - it.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds
        }
        val warnings = mutableListOf<String>()
        if (liveNodes.none { project.runtimeEnvHash in it.readyEnvs }) {
            val prepCount = liveNodes.count { project.runtimeEnvHash in it.preparingEnvs }
            if (prepCount > 0) {
                warnings.add("有 $prepCount 个 Worker 正在下载/编译项目工具链 (${project.leanToolchain})")
            } else {
                warnings.add("当前无匹配项目工具链 (${project.leanToolchain}) 的在线 Worker")
            }
        }
        if (nonVoidCards.any { it.status == CardStatus.PENDING_APPROVAL }) {
            warnings.add("TERMINAL 卡片正在等待管理员人工审批 (PENDING_APPROVAL)")
        }
        if (nonVoidCards.any { it.status == CardStatus.NEEDS_HUMAN_REVIEW }) {
            warnings.add("存在需要人工介入复核的卡片 (NEEDS_HUMAN_REVIEW)")
        }

        return Snapshot(
            stateVersion = project.stateVersion,
            generatedAt = Clock.System.now().toString(),
            project = SnapshotProject(
                id = project.id.value,
                slug = project.slug,
                title = project.title,
                goal = project.goal,
                status = project.status,
                leanToolchain = project.leanToolchain,
                runtimeEnvHash = project.runtimeEnvHash,
                headRevisionSeq = headRev.seq,
            ),
            nodes = nodes,
            edges = edges,
            modules = modulesList,
            sessions = sessionSummaries,
            warnings = warnings,
        )
    }

    suspend fun readDocument(projectIdParam: String?, path: String, line: Int?): ProjectDocument? {
        val project = resolveProject(projectIdParam) ?: return null
        val norm = FileUtils.normalizeRelativePath(path)
        val entry = sourceStore.currentManifest(project.id)[norm]
        val contentAndHash: Pair<String, String>? = if (entry != null) {
            sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8) to entry.sha256
        } else if (norm.startsWith("src/Targets/") && norm.endsWith(".lean")) {
            val code = norm.removePrefix("src/Targets/").removeSuffix(".lean")
            val card = cards.findByProjectAndCode(project.id, code)
            card?.targetCode?.let { it to FileUtils.sha256Hex(it) }
        } else {
            null
        }
        val (content, hash) = contentAndHash ?: return null
        val kind = when {
            norm.endsWith(".lean") -> "lean"
            norm.endsWith(".tex") -> "tex"
            norm.endsWith(".json") -> "json"
            else -> "markdown"
        }
        val totalLines = content.split('\n').size
        return ProjectDocument(
            path = norm,
            kind = kind,
            content = content,
            line = (line ?: 1).coerceIn(1, totalLines.coerceAtLeast(1)),
            totalLines = totalLines,
            contentHash = hash,
        )
    }
}
