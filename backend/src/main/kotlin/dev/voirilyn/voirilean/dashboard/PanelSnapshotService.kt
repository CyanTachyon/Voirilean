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
    private val _revisions = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val revisionUpdates: SharedFlow<String> = _revisions.asSharedFlow()

    fun notifyChanged() {
        _revisions.tryEmit(Clock.System.now().toEpochMilliseconds().toString())
    }

    suspend fun listProjectSummaries(): List<ProjectSummary> {
        val allProjects = projects.listAll()
        val liveWorkers = workerRegistry.listLive().filter {
            it.record.enabled && (Clock.System.now().epochSeconds - it.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds
        }
        return allProjects.map { p ->
            val pCards = cards.listByProject(p.id).filter { !it.status.isVoided() }
            val pSessions = sessions.listActiveByProject(p.id)
            val revSeq = if (sourceStore.hasProjectMainline(p.id)) sourceStore.currentPointer(p.id).seq else 0L
            val readyCount = liveWorkers.count { p.runtimeLockSha256 in it.readyLocks }
            ProjectSummary(
                id = p.id,
                slug = p.slug,
                title = p.title,
                goal = p.goal,
                overviewPath = p.overviewPath,
                status = p.status,
                leanToolchain = p.leanToolchain,
                runtimeLockSha256 = p.runtimeLockSha256,
                config = p.config,
                genesisCardId = p.genesisCardId,
                terminalCardId = p.terminalCardId,
                headRevisionSeq = revSeq,
                completedCards = pCards.count { it.status.isTerminalComplete() },
                totalCards = pCards.size,
                activeSessions = pSessions.size,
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
            nodes = full.nodes.map { n ->
                if (n.review != null && n.review.length > 360) n.copy(review = n.review.take(360)) else n
            },
            modules = full.modules.map { m ->
                m.copy(
                    declarations = emptyList(),
                    declarationCount = m.declarations.size,
                    declarationIndex = m.declarations.map { DeclarationIndexEntry(it.name, it.line) },
                )
            },
        )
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
                    runtimeLockSha256 = "",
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
                campaign = null,
            )
        }

        val ptr = sourceStore.currentPointer(project.id)
        val manifest = sourceStore.revisionManifest(project.id, ptr.revisionId)
        val allCards = cards.listByProject(project.id)
        val allSessions = sessions.listByProject(project.id, 500)
        val allFeedbacks = cardFeedbacks.listByProject(project.id)
        val fbUsers = users.findByIds((allSessions.map { it.userId } + allFeedbacks.mapNotNull { it.byUserId }).distinct())
        val fbByCard = allFeedbacks.groupBy { it.cardId.value }
        val activeByCard = allSessions.filter { it.state.isActive() }.groupBy { it.cardId.value }

        val modulesList = mutableListOf<LeanModule>()
        for ((path, entry) in manifest.files) {
            if (!path.endsWith(".lean")) continue
            val content = sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
            val parsed = indexer.indexLean(path, content)
            val owners = allCards.filter { c ->
                c.ownedPaths.any { it == path || (it.endsWith("/") && path.startsWith(it)) }
            }.map { it.id.value }
            modulesList.add(parsed.copy(taskIds = owners, sourceFingerprint = entry.sha256))
        }

        val moduleByPath = modulesList.associateBy { it.path }
        val nodes = allCards.map { card ->
            val cardSessions = activeByCard[card.id.value].orEmpty()
            val mappedStatus = when (card.status) {
                CardStatus.COMPLETED -> "completed"
                CardStatus.DESIGN -> "design"
                CardStatus.ACTIVE -> "active"
                CardStatus.READY -> "ready"
                CardStatus.BLOCKED -> "blocked"
                CardStatus.PARTIAL -> "partial"
                CardStatus.PLANNED -> "planned"
                CardStatus.ARCHIVED -> "archived"
                CardStatus.PENDING_APPROVAL -> "pending_approval"
                CardStatus.NEEDS_HUMAN_REVIEW -> "needs_human_review"
                CardStatus.ROLLED_BACK -> "rolled_back"
            }
            val ownedModIds = card.ownedPaths.mapNotNull { moduleByPath[it]?.id }
            val evidence = buildList {
                if (card.status.isTerminalComplete()) add("任务登记表已集成")
                if (card.kind == CardKind.DESIGN) add("设计或基础设施交付；不计数学证明")
                if (card.kind == CardKind.GENESIS) add("初始元卡片：可拆出前置 SPEC 定义卡或提交 TERMINAL")
                if (card.kind == CardKind.SPEC) add("公共定义卡：交付 src/Specs/ 形式化定义与非退化契约")
                if (card.kind == CardKind.TERMINAL) add("终极目标卡：完成则项目完成")
            }
            val cardFbs = fbByCard[card.id.value].orEmpty().map { fb ->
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
            ProgressNode(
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
                campaign = project.id.value,
                targetPath = card.targetPath,
                targetSha256 = card.targetSha256,
                splitDepth = card.splitDepth,
                invalidStatementStreak = card.invalidStatementStreak,
                feedbackCount = cardFbs.size,
                feedbacks = cardFbs,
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
        val sessionSummaries = allSessions.map { s ->
            val u = fbUsers[s.userId]
            val c = cardById[s.cardId]
            val mapped = when (s.state) {
                SessionState.ACTIVE -> "claimed"
                SessionState.REVIEW -> "review"
                SessionState.VALIDATION_FAILED -> "validation_failed"
                SessionState.CONFLICT -> "conflict"
                SessionState.COMPLETED -> "integrated"
                SessionState.GIVEN_UP -> "abandoned"
                SessionState.TIMED_OUT -> "timed_out"
                SessionState.ROLLED_BACK -> "rolled_back"
            }
            SessionSummary(
                id = s.id.value,
                task = c?.code ?: s.cardId.value,
                title = c?.title ?: s.cardId.value,
                state = mapped,
                author = u?.let { SessionAuthor(it.displayName, it.email ?: "") },
                participantId = s.userId.toString(),
                createdAt = s.createdAt.toString(),
                updatedAt = s.updatedAt.toString(),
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
        if (liveNodes.none { project.runtimeLockSha256 in it.readyLocks }) {
            val prepCount = liveNodes.count { project.runtimeLockSha256 in it.preparingLocks }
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

        val fpInput = "${project.id.value}:${ptr.revisionId.value}:${ptr.treeHash}:${allCards.size}:$completedCount:$activeCount:${warnings.size}:${allSessions.firstOrNull()?.updatedAt}"
        val fingerprint = FileUtils.sha256Hex(fpInput).take(24)

        return Snapshot(
            version = 2,
            fingerprint = fingerprint,
            sourceFingerprint = ptr.treeHash,
            generatedAt = Clock.System.now().toString(),
            project = SnapshotProject(
                id = project.id.value,
                slug = project.slug,
                name = project.title,
                title = project.title,
                goal = project.goal,
                status = project.status,
                root = "projects/${project.slug}/mainline",
                leanToolchain = project.leanToolchain,
                runtimeLockSha256 = project.runtimeLockSha256,
                head = ptr.revisionId.value,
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
            campaign = CampaignSummary(
                id = project.id.value,
                title = project.title,
                goal = project.goal,
                document = project.overviewPath,
                taskIds = nonVoidCards.map { it.code },
                phaseIds = emptyList(),
                readyTaskIds = nonVoidCards.filter { it.status == CardStatus.READY }.map { it.code },
                blockedTaskIds = nonVoidCards.filter { it.status == CardStatus.BLOCKED }.map { it.code },
                activeTaskIds = nonVoidCards.filter { it.status == CardStatus.ACTIVE }.map { it.code },
                pendingTaskIds = nonVoidCards.filter { !it.status.isTerminalComplete() }.map { it.code },
                gates = emptyList(),
            ),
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
            card?.targetCode?.let { it to (card.targetSha256 ?: FileUtils.sha256Hex(it)) }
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
