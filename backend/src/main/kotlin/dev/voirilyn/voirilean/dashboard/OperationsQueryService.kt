package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.JobAttemptProgressTracker
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock

private data class ActiveWorkload(
    val activeJobs: List<JobSummary>,
    val recentJobs: Slice<JobSummary>,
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
    private val projects: Projects,
    private val jobLogStore: JobLogStore,
    private val progressTracker: JobAttemptProgressTracker,
) {
    private suspend fun loadActiveWorkload(
        begin: Long = 0L,
        count: Int = 100,
        projectId: ProjectId? = null,
    ): ActiveWorkload {
        val activeJobs = jobs.listActiveSummaries(includeLog = false)
        val recentJobs = jobs.listFinishedSummariesSlice(begin, count, projectId)
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (activeJobs.mapNotNull { it.userId } + recentJobs.list.mapNotNull { it.userId }).distinct()
        val userMap = users.findByIds(userIds)
        val cardIds = (activeJobs.mapNotNull { it.cardId } + recentJobs.list.mapNotNull { it.cardId }).distinct()
        val cardMap = cards.findBriefMapByIds(cardIds)

        val activeRows = activeJobs
            .sortedBy { it.createdAt }
            .map { toOpsJobRow(it, nodes, userMap, cardMap, progressTracker.getActiveStepBrief(it.id.value)) }

        return ActiveWorkload(activeJobs, recentJobs, nodes, userMap, cardMap, activeRows)
    }

    suspend fun getPanelJobDetail(jobId: JobId): PanelJobDetailResponse {
        val summary = jobs.findSummaryById(jobId, includeLog = false)
            ?: finishCall(HttpStatus.NotFound.subStatus("作业不存在"))
        val project = projects.findById(summary.projectId)
        val card = summary.cardId?.let { cards.findBriefMapByIds(listOf(it))[it] }
        val owner = summary.userId?.let { users.findByIds(listOf(it))[it] }
        val rawHistory = jobs.findAttemptHistory(jobId)

        val nodeIds = buildSet {
            summary.workerNodeId?.let { add(it) }
            for (att in rawHistory) {
                att.workerNodeId?.toWorkerNodeIdOrNull()?.let { add(it) }
            }
        }.toList()
        val nodeMap = if (nodeIds.isNotEmpty()) workerNodes.findByIds(nodeIds) else emptyMap()
        val latestWorkerName = summary.workerNodeId?.let { nodeMap[it]?.nodeName }

        val liveSteps = if (!summary.state.isTerminal()) {
            progressTracker.getLiveSteps(jobId.value, summary.attempt)
        } else null
        val attempts: List<JobAttemptRecord> = if (rawHistory.isEmpty()) {
            val createdSec = summary.createdAt.epochSeconds
            val defaultSteps = JobAttemptProgressTracker.defaultStepsForKind(summary.kind, createdSec)
            val steps = liveSteps ?: if (summary.state.isTerminal()) {
                JobAttemptProgressTracker.finalizeSteps(
                    defaultSteps,
                    summary.state,
                    summary.failureReason,
                    summary.finishedAt?.epochSeconds ?: createdSec,
                )
            } else {
                defaultSteps
            }
            listOf(
                JobAttemptRecord(
                    attempt = summary.attempt.coerceAtLeast(1),
                    rebaseAttempt = summary.rebaseAttempt,
                    state = mapJobState(summary),
                    phase = summary.phase.name.lowercase(),
                    workerNodeId = summary.workerNodeId?.value,
                    workerNodeName = latestWorkerName,
                    slotIndex = summary.slotIndex,
                    buildSeedUsed = summary.buildSeedUsed,
                    exitCode = summary.exitCode,
                    failureReason = summary.failureReason,
                    createdAt = createdSec,
                    startedAt = summary.startedAt?.epochSeconds,
                    finishedAt = summary.finishedAt?.epochSeconds,
                    durationMs = summary.durationMs,
                    prepareMs = summary.prepareMs,
                    buildMs = summary.buildMs,
                    auditMs = summary.auditMs,
                    steps = steps,
                )
            )
        } else {
            rawHistory.map { att ->
                val resolvedWorker = att.workerNodeName
                    ?: att.workerNodeId?.toWorkerNodeIdOrNull()?.let { nodeMap[it]?.nodeName }
                if (att.attempt == summary.attempt && liveSteps != null) {
                    att.copy(
                        workerNodeName = resolvedWorker,
                        phase = summary.phase.name.lowercase(),
                        steps = liveSteps,
                    )
                } else {
                    att.copy(workerNodeName = resolvedWorker)
                }
            }.sortedByDescending { it.attempt }
        }

        val defaultCardCode = summary.cardId?.cardCode() ?: if (summary.kind.isRebuild()) "REBUILD" else ""
        val defaultCardTitle = if (summary.kind.isRebuild()) "项目全量编译校验与缓存预热" else defaultCardCode
        val defaultOwnerUser = owner?.username ?: if (summary.kind.isRebuild() && summary.userId == null) "console" else null
        val defaultOwnerDisplay = owner?.displayName ?: owner?.username ?: if (summary.kind.isRebuild() && summary.userId == null) "Server Console" else null

        return PanelJobDetailResponse(
            id = summary.id.value,
            projectId = summary.projectId.value,
            projectSlug = project?.slug ?: summary.projectId.value,
            projectTitle = project?.title ?: summary.projectId.value,
            cardCode = card?.code ?: defaultCardCode,
            cardTitle = card?.title ?: defaultCardTitle,
            sessionId = summary.sessionId?.value,
            kind = summary.kind,
            state = mapJobState(summary),
            phase = summary.phase.name.lowercase(),
            ownerUsername = defaultOwnerUser,
            ownerDisplayName = defaultOwnerDisplay,
            workerNodeId = summary.workerNodeId?.value,
            workerNodeName = latestWorkerName,
            slotIndex = summary.slotIndex,
            targetPaths = summary.targetPaths,
            targetMainlineRevisionSeq = summary.targetMainlineRevisionSeq,
            publishedRevisionSeq = summary.publishedRevisionSeq,
            buildSeedUsed = summary.buildSeedUsed,
            attempt = summary.attempt,
            rebaseAttempt = summary.rebaseAttempt,
            exitCode = summary.exitCode,
            failureReason = summary.failureReason,
            waitMs = summary.startedAt?.let { (it - summary.createdAt).inWholeMilliseconds.coerceAtLeast(0L) },
            prepareMs = summary.prepareMs,
            buildMs = summary.buildMs,
            auditMs = summary.auditMs,
            durationMs = summary.durationMs,
            createdAt = summary.createdAt.epochSeconds,
            startedAt = summary.startedAt?.epochSeconds,
            finishedAt = summary.finishedAt?.epochSeconds,
            attempts = attempts,
        )
    }

    suspend fun getOperationsSnapshot(
        begin: Long = 0L,
        count: Int = 50,
        projectId: ProjectId? = null,
    ): OperationsSnapshot {
        val nowSec = Clock.System.now().epochSeconds
        val w = loadActiveWorkload(begin, count, projectId)
        val activeClaims = sessions.listActiveWithDetails()
        val recentJobs = w.recentJobs.map { toOpsJobRow(it, w.nodes, w.userMap, w.cardMap) }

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
            activeJobs = w.activeRows,
            recentJobs = recentJobs,
            claims = activeClaims,
        )
    }

    /** Lightweight per-node workload view for `/api/monitor` without bundling the full `OperationsSnapshot`. */
    suspend fun getMonitorWorkload(): MonitorWorkloadBundle {
        val w = loadActiveWorkload()
        val activeClaims = sessions.listActiveWithDetails()

        val recentByNode = w.recentJobs.list
            .filter { it.workerNodeId != null }
            .groupBy { it.workerNodeId!!.value }
            .mapValues { (_, list) -> list.take(12).map { toOpsJobRow(it, w.nodes, w.userMap, w.cardMap) } }

        val (assignedActive, unassignedActive) = w.activeRows.partition { it.workerNodeId != null }
        val activeJobSessionIds = w.activeRows.mapNotNull { it.sessionId }.toSet()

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
            activeStep: JobAttemptProgressTracker.ActiveStepBrief? = null,
        ): OpsJobRow {
            val owner = j.userId?.let { userMap[it] }
            val card = j.cardId?.let { cardMap[it] }
            val defaultCardCode = j.cardId?.cardCode() ?: if (j.kind.isRebuild()) "REBUILD" else ""
            val defaultCardTitle = if (j.kind.isRebuild()) "项目全量编译校验与缓存预热" else defaultCardCode
            val defaultOwnerUser = owner?.username ?: if (j.kind.isRebuild() && j.userId == null) "console" else null
            val defaultOwnerDisplay = owner?.displayName ?: owner?.username ?: if (j.kind.isRebuild() && j.userId == null) "Server Console" else null
            return OpsJobRow(
                id = j.id.value,
                projectId = j.projectId.value,
                cardCode = card?.code ?: defaultCardCode,
                cardTitle = card?.title ?: defaultCardTitle,
                sessionId = j.sessionId?.value,
                kind = j.kind,
                state = mapJobState(j),
                phase = j.phase.name.lowercase(),
                ownerUsername = defaultOwnerUser,
                ownerDisplayName = defaultOwnerDisplay,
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
                activeStepLabel = activeStep?.label,
                activeStepProgressCurrent = activeStep?.progressCurrent,
                activeStepProgressTotal = activeStep?.progressTotal,
                activeStepProgressUnit = activeStep?.progressUnit,
            )
        }
    }
}
