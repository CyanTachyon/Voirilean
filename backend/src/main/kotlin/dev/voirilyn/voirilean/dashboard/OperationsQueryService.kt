package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import kotlinx.datetime.Clock

data class MonitorWorkloadBundle(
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
    suspend fun getOperationsSnapshot(includePrivateUserInfo: Boolean = false): OperationsSnapshot {
        val nowSec = Clock.System.now().epochSeconds
        val activeJobs = jobs.listActiveSummaries()
        val recentJobs = jobs.listRecentFinishedSummaries(100)
        val rawClaims = sessions.listActiveWithDetails()
        val activeClaims = if (includePrivateUserInfo) rawClaims else rawClaims.map { it.copy(ownerEmail = null) }
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (activeJobs.map { it.userId } + recentJobs.map { it.userId }).distinct()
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
        val formalRecent = recentJobs
            .filter { it.kind.isFormalAcceptance() }
            .take(50)
            .map { toOpsJobRow(it, nodes, userMap, cardMap) }
        val ordinaryRecent = recentJobs
            .filterNot { it.kind.isFormalAcceptance() }
            .take(50)
            .map { toOpsJobRow(it, nodes, userMap, cardMap) }

        val liveNodes = workerRegistry.listLive().filter { it.enabled }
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
    suspend fun getMonitorWorkload(includePrivateUserInfo: Boolean = false): MonitorWorkloadBundle {
        val activeJobs = jobs.listActiveSummaries()
        val recentJobs = jobs.listRecentFinishedSummaries(100)
        val rawClaims = sessions.listActiveWithDetails()
        val activeClaims = if (includePrivateUserInfo) rawClaims else rawClaims.map { it.copy(ownerEmail = null) }
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (activeJobs.map { it.userId } + recentJobs.map { it.userId }).distinct()
        val userMap = users.findByIds(userIds)
        val cardIds = (activeJobs.map { it.cardId } + recentJobs.map { it.cardId }).distinct()
        val cardMap = cards.findBriefMapByIds(cardIds)

        val activeRows = activeJobs.map { toOpsJobRow(it, nodes, userMap, cardMap) }
        val recentRows = recentJobs.map { toOpsJobRow(it, nodes, userMap, cardMap) }

        val assignedActive = activeRows.filter { it.workerNodeId != null }
        val unassignedActive = activeRows.filter { it.workerNodeId == null }.sortedBy { it.createdAt }

        val activeByNode = assignedActive.groupBy { it.workerNodeId!! }
        val recentByNode = recentRows
            .filter { it.workerNodeId != null }
            .groupBy { it.workerNodeId!! }
            .mapValues { (_, list) -> list.take(12) }

        val assignedSessionIds = assignedActive.map { it.sessionId }.toSet()
        val idleClaims = activeClaims.filter { it.sessionId !in assignedSessionIds }

        val queuedAcc = activeJobs.count { it.kind.isFormalAcceptance() && it.state == JobState.QUEUED }
        val queuedDiag = activeJobs.count { !it.kind.isFormalAcceptance() && it.state == JobState.QUEUED }

        return MonitorWorkloadBundle(
            activeByNode = activeByNode,
            recentByNode = recentByNode,
            unassignedJobs = unassignedActive,
            idleClaims = idleClaims,
            queuedAcceptanceCount = queuedAcc,
            queuedDiagnosticCount = queuedDiag,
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
