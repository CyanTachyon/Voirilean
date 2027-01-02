package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.JobAttemptProgressTracker
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import kotlin.time.Duration.Companion.seconds

data class MonitorWorkloadBundle(
    val nodes: List<WorkerNodeRecord>,
    val ownerMap: Map<UserId, UserRecord>,
    val activeByNode: Map<String, List<MonitorActiveJob>>,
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
    private val progressTracker: JobAttemptProgressTracker,
    private val agentRuns: AgentRuns,
) {
    suspend fun getPanelJobDetail(jobId: JobId): PanelJobDetailResponse {
        val summary = jobs.findSummaryById(jobId)
            ?: finishCall(HttpStatus.NotFound.subStatus("作业不存在"))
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

        val resolvedPhase = progressTracker.resolvePhase(jobId.value, summary.state)
        val liveSteps = if (!summary.state.isTerminal()) {
            progressTracker.getLiveSteps(jobId.value, summary.attempt)
        } else null
        val attempts = rawHistory.map { att ->
            val resolvedWorker = att.workerNodeName
                ?: att.workerNodeId?.toWorkerNodeIdOrNull()?.let { nodeMap[it]?.nodeName }
            if (att.attempt == summary.attempt && liveSteps != null) {
                att.copy(
                    workerNodeName = resolvedWorker,
                    phase = resolvedPhase.name.lowercase(),
                    steps = liveSteps,
                )
            } else {
                att.copy(workerNodeName = resolvedWorker)
            }
        }.sortedByDescending { it.attempt }

        val userMap = owner?.let { mapOf(it.id to it) }.orEmpty()
        val cardMap = if (summary.cardId != null && card != null) mapOf(summary.cardId to card) else emptyMap()
        val jobRow = toOpsJobRow(
            j = summary,
            nodes = nodeMap,
            userMap = userMap,
            cardMap = cardMap,
            phase = resolvedPhase,
            activeStep = if (!summary.state.isTerminal()) progressTracker.getActiveStepBrief(jobId.value) else null,
        )

        return PanelJobDetailResponse(
            job = jobRow,
            targetPaths = summary.targetPaths,
            attempts = attempts,
        )
    }

    suspend fun getOperationsSnapshot(
        projectId: ProjectId? = null,
    ): OperationsSnapshot {
        val nowInstant = Clock.System.now()
        val nowSec = nowInstant.epochSeconds
        val outcomeSince = nowInstant - 30.seconds
        val activeJobs = jobs.listActiveSummaries()
        val nodes = workerNodes.findByIds(activeJobs.mapNotNull { it.workerNodeId }.distinct())
        val userMap = users.findByIds(activeJobs.mapNotNull { it.userId }.distinct())
        val cardMap = cards.findBriefMapByIds(activeJobs.mapNotNull { it.cardId }.distinct())
        val activeAgentBySession = agentRuns.listActive().mapNotNull { r -> r.currentSessionId?.value?.let { it to r } }.toMap()
        val activeRows = activeJobs
            .sortedBy { it.createdAt }
            .map {
                toOpsJobRow(
                    it, nodes, userMap, cardMap,
                    phase = progressTracker.resolvePhase(it.id.value, it.state),
                    activeStep = progressTracker.getActiveStepBrief(it.id.value),
                    agentRun = activeAgentBySession[it.sessionId?.value],
                )
            }
        val activeClaims = sessions.listActiveWithDetails().map { c ->
            val run = activeAgentBySession[c.sessionId]
            if (run != null) c.copy(agentRunId = run.id, agentModel = run.model) else c
        }

        val liveNodes = workerRegistry.listOnlineEnabledWorkers(nowSec)
        val warnings = mutableListOf<String>()
        if (liveNodes.none { it.allowsJobKind(JobKind.LEAN) }) warnings.add("当前无在线诊断 Worker (allowDiagnostic=true)")
        if (liveNodes.none { it.allowsJobKind(JobKind.SPLIT_TYPECHECK) }) warnings.add("当前无在线拆卡/预检 Worker (trusted & allowTypecheck)")
        if (liveNodes.none { it.allowsJobKind(JobKind.ACCEPTANCE) }) warnings.add("当前无在线正式验收 Worker (trusted & allowAcceptance)")

        return OperationsSnapshot(
            observedAt = nowSec,
            totalSlots = liveNodes.sumOf { it.configuredSlots },
            onlineWorkers = liveNodes.size,
            warnings = warnings,
            activeJobs = activeRows,
            claims = activeClaims,
            readyCards = cards.listReadyCardRows(projectId),
            finishedJobsCount = jobs.countFinished(projectId),
            recentSessionOutcomes = sessions.listRecentTerminalOutcomes(outcomeSince, projectId),
            recentJobOutcomes = jobs.listRecentTerminalOutcomes(outcomeSince, projectId),
        )
    }

    suspend fun getOperationsHistory(
        begin: Long = 0L,
        count: Int = 50,
        projectId: ProjectId? = null,
        lane: String = "all",
        state: String = "all",
        domino: Boolean? = null,
        searchQuery: String? = null,
    ): Slice<OpsJobRow> {
        val slice = jobs.listFinishedSummariesSlice(begin, count, projectId, lane, state, domino, searchQuery)
        val nodes = workerNodes.findByIds(slice.list.mapNotNull { it.workerNodeId }.distinct())
        val userMap = users.findByIds(slice.list.mapNotNull { it.userId }.distinct())
        val cardMap = cards.findBriefMapByIds(slice.list.mapNotNull { it.cardId }.distinct())
        return slice.map { toOpsJobRow(it, nodes, userMap, cardMap) }
    }

    /** Lightweight per-node workload view for `/api/monitor` (3 minimal queries, no finished-job or session JOINs). */
    suspend fun getMonitorWorkload(): MonitorWorkloadBundle {
        val allNodes = workerNodes.listAll()
        val ownerMap = users.findByIds(allNodes.mapNotNull { it.ownerUserId }.distinct())
        val activeJobs = jobs.listActiveSummaries()
        val activeByNode = activeJobs
            .filter { it.workerNodeId != null }
            .sortedBy { it.createdAt }
            .groupBy(
                keySelector = { it.workerNodeId!!.value },
                valueTransform = { j ->
                    MonitorActiveJob(
                        id = j.id.value,
                        projectId = j.projectId.value,
                        cardCode = j.cardId?.cardCode() ?: if (j.kind.isRebuild()) "REBUILD" else "",
                        kind = j.kind,
                        phase = progressTracker.resolvePhase(j.id.value, j.state).name.lowercase(),
                    )
                },
            )
        return MonitorWorkloadBundle(
            nodes = allNodes,
            ownerMap = ownerMap,
            activeByNode = activeByNode,
            queuedAcceptanceCount = activeJobs.count { it.kind.isFormalAcceptance() && it.state == JobState.QUEUED },
            queuedDiagnosticCount = activeJobs.count { !it.kind.isFormalAcceptance() && it.state == JobState.QUEUED },
        )
    }

    companion object {
        fun toOpsJobRow(
            j: JobSummary,
            nodes: Map<WorkerNodeId, WorkerNodeRecord>,
            userMap: Map<UserId, UserRecord>,
            cardMap: Map<CardId, CardBrief>,
            phase: JobPhase = when {
                j.state.isTerminal() -> JobPhase.FINISHED
                j.state == JobState.QUEUED -> JobPhase.QUEUED
                else -> JobPhase.SYNCING
            },
            activeStep: JobAttemptProgressTracker.ActiveStepBrief? = null,
            agentRun: AgentRunSummary? = null,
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
                state = j.state.name.lowercase(),
                phase = phase.name.lowercase(),
                ownerUsername = defaultOwnerUser,
                ownerDisplayName = defaultOwnerDisplay,
                workerNodeName = j.workerNodeId?.let { nodes[it]?.nodeName },
                targetPath = j.targetPaths.firstOrNull(),
                attempt = j.attempt,
                exitCode = j.exitCode,
                failureReason = j.failureReason,
                publishedRevisionSeq = j.publishedRevisionSeq,
                autoDomino = j.autoDomino,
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
                activeStepStartedAt = activeStep?.startedAt,
                agentRunId = agentRun?.id,
                agentModel = agentRun?.model,
            )
        }
    }
}
