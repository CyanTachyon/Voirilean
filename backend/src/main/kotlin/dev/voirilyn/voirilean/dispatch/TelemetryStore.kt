package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Acceptances
import dev.voirilyn.voirilean.database.Diagnostics
import dev.voirilyn.voirilean.database.WorkerNodes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
                        rx = pts.mapNotNull { it.rx }.takeIf { it.isNotEmpty() }?.average(),
                        tx = pts.mapNotNull { it.tx }.takeIf { it.isNotEmpty() }?.average(),
                    )
                }
        }

        @JvmStatic
        fun computeNetworkTotals(
            points: List<MonitorPoint>,
            spanSec: Long,
            defaultStepSec: Long = 15L,
        ): MonitorNetworkTotals? {
            val netPts = points.filter { it.rx != null || it.tx != null }.sortedBy { it.t }
            if (netPts.isEmpty()) return null
            if (netPts.size == 1) {
                val p = netPts[0]
                val step = defaultStepSec.coerceAtLeast(1L).coerceAtMost(spanSec.coerceAtLeast(1L))
                val rxBytes = ((p.rx ?: 0.0).coerceAtLeast(0.0) * step).toLong()
                val txBytes = ((p.tx ?: 0.0).coerceAtLeast(0.0) * step).toLong()
                return MonitorNetworkTotals(
                    total_bytes = rxBytes + txBytes,
                    rx_bytes = rxBytes,
                    tx_bytes = txBytes,
                    partial = step < (spanSec * 0.8).toLong(),
                    estimated = true,
                    period_seconds = spanSec,
                    covered_seconds = step,
                )
            }
            var rxAcc = 0.0
            var txAcc = 0.0
            var covered = 0L
            var hasGap = false
            val maxContinuousDt = (defaultStepSec * 8L).coerceAtLeast(120L)
            for (i in 1 until netPts.size) {
                val prev = netPts[i - 1]
                val cur = netPts[i]
                val rawDt = cur.t - prev.t
                if (rawDt <= 0L) continue
                val dt = if (rawDt > maxContinuousDt) {
                    hasGap = true
                    defaultStepSec
                } else {
                    rawDt
                }
                val rxRate = listOfNotNull(prev.rx, cur.rx).takeIf { it.isNotEmpty() }?.average()?.coerceAtLeast(0.0) ?: 0.0
                val txRate = listOfNotNull(prev.tx, cur.tx).takeIf { it.isNotEmpty() }?.average()?.coerceAtLeast(0.0) ?: 0.0
                rxAcc += rxRate * dt
                txAcc += txRate * dt
                covered += dt
            }
            val rxBytes = rxAcc.toLong()
            val txBytes = txAcc.toLong()
            return MonitorNetworkTotals(
                total_bytes = rxBytes + txBytes,
                rx_bytes = rxBytes,
                tx_bytes = txBytes,
                partial = hasGap || covered < (spanSec * 0.8).toLong(),
                estimated = true,
                period_seconds = spanSec,
                covered_seconds = covered,
            )
        }
    }

    private val centralId = "central"
    private val historyByNode = ConcurrentHashMap<String, ConcurrentLinkedDeque<MonitorPoint>>()
    private val latestCentral = ConcurrentHashMap<String, MonitorPoint>()
    private var samplerJob: Job? = null

    fun start(scope: CoroutineScope) {
        samplerJob?.cancel()
        samplerJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { recordCentralSample() }
                delay(15_000)
            }
        }
    }

    fun stop() {
        samplerJob?.cancel()
        samplerJob = null
    }

    fun recordCentralSample() {
        val runtime = Runtime.getRuntime()
        val totalMem = runtime.totalMemory().coerceAtLeast(1L)
        val usedMem = (totalMem - runtime.freeMemory()).coerceAtLeast(0L)
        val memPct = usedMem.toDouble() / totalMem.toDouble() * 100.0
        val osBean = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
        val load = osBean.systemLoadAverage.let { if (it < 0) 0.0 else (it / osBean.availableProcessors.coerceAtLeast(1)) * 100.0 }
        val point = MonitorPoint(
            t = Clock.System.now().epochSeconds,
            cpu = load.coerceIn(0.0, 100.0),
            memory = memPct.coerceIn(0.0, 100.0),
            disk = 0.0,
            rx = 0.0,
            tx = 0.0,
        )
        latestCentral[centralId] = point
        appendPoint(centralId, point)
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
            rx = metrics.rxBytesPerSec,
            tx = metrics.txBytesPerSec,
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
        operations: OperationsSnapshot,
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

        val nodesList = mutableListOf<MonitorNode>()
        val allRecs = workerNodes.listAll()
        val liveMap = registry.listLive().associateBy { it.record.id }
        val builtinRec = allRecs.firstOrNull { it.isBuiltinCentral }
        val osBean = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
        val rt = Runtime.getRuntime()

        if (builtinRec != null) {
            val live = liveMap[builtinRec.id]
            val online = live != null
            val metrics = live?.lastMetrics
            val rawHist = (historyByNode[builtinRec.id.value]?.toList() ?: emptyList()).filter { it.t >= fromSec }
            val hist = downsampleHistory(rawHist, fromSec, bucket)
            val memTotal = metrics?.memoryTotalBytes ?: builtinRec.memoryTotalBytes ?: rt.totalMemory()
            val memUsed = metrics?.memoryUsedBytes ?: (rt.totalMemory() - rt.freeMemory())
            val memPct = if (memTotal > 0) memUsed.toDouble() / memTotal.toDouble() * 100.0 else 0.0
            val diskTotal = metrics?.diskTotalBytes ?: builtinRec.diskTotalBytes ?: 0L
            val diskUsed = metrics?.diskUsedBytes ?: 0L
            val diskPct = if (diskTotal > 0) diskUsed.toDouble() / diskTotal.toDouble() * 100.0 else 0.0
            nodesList.add(
                MonitorNode(
                    id = "central",
                    label = builtinRec.label,
                    ip = "127.0.0.1",
                    hostname = builtinRec.hostname ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull(),
                    online = online,
                    enabled = builtinRec.enabled,
                    role = when {
                        !builtinRec.enabled -> "central"
                        builtinRec.allowAcceptance -> "formal_executor"
                        else -> "central_executor"
                    },
                    sampled_at = live?.lastHeartbeatAt?.epochSeconds ?: (builtinRec.lastSeenAt?.epochSeconds ?: nowSec),
                    last_seen = builtinRec.lastSeenAt?.epochSeconds ?: nowSec,
                    local = true,
                    current = MonitorCurrent(
                        cpu = metrics?.cpuPercent ?: latestCentral[centralId]?.cpu ?: 0.0,
                        memory = memPct,
                        disk = diskPct,
                        rx = metrics?.rxBytesPerSec ?: 0.0,
                        tx = metrics?.txBytesPerSec ?: 0.0,
                    ),
                    capacity = MonitorCapacity(
                        cpus = builtinRec.cpuCores ?: osBean.availableProcessors,
                        memory_total = memTotal,
                        memory_available = (memTotal - memUsed).coerceAtLeast(0L),
                        disk_used = diskUsed,
                        disk_total = diskTotal,
                    ),
                    history = hist,
                    network_totals = computeNetworkTotals(rawHist, span),
                )
            )
        } else {
            val centralPoint = latestCentral[centralId]
            val rawCentralHist = (historyByNode[centralId]?.toList() ?: emptyList()).filter { it.t >= fromSec }
            val centralHistory = downsampleHistory(rawCentralHist, fromSec, bucket)
            nodesList.add(
                MonitorNode(
                    id = "central",
                    label = "中央服务器 (Central)",
                    ip = "127.0.0.1",
                    hostname = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull(),
                    online = true,
                    enabled = true,
                    role = "central",
                    sampled_at = centralPoint?.t ?: nowSec,
                    last_seen = centralPoint?.t ?: nowSec,
                    local = true,
                    current = MonitorCurrent(
                        cpu = centralPoint?.cpu ?: 0.0,
                        memory = centralPoint?.memory ?: 0.0,
                        disk = centralPoint?.disk ?: 0.0,
                        rx = 0.0,
                        tx = 0.0,
                    ),
                    capacity = MonitorCapacity(
                        cpus = osBean.availableProcessors,
                        memory_total = rt.totalMemory(),
                        memory_available = rt.freeMemory(),
                        disk_used = 0L,
                        disk_total = 0L,
                    ),
                    history = centralHistory,
                    network_totals = computeNetworkTotals(rawCentralHist, span),
                )
            )
        }

        for (rec in allRecs) {
            if (rec.isBuiltinCentral) continue
            val live = liveMap[rec.id]
            val online = live != null && (nowSec - live.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds
            val metrics = live?.lastMetrics
            val rawHist = (historyByNode[rec.id.value]?.toList() ?: emptyList()).filter { it.t >= fromSec }
            val hist = downsampleHistory(rawHist, fromSec, bucket)
            val memPct = if (metrics != null && metrics.memoryTotalBytes > 0) {
                metrics.memoryUsedBytes.toDouble() / metrics.memoryTotalBytes.toDouble() * 100.0
            } else null
            val diskPct = if (metrics != null && metrics.diskTotalBytes > 0) {
                metrics.diskUsedBytes.toDouble() / metrics.diskTotalBytes.toDouble() * 100.0
            } else null
            nodesList.add(
                MonitorNode(
                    id = rec.id.value,
                    label = rec.label,
                    ip = rec.remoteAddress ?: "unknown",
                    hostname = rec.hostname,
                    online = online,
                    enabled = rec.enabled,
                    role = if (rec.allowAcceptance) "formal_executor" else "diagnostic",
                    sampled_at = live?.lastHeartbeatAt?.epochSeconds ?: (rec.lastSeenAt?.epochSeconds ?: 0L),
                    last_seen = rec.lastSeenAt?.epochSeconds,
                    local = false,
                    current = MonitorCurrent(
                        cpu = metrics?.cpuPercent,
                        memory = memPct,
                        disk = diskPct,
                        rx = metrics?.rxBytesPerSec,
                        tx = metrics?.txBytesPerSec,
                    ),
                    capacity = MonitorCapacity(
                        cpus = rec.cpuCores ?: 0,
                        memory_total = rec.memoryTotalBytes ?: 0L,
                        memory_available = (rec.memoryTotalBytes ?: 0L) - (metrics?.memoryUsedBytes ?: 0L),
                        disk_used = metrics?.diskUsedBytes ?: 0L,
                        disk_total = rec.diskTotalBytes ?: 0L,
                    ),
                    history = hist,
                    network_totals = computeNetworkTotals(rawHist, span),
                )
            )
        }

        return MonitorSnapshot(
            now = nowSec,
            range = normalizedRange,
            bucket = bucket,
            nodes = nodesList,
            operations = operations,
        )
    }
}
