package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.dashboard.MonitorWorkloadBundle
import dev.voirilyn.voirilean.dataClass.*
import kotlinx.datetime.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

class TelemetryStore {
    companion object {
        @JvmStatic
        fun downsampleHistory(points: List<MonitorPoint>, fromSec: Long, bucketSec: Long): List<MonitorPoint> {
            val filtered = points.filter { it.t >= fromSec }
            if (filtered.isEmpty()) return emptyList()
            val ordered = if (filtered.size > 1 && (1 until filtered.size).any { filtered[it].t < filtered[it - 1].t }) {
                filtered.sortedBy { it.t }
            } else {
                filtered
            }
            val b = bucketSec.coerceAtLeast(1L)
            return ordered
                .groupBy { ((it.t - fromSec) / b) * b + fromSec }
                .entries
                .map { (_, pts) ->
                    if (pts.size == 1) pts[0]
                    else MonitorPoint(
                        t = pts.sumOf { it.t } / pts.size,
                        cpu = pts.mapNotNull { it.cpu }.takeIf { it.isNotEmpty() }?.average(),
                        memory = pts.mapNotNull { it.memory }.takeIf { it.isNotEmpty() }?.average(),
                        disk = pts.mapNotNull { it.disk }.takeIf { it.isNotEmpty() }?.average(),
                        rx = pts.mapNotNull { it.rx }.takeIf { it.isNotEmpty() }?.average(),
                        tx = pts.mapNotNull { it.tx }.takeIf { it.isNotEmpty() }?.average(),
                    )
                }
        }
    }

    private data class StoredSample(
        val point: MonitorPoint,
        val rxDeltaBytes: Long?,
        val txDeltaBytes: Long?,
    )

    private val historyByNode = ConcurrentHashMap<String, ConcurrentLinkedDeque<StoredSample>>()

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
            rx = metrics.netRxBytesPerSec,
            tx = metrics.netTxBytesPerSec,
        )
        appendSample(
            nodeId.value,
            StoredSample(
                point = point,
                rxDeltaBytes = metrics.netRxDeltaBytes,
                txDeltaBytes = metrics.netTxDeltaBytes,
            ),
        )
    }

    private fun appendSample(nodeKey: String, sample: StoredSample) {
        val deque = historyByNode.computeIfAbsent(nodeKey) { ConcurrentLinkedDeque() }
        deque.addLast(sample)
        val cutoff = sample.point.t - 4L * 86400L
        while (true) {
            val head = deque.peekFirst() ?: break
            if (head.point.t < cutoff) deque.pollFirst() else break
        }
    }

    private fun computeNetworkTotals(samples: List<StoredSample>, fromSec: Long, spanSec: Long): MonitorNetworkTotals? {
        var rxSum = 0L
        var txSum = 0L
        var covered = 0L
        var count = 0
        var prevT: Long? = null
        for (s in samples) {
            val t = s.point.t
            if (t < fromSec) {
                if (s.rxDeltaBytes != null && s.txDeltaBytes != null) prevT = t
                continue
            }
            val rxD = s.rxDeltaBytes
            val txD = s.txDeltaBytes
            if (rxD != null && txD != null && rxD >= 0L && txD >= 0L) {
                rxSum += rxD
                txSum += txD
                val step = prevT?.let { (t - it).coerceIn(1L, 60L) } ?: 15L
                covered += step
                count++
                prevT = t
            }
        }
        if (count == 0) return null
        return MonitorNetworkTotals(
            rxBytes = rxSum,
            txBytes = txSum,
            totalBytes = rxSum + txSum,
            coveredSeconds = covered.coerceAtMost(spanSec),
            periodSeconds = spanSec,
        )
    }

    fun buildMonitorSnapshot(
        range: String,
        registry: WorkerRegistry,
        workload: MonitorWorkloadBundle,
        viewer: AuthUser? = null,
    ): MonitorSnapshot {
        val nowSec = Clock.System.now().epochSeconds
        val span = when (range) {
            "6h" -> 6L * 3600
            "24h" -> 86400L
            "3d" -> 3L * 86400
            else -> 3600L
        }
        val normalizedRange = if (range in setOf("1h", "6h", "24h", "3d")) range else "1h"
        val bucket = (span / 120L).coerceAtLeast(15L)
        val fromSec = nowSec - span

        val allRecs = workload.nodes
        val liveList = registry.listLive()
        val liveMap = liveList.associateBy { it.record.id }
        val totalSlots = liveList
            .filter { it.enabled && WorkerRegistry.isOnline(it.record, it, nowSec) }
            .sumOf { it.configuredSlots }

        val nodesList = allRecs.map { rec ->
            val live = liveMap[rec.id]
            val online = WorkerRegistry.isOnline(rec, live, nowSec)
            val metrics = live?.lastMetrics
            val rawSamples = historyByNode[rec.id.value]?.toList() ?: emptyList()
            val hist = downsampleHistory(rawSamples.map { it.point }, fromSec, bucket)
            val netTotals = computeNetworkTotals(rawSamples, fromSec, span)
            val memTotal = metrics?.memoryTotalBytes ?: rec.memoryTotalBytes ?: 0L
            val memUsed = metrics?.memoryUsedBytes ?: 0L
            val memPct = if (metrics != null && memTotal > 0L) memUsed.toDouble() / memTotal.toDouble() * 100.0 else null
            val diskTotal = metrics?.diskTotalBytes ?: rec.diskTotalBytes ?: 0L
            val diskUsed = metrics?.diskUsedBytes ?: 0L
            val diskPct = if (metrics != null && diskTotal > 0L) diskUsed.toDouble() / diskTotal.toDouble() * 100.0 else null

            val canSeeNetInfo = WorkerRegistry.canSeeNetInfo(rec, viewer)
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
                busySlots = live?.busySlotsCount ?: 0,
                lastSeenAt = live?.lastHeartbeatAt?.epochSeconds ?: rec.lastSeenAt?.epochSeconds,
                current = MonitorCurrent(
                    cpu = metrics?.cpuPercent,
                    memory = memPct,
                    disk = diskPct,
                    rx = metrics?.netRxBytesPerSec,
                    tx = metrics?.netTxBytesPerSec,
                ),
                capacity = MonitorCapacity(
                    cpus = rec.cpuCores ?: 0,
                    memoryTotal = memTotal,
                    memoryAvailable = if (online) (memTotal - memUsed).coerceAtLeast(0L) else 0L,
                    diskUsed = diskUsed,
                    diskTotal = diskTotal,
                ),
                networkTotals = netTotals,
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
