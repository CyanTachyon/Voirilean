package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Cards
import dev.voirilyn.voirilean.database.Jobs
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.WorkerNodes
import kotlinx.datetime.Clock

class QueueMetricsService(
    private val jobs: Jobs,
    private val workerNodes: WorkerNodes,
    private val cards: Cards,
    private val users: Users,
) {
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
        j: JobSummary,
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
            state = OperationsQueryService.mapJobState(j),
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

    suspend fun getQueueMetrics(): QueueMetricsResponse {
        val nowSec = Clock.System.now().epochSeconds
        val activeJobs = jobs.listActiveSummaries()
        val nodes = workerNodes.listAll().associateBy { it.id }
        val cardMap = cards.findBriefMapByIds(activeJobs.map { it.cardId }.distinct())

        val windowHours = listOf(1, 24, 168)
        val slowFormalByH = mutableMapOf<Int, List<JobSummary>>()
        val slowOrdByH = mutableMapOf<Int, List<JobSummary>>()
        val allSlowUserIds = hashSetOf<UserId>()
        activeJobs.forEach { allSlowUserIds += it.userId }

        for (h in windowHours) {
            val sf = jobs.listSlowestFinishedSummaries(h, acceptanceOnly = true, limit = 12)
            val so = jobs.listSlowestFinishedSummaries(h, acceptanceOnly = false, limit = 12)
            slowFormalByH[h] = sf
            slowOrdByH[h] = so
            sf.forEach { allSlowUserIds += it.userId }
            so.forEach { allSlowUserIds += it.userId }
        }
        val userMap = users.findByIds(allSlowUserIds.toList())

        val formalActive = activeJobs
            .filter { it.kind.isFormalAcceptance() }
            .sortedBy { it.createdAt }
            .map { OperationsQueryService.toOpsJobRow(it, nodes, userMap, cardMap) }
        val ordinaryActive = activeJobs
            .filterNot { it.kind.isFormalAcceptance() }
            .sortedBy { it.createdAt }
            .map { OperationsQueryService.toOpsJobRow(it, nodes, userMap, cardMap) }

        val windows = windowHours.associate { h ->
            val fStats = toWindowSummary(jobs.queryWindowMetrics(h, acceptanceOnly = true))
            val oStats = toWindowSummary(jobs.queryWindowMetrics(h, acceptanceOnly = false))
            val nodeRows = jobs.queryNodeThroughput(h)
            val nodeStats = nodeRows.map { r ->
                NodeThroughputStats(
                    nodeId = r.workerNodeId?.value,
                    nodeName = r.workerNodeId?.let { nodes[it]?.nodeName } ?: "未记录节点",
                    total = r.total,
                    passed = r.passed,
                    failed = (r.total - r.passed).coerceAtLeast(0),
                    avgDurationSec = r.avgDurationSec,
                    p90DurationSec = r.p90DurationSec,
                )
            }

            h.toString() to QueueMetricsWindow(
                formal = fStats,
                ordinary = oStats,
                formalSlowJobs = slowFormalByH[h].orEmpty().map { toSlowJobEntry(it, nodes, userMap) },
                ordinarySlowJobs = slowOrdByH[h].orEmpty().map { toSlowJobEntry(it, nodes, userMap) },
                nodeStats = nodeStats,
            )
        }

        return QueueMetricsResponse(
            at = nowSec,
            formalActive = formalActive,
            ordinaryActive = ordinaryActive,
            windows = windows,
        )
    }
}
