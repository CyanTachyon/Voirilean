package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.dashboard.MonitorWorkloadBundle
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class TelemetryStore(
    private val customFile: File? = null,
) {
    companion object {
        private const val RETENTION_SECONDS = 4L * 86400L
        private const val FLUSH_INTERVAL_MS = 60_000L

        private inline fun avgOrNull(pts: List<MonitorPoint>, sel: (MonitorPoint) -> Double?): Double? {
            var sum = 0.0
            var count = 0
            for (p in pts) sel(p)?.let { sum += it; count++ }
            return if (count > 0) sum / count else null
        }

        private fun pct(used: Long, total: Long): Double? =
            if (total > 0L) used.toDouble() / total.toDouble() * 100.0 else null

        fun downsampleHistory(points: List<MonitorPoint>, fromSec: Long, bucketSec: Long): List<MonitorPoint> {
            val filtered = points.filter { (it.t ?: 0L) >= fromSec }
            if (filtered.isEmpty()) return emptyList()
            val ordered = if (filtered.size > 1 && (1 until filtered.size).any { (filtered[it].t ?: 0L) < (filtered[it - 1].t ?: 0L) }) {
                filtered.sortedBy { it.t ?: 0L }
            } else {
                filtered
            }
            val b = bucketSec.coerceAtLeast(1L)
            return ordered
                .groupBy { (((it.t ?: 0L) - fromSec) / b) * b + fromSec }
                .entries
                .map { (_, pts) ->
                    if (pts.size == 1) pts[0]
                    else MonitorPoint(
                        t = pts.sumOf { it.t ?: 0L } / pts.size,
                        cpu = avgOrNull(pts) { it.cpu },
                        memory = avgOrNull(pts) { it.memory },
                        disk = avgOrNull(pts) { it.disk },
                        rx = avgOrNull(pts) { it.rx },
                        tx = avgOrNull(pts) { it.tx },
                    )
                }
        }
    }

    @Serializable
    private data class StoredSample(
        val point: MonitorPoint,
        val rxDeltaBytes: Long? = null,
        val txDeltaBytes: Long? = null,
    )

    private val logger = VoirileanLogger.getLogger<TelemetryStore>()
    private val storageFile: File get() = customFile ?: File(dataDir, "telemetry.json.gz")
    private val historyByNode = ConcurrentHashMap<String, ConcurrentLinkedDeque<StoredSample>>()
    private val dirty = AtomicBoolean(false)
    private val flushLock = Any()

    @Volatile
    private var flushJob: Job? = null

    fun start(scope: CoroutineScope) {
        loadFromDisk()
        flushJob?.cancel()
        flushJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(FLUSH_INTERVAL_MS)
                flushDirty()
            }
        }
    }

    fun stopAndFlush() {
        flushJob?.cancel()
        flushJob = null
        flushDirty()
    }

    fun loadFromDisk(nowSec: Long = Clock.System.now().epochSeconds) {
        val file = storageFile
        if (!file.isFile) return
        val cutoff = nowSec - RETENTION_SECONDS
        val parsed = runCatching {
            GZIPInputStream(file.inputStream().buffered()).use { ins ->
                dataJson.decodeFromString<Map<String, List<StoredSample>>>(ins.readBytes().toString(Charsets.UTF_8))
            }
        }.onFailure { err ->
            logger.warning("Removing unreadable telemetry file ${file.name}: ${err.message}")
            runCatching { file.delete() }
        }.getOrNull() ?: return

        parsed.forEach { (nodeKey, list) ->
            val fresh = list.filter { (it.point.t ?: 0L) >= cutoff }.sortedBy { it.point.t ?: 0L }
            if (fresh.isNotEmpty()) historyByNode[nodeKey] = ConcurrentLinkedDeque(fresh)
        }
    }

    fun flushDirty(nowSec: Long = Clock.System.now().epochSeconds) {
        if (!dirty.compareAndSet(true, false)) return
        synchronized(flushLock) {
            val cutoff = nowSec - RETENTION_SECONDS
            val snapshot = historyByNode.mapValues { (_, q) -> q.filter { (it.point.t ?: 0L) >= cutoff } }
                .filterValues { it.isNotEmpty() }
            runCatching {
                if (snapshot.isEmpty()) {
                    storageFile.delete()
                } else {
                    val bytes = ByteArrayOutputStream().apply {
                        GZIPOutputStream(this).use { it.write(dataJson.encodeToString(snapshot).toByteArray()) }
                    }.toByteArray()
                    FileUtils.atomicWriteBytes(storageFile, bytes)
                }
            }.onFailure { err ->
                dirty.set(true)
                logger.warning("Failed persisting telemetry: ${err.message}")
            }
        }
    }

    fun removeNode(nodeId: WorkerNodeId) {
        historyByNode.remove(nodeId.value)
        dirty.set(true)
    }

    fun recordWorkerHeartbeat(
        nodeId: WorkerNodeId,
        metrics: WorkerFrame.TelemetryMetrics,
        timestampSec: Long = Clock.System.now().epochSeconds,
    ) {
        val point = MonitorPoint(
            t = timestampSec,
            cpu = metrics.cpuPercent,
            memory = pct(metrics.memoryUsedBytes, metrics.memoryTotalBytes) ?: 0.0,
            disk = pct(metrics.diskUsedBytes, metrics.diskTotalBytes) ?: 0.0,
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
        val cutoff = (sample.point.t ?: 0L) - RETENTION_SECONDS
        while (true) {
            val head = deque.peekFirst() ?: break
            if ((head.point.t ?: 0L) < cutoff) deque.pollFirst() else break
        }
        dirty.set(true)
    }

    private fun computeNetworkTotals(samples: List<StoredSample>, fromSec: Long): MonitorNetworkTotals? {
        var rxSum = 0L
        var txSum = 0L
        var count = 0
        for (s in samples) {
            if ((s.point.t ?: 0L) < fromSec) continue
            val rxD = s.rxDeltaBytes
            val txD = s.txDeltaBytes
            if (rxD != null && txD != null && rxD >= 0L && txD >= 0L) {
                rxSum += rxD
                txSum += txD
                count++
            }
        }
        if (count == 0) return null
        return MonitorNetworkTotals(rxBytes = rxSum, txBytes = txSum)
    }

    fun buildMonitorSnapshot(
        range: String,
        registry: WorkerRegistry,
        workload: MonitorWorkloadBundle,
        viewer: AuthUser? = null,
        targetEnvHash: String? = null,
    ): MonitorSnapshot {
        val nowSec = Clock.System.now().epochSeconds
        val span = when (range) {
            "6h" -> 6L * 3600
            "24h" -> 86400L
            "3d" -> 3L * 86400
            else -> 3600L
        }
        val bucket = (span / 120L).coerceAtLeast(15L)
        val fromSec = nowSec - span

        val liveList = registry.listLive()
        val liveMap = liveList.associateBy { it.record.id }
        val totalSlots = liveList
            .filter { it.enabled && WorkerRegistry.isOnline(it.record, it, nowSec) }
            .sumOf { it.configuredSlots }

        val nodesList = workload.nodes.map { rec ->
            val live = liveMap[rec.id]
            val online = WorkerRegistry.isOnline(rec, live, nowSec)
            val metrics = live?.lastMetrics
            val rawSamples = historyByNode[rec.id.value]?.toList() ?: emptyList()
            val hist = downsampleHistory(rawSamples.map { it.point }, fromSec, bucket)
            val netTotals = computeNetworkTotals(rawSamples, fromSec)
            val memTotal = metrics?.memoryTotalBytes ?: rec.memoryTotalBytes ?: 0L
            val memUsed = metrics?.memoryUsedBytes ?: 0L
            val memPct = if (metrics != null) pct(memUsed, memTotal) else null
            val diskTotal = metrics?.diskTotalBytes ?: rec.diskTotalBytes ?: 0L
            val diskUsed = metrics?.diskUsedBytes ?: 0L
            val diskPct = if (metrics != null) pct(diskUsed, diskTotal) else null

            val resolvedIp = if (WorkerRegistry.canSeeNetInfo(rec, viewer)) {
                if (rec.isBuiltinCentral) "127.0.0.1" else (rec.remoteAddress ?: "unknown")
            } else null
            val owner = if (rec.isBuiltinCentral) null else rec.ownerUserId?.let { workload.ownerMap[it] }
            val readyList = live?.readyEnvs?.toList()?.sorted() ?: rec.readyEnvs
            val prepList = live?.preparingEnvs?.toList()?.sorted() ?: emptyList()
            val failedMap = live?.failedEnvs?.toMap() ?: rec.failedEnvs
            val versMap = live?.envVersions?.toMap() ?: rec.envVersions
            MonitorNode(
                id = rec.id.value,
                nodeName = rec.nodeName,
                label = rec.label,
                isBuiltinCentral = rec.isBuiltinCentral,
                ownerUsername = owner?.username,
                ownerDisplayName = owner?.displayName,
                osPlatform = rec.osPlatform,
                ip = resolvedIp,
                online = online,
                enabled = rec.enabled,
                trusted = rec.trusted,
                allowDiagnostic = rec.allowDiagnostic,
                allowTypecheck = rec.allowTypecheck,
                allowAcceptance = rec.allowAcceptance,
                preferRemoteForDiagnostic = rec.preferRemoteForDiagnostic,
                allowAgentSandbox = rec.allowAgentSandbox,
                agentSandboxSlots = rec.agentSandboxSlots,
                agentSandboxMemoryMb = rec.agentSandboxMemoryMb,
                agentSandboxCpuCores = rec.agentSandboxCpuCores,
                agentSandboxPidsLimit = rec.agentSandboxPidsLimit,
                sandbox = if (online) live?.sandbox else null,
                configuredSlots = rec.configuredSlots,
                capacityConfig = rec.capacity,
                busySlots = live?.busySlotsCount ?: 0,
                runtimeMatched = targetEnvHash == null || targetEnvHash in readyList,
                readyEnvs = readyList,
                preparingEnvs = prepList,
                failedEnvs = failedMap,
                envVersions = versMap,
                canEditSlots = viewer != null && (viewer.permission.isAdmin() || (!rec.isBuiltinCentral && rec.ownerUserId == viewer.id)),
                canEditRoles = viewer?.permission?.isAdmin() == true,
                current = MonitorPoint(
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
            )
        }

        return MonitorSnapshot(
            now = nowSec,
            bucket = bucket,
            totalSlots = totalSlots,
            queuedAcceptanceCount = workload.queuedAcceptanceCount,
            queuedDiagnosticCount = workload.queuedDiagnosticCount,
            nodes = nodesList,
        )
    }
}
