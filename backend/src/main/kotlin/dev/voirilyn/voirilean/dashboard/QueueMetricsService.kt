package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Jobs
import kotlinx.datetime.Clock

class QueueMetricsService(
    private val jobs: Jobs,
    private val operationsQueryService: OperationsQueryService,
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
        val windowHours = listOf(1, 24, 168)
        val slowFormalByH = mutableMapOf<Int, List<JobSummary>>()
        val slowOrdByH = mutableMapOf<Int, List<JobSummary>>()
        val extraUserIds = hashSetOf<UserId>()

        for (h in windowHours) {
            val sf = jobs.listSlowestFinishedSummaries(h, acceptanceOnly = true, limit = 12)
            val so = jobs.listSlowestFinishedSummaries(h, acceptanceOnly = false, limit = 12)
            slowFormalByH[h] = sf
            slowOrdByH[h] = so
            sf.forEach { extraUserIds += it.userId }
            so.forEach { extraUserIds += it.userId }
        }
        val w = operationsQueryService.loadActiveWorkload(includeRecent = false, extraUserIds = extraUserIds)
        val metricsByWindow = jobs.queryWindowMetricsAll(windowHours)
        val throughputByWindow = jobs.queryNodeThroughputAll(windowHours)
        val emptyRow = JobWindowStatsRow(0, 0, 0, null, null, 0, null, null, null, null, null)

        val windows = windowHours.associate { h ->
            val (fRow, oRow) = metricsByWindow[h] ?: (emptyRow to emptyRow)
            val fStats = toWindowSummary(fRow)
            val oStats = toWindowSummary(oRow)
            val nodeStats = throughputByWindow[h].orEmpty().map { r ->
                NodeThroughputStats(
                    nodeId = r.workerNodeId?.value,
                    nodeName = r.workerNodeId?.let { w.nodes[it]?.nodeName } ?: "未记录节点",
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
                formalSlowJobs = slowFormalByH[h].orEmpty().map { toSlowJobEntry(it, w.nodes, w.userMap) },
                ordinarySlowJobs = slowOrdByH[h].orEmpty().map { toSlowJobEntry(it, w.nodes, w.userMap) },
                nodeStats = nodeStats,
            )
        }

        fun toBrief(r: OpsJobRow) = ActiveJobBrief(
            projectId = r.projectId,
            cardCode = r.cardCode,
            state = r.state,
            phase = r.phase,
            createdAt = r.createdAt,
            startedAt = r.startedAt,
        )

        return QueueMetricsResponse(
            at = nowSec,
            formalActive = w.formalActive.map(::toBrief),
            ordinaryActive = w.ordinaryActive.map(::toBrief),
            windows = windows,
        )
    }
}
