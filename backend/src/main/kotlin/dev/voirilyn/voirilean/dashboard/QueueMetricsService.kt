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
            state = OperationsQueryService.mapJobState(j),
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

    private fun toActiveBrief(j: JobSummary) = ActiveJobBrief(
        projectId = j.projectId.value,
        cardCode = j.cardId?.cardCode() ?: if (j.kind.isRebuild()) "REBUILD" else "",
        state = OperationsQueryService.mapJobState(j),
        phase = j.phase.name.lowercase(),
        createdAt = j.createdAt.epochSeconds,
        startedAt = j.startedAt?.epochSeconds,
    )

    suspend fun getQueueMetrics(): QueueMetricsResponse {
        val now = Clock.System.now()
        val nowSec = now.epochSeconds
        val windowHours = listOf(1, 24, 168)

        data class SnapshotData(
            val activeJobs: List<JobSummary>,
            val slowFormalByH: Map<Int, List<JobSummary>>,
            val slowOrdByH: Map<Int, List<JobSummary>>,
            val metricsByWindow: Map<Int, Pair<JobWindowStatsRow, JobWindowStatsRow>>,
            val throughputByWindow: Map<Int, List<NodeJobThroughputRow>>,
            val nodes: Map<WorkerNodeId, WorkerNodeRecord>,
            val userMap: Map<UserId, UserRecord>,
        )

        val snap = SqlDatabase.txRepeatableReadOnly {
            val activeJobs = jobs.listActiveSummaries(includeLog = false)
            val slowFormalByH = mutableMapOf<Int, List<JobSummary>>()
            val slowOrdByH = mutableMapOf<Int, List<JobSummary>>()
            val userIds = hashSetOf<UserId>()
            for (h in windowHours) {
                val sf = jobs.listSlowestFinishedSummaries(h, acceptanceOnly = true, limit = 12, now = now)
                val so = jobs.listSlowestFinishedSummaries(h, acceptanceOnly = false, limit = 12, now = now)
                slowFormalByH[h] = sf
                slowOrdByH[h] = so
                sf.forEach { j -> j.userId?.let { userIds += it } }
                so.forEach { j -> j.userId?.let { userIds += it } }
            }
            val metricsByWindow = jobs.queryWindowMetricsAll(windowHours, now)
            val throughputByWindow = jobs.queryNodeThroughputAll(windowHours, now)
            val nodes = workerNodes.listAll().associateBy { it.id }
            val userMap = users.findByIds(userIds)
            SnapshotData(activeJobs, slowFormalByH, slowOrdByH, metricsByWindow, throughputByWindow, nodes, userMap)
        }

        val emptyRow = JobWindowStatsRow(0, 0, 0, null, null, 0, null, null, null, null, null)
        val windows = windowHours.associate { h ->
            val (fRow, oRow) = snap.metricsByWindow[h] ?: (emptyRow to emptyRow)
            val fStats = toWindowSummary(fRow)
            val oStats = toWindowSummary(oRow)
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
                formal = fStats,
                ordinary = oStats,
                formalSlowJobs = snap.slowFormalByH[h].orEmpty().map { toSlowJobEntry(it, snap.nodes, snap.userMap) },
                ordinarySlowJobs = snap.slowOrdByH[h].orEmpty().map { toSlowJobEntry(it, snap.nodes, snap.userMap) },
                nodeStats = nodeStats,
            )
        }

        val (formalActive, ordinaryActive) = snap.activeJobs.partition { it.kind.isFormalAcceptance() }
        return QueueMetricsResponse(
            at = nowSec,
            formalActive = formalActive.map(::toActiveBrief),
            ordinaryActive = ordinaryActive.map(::toActiveBrief),
            windows = windows,
        )
    }
}
