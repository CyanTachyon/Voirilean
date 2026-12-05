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

    private val systemdAvailable: Boolean by lazy {
        val os = System.getProperty("os.name")?.lowercase().orEmpty()
        if (!os.contains("linux")) return@lazy false
        runCatching {
            val proc = ProcessBuilder("systemd-run", "--user", "--wait", "--quiet", "true")
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        }.getOrDefault(false)
    }

    fun isSandboxedAvailable(): Boolean = when (runtimeConfig.isolationMode) {
        IsolationMode.SYSTEMD_CGROUP -> systemdAvailable
        IsolationMode.BUBBLEWRAP -> File(runtimeConfig.bwrapPath).canExecute()
        IsolationMode.SUBPROCESS -> false
    }

    fun wrapCommand(
        jobId: String,
        budget: SlotBudget,
        workDir: File,
        tmpDir: File,
        env: Map<String, String>,
        command: List<String>,
    ): Pair<List<String>, String?> {
        val useBwrap = runtimeConfig.isolationMode == IsolationMode.BUBBLEWRAP &&
            File(runtimeConfig.bwrapPath).canExecute()
        val inner = if (useBwrap) {
            listOf(
                runtimeConfig.bwrapPath,
                "--ro-bind", "/", "/",
                "--dev", "/dev",
                "--proc", "/proc",
                "--bind", workDir.canonicalPath, workDir.canonicalPath,
                "--bind", tmpDir.canonicalPath, tmpDir.canonicalPath,
                "--chdir", workDir.canonicalPath,
                "--unshare-net",
                "--die-with-parent",
                "--",
            ) + command
        } else {
            command
        }
        if (runtimeConfig.isolationMode == IsolationMode.SYSTEMD_CGROUP && systemdAvailable) {
            val unitName = "voirilean-$jobId-${UUID.randomUUID().toString().take(8)}.service"
            val wrapped = mutableListOf(
                "systemd-run",
                "--user",
                "--wait",
                "--pipe",
                "--collect",
                "--unit=$unitName",
                "--working-directory=${workDir.canonicalPath}",
                "--property=KillMode=control-group",
                "--property=MemoryMax=${budget.memoryBytes}",
                "--property=MemorySwapMax=0",
                "--property=TasksMax=4096",
                "--property=RuntimeMaxSec=${budget.maxSeconds}",
            )
            if (capacityConfig.maxCpuCores > 0) {
                wrapped.add("--property=CPUQuota=${capacityConfig.maxCpuCores * 100}%")
            }
            for ((k, v) in env) {
                wrapped.add("--setenv=$k=$v")
            }
            wrapped.add("--")
            wrapped.addAll(inner)
            return wrapped to unitName
        }
        return inner to null
    }
}
