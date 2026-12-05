package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import kotlinx.datetime.Clock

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
        JobState.DISPATCHING -> "launching"
        JobState.RUNNING -> "running"
        JobState.PASSED -> if (job.kind.isFormalAcceptance()) "integrated" else "passed"
        JobState.FAILED -> "failed"
        JobState.RESOURCE_FAILED -> "resource_failed"
        JobState.CANCELLED -> "cancelled"
    }

    private fun toQueueRows(
        recs: List<JobRecord>,
        nodes: Map<WorkerNodeId, WorkerNodeRecord>,
        userMap: Map<UserId, UserRecord>,
    ): List<QueueRow> = recs.mapIndexed { idx, j ->
        QueueRow(
            id = j.id.value,
            task = j.cardId.value,
            projectId = j.projectId.value,
            cardCode = j.cardId.cardCode(),
            session = j.sessionId.value,
            owner = userMap[j.userId]?.username,
            state = mapJobState(j),
            phase = j.phase.name.lowercase(),
            sequence = idx.toLong(),
            enter = j.createdAt.epochSeconds,
            submitted = j.createdAt.epochSeconds,
            start = j.startedAt?.epochSeconds,
            end = j.finishedAt?.epochSeconds,
            node = j.workerNodeId?.let { nodes[it]?.nodeName },
            nodeId = j.workerNodeId?.value,
            slot = j.slotIndex,
            path = j.targetPaths.firstOrNull(),
            commit = j.publishedRevisionId?.value,
            exit = j.exitCode,
            source = "Attempt #${j.attempt}",
        )
    }

    private fun toQueueWindowStats(row: JobWindowStatsRow): QueueWindowStats = QueueWindowStats(
        total = row.total,
        success = row.passed,
        wait = QueueMeasure(row.waitCount, row.waitMeanSec, row.waitP90Sec),
        run = QueueMeasure(row.runCount, row.runMeanSec, row.runP90Sec),
    )

    suspend fun getOperationsSnapshot(): OperationsSnapshot {
        val nowInstant = Clock.System.now()
        val now = nowInstant.toString()
        val nowSec = nowInstant.epochSeconds
        val activeJobs = jobs.listActiveJobs()
        val recentJobs = jobs.listRecentFinished(100)
        val allSessions = sessions.listActive()
        val activeClaims = sessions.listActiveWithDetails()
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (activeJobs.map { it.userId } + recentJobs.map { it.userId } + allSessions.map { it.userId }).distinct()
        val userMap = users.findByIds(userIds)
        val cardMap = cards.listAll().associateBy { it.id }

        val activeFormal = activeJobs.filter { it.kind.isFormalAcceptance() }
        val activeOrd = activeJobs.filterNot { it.kind.isFormalAcceptance() }
        val recentFormal = recentJobs.filter { it.kind.isFormalAcceptance() }.take(50)
        val recentOrd = recentJobs.filterNot { it.kind.isFormalAcceptance() }.take(50)

        val opJobs = (activeJobs + recentJobs).take(100).map { j ->
            OperationsJob(
                id = j.id.value,
                session = j.sessionId.value,
                task = j.cardId.value,
                kind = j.kind.name.lowercase(),
                path = j.targetPaths.firstOrNull(),
                state = j.state.name.lowercase(),
                phase = j.phase.name.lowercase(),
                node = j.workerNodeId?.value,
                slot = j.slotIndex,
                attempt = j.attempt,
                next_action = j.failureReason ?: j.phase.name.lowercase(),
                source_key = "Attempt #${j.attempt}",
                exit_code = j.exitCode,
                submitted_at = j.createdAt.toString(),
                started_at = j.startedAt?.toString(),
                finished_at = j.finishedAt?.toString(),
                worker = OperationsJobWorker(
                    reason = j.failureReason,
                    build_seed = if (j.buildSeedUsed) "warm" else null,
                ),
            )
        }

        val activeAccBySession = activeFormal.associateBy { it.sessionId }
        val opSessions = allSessions.map { s ->
            val acc = activeAccBySession[s.id]
            val card = cardMap[s.cardId]
            val owner = userMap[s.userId]
            OperationsSession(
                id = s.id.value,
                task = s.cardId.value,
                title = card?.title,
                author = owner?.displayName ?: owner?.username,
                state = s.state.name.lowercase(),
                phase = acc?.phase?.name?.lowercase() ?: "editing",
                phase_label = acc?.phase?.name ?: s.state.name,
                next_action = s.failureReason ?: "进行中",
                validation_log = acc?.logExcerpt,
                commit = s.publishedRevisionId?.value,
                finish_job = acc?.id?.value,
                finish_state = acc?.state?.name?.lowercase(),
                submitted_at = acc?.createdAt?.toString(),
            )
        }

        val liveNodes = workerRegistry.listLive()
        val totalSlots = liveNodes.sumOf { it.configuredSlots }
        val opNodes = nodes.values.map { n ->
            val live = liveNodes.firstOrNull { it.record.id == n.id }
            OperationsNode(
                id = n.id.value,
                active_jobs = live?.runningJobIds?.toList() ?: emptyList(),
            )
        }

        val queuedCount = activeFormal.count { it.state == JobState.QUEUED }
        val runningCount = activeFormal.count { it.state == JobState.RUNNING || it.state == JobState.DISPATCHING }
        val warnings = mutableListOf<String>()
        if (liveNodes.none { it.enabled && it.allowDiagnostic }) warnings.add("当前无在线诊断 Worker (allowDiagnostic=true)")
        if (liveNodes.none { it.enabled && it.allowAcceptance }) warnings.add("当前无在线正式验收 Worker (allowAcceptance=true)")

        return OperationsSnapshot(
            revision = now,
            observed_at = now,
            at = nowSec,
            policy = OperationsPolicy(
                mode = "cluster",
                label = "Voirilean 动态算力集群",
                helper_slots = totalSlots,
            ),
            counts = mapOf(
                "queued" to activeOrd.count { it.state == JobState.QUEUED },
                "running" to activeOrd.count { it.state == JobState.RUNNING || it.state == JobState.DISPATCHING },
                "passed" to recentOrd.count { it.state == JobState.PASSED },
                "failed" to recentOrd.count { it.state == JobState.FAILED },
            ),
            finish_queue = queuedCount + runningCount,
            jobs = opJobs,
            sessions = opSessions,
            finish_counts = FinishCounts(queued = queuedCount, running = runningCount, attention = 0),
            nodes = opNodes,
            warnings = warnings,
            formal_active = toQueueRows(activeFormal, nodes, userMap),
            formal_recent = toQueueRows(recentFormal, nodes, userMap),
            ordinary_active = toQueueRows(activeOrd, nodes, userMap),
            ordinary_recent = toQueueRows(recentOrd, nodes, userMap),
            claims = activeClaims,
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
        val (entries, unattributed) = cards.queryLeaderboard(if (isAll) null else project?.id)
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
    ): LeaderboardUserTasksResponse? {
        val user = users.findById(userId) ?: return null
        val safePage = page.coerceAtLeast(1)
        val safePageSize = pageSize.coerceIn(1, 100)
        val (isAll, project) = resolveProjectScope(projectIdParam, scopeParam)
        if (!isAll && project == null) {
            return LeaderboardUserTasksResponse(
                userId = user.id.value.toLong(),
                username = user.username,
                displayName = user.displayName,
                email = user.email,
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
            email = user.email,
            scope = if (isAll) "all" else "project",
            projectId = if (isAll) null else project?.id?.value,
            page = safePage,
            pageSize = safePageSize,
            total = total,
            totalPages = totalPages,
            items = items,
        )
    }

    suspend fun getQueueObservations(): QueueView {
        val nowSec = Clock.System.now().epochSeconds
        val activeJobs = jobs.listActiveJobs()
        val recentJobs = jobs.listRecentFinished(100)
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (activeJobs.map { it.userId } + recentJobs.map { it.userId }).distinct()
        val userMap = users.findByIds(userIds)

        val formalActive = toQueueRows(activeJobs.filter { it.kind.isFormalAcceptance() }, nodes, userMap)
        val formalRecent = toQueueRows(recentJobs.filter { it.kind.isFormalAcceptance() }.take(50), nodes, userMap)
        val ordActive = toQueueRows(activeJobs.filterNot { it.kind.isFormalAcceptance() }, nodes, userMap)
        val ordRecent = toQueueRows(recentJobs.filterNot { it.kind.isFormalAcceptance() }.take(50), nodes, userMap)

        val formalWindows = listOf(1, 24, 168).associate { h ->
            h.toString() to toQueueWindowStats(jobs.queryWindowMetrics(h, acceptanceOnly = true))
        }
        val ordWindows = listOf(1, 24, 168).associate { h ->
            h.toString() to toQueueWindowStats(jobs.queryWindowMetrics(h, acceptanceOnly = false))
        }

        return QueueView(
            at = nowSec,
            historyAt = nowSec,
            formal = QueueLane(formalActive, formalRecent, formalWindows),
            ordinary = QueueLane(ordActive, ordRecent, ordWindows),
        )
    }

    suspend fun getQueuePerformance(): PerformanceReport {
        val nowSec = Clock.System.now().epochSeconds
        val windows = listOf("1", "24", "168").associateWith { h ->
            val hours = h.toInt()
            val fRow = jobs.queryWindowMetrics(hours, acceptanceOnly = true)
            val oRow = jobs.queryWindowMetrics(hours, acceptanceOnly = false)
            val nodeRows = jobs.queryNodeThroughput(hours)
            val nodes = workerNodes.listAll().associateBy { it.id }
            PerfPeriod(
                formal = PerfFormalBatch(
                    seen = fRow.total,
                    expected = fRow.total,
                    complete = fRow.passed,
                    stages = mapOf(
                        "prepare" to QueueMeasure(fRow.runCount, fRow.prepareMeanSec, null),
                        "build" to QueueMeasure(fRow.runCount, fRow.buildMeanSec, null),
                        "audit" to QueueMeasure(fRow.runCount, fRow.auditMeanSec, null),
                    ),
                    rank = emptyMap(),
                    jobs = emptyMap(),
                ),
                ordinary = PerfOrdinaryBatch(
                    seen = oRow.total,
                    expected = oRow.total,
                    rank = emptyMap(),
                    jobs = emptyMap(),
                    nodes = nodeRows.filterNot { it.kind.isFormalAcceptance() }.map { nr ->
                        PerfNodeStats(
                            name = nr.workerNodeId?.let { nodes[it]?.nodeName } ?: "unassigned",
                            total = nr.total,
                            failed = (nr.total - nr.passed).coerceAtLeast(0),
                            retried = 0,
                            wait = QueueMeasure(0, null, null),
                            run = QueueMeasure(nr.total, nr.avgDurationSec, nr.p90DurationSec),
                        )
                    },
                ),
            )
        }
        return PerformanceReport(version = 1, at = nowSec, windows = windows)
    }
}
