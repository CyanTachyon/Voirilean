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

class OperationsService(
    private val projects: Projects,
    private val sessions: Sessions,
    private val jobs: Jobs,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val cards: Cards,
    private val users: Users,
) {
    private fun mapJobState(job: JobRecord): String = when (job.state) {
        JobState.QUEUED -> "queued"
        JobState.DISPATCHING -> "dispatching"
        JobState.RUNNING -> "running"
        JobState.PASSED -> if (job.kind.isFormalAcceptance()) "integrated" else "passed"
        JobState.FAILED -> "failed"
        JobState.RESOURCE_FAILED -> "resource_failed"
        JobState.CANCELLED -> "cancelled"
    }

    private fun toOpsJobRow(
        j: JobRecord,
        nodes: Map<WorkerNodeId, WorkerNodeRecord>,
        userMap: Map<UserId, UserRecord>,
        cardMap: Map<CardId, CardRecord>,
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

    private fun toWindowSummary(row: JobWindowStatsRow): QueueWindowSummary = QueueWindowSummary(
        total = row.total,
        success = row.passed,
        wait = QueueMeasure(row.waitCount, row.waitMeanSec, row.waitP90Sec),
        run = QueueMeasure(row.runCount, row.runMeanSec, row.runP90Sec),
        prepareMean = row.prepareMeanSec,
        buildMean = row.buildMeanSec,
        auditMean = row.auditMeanSec,
    )

    private fun toSlowJobEntry(
        j: JobRecord,
        nodes: Map<WorkerNodeId, WorkerNodeRecord>,
        userMap: Map<UserId, UserRecord>,
    ): SlowJobEntry {
        val enterMs = j.createdAt.toEpochMilliseconds()
        val startMs = j.startedAt?.toEpochMilliseconds()
        val endMs = j.finishedAt?.toEpochMilliseconds() ?: enterMs
        val waitSec = if (startMs != null && startMs >= enterMs) (startMs - enterMs) / 1000.0 else null
        val runSec = when {
            j.durationMs != null -> j.durationMs / 1000.0
            startMs != null && endMs >= startMs -> (endMs - startMs) / 1000.0
            else -> null
        }
        val totalSec = if (endMs >= enterMs) (endMs - enterMs) / 1000.0 else runSec
        return SlowJobEntry(
            id = j.id.value,
            projectId = j.projectId.value,
            cardCode = j.cardId.cardCode(),
            kind = j.kind,
            state = mapJobState(j),
            ownerUsername = userMap[j.userId]?.username,
            workerNodeName = j.workerNodeId?.let { nodes[it]?.nodeName },
            targetPath = j.targetPaths.firstOrNull(),
            retried = j.attempt > 1,
            finishedAt = (j.finishedAt ?: j.createdAt).epochSeconds,
            waitSec = waitSec,
            runSec = runSec,
            totalSec = totalSec,
            prepareSec = j.prepareMs?.let { it / 1000.0 },
            buildSec = j.buildMs?.let { it / 1000.0 },
            auditSec = j.auditMs?.let { it / 1000.0 },
        )
    }

    suspend fun getOperationsSnapshot(): OperationsSnapshot {
        val nowSec = Clock.System.now().epochSeconds
        val activeJobs = jobs.listActiveJobs() // priority DESC, createdAt ASC
        val recentJobs = jobs.listRecentFinished(100) // finishedAt DESC
        val activeClaims = sessions.listActiveWithDetails()
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (activeJobs.map { it.userId } + recentJobs.map { it.userId }).distinct()
        val userMap = users.findByIds(userIds)
        val cardMap = cards.listAll().associateBy { it.id }

        // Ensure strict FIFO (createdAt ASC) within each lane!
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
    suspend fun getMonitorWorkload(): MonitorWorkloadBundle {
        val activeJobs = jobs.listActiveJobs()
        val recentJobs = jobs.listRecentFinished(100)
        val activeClaims = sessions.listActiveWithDetails()
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (activeJobs.map { it.userId } + recentJobs.map { it.userId }).distinct()
        val userMap = users.findByIds(userIds)
        val cardMap = cards.listAll().associateBy { it.id }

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

    suspend fun getQueueMetrics(): QueueMetricsResponse {
        val nowSec = Clock.System.now().epochSeconds
        val activeJobs = jobs.listActiveJobs()
        val nodes = workerNodes.listAll().associateBy { it.id }
        val cardMap = cards.listAll().associateBy { it.id }

        val windowHours = listOf(1, 24, 168)
        val slowFormalByH = mutableMapOf<Int, List<JobRecord>>()
        val slowOrdByH = mutableMapOf<Int, List<JobRecord>>()
        val allSlowUserIds = hashSetOf<UserId>()
        activeJobs.forEach { allSlowUserIds += it.userId }

        for (h in windowHours) {
            val sf = jobs.listSlowestFinished(h, acceptanceOnly = true, limit = 12)
            val so = jobs.listSlowestFinished(h, acceptanceOnly = false, limit = 12)
            slowFormalByH[h] = sf
            slowOrdByH[h] = so
            sf.forEach { allSlowUserIds += it.userId }
            so.forEach { allSlowUserIds += it.userId }
        }
        val userMap = users.findByIds(allSlowUserIds.toList())

        val formalActive = activeJobs
            .filter { it.kind.isFormalAcceptance() }
            .sortedBy { it.createdAt }
            .map { toOpsJobRow(it, nodes, userMap, cardMap) }
        val ordinaryActive = activeJobs
            .filterNot { it.kind.isFormalAcceptance() }
            .sortedBy { it.createdAt }
            .map { toOpsJobRow(it, nodes, userMap, cardMap) }

        val windows = windowHours.associate { h ->
            val fStats = toWindowSummary(jobs.queryWindowMetrics(h, acceptanceOnly = true))
            val oStats = toWindowSummary(jobs.queryWindowMetrics(h, acceptanceOnly = false))
            val nodeRows = jobs.queryNodeThroughput(h)
            val mergedByNode = nodeRows.groupBy { it.workerNodeId }.entries.map { (wid, list) ->
                val tot = list.sumOf { it.total }
                val pas = list.sumOf { it.passed }
                val weightedAvg = list.mapNotNull { r -> r.avgDurationSec?.let { it * r.total } }
                    .takeIf { it.isNotEmpty() && tot > 0 }
                    ?.sum()?.div(tot)
                val maxP90 = list.mapNotNull { it.p90DurationSec }.maxOrNull()
                NodeThroughputStats(
                    nodeId = wid?.value,
                    nodeName = wid?.let { nodes[it]?.nodeName } ?: "未记录节点",
                    total = tot,
                    passed = pas,
                    failed = (tot - pas).coerceAtLeast(0),
                    avgDurationSec = weightedAvg,
                    p90DurationSec = maxP90,
                )
            }.sortedByDescending { it.total }

            h.toString() to QueueMetricsWindow(
                formal = fStats,
                ordinary = oStats,
                formalSlowJobs = slowFormalByH[h].orEmpty().map { toSlowJobEntry(it, nodes, userMap) },
                ordinarySlowJobs = slowOrdByH[h].orEmpty().map { toSlowJobEntry(it, nodes, userMap) },
                nodeStats = mergedByNode,
            )
        }

        return QueueMetricsResponse(
            at = nowSec,
            formalActive = formalActive,
            ordinaryActive = ordinaryActive,
            windows = windows,
        )
    }

    private suspend fun resolveProjectScope(
        projectIdParam: String?,
        scopeParam: String?,
    ): Pair<Boolean, ProjectRecord?> {
        val isAll = scopeParam.equals("all", ignoreCase = true) || projectIdParam.isNullOrBlank()
        if (isAll) return true to null
        val trimmed = projectIdParam.trim()
        val project = trimmed.toProjectIdOrNull()?.let { projects.findById(it) }
            ?: projects.findBySlugOrNull(trimmed)
        return false to project
    }

    suspend fun getLeaderboard(
        projectIdParam: String? = null,
        scopeParam: String? = null,
        includePrivateUserInfo: Boolean = false,
    ): LeaderboardResponse {
        val now = Clock.System.now().toString()
        val (isAll, project) = resolveProjectScope(projectIdParam, scopeParam)
        if (!isAll && project == null) {
            return LeaderboardResponse(
                scope = "project",
                projectId = projectIdParam?.trim(),
                projectTitle = null,
                generatedAt = now,
                totalCompleted = 0,
                unattributedCount = 0,
                entries = emptyList(),
            )
        }
        val (rawEntries, unattributed) = cards.queryLeaderboard(if (isAll) null else project?.id)
        val entries = if (includePrivateUserInfo) rawEntries else rawEntries.map { it.copy(email = null) }
        return LeaderboardResponse(
            scope = if (isAll) "all" else "project",
            projectId = if (isAll) null else project?.id?.value,
            projectTitle = if (isAll) null else project?.title,
            generatedAt = now,
            totalCompleted = entries.sumOf { it.completedCount } + unattributed,
            unattributedCount = unattributed,
            entries = entries,
        )
    }

    suspend fun getLeaderboardUserTasks(
        userId: UserId,
        projectIdParam: String? = null,
        scopeParam: String? = null,
        page: Int = 1,
        pageSize: Int = 20,
        includePrivateUserInfo: Boolean = false,
    ): LeaderboardUserTasksResponse? {
        val user = users.findById(userId) ?: return null
        val visibleEmail = if (includePrivateUserInfo) user.email else null
        val safePage = page.coerceAtLeast(1)
        val safePageSize = pageSize.coerceIn(1, 100)
        val (isAll, project) = resolveProjectScope(projectIdParam, scopeParam)
        if (!isAll && project == null) {
            return LeaderboardUserTasksResponse(
                userId = user.id.value.toLong(),
                username = user.username,
                displayName = user.displayName,
                email = visibleEmail,
                scope = "project",
                projectId = projectIdParam?.trim(),
                page = safePage,
                pageSize = safePageSize,
                total = 0,
                totalPages = 1,
                items = emptyList(),
            )
        }
        val (total, items) = cards.queryUserCompletedCards(
            userId = user.id,
            projectId = if (isAll) null else project?.id,
            page = safePage,
            pageSize = safePageSize,
        )
        val totalPages = if (total == 0) 1 else (total + safePageSize - 1) / safePageSize
        return LeaderboardUserTasksResponse(
            userId = user.id.value.toLong(),
            username = user.username,
            displayName = user.displayName,
            email = visibleEmail,
            scope = if (isAll) "all" else "project",
            projectId = if (isAll) null else project?.id?.value,
            page = safePage,
            pageSize = safePageSize,
            total = total,
            totalPages = totalPages,
            items = items,
        )
    }
}
