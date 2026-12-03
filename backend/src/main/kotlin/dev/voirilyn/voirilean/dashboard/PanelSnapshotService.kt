package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.datetime.Clock

class PanelSnapshotService(
    private val cards: Cards,
    private val sessions: Sessions,
    private val users: Users,
    private val campaigns: Campaigns,
    private val revisions: Revisions,
    private val sourceStore: SourceStore,
    private val indexer: LeanSourceIndexer,
) {
    constructor(
        cards: Cards,
        sessions: Sessions,
        users: Users,
        campaigns: Campaigns,
        sourceStore: SourceStore,
    ) : this(
        cards,
        sessions,
        users,
        campaigns,
        dev.voirilyn.voirilean.utils.getKoin().get(),
        sourceStore,
        dev.voirilyn.voirilean.utils.getKoin().get(),
    )

    private val _revisions = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val revisionUpdates: SharedFlow<String> = _revisions.asSharedFlow()

    @Volatile
    private var cachedSnapshot: Snapshot? = null

    fun notifyChanged() {
        cachedSnapshot = null
        _revisions.tryEmit(Clock.System.now().toEpochMilliseconds().toString())
    }

    suspend fun getSnapshot(overview: Boolean = false): Snapshot {
        val full = buildSnapshot()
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

    private suspend fun buildSnapshot(): Snapshot {
        val ptr = sourceStore.currentPointer()
        val manifest = sourceStore.revisionManifest(ptr.revisionId)
        val allCards = cards.listAll()
        val allSessions = sessions.listAll(500)
        val userMap = users.findByIds(allSessions.map { it.userId }.distinct())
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
                CardStatus.ARCHIVED -> "planned"
            }
            val ownedModIds = card.ownedPaths.mapNotNull { moduleByPath[it]?.id }
            val evidence = buildList {
                if (card.status.isTerminalComplete()) add("任务登记表已集成")
                if (card.kind == CardKind.DESIGN) add("设计或基础设施交付；不计数学证明")
            }
            ProgressNode(
                id = card.id.value,
                title = card.title,
                kind = "task",
                cardKind = card.kind,
                group = card.groupCode,
                status = mappedStatus,
                dependsOn = card.dependsOn,
                paths = card.ownedPaths,
                card = card.ownedPaths.firstOrNull { it.endsWith(".md") },
                notes = card.notesPaths,
                review = card.reviewSummary,
                validation = if (card.status.isTerminalComplete()) ValidationSummary(0, card.updatedAt.toString()) else null,
                scope = card.scope,
                modules = ownedModIds,
                sessionIds = cardSessions.map { it.id.value },
                children = emptyList(),
                evidence = evidence,
                priority = card.priority,
                campaign = card.campaignId,
            )
        }

        val edges = allCards.flatMap { card ->
            card.dependsOn.map { dep -> SnapshotEdge(source = dep, target = card.id.value, kind = "dependency") }
        }

        val sessionSummaries = allSessions.map { s ->
            val u = userMap[s.userId]
            val mapped = when (s.state) {
                SessionState.ACTIVE -> "claimed"
                SessionState.REVIEW -> "review"
                SessionState.VALIDATION_FAILED -> "validation_failed"
                SessionState.CONFLICT -> "conflict"
                SessionState.COMPLETED -> "integrated"
                SessionState.GIVEN_UP -> "abandoned"
                SessionState.TIMED_OUT -> "timed_out"
            }
            SessionSummary(
                id = s.id.value,
                task = s.cardId.value,
                title = allCards.find { it.id == s.cardId }?.title ?: s.cardId.value,
                state = mapped,
                author = u?.let { SessionAuthor(it.displayName, it.email ?: "") },
                participantId = s.userId.toString(),
                createdAt = s.createdAt.toString(),
                updatedAt = s.updatedAt.toString(),
                commit = s.publishedRevisionId?.value,
            )
        }

        val events = revisions.listRecent(30).map { rev ->
            ProgressEvent(
                id = rev.id.value,
                task = rev.cardId?.value ?: "MAIN",
                title = rev.summary,
                type = "integrated",
                at = rev.createdAt.toString(),
                detail = rev.summary,
                commit = rev.id.value,
            )
        }

        val currentCampaign = campaigns.findCurrent()?.let { c ->
            val cardMap = allCards.associateBy { it.id.value }
            val closure = mutableSetOf<String>()
            fun visit(id: String) {
                if (!closure.add(id)) return
                cardMap[id]?.dependsOn?.forEach(::visit)
            }
            c.rootCardIds.forEach(::visit)
            val campCards = closure.mapNotNull { cardMap[it] }
            CampaignSummary(
                id = c.id,
                title = c.title,
                goal = c.goal,
                document = c.documentPath ?: "",
                taskIds = closure.toList(),
                phaseIds = emptyList(),
                readyTaskIds = campCards.filter { it.status == CardStatus.READY }.map { it.id.value },
                blockedTaskIds = campCards.filter { it.status == CardStatus.BLOCKED }.map { it.id.value },
                activeTaskIds = campCards.filter { it.status == CardStatus.ACTIVE }.map { it.id.value },
                pendingTaskIds = campCards.filter { !it.status.isTerminalComplete() }.map { it.id.value },
                gates = c.gates.map { CampaignSummaryGate(it.id, it.title, it.taskIds, it.description, it.status) },
            )
        }

        val toolchain = manifest.files["lean-toolchain"]?.let {
            sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8).trim()
        } ?: "lean4"

        val completedCount = allCards.count { it.status == CardStatus.COMPLETED }
        val activeCount = allCards.count { it.status == CardStatus.ACTIVE }
        val readyCount = allCards.count { it.status == CardStatus.READY }
        val blockedCount = allCards.count { it.status == CardStatus.BLOCKED }
        val plannedCount = allCards.count { it.status == CardStatus.PLANNED }
        val designCount = allCards.count { it.status == CardStatus.DESIGN }
        val totalDecls = modulesList.sumOf { it.declarations.size }

        val fpInput = "${ptr.revisionId.value}:${ptr.treeHash}:${allCards.size}:$completedCount:$activeCount:${allSessions.firstOrNull()?.updatedAt}"
        val fingerprint = FileUtils.sha256Hex(fpInput).take(24)

        val snap = Snapshot(
            version = 1,
            fingerprint = fingerprint,
            sourceFingerprint = ptr.treeHash,
            generatedAt = Clock.System.now().toString(),
            project = SnapshotProject(
                name = systemConfig.projectName,
                root = "source-store",
                leanToolchain = toolchain,
                head = ptr.revisionId.value,
                scope = currentCampaign?.id ?: "all",
            ),
            consistency = SnapshotConsistency(
                state = "stable",
                message = "主线与数据库状态一致",
                lastStableAt = Clock.System.now().toString(),
            ),
            stats = SnapshotStats(
                tasks = allCards.size,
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
            warnings = emptyList(),
            campaign = currentCampaign,
        )
        cachedSnapshot = snap
        return snap
    }

    fun readDocument(path: String, line: Int?): ProjectDocument? {
        val norm = FileUtils.normalizeRelativePath(path)
        val manifest = sourceStore.currentManifest()
        val entry = manifest.files[norm] ?: return null
        val content = sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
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
            fingerprint = entry.sha256,
        )
    }
}
