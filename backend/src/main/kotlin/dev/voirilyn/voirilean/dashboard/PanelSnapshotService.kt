package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.datetime.Clock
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
    private val revisions: Revisions,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val indexer: LeanSourceIndexer,
) {
    private val revisionSeq = AtomicLong(0)
    private val _revisions = MutableSharedFlow<RevisionEvent>(extraBufferCapacity = 64)
    val revisionUpdates: SharedFlow<RevisionEvent> = _revisions.asSharedFlow()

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

    suspend fun listProjectSummaries(): List<ProjectSummary> {
        val allProjects = projects.listAll()
        val cardCounts = cards.countSummaryByProject()
        val activeSessionCounts = sessions.countActiveByProject()
        val liveWorkers = workerRegistry.listLive().filter {
            it.record.enabled && (Clock.System.now().epochSeconds - it.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds
        }
        return allProjects.map { p ->
            val (totalCnt, completedCnt) = cardCounts[p.id] ?: (0 to 0)
            val activeCnt = activeSessionCounts[p.id] ?: 0
            val revSeq = p.headRevisionSeq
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
                headRevisionSeq = revSeq,
                completedCards = completedCnt,
                totalCards = totalCnt,
                activeSessions = activeCnt,
                readyWorkers = readyCount,
                createdAt = p.createdAt,
                updatedAt = p.updatedAt,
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

    suspend fun getSnapshot(projectIdParam: String? = null, overview: Boolean = false): Snapshot {
        val full = buildSnapshot(projectIdParam)
        if (!overview) return full
        return full.copy(
            modules = full.modules.map { m ->
                m.copy(
                    declarations = emptyList(),
                    declarationCount = m.declarations.size,
                    declarationIndex = m.declarations.map { DeclarationIndexEntry(it.name, it.line) },
                )
            },
        )
    }

    private fun toProgressNode(
        card: CardRecord,
        projectId: ProjectId,
        moduleIdByPath: Map<String, String>,
        cardSessions: List<SessionRecord>,
        cardFbs: List<CardFeedbackRecord>,
        fbUsers: Map<UserId, UserRecord>,
    ): ProgressNode {
        val mappedStatus = card.status.name.lowercase()
        val ownedModIds = card.ownedPaths.mapNotNull { moduleIdByPath[it] }
        val evidence = buildList {
            if (card.kind == CardKind.GENESIS) add("初始元卡片：可拆出前置 SPEC 定义卡或提交 TERMINAL")
            if (card.kind == CardKind.SPEC) add("公共定义卡：交付 src/Specs/ 形式化定义与非退化契约")
            if (card.kind == CardKind.TERMINAL) add("终极目标卡：完成则项目完成")
        }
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
            kind = "task",
            cardKind = card.kind,
            group = card.groupCode,
            status = mappedStatus,
            dependsOn = card.dependsOn.map { CardId(it).cardCode() },
            paths = card.ownedPaths,
            card = card.targetPath ?: card.ownedPaths.firstOrNull { it.endsWith(".md") },
            notes = card.notesPaths,
            review = card.reviewSummary,
            validation = if (card.status.isTerminalComplete()) ValidationSummary(0, card.updatedAt.toString()) else null,
            scope = card.scope,
            modules = ownedModIds,
            sessionIds = cardSessions.map { it.id.value },
            children = emptyList(),
            evidence = evidence,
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
        val manifest = TreeManifest(headRev.files)
        val cardFbs = cardFeedbacks.listByCard(card.id)
        val activeSess = sessions.findActiveByCard(card.id)?.let { listOf(it) } ?: emptyList()
        val fbUsers = users.findByIds(cardFbs.mapNotNull { it.byUserId }.distinct())
        val modIds = buildMap {
            for (path in card.ownedPaths) {
                if (path.endsWith(".lean") && manifest.files.containsKey(path)) {
                    put(path, path.removeSuffix(".lean").replace('/', '.'))
                }
            }
        }
        val node = toProgressNode(card, project.id, modIds, activeSess, cardFbs, fbUsers)
        return TaskDetailResponse(revision = headRev.id.value, node = node)
    }

    suspend fun getModuleDetail(projectIdParam: String?, moduleId: String): LeanModule? {
        val project = resolveProject(projectIdParam) ?: return null
        if (!sourceStore.hasProjectMainline(project.id)) return null
        val manifest = sourceStore.currentManifest(project.id)
        val match = manifest.files.entries.firstOrNull { (path, _) ->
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
        return parsed.copy(taskIds = owners, sourceFingerprint = entry.sha256)
    }

    suspend fun searchModules(projectIdParam: String?, rawQuery: String): ModuleSearchResponse {
        val q = rawQuery.trim().lowercase()
        val project = resolveProject(projectIdParam)
        if (project == null || !sourceStore.hasProjectMainline(project.id)) {
            return ModuleSearchResponse(revision = "", query = q, ids = emptyList())
        }
        val headRev = sourceStore.currentRevision(project.id)
        if (q.isEmpty()) return ModuleSearchResponse(revision = headRev.id.value, query = q, ids = emptyList())
        val manifest = TreeManifest(headRev.files)
        val ids = manifest.files.entries.mapNotNull { (path, entry) ->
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

    private suspend fun buildSnapshot(projectIdParam: String?): Snapshot {
        val project = resolveProject(projectIdParam)
        if (project == null || !sourceStore.hasProjectMainline(project.id)) {
            val now = Clock.System.now().toString()
            return Snapshot(
                version = 2,
                fingerprint = FileUtils.sha256Hex("empty-$now").take(24),
                sourceFingerprint = "",
                generatedAt = now,
                project = SnapshotProject(
                    id = "",
                    slug = "",
                    name = "Voirilean",
                    title = "No Project Created",
                    goal = "管理员或授权用户创建项目后即可开始形式化推进。",
                    status = ProjectStatus.INITIALIZING,
                    root = "projects",
                    leanToolchain = "lean4",
                    runtimeEnvHash = "",
                    head = "",
                    scope = "empty",
                ),
                consistency = SnapshotConsistency("stable", "当前尚无已初始化的项目", now),
                stats = SnapshotStats(0, 0, 0, 0, 0, 0, 0, 0, 0),
                nodes = emptyList(),
                edges = emptyList(),
                modules = emptyList(),
                sessions = emptyList(),
                events = emptyList(),
                warnings = listOf("当前平台尚无项目，请先创建项目"),
            )
        }

        val headRev = sourceStore.currentRevision(project.id)
        val manifest = TreeManifest(headRev.files)
        val allCards = cards.listByProject(project.id)
        val activeSessions = sessions.listActiveByProject(project.id)
        val allFeedbacks = cardFeedbacks.listByProject(project.id)
        val fbUsers = users.findByIds((activeSessions.map { it.userId } + allFeedbacks.mapNotNull { it.byUserId }).distinct())
        val fbByCard = allFeedbacks.groupBy { it.cardId.value }
        val activeByCard = activeSessions.groupBy { it.cardId.value }

        val modulesList = mutableListOf<LeanModule>()
        for ((path, entry) in manifest.files) {
            if (!path.endsWith(".lean")) continue
            val parsed = indexer.indexLeanCached(path, entry.sha256) {
                sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
            }
            val owners = allCards.filter { c ->
                c.ownedPaths.any { o ->
                    val normO = o.trimEnd('/')
                    path == normO || path.startsWith("$normO/")
                }
            }.map { it.code }
            modulesList.add(parsed.copy(taskIds = owners, sourceFingerprint = entry.sha256))
        }

        val moduleIdByPath = modulesList.associate { it.path to it.id }
        val nodes = allCards.map { card ->
            toProgressNode(
                card = card,
                projectId = project.id,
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
                author = u?.let { SessionAuthor(it.displayName, it.email ?: "") },
                participantId = s.userId.toString(),
                username = u?.username,
                displayName = u?.displayName,
                projectId = project.id.value,
                createdAt = s.createdAt.toString(),
                updatedAt = s.updatedAt.toString(),
                lastActivityAt = s.lastActivityAt.toString(),
                expiresAt = s.expiresAt.toString(),
                commit = s.publishedRevisionId?.value,
            )
        }

        val events = revisions.listRecent(project.id, 30).map { rev ->
            ProgressEvent(
                id = rev.id.value,
                task = rev.cardId?.cardCode() ?: "MAIN",
                title = rev.summary,
                type = "integrated",
                at = rev.createdAt.toString(),
                detail = rev.summary,
                commit = rev.id.value,
            )
        }

        val nonVoidCards = allCards.filter { !it.status.isVoided() }
        val completedCount = nonVoidCards.count { it.status == CardStatus.COMPLETED }
        val activeCount = nonVoidCards.count { it.status == CardStatus.ACTIVE }
        val readyCount = nonVoidCards.count { it.status == CardStatus.READY }
        val blockedCount = nonVoidCards.count { it.status == CardStatus.BLOCKED }
        val plannedCount = nonVoidCards.count { it.status == CardStatus.PLANNED || it.status == CardStatus.PENDING_APPROVAL || it.status == CardStatus.NEEDS_HUMAN_REVIEW }
        val designCount = nonVoidCards.count { it.status == CardStatus.DESIGN }
        val totalDecls = modulesList.sumOf { it.declarations.size }

        val liveNodes = workerRegistry.listLive().filter {
            it.record.enabled && (Clock.System.now().epochSeconds - it.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds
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

        val fingerprint = "v${project.stateVersion}-${warnings.size}"

        return Snapshot(
            version = 2,
            fingerprint = fingerprint,
            sourceFingerprint = headRev.id.value,
            generatedAt = Clock.System.now().toString(),
            project = SnapshotProject(
                id = project.id.value,
                slug = project.slug,
                name = project.title,
                title = project.title,
                goal = project.goal,
                status = project.status,
                root = "projects/${project.slug}",
                leanToolchain = project.leanToolchain,
                runtimeEnvHash = project.runtimeEnvHash,
                head = headRev.id.value,
                scope = project.id.value,
            ),
            consistency = SnapshotConsistency(
                state = "stable",
                message = "主线与数据库状态一致",
                lastStableAt = Clock.System.now().toString(),
            ),
            stats = SnapshotStats(
                tasks = nonVoidCards.size,
                completed = completedCount,
                active = activeCount,
                ready = readyCount,
                blocked = blockedCount,
                planned = plannedCount,
                design = designCount,
                modules = modulesList.size,
                declarations = totalDecls,
            ),
            nodes = nodes,
            edges = edges,
            modules = modulesList,
            sessions = sessionSummaries,
            events = events,
            warnings = warnings,
        )
    }

    suspend fun readDocument(projectIdParam: String?, path: String, line: Int?): ProjectDocument? {
        val project = resolveProject(projectIdParam) ?: return null
        val norm = FileUtils.normalizeRelativePath(path)
        // Check mainline first, then DB card targetCode if under src/Targets/
        val manifest = sourceStore.currentManifest(project.id)
        val entry = manifest.files[norm]
        val contentAndFp: Pair<String, String>? = if (entry != null) {
            sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8) to entry.sha256
        } else if (norm.startsWith("src/Targets/") && norm.endsWith(".lean")) {
            val code = norm.removePrefix("src/Targets/").removeSuffix(".lean")
            val card = cards.findByProjectAndCode(project.id, code)
            card?.targetCode?.let { it to FileUtils.sha256Hex(it) }
        } else {
            null
        }
        val (content, fp) = contentAndFp ?: return null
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
            fingerprint = fp,
        )
    }
}
