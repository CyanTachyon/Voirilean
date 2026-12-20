package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import kotlinx.datetime.Clock

private data class ActiveWorkload(
    val activeJobs: List<JobSummary>,
    val recentJobs: List<JobSummary>,
    val nodes: Map<WorkerNodeId, WorkerNodeRecord>,
    val userMap: Map<UserId, UserRecord>,
    val cardMap: Map<CardId, CardBrief>,
    val activeRows: List<OpsJobRow>,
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
    private suspend fun loadActiveWorkload(): ActiveWorkload {
        val activeJobs = jobs.listActiveSummaries()
        val recentJobs = jobs.listRecentFinishedSummaries(100)
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (activeJobs.map { it.userId } + recentJobs.map { it.userId }).distinct()
        val userMap = users.findByIds(userIds)
        val cardIds = (activeJobs.map { it.cardId } + recentJobs.map { it.cardId }).distinct()
        val cardMap = cards.findBriefMapByIds(cardIds)

        val activeRows = activeJobs
            .sortedBy { it.createdAt }
            .map { toOpsJobRow(it, nodes, userMap, cardMap) }

        return ActiveWorkload(activeJobs, recentJobs, nodes, userMap, cardMap, activeRows)
    }

    suspend fun getOperationsSnapshot(): OperationsSnapshot {
        val nowSec = Clock.System.now().epochSeconds
        val w = loadActiveWorkload()
        val activeClaims = sessions.listActiveWithDetails()

        val (formalActive, ordinaryActive) = w.activeRows.partition { it.kind.isFormalAcceptance() }
        val formalRecent = w.recentJobs.filter { it.kind.isFormalAcceptance() }.take(50)
            .map { toOpsJobRow(it, w.nodes, w.userMap, w.cardMap) }
        val ordinaryRecent = w.recentJobs.filterNot { it.kind.isFormalAcceptance() }.take(50)
            .map { toOpsJobRow(it, w.nodes, w.userMap, w.cardMap) }

        val liveNodes = workerRegistry.listOnlineEnabledWorkers(nowSec)
        val totalSlots = liveNodes.sumOf { it.configuredSlots }
        val warnings = mutableListOf<String>()
        if (liveNodes.none { it.allowDiagnostic }) warnings.add("当前无在线诊断 Worker (allowDiagnostic=true)")
        if (liveNodes.none { it.allowAcceptance }) warnings.add("当前无在线正式验收 Worker (allowAcceptance=true)")

        return OperationsSnapshot(
            observedAt = nowSec,
            totalSlots = totalSlots,
            onlineWorkers = liveNodes.size,
            warnings = warnings,
            formalActive = formalActive,
            formalRecent = formalRecent,
            ordinaryActive = ordinaryActive,
            ordinaryRecent = ordinaryRecent,
            claims = activeClaims,
        )
    }

    /** Lightweight per-node workload view for `/api/monitor` without bundling the full `OperationsSnapshot`. */
    suspend fun getMonitorWorkload(): MonitorWorkloadBundle {
        val w = loadActiveWorkload()
        val activeClaims = sessions.listActiveWithDetails()

        val recentByNode = w.recentJobs
            .filter { it.workerNodeId != null }
            .groupBy { it.workerNodeId!!.value }
            .mapValues { (_, list) -> list.take(12).map { toOpsJobRow(it, w.nodes, w.userMap, w.cardMap) } }

        val (assignedActive, unassignedActive) = w.activeRows.partition { it.workerNodeId != null }
        val activeJobSessionIds = w.activeRows.map { it.sessionId }.toSet()

        return MonitorWorkloadBundle(
            nodes = w.nodes.values.toList(),
            activeByNode = assignedActive.groupBy { it.workerNodeId!! },
            recentByNode = recentByNode,
            unassignedJobs = unassignedActive,
            idleClaims = activeClaims.filter { it.sessionId !in activeJobSessionIds },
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
                publishedRevisionSeq = j.publishedRevisionSeq,
                logExcerpt = j.logExcerpt.takeIf { it.isNotBlank() },
                waitMs = j.startedAt?.let { (it - j.createdAt).inWholeMilliseconds.coerceAtLeast(0L) },
                prepareMs = j.prepareMs,
                buildMs = j.buildMs,
                auditMs = j.auditMs,
                durationMs = j.durationMs,
                createdAt = j.createdAt.epochSeconds,
                startedAt = j.startedAt?.epochSeconds,
                finishedAt = j.finishedAt?.epochSeconds,
            )
        }
    }
}
