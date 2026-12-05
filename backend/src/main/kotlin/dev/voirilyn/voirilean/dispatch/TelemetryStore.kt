package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dashboard.MonitorWorkloadBundle
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.WorkerNodes
import kotlinx.datetime.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

class TelemetryStore {
    companion object {
        @JvmStatic
        fun downsampleHistory(points: List<MonitorPoint>, fromSec: Long, bucketSec: Long): List<MonitorPoint> {
            val filtered = points.filter { it.t >= fromSec }.sortedBy { it.t }
            if (filtered.isEmpty()) return emptyList()
            val b = bucketSec.coerceAtLeast(1L)
            return filtered
                .groupBy { ((it.t - fromSec) / b) * b + fromSec }
                .entries
                .sortedBy { it.key }
                .map { (_, pts) ->
                    if (pts.size == 1) pts[0]
                    else MonitorPoint(
                        t = pts.sumOf { it.t } / pts.size,
                        cpu = pts.mapNotNull { it.cpu }.takeIf { it.isNotEmpty() }?.average(),
                        memory = pts.mapNotNull { it.memory }.takeIf { it.isNotEmpty() }?.average(),
                        disk = pts.mapNotNull { it.disk }.takeIf { it.isNotEmpty() }?.average(),
                    )
                }
        }
    }

    private val historyByNode = ConcurrentHashMap<String, ConcurrentLinkedDeque<MonitorPoint>>()

    fun removeNode(nodeId: WorkerNodeId) {
        historyByNode.remove(nodeId.value)
    }

    fun recordWorkerHeartbeat(nodeId: WorkerNodeId, metrics: WorkerFrame.TelemetryMetrics) {
        val memPct = if (metrics.memoryTotalBytes > 0) {
            metrics.memoryUsedBytes.toDouble() / metrics.memoryTotalBytes.toDouble() * 100.0
        } else 0.0
        val diskPct = if (metrics.diskTotalBytes > 0) {
            metrics.diskUsedBytes.toDouble() / metrics.diskTotalBytes.toDouble() * 100.0
        } else 0.0
        val point = MonitorPoint(
            t = Clock.System.now().epochSeconds,
            cpu = metrics.cpuPercent,
            memory = memPct,
            disk = diskPct,
        )
        appendPoint(nodeId.value, point)
    }

    private fun appendPoint(nodeKey: String, point: MonitorPoint) {
        val deque = historyByNode.computeIfAbsent(nodeKey) { ConcurrentLinkedDeque() }
        deque.addLast(point)
        val cutoff = point.t - 4L * 86400L
        while (true) {
            val head = deque.peekFirst() ?: break
            if (head.t < cutoff) deque.pollFirst() else break
        }
    }

    suspend fun buildMonitorSnapshot(
        range: String,
        workerNodes: WorkerNodes,
        registry: WorkerRegistry,
        workload: MonitorWorkloadBundle,
        viewer: AuthUser? = null,
    ): MonitorSnapshot {
        val nowSec = Clock.System.now().epochSeconds
        val span = when (range) {
            "5h" -> 5L * 3600
            "1d" -> 86400L
            "3d" -> 3L * 86400
            else -> 3600L
        }
        val normalizedRange = if (range in setOf("1h", "5h", "1d", "3d")) range else "1h"
        val bucket = (span / 120L).coerceAtLeast(15L)
        val fromSec = nowSec - span

        val allRecs = workerNodes.listAll()
        val liveList = registry.listLive()
        val liveMap = liveList.associateBy { it.record.id }
        val totalSlots = liveList.filter { it.enabled }.sumOf { it.configuredSlots }

        val nodesList = allRecs.map { rec ->
            val live = liveMap[rec.id]
            val online = if (rec.isBuiltinCentral) {
                live != null
            } else {
                live != null && (nowSec - live.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds
            }
            val metrics = live?.lastMetrics
            val rawHist = (historyByNode[rec.id.value]?.toList() ?: emptyList()).filter { it.t >= fromSec }
            val hist = downsampleHistory(rawHist, fromSec, bucket)
            val memTotal = metrics?.memoryTotalBytes ?: rec.memoryTotalBytes ?: 0L
            val memUsed = metrics?.memoryUsedBytes ?: 0L
            val memPct = if (metrics != null && memTotal > 0L) memUsed.toDouble() / memTotal.toDouble() * 100.0 else null
            val diskTotal = metrics?.diskTotalBytes ?: rec.diskTotalBytes ?: 0L
            val diskUsed = metrics?.diskUsedBytes ?: 0L
            val diskPct = if (metrics != null && diskTotal > 0L) diskUsed.toDouble() / diskTotal.toDouble() * 100.0 else null

            val canSeeNetInfo = viewer != null &&
                (viewer.permission.isAdmin() || rec.ownerUserId == viewer.id)
            val resolvedIp = if (canSeeNetInfo) {
                if (rec.isBuiltinCentral) "127.0.0.1" else (rec.remoteAddress ?: "unknown")
            } else {
                null
            }
            MonitorNode(
                id = rec.id.value,
                nodeName = rec.nodeName,
                label = rec.label,
                isBuiltinCentral = rec.isBuiltinCentral,
                ip = resolvedIp,
                hostname = if (canSeeNetInfo) rec.hostname else null,
                online = online,
                enabled = rec.enabled,
                allowDiagnostic = rec.allowDiagnostic,
                allowAcceptance = rec.allowAcceptance,
                configuredSlots = rec.configuredSlots,
                busySlots = live?.busySlots?.size ?: 0,
                sampledAt = live?.lastHeartbeatAt?.epochSeconds ?: (rec.lastSeenAt?.epochSeconds ?: 0L),
                lastSeenAt = rec.lastSeenAt?.epochSeconds,
                current = MonitorCurrent(
                    cpu = metrics?.cpuPercent,
                    memory = memPct,
                    disk = diskPct,
                ),
                capacity = MonitorCapacity(
                    cpus = rec.cpuCores ?: 0,
                    memoryTotal = memTotal,
                    memoryAvailable = if (online) (memTotal - memUsed).coerceAtLeast(0L) else 0L,
                    diskUsed = diskUsed,
                    diskTotal = diskTotal,
                ),
                history = hist,
                activeJobs = workload.activeByNode[rec.id.value].orEmpty(),
                recentJobs = workload.recentByNode[rec.id.value].orEmpty(),
            )
        }

        return MonitorSnapshot(
            now = nowSec,
            range = normalizedRange,
            bucket = bucket,
            totalSlots = totalSlots,
            queuedAcceptanceCount = workload.queuedAcceptanceCount,
            queuedDiagnosticCount = workload.queuedDiagnosticCount,
            nodes = nodesList,
            unassignedJobs = workload.unassignedJobs,
            idleClaims = workload.idleClaims,
        )
    }
}
