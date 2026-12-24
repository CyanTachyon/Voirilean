package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.dataDir
import java.io.File
import java.lang.management.ManagementFactory

class SystemSampler {
    data class NetworkRates(
        val rxBytesPerSec: Double,
        val txBytesPerSec: Double,
        val rxDeltaBytes: Long,
        val txDeltaBytes: Long,
    )

    companion object {
        private val MEMINFO_LINE = Regex("""^([A-Za-z0-9_()]+):\s+(\d+)\s*(kB|B)?""")
        private val VM_STAT_PAGE_SIZE = Regex("""page size of (\d+) bytes""")
        private val VM_STAT_FIELD = Regex("""^([^:]+):\s+(\d+)\.?$""")
        private val LINUX_IGNORED_IFACE_PREFIXES = listOf("veth", "docker", "br-", "virbr", "cni", "flannel", "cali")
        private val MAC_IGNORED_IFACE_PREFIXES = listOf("lo", "gif", "stf", "utun", "awdl", "llw", "bridge", "anpi", "ap")

        /**
         * Parses Linux `/proc/net/dev` into `interface -> (rxBytes, txBytes)`,
         * excluding loopback and common container/virtual bridge interfaces.
         */
        @JvmStatic
        fun parseProcNetDev(content: String): Map<String, Pair<Long, Long>> {
            val out = linkedMapOf<String, Pair<Long, Long>>()
            val lines = content.lines()
            for (i in 2 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val name = line.substring(0, colon).trim()
                if (name.isEmpty() || name == "lo" || LINUX_IGNORED_IFACE_PREFIXES.any { name.startsWith(it) }) continue
                val nums = line.substring(colon + 1).trim().split(Regex("""\s+"""))
                if (nums.size < 9) continue
                val rx = nums[0].toLongOrNull() ?: continue
                val tx = nums[8].toLongOrNull() ?: continue
                if (rx >= 0L && tx >= 0L) out[name] = rx to tx
            }
            return out
        }

        /**
         * Parses macOS `netstat -ibn` `<Link#N>` rows into `interface -> (ibytes, obytes)`,
         * handling both rows with and without a link-layer address column.
         */
        @JvmStatic
        fun parseMacNetstat(content: String): Map<String, Pair<Long, Long>> {
            val out = linkedMapOf<String, Pair<Long, Long>>()
            for (line in content.lineSequence()) {
                if (!line.contains("<Link#")) continue
                val parts = line.trim().split(Regex("""\s+"""))
                if (parts.size < 10) continue
                val name = parts[0].trimEnd('*')
                if (name.isEmpty() || MAC_IGNORED_IFACE_PREFIXES.any { name.startsWith(it) }) continue
                val rx = parts[parts.size - 5].toLongOrNull() ?: continue
                val tx = parts[parts.size - 2].toLongOrNull() ?: continue
                if (rx >= 0L && tx >= 0L) out[name] = rx to tx
            }
            return out
        }

        @JvmStatic
        fun computeNetworkRates(
            prev: Map<String, Pair<Long, Long>>,
            curr: Map<String, Pair<Long, Long>>,
            elapsedSec: Double,
        ): NetworkRates? {
            if (!elapsedSec.isFinite() || elapsedSec < 0.5 || elapsedSec > 120.0) return null
            var deltaRx = 0L
            var deltaTx = 0L
            var matched = 0
            for ((iface, curPair) in curr) {
                val oldPair = prev[iface] ?: continue
                val dRx = curPair.first - oldPair.first
                val dTx = curPair.second - oldPair.second
                if (dRx < 0L || dTx < 0L) continue
                deltaRx += dRx
                deltaTx += dTx
                matched++
            }
            if (matched == 0) return null
            return NetworkRates(
                rxBytesPerSec = deltaRx.toDouble() / elapsedSec,
                txBytesPerSec = deltaTx.toDouble() / elapsedSec,
                rxDeltaBytes = deltaRx,
                txDeltaBytes = deltaTx,
            )
        }

        /**
         * Parses Linux `/proc/meminfo` and returns `(totalBytes, availableBytes)`.
         * Prefers `MemAvailable` (excludes reclaimable page cache/buffers/slab); falls back on older
         * kernels to `MemFree + Buffers + Cached + SReclaimable - Shmem`.
         */
        @JvmStatic
        fun parseProcMemInfo(content: String): Pair<Long, Long>? {
            val values = hashMapOf<String, Long>()
            for (line in content.lineSequence()) {
                val m = MEMINFO_LINE.find(line.trim()) ?: continue
                val key = m.groupValues[1]
                val num = m.groupValues[2].toLongOrNull() ?: continue
                val unit = m.groupValues[3]
                values[key] = if (unit.equals("kB", ignoreCase = true) || unit.isEmpty()) num * 1024L else num
            }
            val total = values["MemTotal"] ?: return null
            if (total <= 0L) return null
            val available = values["MemAvailable"] ?: run {
                val free = values["MemFree"] ?: return null
                val buffers = values["Buffers"] ?: 0L
                val cached = values["Cached"] ?: 0L
                val reclaimable = values["SReclaimable"] ?: 0L
                val shmem = values["Shmem"] ?: 0L
                (free + buffers + cached + reclaimable - shmem).coerceIn(0L, total)
            }
            return total to available.coerceIn(0L, total)
        }

        private fun parseStatField(statText: String?, key: String): Long {
            if (statText.isNullOrBlank()) return 0L
            for (line in statText.lineSequence()) {
                val parts = line.trim().split(Regex("""\s+"""))
                if (parts.size >= 2 && parts[0] == key) {
                    return parts[1].toLongOrNull() ?: 0L
                }
            }
            return 0L
        }

        /**
         * Computes Linux cgroup v2 working-set used bytes (`memory.current - inactive_file`),
         * matching `docker stats` and Kubernetes working-set semantics.
         */
        @JvmStatic
        fun parseCgroupV2UsedBytes(currentText: String, statText: String?, limitBytes: Long): Long? {
            val current = currentText.trim().toLongOrNull() ?: return null
            val inactiveFile = parseStatField(statText, "inactive_file")
            return (current - inactiveFile).coerceIn(0L, limitBytes.coerceAtLeast(0L))
        }

        /**
         * Computes Linux cgroup v1 working-set used bytes (`memory.usage_in_bytes - total_inactive_file`).
         */
        @JvmStatic
        fun parseCgroupV1UsedBytes(usageText: String, statText: String?, limitBytes: Long): Long? {
            val usage = usageText.trim().toLongOrNull() ?: return null
            val inactiveFile = parseStatField(statText, "total_inactive_file")
                .takeIf { it > 0L }
                ?: parseStatField(statText, "inactive_file")
            return (usage - inactiveFile).coerceIn(0L, limitBytes.coerceAtLeast(0L))
        }

        /**
         * Parses macOS `vm_stat` output and returns used memory bytes aligned with `btop`
         * (`(Pages active + Pages wired down) * pageSize`), clamped to `[0, totalBytes]`.
         */
        @JvmStatic
        fun parseMacVmStatUsedBytes(content: String, totalBytes: Long): Long? {
            if (content.isBlank() || totalBytes <= 0L) return null
            var pageSize = 4096L
            var activePages: Long? = null
            var wiredPages: Long? = null
            for (rawLine in content.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val headerMatch = VM_STAT_PAGE_SIZE.find(line)
                if (headerMatch != null) {
                    val ps = headerMatch.groupValues[1].toLongOrNull()
                    if (ps != null && ps > 0L) pageSize = ps
                    continue
                }
                val fieldMatch = VM_STAT_FIELD.matchEntire(line) ?: continue
                val key = fieldMatch.groupValues[1].trim()
                val count = fieldMatch.groupValues[2].toLongOrNull() ?: continue
                when (key) {
                    "Pages active" -> activePages = count
                    "Pages wired down" -> wiredPages = count
                }
            }
            val active = activePages ?: return null
            val wired = wiredPages ?: return null
            if (active < 0L || wired < 0L) return null
            return ((active + wired) * pageSize).coerceIn(0L, totalBytes)
        }

        @JvmStatic
        fun detectOsPlatform(
            osName: String = System.getProperty("os.name").orEmpty(),
            osArch: String = System.getProperty("os.arch").orEmpty(),
        ): String {
            val osLower = osName.lowercase()
            val osLabel = when {
                osLower.contains("linux") -> "Linux"
                osLower.contains("mac") || osLower.contains("darwin") -> "macOS"
                osLower.contains("win") -> "Windows"
                else -> osName.trim().ifEmpty { "Unknown" }
            }
            val archLower = osArch.lowercase()
            val archLabel = when (archLower) {
                "amd64", "x86_64", "x64" -> "x86_64"
                "aarch64", "arm64" -> "arm64"
                else -> osArch.trim().ifEmpty { "unknown" }
            }
            return "$osLabel $archLabel"
        }
    }

    data class HardwareInfo(
        val cpuCores: Int,
        val memoryTotalBytes: Long,
        val diskTotalBytes: Long,
        val diskFreeBytes: Long,
        val recommendedSlots: Int,
        val hardwareMaxSlots: Int,
        val osPlatform: String,
    )

    private val isLinux: Boolean
        get() = System.getProperty("os.name")?.lowercase().orEmpty().contains("linux")

    private val isMac: Boolean
        get() = System.getProperty("os.name")?.lowercase().orEmpty().let { it.contains("mac") || it.contains("darwin") }

    private var lastNetSample: Pair<Long, Map<String, Pair<Long, Long>>>? = null

    private fun readNetworkCounters(): Map<String, Pair<Long, Long>> {
        if (isLinux) {
            return runCatching {
                val f = File("/proc/net/dev")
                if (f.isFile) parseProcNetDev(f.readText()) else emptyMap()
            }.getOrDefault(emptyMap())
        }
        if (isMac) {
            return runCatching {
                val res = ProcessRunner.runQuick(listOf("netstat", "-ibn"), timeoutSeconds = 2, tailLimitChars = 65536)
                if (!res.timedOut && res.exitCode == 0) parseMacNetstat(res.outputTail) else emptyMap()
            }.getOrDefault(emptyMap())
        }
        return emptyMap()
    }

    @Synchronized
    private fun sampleNetwork(seedOnly: Boolean = false): NetworkRates? {
        if (seedOnly && lastNetSample != null) return null
        val curr = readNetworkCounters()
        if (curr.isEmpty()) return null
        val nowNanos = System.nanoTime()
        val prev = lastNetSample
        lastNetSample = nowNanos to curr
        if (seedOnly || prev == null) return null
        val elapsedSec = (nowNanos - prev.first) / 1_000_000_000.0
        return computeNetworkRates(prev.second, curr, elapsedSec)
    }

    fun hardwareInfo(reserveMemoryBytes: Long = 0L, reserveCpuCores: Int = 0): HardwareInfo {
        sampleNetwork(seedOnly = true)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val memTotal = readTotalPhysicalMemory()
        val diskTotal = dataDir.totalSpace.coerceAtLeast(1L)
        val diskFree = dataDir.usableSpace.coerceAtLeast(0L)
        val usableMem = (memTotal - reserveMemoryBytes).coerceAtLeast(3L * 1024 * 1024 * 1024)
        val usableCores = (cores - reserveCpuCores).coerceAtLeast(1)
        val memSlots = (usableMem / (3L * 1024 * 1024 * 1024)).toInt().coerceAtLeast(1)
        val cpuSlots = (usableCores / 2).coerceAtLeast(1)
        val hwMax = capacityConfig.hardwareMaxSlots.coerceAtLeast(1)
        val recommended = if (capacityConfig.defaultSlots > 0) {
            capacityConfig.defaultSlots.coerceIn(1, hwMax)
        } else {
            minOf(memSlots, cpuSlots, hwMax).coerceAtLeast(1)
        }
        return HardwareInfo(
            cpuCores = cores,
            memoryTotalBytes = memTotal,
            diskTotalBytes = diskTotal,
            diskFreeBytes = diskFree,
            recommendedSlots = recommended,
            hardwareMaxSlots = hwMax,
            osPlatform = detectOsPlatform(),
        )
    }

    fun sampleMetrics(): WorkerFrame.TelemetryMetrics {
        val osBean = ManagementFactory.getOperatingSystemMXBean()
        val cpuPct = if (osBean is com.sun.management.OperatingSystemMXBean) {
            (osBean.cpuLoad * 100.0).let { if (it.isNaN() || it < 0) 0.0 else it }
        } else {
            0.0
        }
        val (memTotal, memUsed) = readMemoryUsage()
        val net = sampleNetwork(seedOnly = false)
        val diskTotal = dataDir.totalSpace.coerceAtLeast(1L)
        val diskFree = dataDir.usableSpace.coerceAtLeast(0L)
        val diskUsed = (diskTotal - diskFree).coerceAtLeast(0L)
        return WorkerFrame.TelemetryMetrics(
            cpuPercent = cpuPct.coerceIn(0.0, 100.0),
            memoryUsedBytes = memUsed,
            memoryTotalBytes = memTotal,
            diskUsedBytes = diskUsed,
            diskFreeBytes = diskFree,
            diskTotalBytes = diskTotal,
            netRxBytesPerSec = net?.rxBytesPerSec,
            netTxBytesPerSec = net?.txBytesPerSec,
            netRxDeltaBytes = net?.rxDeltaBytes,
            netTxDeltaBytes = net?.txDeltaBytes,
        )
    }

    private fun readMemoryUsage(): Pair<Long, Long> {
        val osTotal = readTotalPhysicalMemory()
        if (isLinux) {
            val procMem = runCatching {
                val f = File("/proc/meminfo")
                if (f.isFile) parseProcMemInfo(f.readText()) else null
            }.getOrNull()
            if (procMem != null) {
                val (hostTotal, hostAvailable) = procMem
                if (osTotal > 0L && osTotal < (hostTotal * 98L) / 100L) {
                    // Container cgroup memory limit is tighter than host RAM; read cgroup working set.
                    val cgroupUsed = readLinuxCgroupUsedBytes(osTotal)
                        ?: (osTotal - readFreePhysicalMemory(osTotal)).coerceIn(0L, osTotal)
                    return osTotal to cgroupUsed
                }
                return hostTotal to (hostTotal - hostAvailable).coerceIn(0L, hostTotal)
            }
        }
        if (isMac && osTotal > 0L) {
            val macUsed = runCatching {
                val res = ProcessRunner.runQuick(listOf("vm_stat"), timeoutSeconds = 2, tailLimitChars = 16384)
                if (!res.timedOut && res.exitCode == 0) parseMacVmStatUsedBytes(res.outputTail, osTotal) else null
            }.getOrNull()
            if (macUsed != null) {
                return osTotal to macUsed
            }
        }
        val memFree = readFreePhysicalMemory(osTotal)
        return osTotal to (osTotal - memFree).coerceAtLeast(0L)
    }

    private fun readLinuxCgroupUsedBytes(limitBytes: Long): Long? {
        // Resolve cgroup v2 directories: process-specific path from /proc/self/cgroup + container root /sys/fs/cgroup
        val v2Candidates = mutableListOf<File>()
        runCatching {
            val selfCg = File("/proc/self/cgroup")
            if (selfCg.isFile) {
                for (line in selfCg.readLines()) {
                    if (line.startsWith("0::")) {
                        val rel = line.removePrefix("0::").trim().trimStart('/')
                        if (rel.isNotEmpty()) v2Candidates.add(File("/sys/fs/cgroup/$rel"))
                    }
                }
            }
        }
        v2Candidates.add(File("/sys/fs/cgroup"))
        for (dir in v2Candidates.distinct()) {
            val curFile = File(dir, "memory.current")
            if (curFile.isFile) {
                val statText = runCatching { File(dir, "memory.stat").takeIf { it.isFile }?.readText() }.getOrNull()
                val parsed = runCatching { parseCgroupV2UsedBytes(curFile.readText(), statText, limitBytes) }.getOrNull()
                if (parsed != null) return parsed
            }
        }
        // Fallback to cgroup v1 memory controller
        val v1Dir = File("/sys/fs/cgroup/memory")
        val v1Usage = File(v1Dir, "memory.usage_in_bytes")
        if (v1Usage.isFile) {
            val statText = runCatching { File(v1Dir, "memory.stat").takeIf { it.isFile }?.readText() }.getOrNull()
            return runCatching { parseCgroupV1UsedBytes(v1Usage.readText(), statText, limitBytes) }.getOrNull()
        }
        return null
    }

    private fun readTotalPhysicalMemory(): Long {
        val osBean = ManagementFactory.getOperatingSystemMXBean()
        if (osBean is com.sun.management.OperatingSystemMXBean) {
            val v = osBean.totalMemorySize
            if (v > 0) return v
        }
        return Runtime.getRuntime().maxMemory()
    }

    private fun readFreePhysicalMemory(total: Long): Long {
        val osBean = ManagementFactory.getOperatingSystemMXBean()
        if (osBean is com.sun.management.OperatingSystemMXBean) {
            val v = osBean.freeMemorySize
            if (v >= 0) return v
        }
        return total / 2
    }
}
