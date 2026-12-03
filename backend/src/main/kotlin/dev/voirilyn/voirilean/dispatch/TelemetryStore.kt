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
        val centralPoint = latestCentral[centralId]
        val centralHistory = (historyByNode[centralId]?.toList() ?: emptyList()).filter { it.t >= fromSec }
        val osBean = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
        val rt = Runtime.getRuntime()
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
            )
        )

        val liveMap = registry.listLive().associateBy { it.record.id }
        for (rec in workerNodes.listAll()) {
            val live = liveMap[rec.id]
            val online = live != null && (nowSec - live.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds
            val metrics = live?.lastMetrics
            val hist = (historyByNode[rec.id.value]?.toList() ?: emptyList()).filter { it.t >= fromSec }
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
