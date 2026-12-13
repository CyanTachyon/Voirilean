package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.IsolationMode
import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.workDir
import java.io.File
import java.util.UUID

class CgroupGuard {
    companion object {
        private val NON_MASKABLE_ROOTS = setOf(
            "/", "/usr", "/lib", "/lib64", "/bin", "/sbin",
            "/etc", "/var", "/opt", "/tmp", "/proc", "/dev", "/sys", "/run",
        )

        @JvmStatic
        @JvmOverloads
        fun resolveEffectiveMode(
            configured: IsolationMode,
            isLinux: Boolean,
            bwrapAvailable: Boolean,
            systemdAvailable: Boolean,
            bwrapPath: String = "/usr/bin/bwrap",
        ): IsolationMode = when (configured) {
            IsolationMode.AUTO -> when {
                !isLinux -> IsolationMode.SUBPROCESS
                bwrapAvailable -> IsolationMode.BUBBLEWRAP
                systemdAvailable -> IsolationMode.SYSTEMD_CGROUP
                else -> throw IllegalStateException(
                    "isolationMode=AUTO requires Linux isolation (bubblewrap at '$bwrapPath' or 'systemd-run --user'), neither of which is available on this host. Install bubblewrap (e.g. apt install bubblewrap) or explicitly set runtime.isolationMode: SUBPROCESS to opt out."
                )
            }
            IsolationMode.SUBPROCESS -> IsolationMode.SUBPROCESS
            IsolationMode.SYSTEMD_CGROUP -> IsolationMode.SYSTEMD_CGROUP
            IsolationMode.BUBBLEWRAP -> IsolationMode.BUBBLEWRAP
        }
    }

    data class SlotBudget(
        val memoryBytes: Long,
        val threads: Int,
        val maxSeconds: Long,
    )

    @JvmOverloads
    fun computeBudget(
        configuredSlots: Int,
        totalMemoryBytes: Long,
        cpuCores: Int,
        maxSeconds: Long,
        activeBusySlots: Int = configuredSlots,
    ): SlotBudget {
        val slots = configuredSlots.coerceAtLeast(1)
        val busy = activeBusySlots.coerceAtLeast(1)
        val usable = minOf(
            (totalMemoryBytes * capacityConfig.memoryFraction).toLong(),
            (totalMemoryBytes - capacityConfig.hostMemoryFloorBytes).coerceAtLeast(512L * 1024 * 1024)
        )
        val perSlotMem = (usable / slots).coerceAtLeast(512L * 1024 * 1024)
        val memThreads = ((perSlotMem - 1024L * 1024 * 1024) / (512L * 1024 * 1024)).toInt().coerceAtLeast(1)
        val maxCpu = (if (capacityConfig.maxCpuCores > 0) minOf(cpuCores, capacityConfig.maxCpuCores) else cpuCores).coerceAtLeast(1)
        val cpuShare = ((maxCpu + busy - 1) / busy).coerceAtLeast(1)
        val threads = minOf(cpuShare, memThreads, 16).coerceAtLeast(1)
        return SlotBudget(
            memoryBytes = perSlotMem,
            threads = threads,
            maxSeconds = maxSeconds.coerceAtMost(capacityConfig.maxJobSeconds),
        )
    }

    private val isLinux: Boolean
        get() = System.getProperty("os.name")?.lowercase().orEmpty().contains("linux")

    private val bwrapAvailable: Boolean by lazy {
        if (!isLinux) return@lazy false
        val bwrapBin = File(runtimeConfig.bwrapPath)
        if (!bwrapBin.isFile || !bwrapBin.canExecute()) return@lazy false
        runCatching {
            val res = ProcessRunner.runQuick(
                listOf(runtimeConfig.bwrapPath, "--ro-bind", "/", "/", "--", "true"),
                timeoutSeconds = 3,
            )
            !res.timedOut && res.exitCode == 0
        }.getOrDefault(false)
    }

    private val systemdAvailable: Boolean by lazy {
        if (!isLinux) return@lazy false
        runCatching {
            val res = ProcessRunner.runQuick(listOf("systemd-run", "--user", "--wait", "--quiet", "true"), timeoutSeconds = 3)
            !res.timedOut && res.exitCode == 0
        }.getOrDefault(false)
    }

    private fun wrapWithSystemd(
        jobId: String,
        budget: SlotBudget,
        jobWorkDir: File,
        env: Map<String, String>,
        innerCommand: List<String>,
    ): Pair<List<String>, String> {
        val unitName = "voirilean-$jobId-${UUID.randomUUID().toString().take(8)}.service"
        val wrapped = mutableListOf(
            "systemd-run",
            "--user",
            "--wait",
            "--pipe",
            "--collect",
            "--unit=$unitName",
            "--working-directory=${jobWorkDir.canonicalPath}",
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
        wrapped.addAll(innerCommand)
        return wrapped to unitName
    }

    private fun collectSensitiveMaskDirs(): List<String> {
        val rawCandidates = buildList {
            add(File("/root"))
            System.getenv("HOME")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(workDir)
            add(dataDir)
        }
        val canonical = rawCandidates
            .filter { it.isDirectory }
            .mapNotNull { runCatching { it.canonicalPath }.getOrNull() }
            .filter { p -> p.startsWith("/") && p !in NON_MASKABLE_ROOTS }
            .distinct()
            .sortedBy { it.length }
        val minimal = mutableListOf<String>()
        for (path in canonical) {
            if (minimal.none { parent -> path == parent || path.startsWith("$parent/") }) {
                minimal.add(path)
            }
        }
        return minimal
    }

    @JvmOverloads
    fun wrapCommand(
        jobId: String,
        budget: SlotBudget,
        workDir: File,
        tmpDir: File,
        env: Map<String, String>,
        command: List<String>,
        roBindDirs: List<File> = emptyList(),
    ): Pair<List<String>, String?> {
        val effectiveMode = resolveEffectiveMode(
            configured = runtimeConfig.isolationMode,
            isLinux = isLinux,
            bwrapAvailable = bwrapAvailable,
            systemdAvailable = systemdAvailable,
            bwrapPath = runtimeConfig.bwrapPath,
        )
        return when (effectiveMode) {
            IsolationMode.AUTO -> error("IsolationMode.AUTO must be resolved before wrapCommand")
            IsolationMode.SUBPROCESS -> command to null

            IsolationMode.SYSTEMD_CGROUP -> {
                if (!systemdAvailable) {
                    throw IllegalStateException(
                        "isolationMode=SYSTEMD_CGROUP requires Linux with a working 'systemd-run --user' session, which is unavailable on this host"
                    )
                }
                wrapWithSystemd(jobId, budget, workDir, env, command)
            }

            IsolationMode.BUBBLEWRAP -> {
                val bwrapBin = File(runtimeConfig.bwrapPath)
                if (!isLinux || !bwrapBin.isFile || !bwrapBin.canExecute()) {
                    throw IllegalStateException(
                        "isolationMode=BUBBLEWRAP requires Linux with executable bwrap at '${runtimeConfig.bwrapPath}', which is unavailable on this host"
                    )
                }
                val bwrapCmd = mutableListOf(
                    runtimeConfig.bwrapPath,
                    "--ro-bind", "/", "/",
                    "--dev", "/dev",
                    "--proc", "/proc",
                )
                for (maskDir in collectSensitiveMaskDirs()) {
                    bwrapCmd.addAll(listOf("--tmpfs", maskDir))
                }
                val normalizedRoBinds = roBindDirs
                    .filter { it.isDirectory }
                    .mapNotNull { runCatching { it.canonicalPath }.getOrNull() }
                    .filter { it.startsWith("/") && it != "/" }
                    .distinct()
                    .sortedBy { it.length }
                for (roPath in normalizedRoBinds) {
                    bwrapCmd.addAll(listOf("--ro-bind", roPath, roPath))
                }
                val jobWorkPath = workDir.canonicalPath
                val jobTmpPath = tmpDir.canonicalPath
                bwrapCmd.addAll(
                    listOf(
                        "--bind", jobWorkPath, jobWorkPath,
                        "--bind", jobTmpPath, jobTmpPath,
                        "--chdir", jobWorkPath,
                        "--unshare-net",
                        "--die-with-parent",
                        "--",
                    )
                )
                bwrapCmd.addAll(command)
                if (systemdAvailable) {
                    wrapWithSystemd(jobId, budget, workDir, env, bwrapCmd)
                } else {
                    bwrapCmd to null
                }
            }
        }
    }
}
