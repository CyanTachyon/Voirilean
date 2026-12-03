package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.IsolationMode
import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.config.runtimeConfig
import java.io.File
import java.util.UUID

class CgroupGuard {
    data class SlotBudget(
        val slotIndex: Int,
        val memoryBytes: Long,
        val threads: Int,
        val maxSeconds: Long,
    )

    fun computeBudget(slotIndex: Int, activeSlots: Int, totalMemoryBytes: Long, cpuCores: Int, maxSeconds: Long): SlotBudget {
        val slots = activeSlots.coerceAtLeast(1)
        val usable = minOf(
            (totalMemoryBytes * capacityConfig.memoryFraction).toLong(),
            (totalMemoryBytes - capacityConfig.hostMemoryFloorBytes).coerceAtLeast(512L * 1024 * 1024)
        )
        val perSlotMem = (usable / slots).coerceAtLeast(512L * 1024 * 1024)
        val memThreads = ((perSlotMem - 1024L * 1024 * 1024) / (512L * 1024 * 1024)).toInt().coerceAtLeast(1)
        val maxCpu = if (capacityConfig.maxCpuCores > 0) minOf(cpuCores, capacityConfig.maxCpuCores) else cpuCores
        val threads = minOf(maxCpu.coerceAtLeast(1), memThreads, 16).coerceAtLeast(1)
        return SlotBudget(
            slotIndex = slotIndex,
            memoryBytes = perSlotMem,
            threads = threads,
            maxSeconds = maxSeconds.coerceAtMost(capacityConfig.maxJobSeconds),
        )
    }

    fun isSandboxedAvailable(): Boolean {
        if (runtimeConfig.isolationMode != IsolationMode.SYSTEMD_CGROUP) return false
        val os = System.getProperty("os.name")?.lowercase().orEmpty()
        if (!os.contains("linux")) return false
        return runCatching {
            val proc = ProcessBuilder("systemd-run", "--user", "--version").start()
            proc.waitFor() == 0
        }.getOrDefault(false)
    }

    fun wrapCommand(jobId: String, budget: SlotBudget, command: List<String>): Pair<List<String>, String?> {
        val inner = if (runtimeConfig.useBubblewrap && File(runtimeConfig.bwrapPath).canExecute()) {
            listOf(runtimeConfig.bwrapPath, "--unshare-net", "--die-with-parent", "--") + command
        } else {
            command
        }
        if (isSandboxedAvailable()) {
            val unitName = "voirilean-$jobId-${UUID.randomUUID().toString().take(8)}.service"
            val wrapped = mutableListOf(
                "systemd-run",
                "--user",
                "--wait",
                "--pipe",
                "--collect",
                "--unit=$unitName",
                "--property=KillMode=control-group",
                "--property=MemoryMax=${budget.memoryBytes}",
                "--property=MemorySwapMax=0",
                "--property=TasksMax=4096",
                "--property=RuntimeMaxSec=${budget.maxSeconds}",
            )
            if (capacityConfig.maxCpuCores > 0) {
                wrapped.add("--property=CPUQuota=${capacityConfig.maxCpuCores * 100}%")
            }
            wrapped.add("--")
            wrapped.addAll(inner)
            return wrapped to unitName
        }
        return inner to null
    }
}
