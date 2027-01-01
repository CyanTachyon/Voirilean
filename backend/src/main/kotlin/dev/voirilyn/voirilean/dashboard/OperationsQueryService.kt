package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.Slice
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.JobAttemptProgressTracker
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.*
import kotlin.math.ln
import kotlin.math.round
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

data class MonitorWorkloadBundle(
    val nodes: List<WorkerNodeRecord>,
    val ownerMap: Map<UserId, UserRecord>,
    val activeByNode: Map<String, List<MonitorActiveJob>>,
    val queuedAcceptanceCount: Int,
    val queuedDiagnosticCount: Int,
)

data class PulseProjectRow(
    val id: ProjectId,
    val status: ProjectStatus,
    val createdAt: Instant,
)

data class PulseActiveSessionRow(
    val id: SessionId,
    val projectId: ProjectId,
)

data class PulseAgentRunRow(
    val id: String,
    val projectId: ProjectId?,
    val currentSessionId: SessionId?,
    val status: AgentRunStatus,
    val totalTokens: Long,
    val elapsedMs: Long,
    val rounds: List<AgentRunRoundMeta>,
    val startedAt: Instant?,
    val finishedAt: Instant?,
    val createdAt: Instant,
)

data class PulseFrontierCardRow(
    val projectId: ProjectId,
    val code: String,
    val title: String,
    val kind: CardKind,
    val status: CardStatus,
    val priority: Int,
)

data class AdminInboxCardRow(
    val projectId: ProjectId,
    val projectTitle: String,
    val cardCode: String,
    val title: String,
    val kind: CardKind,
    val status: CardStatus,
    val updatedAt: Instant,
)

data class AdminInboxDepRequestRow(
    val id: DependencyRequestId,
    val projectId: ProjectId,
    val projectTitle: String,
    val dependsOnProjectId: ProjectId,
    val reason: String,
    val requestedByUsername: String?,
    val createdAt: Instant,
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
    private data class PulseQuerySnapshot(
        val projects: List<PulseProjectRow>,
        val cardCountsByProject: Map<ProjectId, Pair<Int, Int>>,
        val activeSessions: List<PulseActiveSessionRow>,
        val activeJobsByProject: Map<ProjectId, Int>,
        val totalTokens: Long,
        val recentOrActiveRuns: List<PulseAgentRunRow>,
        val frontierCards: List<PulseFrontierCardRow>,
    )

    suspend fun getGlobalPulse(now: Instant = Clock.System.now()): GlobalPulseResponse {
        val oneHourAgo = now - 1.hours
        val snap = SqlDatabase.txRepeatableReadOnly {
            val projectRows = Projects.ProjectTable
                .select(Projects.ProjectTable.id, Projects.ProjectTable.status, Projects.ProjectTable.createdAt)
                .map { row ->
                    PulseProjectRow(
                        id = row[Projects.ProjectTable.id].value,
                        status = row[Projects.ProjectTable.status],
                        createdAt = row[Projects.ProjectTable.createdAt],
                    )
                }

            val cardCounts = cards.countSummaryByProject(null)

            val activeSessionRows = Sessions.SessionTable
                .select(Sessions.SessionTable.id, Sessions.SessionTable.projectId)
                .where { Sessions.SessionTable.state eq SessionState.ACTIVE }
                .map { row ->
                    PulseActiveSessionRow(
                        id = row[Sessions.SessionTable.id].value,
                        projectId = row[Sessions.SessionTable.projectId],
                    )
                }

            val activeJobCntExpr = Jobs.JobTable.id.count()
            val activeJobsByProject = Jobs.JobTable
                .select(Jobs.JobTable.projectId, activeJobCntExpr)
                .where { Jobs.JobTable.state inList ACTIVE_JOB_STATES }
                .groupBy(Jobs.JobTable.projectId)
                .associate { row -> row[Jobs.JobTable.projectId] to row[activeJobCntExpr].toInt() }

            val sumPrompt = AgentRuns.AgentRunTable.promptTokens.sum()
            val sumCompletion = AgentRuns.AgentRunTable.completionTokens.sum()
            val sumCached = AgentRuns.AgentRunTable.cachedTokens.sum()
            val sumCacheWrite = AgentRuns.AgentRunTable.cacheWriteTokens.sum()
            val tokenRow = AgentRuns.AgentRunTable
                .select(sumPrompt, sumCompletion, sumCached, sumCacheWrite)
                .singleOrNull()
            val totalTokens = (
                (tokenRow?.get(sumPrompt) ?: 0L) +
                    (tokenRow?.get(sumCompletion) ?: 0L) +
                    (tokenRow?.get(sumCached) ?: 0L) +
                    (tokenRow?.get(sumCacheWrite) ?: 0L)
                ).coerceAtLeast(0L)

            val runRows = AgentRuns.AgentRunTable
                .select(
                    AgentRuns.AgentRunTable.id,
                    AgentRuns.AgentRunTable.projectId,
                    AgentRuns.AgentRunTable.currentSessionId,
                    AgentRuns.AgentRunTable.status,
                    AgentRuns.AgentRunTable.promptTokens,
                    AgentRuns.AgentRunTable.completionTokens,
                    AgentRuns.AgentRunTable.cachedTokens,
                    AgentRuns.AgentRunTable.cacheWriteTokens,
                    AgentRuns.AgentRunTable.elapsedMs,
                    AgentRuns.AgentRunTable.roundsJson,
                    AgentRuns.AgentRunTable.startedAt,
                    AgentRuns.AgentRunTable.finishedAt,
                    AgentRuns.AgentRunTable.createdAt,
                )
                .where {
                    (AgentRuns.AgentRunTable.status inList ACTIVE_AGENT_STATUSES) or
                        (AgentRuns.AgentRunTable.finishedAt greaterEq oneHourAgo) or
                        (AgentRuns.AgentRunTable.finishedAt.isNull() and (AgentRuns.AgentRunTable.createdAt greaterEq oneHourAgo))
                }
                .map { row ->
                    val runTotal = (
                        row[AgentRuns.AgentRunTable.promptTokens] +
                            row[AgentRuns.AgentRunTable.completionTokens] +
                            row[AgentRuns.AgentRunTable.cachedTokens] +
                            row[AgentRuns.AgentRunTable.cacheWriteTokens]
                        ).coerceAtLeast(0L)
                    PulseAgentRunRow(
                        id = row[AgentRuns.AgentRunTable.id],
                        projectId = row[AgentRuns.AgentRunTable.projectId],
                        currentSessionId = row[AgentRuns.AgentRunTable.currentSessionId],
                        status = row[AgentRuns.AgentRunTable.status],
                        totalTokens = runTotal,
                        elapsedMs = row[AgentRuns.AgentRunTable.elapsedMs],
                        rounds = row[AgentRuns.AgentRunTable.roundsJson],
                        startedAt = row[AgentRuns.AgentRunTable.startedAt],
                        finishedAt = row[AgentRuns.AgentRunTable.finishedAt],
                        createdAt = row[AgentRuns.AgentRunTable.createdAt],
                    )
                }

            val frontierRows = Cards.CardTable
                .innerJoin(Projects.ProjectTable, { Cards.CardTable.projectId }, { Projects.ProjectTable.id })
                .select(
                    Cards.CardTable.projectId,
                    Cards.CardTable.code,
                    Cards.CardTable.title,
                    Cards.CardTable.kind,
                    Cards.CardTable.status,
                    Cards.CardTable.priority,
                )
                .where {
                    (Cards.CardTable.status inList FRONTIER_CARD_STATUSES) and
                        (Projects.ProjectTable.status neq ProjectStatus.ARCHIVED)
                }
                .map { row ->
                    PulseFrontierCardRow(
                        projectId = row[Cards.CardTable.projectId],
                        code = row[Cards.CardTable.code],
                        title = row[Cards.CardTable.title],
                        kind = row[Cards.CardTable.kind],
                        status = row[Cards.CardTable.status],
                        priority = row[Cards.CardTable.priority],
                    )
                }

            PulseQuerySnapshot(
                projects = projectRows,
                cardCountsByProject = cardCounts,
                activeSessions = activeSessionRows,
                activeJobsByProject = activeJobsByProject,
                totalTokens = totalTokens,
                recentOrActiveRuns = runRows,
                frontierCards = frontierRows,
            )
        }

        val onlineWorkersCount = workerRegistry.listOnlineEnabledWorkers(now.epochSeconds).size
        return aggregateGlobalPulse(
            projects = snap.projects,
            cardCountsByProject = snap.cardCountsByProject,
            activeSessions = snap.activeSessions,
            activeJobsByProject = snap.activeJobsByProject,
            onlineWorkersCount = onlineWorkersCount,
            totalTokens = snap.totalTokens,
            recentOrActiveRuns = snap.recentOrActiveRuns,
            frontierCards = snap.frontierCards,
            now = now,
        )
    }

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
        val nowSec = Clock.System.now().epochSeconds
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

    /** Pending approvals & dependency requests across projects managed by caller (`managedProjectIds == null` means global ADMIN). */
    suspend fun getAdminInbox(managedProjectIds: Set<ProjectId>?): AdminInboxResponse {
        if (managedProjectIds != null && managedProjectIds.isEmpty()) {
            return AdminInboxResponse(totalPendingCount = 0)
        }
        val (cardRows, depRows) = SqlDatabase.txRepeatableReadOnly {
            val scopeIds = managedProjectIds?.toList()
            val pendingCards = Cards.CardTable
                .innerJoin(Projects.ProjectTable, { Cards.CardTable.projectId }, { Projects.ProjectTable.id })
                .select(
                    Cards.CardTable.projectId,
                    Projects.ProjectTable.title,
                    Cards.CardTable.code,
                    Cards.CardTable.title,
                    Cards.CardTable.kind,
                    Cards.CardTable.status,
                    Cards.CardTable.updatedAt,
                )
                .where {
                    val base = Cards.CardTable.status inList ADMIN_INBOX_CARD_STATUSES
                    if (scopeIds != null) base and (Cards.CardTable.projectId inList scopeIds) else base
                }
                .map { row ->
                    AdminInboxCardRow(
                        projectId = row[Cards.CardTable.projectId],
                        projectTitle = row[Projects.ProjectTable.title],
                        cardCode = row[Cards.CardTable.code],
                        title = row[Cards.CardTable.title],
                        kind = row[Cards.CardTable.kind],
                        status = row[Cards.CardTable.status],
                        updatedAt = row[Cards.CardTable.updatedAt],
                    )
                }

            val reqTable = ProjectDependencyRequests.ProjectDependencyRequestTable
            val pendingDepQuery = reqTable
                .innerJoin(Projects.ProjectTable, { reqTable.projectId }, { Projects.ProjectTable.id })
                .leftJoin(Users.UserTable, { reqTable.requestedByUserId }, { Users.UserTable.id })
                .select(
                    reqTable.id,
                    reqTable.projectId,
                    Projects.ProjectTable.title,
                    reqTable.dependsOnProjectId,
                    reqTable.reason,
                    reqTable.createdAt,
                    Users.UserTable.username,
                )
                .where {
                    val base = reqTable.status eq DependencyRequestStatus.PENDING
                    if (scopeIds != null) base and (reqTable.projectId inList scopeIds) else base
                }
            val pendingDeps = pendingDepQuery.map { row ->
                AdminInboxDepRequestRow(
                    id = row[reqTable.id].value,
                    projectId = row[reqTable.projectId],
                    projectTitle = row[Projects.ProjectTable.title],
                    dependsOnProjectId = row[reqTable.dependsOnProjectId],
                    reason = row[reqTable.reason],
                    requestedByUsername = row.getOrNull(Users.UserTable.username),
                    createdAt = row[reqTable.createdAt],
                )
            }

            pendingCards to pendingDeps
        }
        return aggregateAdminInbox(cardRows, depRows, managedProjectIds)
    }

    companion object {
        const val MAX_FRONTIER_CARDS_PER_PROJECT = 12

        val ADMIN_INBOX_CARD_STATUSES: List<CardStatus> = listOf(
            CardStatus.PENDING_APPROVAL,
            CardStatus.NEEDS_HUMAN_REVIEW,
        )

        fun aggregateAdminInbox(
            cardRows: List<AdminInboxCardRow>,
            depRows: List<AdminInboxDepRequestRow>,
            managedProjectIds: Set<ProjectId>? = null,
        ): AdminInboxResponse {
            val cards = cardRows
                .asSequence()
                .filter { it.status in ADMIN_INBOX_CARD_STATUSES }
                .filter { managedProjectIds == null || it.projectId in managedProjectIds }
                .sortedWith(
                    compareBy<AdminInboxCardRow>(
                        { if (it.status == CardStatus.PENDING_APPROVAL) 0 else 1 },
                        { -it.updatedAt.toEpochMilliseconds() },
                        { it.projectId.value },
                        { it.cardCode },
                    ),
                )
                .map { r ->
                    AdminInboxCardItem(
                        projectId = r.projectId.value,
                        projectTitle = r.projectTitle,
                        cardCode = r.cardCode,
                        title = r.title,
                        kind = r.kind,
                        status = r.status,
                        updatedAt = r.updatedAt.toString(),
                    )
                }
                .toList()

            val deps = depRows
                .asSequence()
                .filter { managedProjectIds == null || it.projectId in managedProjectIds }
                .sortedWith(
                    compareBy<AdminInboxDepRequestRow>(
                        { -it.createdAt.toEpochMilliseconds() },
                        { it.id.value },
                    ),
                )
                .map { r ->
                    AdminInboxDepRequestItem(
                        id = r.id.value,
                        projectId = r.projectId.value,
                        projectTitle = r.projectTitle,
                        dependsOnProjectId = r.dependsOnProjectId.value,
                        reason = r.reason,
                        requestedByUsername = r.requestedByUsername,
                        createdAt = r.createdAt.toString(),
                    )
                }
                .toList()

            return AdminInboxResponse(
                totalPendingCount = cards.size + deps.size,
                pendingCards = cards,
                dependencyRequests = deps,
            )
        }

        val HOSTED_ACTIVE_AGENT_STATUSES: Set<AgentRunStatus> = setOf(
            AgentRunStatus.QUEUED,
            AgentRunStatus.STARTING,
            AgentRunStatus.RUNNING,
        )

        private val ACTIVE_AGENT_STATUSES: List<AgentRunStatus> =
            AgentRunStatus.entries.filter { it.isActive() }

        private val ACTIVE_JOB_STATES: List<JobState> = listOf(
            JobState.QUEUED,
            JobState.DISPATCHING,
            JobState.RUNNING,
        )

        private val FRONTIER_CARD_STATUSES: List<CardStatus> = listOf(
            CardStatus.ACTIVE,
            CardStatus.READY,
        )

        internal fun overlapFractionInWindow(
            segStart: Instant,
            segEnd: Instant,
            windowStart: Instant,
            windowEnd: Instant,
        ): Double {
            if (windowEnd <= windowStart) return 0.0
            val clampedEnd = if (segEnd < segStart) segStart else segEnd
            val segMs = (clampedEnd - segStart).inWholeMilliseconds
            if (segMs <= 0L) {
                return if (clampedEnd > windowStart && clampedEnd <= windowEnd) 1.0 else 0.0
            }
            if (clampedEnd <= windowStart || segStart >= windowEnd) return 0.0
            val ovStart = maxOf(segStart, windowStart)
            val ovEnd = minOf(clampedEnd, windowEnd)
            val ovMs = (ovEnd - ovStart).inWholeMilliseconds.coerceAtLeast(0L)
            return (ovMs.toDouble() / segMs.toDouble()).coerceIn(0.0, 1.0)
        }

        internal fun computeProjectActiveWeight(
            activeSessions: Int,
            activeJobs: Int,
            unattachedHostedRuns: Int,
            recentTokens1h: Long,
        ): Double {
            val sessionsScore = activeSessions.coerceAtLeast(0) * 1.0
            val jobsScore = activeJobs.coerceAtLeast(0) * 1.2
            val queuedRunScore = unattachedHostedRuns.coerceAtLeast(0) * 0.6
            val tokenScore = if (recentTokens1h > 0L) ln(1.0 + recentTokens1h.toDouble() / 25_000.0) else 0.0
            val raw = sessionsScore + jobsScore + queuedRunScore + tokenScore
            if (raw <= 0.0) return 0.0
            val normalized = (raw / (raw + 2.5)).coerceIn(0.0, 1.0)
            return round(normalized * 10_000.0) / 10_000.0
        }

        fun aggregateGlobalPulse(
            projects: List<PulseProjectRow>,
            cardCountsByProject: Map<ProjectId, Pair<Int, Int>>,
            activeSessions: List<PulseActiveSessionRow>,
            activeJobsByProject: Map<ProjectId, Int>,
            onlineWorkersCount: Int,
            totalTokens: Long,
            recentOrActiveRuns: List<PulseAgentRunRow>,
            frontierCards: List<PulseFrontierCardRow>,
            now: Instant = Clock.System.now(),
        ): GlobalPulseResponse {
            val windowStart = now - 1.hours
            val sessionProjectById = activeSessions.associate { it.id to it.projectId }
            val activeSessionsByProject = activeSessions.groupingBy { it.projectId }.eachCount()

            var hostedActiveCount = 0
            val hostedSessionIds = HashSet<SessionId>()
            val unattachedHostedRunsByProject = LinkedHashMap<ProjectId, Int>()
            val recentTokensByProject = LinkedHashMap<ProjectId, Long>()
            var rawTokensPerHour = 0L

            for (run in recentOrActiveRuns) {
                val isHostedActive = run.status in HOSTED_ACTIVE_AGENT_STATUSES
                if (isHostedActive) {
                    hostedActiveCount += 1
                    val sid = run.currentSessionId
                    if (sid != null) {
                        hostedSessionIds.add(sid)
                    }
                    if ((sid == null || sid !in sessionProjectById) && run.projectId != null) {
                        unattachedHostedRunsByProject[run.projectId] =
                            (unattachedHostedRunsByProject[run.projectId] ?: 0) + 1
                    }
                }

                val hasTimedTokenRounds = run.rounds.any { it.totalTokens > 0L && it.startedAt != null }
                if (hasTimedTokenRounds) {
                    for (rd in run.rounds) {
                        val rdTokens = rd.totalTokens.coerceAtLeast(0L)
                        if (rdTokens == 0L) continue
                        val rdStart = rd.startedAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: continue
                        val rdEnd = rd.finishedAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
                            ?: if (isHostedActive) now else (run.finishedAt ?: rdStart)
                        val frac = overlapFractionInWindow(rdStart, rdEnd, windowStart, now)
                        val attributed = round(rdTokens * frac).toLong().coerceAtLeast(0L)
                        if (attributed > 0L) {
                            rawTokensPerHour += attributed
                            val pid = rd.projectId?.toProjectIdOrNull()
                                ?: rd.sessionId?.toSessionIdOrNull()?.let { sessionProjectById[it] }
                                ?: run.projectId
                            if (pid != null) {
                                recentTokensByProject[pid] = (recentTokensByProject[pid] ?: 0L) + attributed
                            }
                        }
                    }
                } else if (run.totalTokens > 0L) {
                    val runTokens = run.totalTokens.coerceAtLeast(0L)
                    val wallStart = run.startedAt ?: run.createdAt
                    val runEnd = when {
                        run.finishedAt != null -> run.finishedAt
                        isHostedActive -> now
                        else -> wallStart
                    }
                    val runStart = if (run.elapsedMs > 0L) {
                        when {
                            run.finishedAt != null -> minOf(wallStart, runEnd - run.elapsedMs.milliseconds)
                            isHostedActive -> {
                                val segMs = run.startedAt?.let { (now - it).inWholeMilliseconds.coerceAtLeast(0L) } ?: 0L
                                minOf(wallStart, now - (run.elapsedMs + segMs).milliseconds)
                            }
                            else -> wallStart
                        }
                    } else {
                        wallStart
                    }
                    val frac = overlapFractionInWindow(runStart, runEnd, windowStart, now)
                    val attributed = round(runTokens * frac).toLong().coerceAtLeast(0L)
                    if (attributed > 0L) {
                        rawTokensPerHour += attributed
                        val pid = run.projectId ?: run.currentSessionId?.let { sessionProjectById[it] }
                        if (pid != null) {
                            recentTokensByProject[pid] = (recentTokensByProject[pid] ?: 0L) + attributed
                        }
                    }
                }
            }

            val externalActiveSessionsCount = activeSessions.count { it.id !in hostedSessionIds }
            val activeAgentsCount = hostedActiveCount + externalActiveSessionsCount
            val clampedTotalTokens = totalTokens.coerceAtLeast(0L)
            val clampedTokensPerHour = rawTokensPerHour.coerceIn(0L, clampedTotalTokens)
            val activeJobsCount = activeJobsByProject.values.sumOf { it.coerceAtLeast(0) }
            val totalCards = cardCountsByProject.values.sumOf { it.first.coerceAtLeast(0) }
            val totalCompletedCards = cardCountsByProject.values.sumOf { it.second.coerceAtLeast(0) }

            val frontierByProject = frontierCards
                .asSequence()
                .filter { it.status in FRONTIER_CARD_STATUSES }
                .groupBy { it.projectId }
                .mapValues { (_, list) ->
                    list.sortedWith(
                        compareBy<PulseFrontierCardRow>(
                            { if (it.status == CardStatus.ACTIVE) 0 else 1 },
                            { -it.priority },
                            { it.code },
                        ),
                    )
                        .take(MAX_FRONTIER_CARDS_PER_PROJECT)
                        .map { card ->
                            FrontierCardPulse(
                                code = card.code,
                                title = card.title,
                                kind = card.kind.name,
                                status = card.status.name.lowercase(),
                            )
                        }
                }

            val sortedProjects = projects.sortedWith(
                compareBy<PulseProjectRow>({ it.status.displayOrder() }, { it.createdAt }, { it.id.value }),
            )
            val projectSummaries = sortedProjects.map { p ->
                val pSessions = activeSessionsByProject[p.id] ?: 0
                val pJobs = (activeJobsByProject[p.id] ?: 0).coerceAtLeast(0)
                val pUnattached = unattachedHostedRunsByProject[p.id] ?: 0
                val pRecentTokens = recentTokensByProject[p.id] ?: 0L
                ProjectPulseSummary(
                    projectId = p.id.value,
                    activeWeight = computeProjectActiveWeight(pSessions, pJobs, pUnattached, pRecentTokens),
                    activeSessions = pSessions,
                    activeJobs = pJobs,
                    frontierCards = if (p.status == ProjectStatus.ARCHIVED) emptyList() else frontierByProject[p.id].orEmpty(),
                )
            }

            return GlobalPulseResponse(
                totalTokens = clampedTotalTokens,
                tokensPerHour = clampedTokensPerHour,
                activeAgentsCount = activeAgentsCount,
                onlineWorkersCount = onlineWorkersCount.coerceAtLeast(0),
                activeJobsCount = activeJobsCount,
                totalCompletedCards = totalCompletedCards,
                totalCards = totalCards,
                projects = projectSummaries,
            )
        }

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
