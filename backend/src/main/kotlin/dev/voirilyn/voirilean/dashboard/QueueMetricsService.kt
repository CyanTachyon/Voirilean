package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Jobs
import dev.voirilyn.voirilean.database.SqlDatabase
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.WorkerNodes
import kotlinx.datetime.Clock

class QueueMetricsService(
    private val jobs: Jobs,
    private val workerNodes: WorkerNodes,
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
        val runSec = j.durationMs?.let { it / 1000.0 }
        val totalSec = if (endMs >= enterMs) (endMs - enterMs) / 1000.0 else runSec
        return SlowJobEntry(
            id = j.id.value,
            projectId = j.projectId.value,
            cardCode = j.cardId?.cardCode() ?: if (j.kind.isRebuild()) "REBUILD" else "",
            sessionId = j.sessionId?.value,
            state = j.state.toPanelState(j.kind),
            ownerUsername = j.userId?.let { userMap[it]?.username } ?: if (j.kind.isRebuild()) "console" else null,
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
        val now = Clock.System.now()
        val windowHours = listOf(1, 24, 168)

        data class SnapshotData(
            val slowByWindow: Map<Int, Pair<List<JobSummary>, List<JobSummary>>>,
            val metricsByWindow: Map<Int, Pair<JobWindowStatsRow, JobWindowStatsRow>>,
            val throughputByWindow: Map<Int, List<NodeJobThroughputRow>>,
            val nodes: Map<WorkerNodeId, WorkerNodeRecord>,
            val userMap: Map<UserId, UserRecord>,
        )

        val snap = SqlDatabase.txRepeatableReadOnly {
            val slowByWindow = jobs.listSlowestFinishedSummariesAll(windowHours, limitPerBucket = 12, now = now)
            val userIds = hashSetOf<UserId>()
            for ((sf, so) in slowByWindow.values) {
                sf.forEach { j -> j.userId?.let { userIds += it } }
                so.forEach { j -> j.userId?.let { userIds += it } }
            }
            val metricsByWindow = jobs.queryWindowMetricsAll(windowHours, now)
            val throughputByWindow = jobs.queryNodeThroughputAll(windowHours, now)
            val nodes = workerNodes.listAll().associateBy { it.id }
            val userMap = users.findByIds(userIds)
            SnapshotData(slowByWindow, metricsByWindow, throughputByWindow, nodes, userMap)
        }

        val emptyRow = JobWindowStatsRow(0, 0, 0, null, null, 0, null, null, null, null, null)
        val windows = windowHours.associate { h ->
            val (fRow, oRow) = snap.metricsByWindow[h] ?: (emptyRow to emptyRow)
            val (slowFormal, slowOrd) = snap.slowByWindow[h] ?: (emptyList<JobSummary>() to emptyList())
            val nodeStats = snap.throughputByWindow[h].orEmpty().map { r ->
                NodeThroughputStats(
                    nodeId = r.workerNodeId?.value,
                    nodeName = r.workerNodeId?.let { snap.nodes[it]?.nodeName } ?: "未记录节点",
                    total = r.total,
                    passed = r.passed,
                    failed = (r.total - r.passed).coerceAtLeast(0),
                    avgDurationSec = r.avgDurationSec,
                    p90DurationSec = r.p90DurationSec,
                )
            }
            h.toString() to QueueMetricsWindow(
                formal = toWindowSummary(fRow),
                ordinary = toWindowSummary(oRow),
                formalSlowJobs = slowFormal.map { toSlowJobEntry(it, snap.nodes, snap.userMap) },
                ordinarySlowJobs = slowOrd.map { toSlowJobEntry(it, snap.nodes, snap.userMap) },
                nodeStats = nodeStats,
            )
        }

        return QueueMetricsResponse(
            at = now.epochSeconds,
            windows = windows,
        )
    }
}
