package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import kotlinx.datetime.Clock

data class ActiveWorkload(
    val activeJobs: List<JobSummary>,
    val recentJobs: List<JobSummary>,
    val nodes: Map<WorkerNodeId, WorkerNodeRecord>,
    val userMap: Map<UserId, UserRecord>,
    val cardMap: Map<CardId, CardBrief>,
    val formalActive: List<OpsJobRow>,
    val ordinaryActive: List<OpsJobRow>,
)

data class MonitorWorkloadBundle(
    val nodes: List<WorkerNodeRecord>,
    val activeByNode: Map<String, List<OpsJobRow>>,
    val recentByNode: Map<String, List<OpsJobRow>>,
    val unassignedJobs: List<OpsJobRow>,
    val idleClaims: List<ActiveClaimRow>,
    val queuedAcceptanceCount: Int,
    val queuedDiagnosticCount: Int,
)

class OperationsQueryService(
    private val sessions: Sessions,
    private val jobs: Jobs,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val cards: Cards,
    private val users: Users,
) {
    suspend fun loadActiveWorkload(
        includeRecent: Boolean = true,
        extraUserIds: Collection<UserId> = emptyList(),
    ): ActiveWorkload {
        val activeJobs = jobs.listActiveSummaries()
        val recentJobs = if (includeRecent) jobs.listRecentFinishedSummaries(100) else emptyList()
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (activeJobs.map { it.userId } + recentJobs.map { it.userId } + extraUserIds).distinct()
        val userMap = users.findByIds(userIds)
        val cardIds = (activeJobs.map { it.cardId } + recentJobs.map { it.cardId }).distinct()
        val cardMap = cards.findBriefMapByIds(cardIds)

        val formalActive = activeJobs
            .filter { it.kind.isFormalAcceptance() }
            .sortedBy { it.createdAt }
            .map { toOpsJobRow(it, nodes, userMap, cardMap) }
        val ordinaryActive = activeJobs
            .filterNot { it.kind.isFormalAcceptance() }
            .sortedBy { it.createdAt }
            .map { toOpsJobRow(it, nodes, userMap, cardMap) }

        return ActiveWorkload(activeJobs, recentJobs, nodes, userMap, cardMap, formalActive, ordinaryActive)
    }

    suspend fun getOperationsSnapshot(includePrivateUserInfo: Boolean = false): OperationsSnapshot {
        val nowSec = Clock.System.now().epochSeconds
        val w = loadActiveWorkload(includeRecent = true)
        val rawClaims = sessions.listActiveWithDetails()
        val activeClaims = if (includePrivateUserInfo) rawClaims else rawClaims.map { it.copy(ownerEmail = null) }

        val formalRecent = w.recentJobs.filter { it.kind.isFormalAcceptance() }.take(50)
            .map { toOpsJobRow(it, w.nodes, w.userMap, w.cardMap) }
        val ordinaryRecent = w.recentJobs.filterNot { it.kind.isFormalAcceptance() }.take(50)
            .map { toOpsJobRow(it, w.nodes, w.userMap, w.cardMap) }

        val liveNodes = workerRegistry.listLive().filter {
            it.enabled && WorkerRegistry.isOnline(it.record, it, nowSec)
        }
        val totalSlots = liveNodes.sumOf { it.configuredSlots }
        val warnings = mutableListOf<String>()
        if (liveNodes.none { it.allowDiagnostic }) warnings.add("当前无在线诊断 Worker (allowDiagnostic=true)")
        if (liveNodes.none { it.allowAcceptance }) warnings.add("当前无在线正式验收 Worker (allowAcceptance=true)")

        return OperationsSnapshot(
            observedAt = nowSec,
            totalSlots = totalSlots,
            onlineWorkers = liveNodes.size,
            warnings = warnings,
            formalActive = w.formalActive,
            formalRecent = formalRecent,
            ordinaryActive = w.ordinaryActive,
            ordinaryRecent = ordinaryRecent,
            claims = activeClaims,
        )
    }

    /** Lightweight per-node workload view for `/api/monitor` without bundling the full `OperationsSnapshot`. */
    suspend fun getMonitorWorkload(includePrivateUserInfo: Boolean = false): MonitorWorkloadBundle {
        val w = loadActiveWorkload(includeRecent = true)
        val rawClaims = sessions.listActiveWithDetails()
        val activeClaims = if (includePrivateUserInfo) rawClaims else rawClaims.map { it.copy(ownerEmail = null) }

        val activeRows = w.formalActive + w.ordinaryActive
        val recentByNode = w.recentJobs
            .filter { it.workerNodeId != null }
            .groupBy { it.workerNodeId!!.value }
            .mapValues { (_, list) -> list.take(12).map { toOpsJobRow(it, w.nodes, w.userMap, w.cardMap) } }

        val assignedActive = activeRows.filter { it.workerNodeId != null }
        val unassignedActive = activeRows.filter { it.workerNodeId == null }.sortedBy { it.createdAt }
        val assignedSessionIds = assignedActive.map { it.sessionId }.toSet()

        return MonitorWorkloadBundle(
            nodes = w.nodes.values.toList(),
            activeByNode = assignedActive.groupBy { it.workerNodeId!! },
            recentByNode = recentByNode,
            unassignedJobs = unassignedActive,
            idleClaims = activeClaims.filter { it.sessionId !in assignedSessionIds },
            queuedAcceptanceCount = w.activeJobs.count { it.kind.isFormalAcceptance() && it.state == JobState.QUEUED },
            queuedDiagnosticCount = w.activeJobs.count { !it.kind.isFormalAcceptance() && it.state == JobState.QUEUED },
        )
    }

    companion object {
        fun mapJobState(job: JobSummary): String = when (job.state) {
            JobState.QUEUED -> "queued"
            JobState.DISPATCHING -> "dispatching"
            JobState.RUNNING -> "running"
            JobState.PASSED -> if (job.kind.isFormalAcceptance()) "integrated" else "passed"
            JobState.FAILED -> "failed"
            JobState.RESOURCE_FAILED -> "resource_failed"
            JobState.CANCELLED -> "cancelled"
        }

        fun toOpsJobRow(
            j: JobSummary,
            nodes: Map<WorkerNodeId, WorkerNodeRecord>,
            userMap: Map<UserId, UserRecord>,
            cardMap: Map<CardId, CardBrief>,
        ): OpsJobRow {
            val owner = userMap[j.userId]
            val card = cardMap[j.cardId]
            return OpsJobRow(
                id = j.id.value,
                projectId = j.projectId.value,
                cardCode = card?.code ?: j.cardId.cardCode(),
                cardTitle = card?.title ?: j.cardId.cardCode(),
                sessionId = j.sessionId.value,
                kind = j.kind,
                state = mapJobState(j),
                phase = j.phase.name.lowercase(),
                ownerUsername = owner?.username,
                ownerDisplayName = owner?.displayName ?: owner?.username,
                workerNodeId = j.workerNodeId?.value,
                workerNodeName = j.workerNodeId?.let { nodes[it]?.nodeName },
                slotIndex = j.slotIndex,
                targetPath = j.targetPaths.firstOrNull(),
                attempt = j.attempt,
                rebaseAttempt = j.rebaseAttempt,
                exitCode = j.exitCode,
                failureReason = j.failureReason,
                buildSeedUsed = j.buildSeedUsed,
                publishedRevisionId = j.publishedRevisionId?.value,
                logExcerpt = j.logExcerpt.takeIf { it.isNotBlank() },
                createdAt = j.createdAt.epochSeconds,
                startedAt = j.startedAt?.epochSeconds,
                finishedAt = j.finishedAt?.epochSeconds,
            )
        }
    }
}
