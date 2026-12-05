package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.dataDir
import java.io.File
import java.lang.management.ManagementFactory

class SystemSampler {
    data class HardwareInfo(
        val cpuCores: Int,
        val memoryTotalBytes: Long,
        val diskTotalBytes: Long,
        val recommendedSlots: Int,
        val hardwareMaxSlots: Int,
    )

    fun hardwareInfo(reserveMemoryBytes: Long = 0L, reserveCpuCores: Int = 0): HardwareInfo {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val memTotal = readTotalPhysicalMemory()
        val diskTotal = dataDir.totalSpace.coerceAtLeast(1L)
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
            recommendedSlots = recommended,
            hardwareMaxSlots = hwMax,
        )
    }

    fun sampleMetrics(): WorkerFrame.TelemetryMetrics {
        val osBean = ManagementFactory.getOperatingSystemMXBean()
        val cpuPct = if (osBean is com.sun.management.OperatingSystemMXBean) {
            (osBean.cpuLoad * 100.0).let { if (it.isNaN() || it < 0) 0.0 else it }
        } else {
            0.0
        }
        val memTotal = readTotalPhysicalMemory()
        val memFree = readFreePhysicalMemory(memTotal)
        val memUsed = (memTotal - memFree).coerceAtLeast(0L)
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
        )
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

    fun machineId(): String {
        val f = File("/etc/machine-id")
        if (f.isFile) return f.readText().trim()
        val host = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("localhost")
        return dev.voirilyn.voirilean.utils.FileUtils.sha256Hex("$host:${System.getProperty("user.name")}").take(32)
    }
}
