package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.source.SourceStore
import kotlinx.datetime.Clock

class OperationsService(
    private val projects: Projects,
    private val sessions: Sessions,
    private val diagnostics: Diagnostics,
    private val acceptances: Acceptances,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val cards: Cards,
    private val revisions: Revisions,
    private val users: Users,
    private val sourceStore: SourceStore,
) {
    private fun calcMeasure(values: List<Double>): QueueMeasure {
        if (values.isEmpty()) return QueueMeasure(0, null, null)
        val sorted = values.sorted()
        val mean = sorted.sum() / sorted.size
        val idx = ((sorted.size - 1) * 0.90).toInt().coerceIn(0, sorted.lastIndex)
        return QueueMeasure(sorted.size, mean, sorted[idx])
    }

    private fun mapAccState(s: AcceptanceState): String = when (s) {
        AcceptanceState.QUEUED -> "queued"
        AcceptanceState.PREPARING -> "preparing"
        AcceptanceState.DISPATCHING -> "launching"
        AcceptanceState.RUNNING -> "running"
        AcceptanceState.PUBLISHING -> "running"
        AcceptanceState.PASSED -> "integrated"
        AcceptanceState.FAILED -> "failed"
        AcceptanceState.CONFLICT -> "conflict"
        AcceptanceState.RESOURCE_FAILED -> "resource_failed"
        AcceptanceState.CANCELLED -> "cancelled"
        AcceptanceState.STALE -> "stale"
    }

    private fun mapDiagState(s: DiagnosticState): String = when (s) {
        DiagnosticState.QUEUED -> "queued"
        DiagnosticState.DISPATCHING -> "launching"
        DiagnosticState.RUNNING -> "running"
        DiagnosticState.PASSED -> "passed"
        DiagnosticState.FAILED -> "failed"
        DiagnosticState.RESOURCE_FAILED -> "resource_failed"
        DiagnosticState.CANCELLED -> "cancelled"
        DiagnosticState.STALE -> "stale"
    }

    private fun toAcceptanceQueueRows(
        recs: List<AcceptanceRecord>,
        nodes: Map<WorkerNodeId, WorkerNodeRecord>,
        userMap: Map<UserId, UserRecord>,
    ): List<QueueRow> = recs.mapIndexed { idx, a ->
        QueueRow(
            id = a.id.value,
            task = a.cardId.value,
            projectId = a.projectId.value,
            cardCode = a.cardId.cardCode(),
            session = a.sessionId.value,
            owner = userMap[a.userId]?.username,
            state = mapAccState(a.state),
            phase = a.phase.name.lowercase(),
            sequence = idx.toLong(),
            enter = a.createdAt.epochSeconds,
            submitted = a.createdAt.epochSeconds,
            start = a.startedAt?.epochSeconds,
            end = a.finishedAt?.epochSeconds,
            node = a.workerNodeId?.let { nodes[it]?.nodeName },
            nodeId = a.workerNodeId?.let { wid ->
                val rec = nodes[wid]
                if (rec?.isBuiltinCentral == true) "central" else wid.value
            },
            slot = a.slotIndex,
            path = null,
            commit = a.publishedRevisionId?.value,
            exit = a.exitCode,
            source = a.candidateTreeHash.take(12),
        )
    }

    private fun toDiagnosticQueueRows(
        recs: List<DiagnosticRecord>,
        nodes: Map<WorkerNodeId, WorkerNodeRecord>,
        userMap: Map<UserId, UserRecord>,
    ): List<QueueRow> = recs.mapIndexed { idx, d ->
        QueueRow(
            id = d.id.value,
            task = d.cardId.value,
            projectId = d.projectId.value,
            cardCode = d.cardId.cardCode(),
            session = d.sessionId.value,
            owner = userMap[d.userId]?.username,
            state = mapDiagState(d.state),
            phase = d.phase.name.lowercase(),
            sequence = idx.toLong(),
            enter = d.createdAt.epochSeconds,
            submitted = d.createdAt.epochSeconds,
            start = d.startedAt?.epochSeconds,
            end = d.finishedAt?.epochSeconds,
            node = d.workerNodeId?.let { nodes[it]?.nodeName },
            nodeId = d.workerNodeId?.let { wid ->
                val rec = nodes[wid]
                if (rec?.isBuiltinCentral == true) "central" else wid.value
            },
            slot = d.slotIndex,
            path = d.targetPath,
            commit = null,
            exit = d.exitCode,
            source = d.sourceTreeHash.take(12),
        )
    }

    suspend fun getOperationsSnapshot(): OperationsSnapshot {
        val nowInstant = Clock.System.now()
        val now = nowInstant.toString()
        val nowSec = nowInstant.epochSeconds
        val recentDiags = diagnostics.listActiveAndRecent(200)
        val activeAccs = acceptances.listActiveAndRecent(200)
        val allSessions = sessions.listActive()
        val activeClaims = sessions.listActiveWithDetails()
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (activeAccs.map { it.userId } + recentDiags.map { it.userId } + allSessions.map { it.userId }).distinct()
        val userMap = users.findByIds(userIds)

        fun monitorNodeIdOf(wid: WorkerNodeId?): String? {
            val rec = wid?.let { nodes[it] } ?: return wid?.value
            return if (rec.isBuiltinCentral) "central" else rec.id.value
        }

        val jobs = recentDiags.take(100).map { d ->
            OperationsJob(
                id = d.id.value,
                session = d.sessionId.value,
                task = d.cardId.value,
                kind = d.kind.name.lowercase(),
                path = d.targetPath,
                state = d.state.name.lowercase(),
                phase = d.phase.name.lowercase(),
                node = monitorNodeIdOf(d.workerNodeId),
                slot = d.slotIndex,
                attempt = d.attempt - 1,
                next_action = d.failureReason ?: d.phase.name.lowercase(),
                source_key = d.sourceTreeHash.take(12),
                exit_code = d.exitCode,
                submitted_at = d.createdAt.toString(),
                started_at = d.startedAt?.toString(),
                finished_at = d.finishedAt?.toString(),
                worker = OperationsJobWorker(
                    reason = d.failureReason,
                    build_seed = if (d.buildSeedUsed) "warm" else null,
                ),
            )
        }

        val opSessions = allSessions.map { s ->
            val acc = activeAccs.firstOrNull { it.sessionId == s.id }
            OperationsSession(
                id = s.id.value,
                task = s.cardId.value,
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
                id = if (n.isBuiltinCentral) "central" else n.id.value,
                active_jobs = live?.runningJobIds?.toList() ?: emptyList(),
            )
        }

        val accRows = toAcceptanceQueueRows(activeAccs, nodes, userMap)
        val diagRows = toDiagnosticQueueRows(recentDiags, nodes, userMap)
        val formalActiveStates = setOf("queued", "preparing", "launching", "running")
        val ordActiveStates = setOf("queued", "launching", "running")
        val formalActive = accRows.filter { it.state in formalActiveStates }
        val formalRecent = accRows.filter { it.state !in formalActiveStates }.take(50)
        val ordActive = diagRows.filter { it.state in ordActiveStates }
        val ordRecent = diagRows.filter { it.state !in ordActiveStates }.take(50)

        val queuedCount = activeAccs.count { it.state == AcceptanceState.QUEUED }
        val runningCount = activeAccs.count { it.state == AcceptanceState.RUNNING || it.state == AcceptanceState.DISPATCHING }
        val warnings = mutableListOf<String>()
        val diagWorkers = liveNodes.count { it.enabled && it.allowDiagnostic }
        val accWorkers = liveNodes.count { it.enabled && it.allowAcceptance }
        if (diagWorkers == 0) warnings.add("当前无在线诊断 Worker (allowDiagnostic=true)")
        if (accWorkers == 0) warnings.add("当前无在线正式验收 Worker (allowAcceptance=true)")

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
                "queued" to recentDiags.count { it.state == DiagnosticState.QUEUED },
                "running" to recentDiags.count { it.state == DiagnosticState.RUNNING },
                "passed" to recentDiags.count { it.state == DiagnosticState.PASSED },
                "failed" to recentDiags.count { it.state == DiagnosticState.FAILED },
            ),
            finish_queue = queuedCount + runningCount,
            jobs = jobs.take(100),
            sessions = opSessions,
            finish_counts = FinishCounts(queued = queuedCount, running = runningCount, attention = 0),
            nodes = opNodes,
            warnings = warnings,
            formal_active = formalActive,
            formal_recent = formalRecent,
            ordinary_active = ordActive,
            ordinary_recent = ordRecent,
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
        val recentAccs = acceptances.listActiveAndRecent(200)
        val recentDiags = diagnostics.listActiveAndRecent(300)
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (recentAccs.map { it.userId } + recentDiags.map { it.userId }).distinct()
        val userMap = users.findByIds(userIds)

        val accRows = toAcceptanceQueueRows(recentAccs, nodes, userMap)
        val diagRows = toDiagnosticQueueRows(recentDiags, nodes, userMap)

        val formalActiveStates = setOf("queued", "preparing", "launching", "running")
        val formalActive = accRows.filter { it.state in formalActiveStates }
        val formalRecent = accRows.filter { it.state !in formalActiveStates }.take(50)
        val ordActive = diagRows.filter { it.state in setOf("queued", "launching", "running") }
        val ordRecent = diagRows.filter { it.state !in setOf("queued", "launching", "running") }.take(50)

        val formalWindows = acceptances.queryWindowStats(listOf(1, 24, 168))
        val ordWindows = diagnostics.queryWindowStats(listOf(1, 24, 168))

        return QueueView(
            at = nowSec,
            historyAt = nowSec,
            formal = QueueLane(formalActive, formalRecent, formalWindows),
            ordinary = QueueLane(ordActive, ordRecent, ordWindows),
        )
    }

    suspend fun getQueuePerformance(): PerformanceReport {
        val nowSec = Clock.System.now().epochSeconds
        val recentAccs = acceptances.listActiveAndRecent(500).filter { it.finishedAt != null }
        val recentDiags = diagnostics.listActiveAndRecent(500).filter { it.finishedAt != null }
        val nodes = workerNodes.listAll().associateBy { it.id }
        val userIds = (recentAccs.map { it.userId } + recentDiags.map { it.userId }).distinct()
        val userMap = users.findByIds(userIds)

        val windows = listOf("1", "24", "168").associateWith { h ->
            val cutoff = nowSec - h.toLong() * 3600L

            // Formal batch — real measured phase durations only (no fake percentage split)
            val fList = recentAccs.filter { (it.finishedAt?.epochSeconds ?: 0L) >= cutoff }
            val fJobs = linkedMapOf<String, PerfJob>()
            val stageLists = mapOf(
                "prepare" to mutableListOf<Double>(),
                "build" to mutableListOf<Double>(),
                "audit" to mutableListOf<Double>(),
                "finish" to mutableListOf<Double>(),
            )
            var fComplete = 0
            for (a in fList) {
                val endSec = a.finishedAt?.epochSeconds ?: continue
                val enterMs = a.createdAt.toEpochMilliseconds()
                val startMs = a.startedAt?.toEpochMilliseconds() ?: enterMs
                val endMs = a.finishedAt.toEpochMilliseconds()
                val waitSec = ((startMs - enterMs).coerceAtLeast(0L)) / 1000.0
                val runSec = ((endMs - startMs).coerceAtLeast(0L)) / 1000.0
                val totalSec = waitSec + runSec
                val values = linkedMapOf("total" to totalSec, "wait" to waitSec, "run" to runSec)
                var trace = "partial"
                if (a.prepareMs != null && a.buildMs != null) {
                    val prep = a.prepareMs.coerceAtLeast(0L) / 1000.0
                    val build = a.buildMs.coerceAtLeast(0L) / 1000.0
                    val audit = (a.auditMs ?: 0L).coerceAtLeast(0L) / 1000.0
                    val finish = (runSec - prep - build - audit).coerceAtLeast(0.0)
                    values["prepare"] = prep
                    values["build"] = build
                    values["audit"] = audit
                    values["finish"] = finish
                    stageLists["prepare"]!!.add(prep)
                    stageLists["build"]!!.add(build)
                    if (a.auditMs != null) stageLists["audit"]!!.add(audit)
                    stageLists["finish"]!!.add(finish)
                    trace = "complete"
                    fComplete++
                }
                val st = when (a.state) {
                    AcceptanceState.PASSED -> "integrated"
                    else -> a.state.name.lowercase()
                }
                fJobs[a.id.value] = PerfJob(
                    id = a.id.value,
                    task = a.cardId.value,
                    state = st,
                    node = a.workerNodeId?.let { nodes[it]?.nodeName },
                    owner = userMap[a.userId]?.username,
                    end = endSec,
                    retried = a.attempt > 1,
                    values = values,
                    trace = trace,
                )
            }
            val formalFields = listOf("total", "wait", "run", "prepare", "build", "audit", "finish")
            val fRank = formalFields.associateWith { field ->
                fJobs.values
                    .filter { it.values[field] != null }
                    .sortedByDescending { it.values[field] ?: 0.0 }
                    .take(12)
                    .map { it.id }
            }
            val formalBatch = PerfFormalBatch(
                seen = fList.size,
                expected = fList.size,
                complete = fComplete,
                stages = stageLists.mapValues { calcMeasure(it.value) },
                rank = fRank,
                jobs = fJobs,
            )

            // Ordinary batch
            val oList = recentDiags.filter { (it.finishedAt?.epochSeconds ?: 0L) >= cutoff }
            val oJobs = linkedMapOf<String, PerfJob>()
            for (d in oList) {
                val endSec = d.finishedAt?.epochSeconds ?: continue
                val enterMs = d.createdAt.toEpochMilliseconds()
                val startMs = d.startedAt?.toEpochMilliseconds() ?: enterMs
                val endMs = d.finishedAt.toEpochMilliseconds()
                val waitSec = ((startMs - enterMs).coerceAtLeast(0L)) / 1000.0
                val runSec = ((d.durationMs ?: (endMs - startMs)).coerceAtLeast(0L)) / 1000.0
                oJobs[d.id.value] = PerfJob(
                    id = d.id.value,
                    task = d.cardId.value,
                    state = d.state.name.lowercase(),
                    node = d.workerNodeId?.let { nodes[it]?.nodeName },
                    owner = userMap[d.userId]?.username,
                    path = d.targetPath,
                    end = endSec,
                    retried = d.attempt > 1,
                    values = mapOf("total" to (waitSec + runSec), "wait" to waitSec, "run" to runSec),
                )
            }
            val oRank = listOf("total", "wait", "run").associateWith { field ->
                oJobs.values
                    .filter { it.values[field] != null }
                    .sortedByDescending { it.values[field] ?: 0.0 }
                    .take(12)
                    .map { it.id }
            }
            val nodeStats = oJobs.values
                .groupBy { it.node ?: "central" }
                .entries
                .sortedBy { it.key }
                .map { (name, rows) ->
                    PerfNodeStats(
                        name = name,
                        total = rows.size,
                        failed = rows.count { it.state == "failed" || it.state == "resource_failed" },
                        retried = rows.count { it.retried },
                        wait = calcMeasure(rows.mapNotNull { it.values["wait"] }),
                        run = calcMeasure(rows.mapNotNull { it.values["run"] }),
                    )
                }
            val ordBatch = PerfOrdinaryBatch(
                seen = oList.size,
                expected = oList.size,
                rank = oRank,
                jobs = oJobs,
                nodes = nodeStats,
            )

            PerfPeriod(formalBatch, ordBatch)
        }

        return PerformanceReport(version = 1, at = nowSec, windows = windows)
    }
}
