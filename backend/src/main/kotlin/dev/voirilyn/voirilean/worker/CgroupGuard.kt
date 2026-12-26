package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.config.IsolationMode
import dev.voirilyn.voirilean.config.capacityConfig
import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.utils.HostOs
import dev.voirilyn.voirilean.workDir
import java.io.File
import java.util.Locale
import java.util.UUID

class CgroupGuard {
    private val logger = VoirileanLogger.getLogger<CgroupGuard>()
    private val sliceLock = Any()
    private var sliceSupported: Boolean? = null
    private var configuredSliceMemMax: Long = -1L

    companion object {
        internal const val JOBS_SLICE_NAME = "voirilean-jobs.slice"
        internal const val JOB_SWAP_MAX_BYTES = 2L * 1024 * 1024 * 1024

        private val NON_MASKABLE_ROOTS = setOf(
            "/", "/usr", "/lib", "/lib64", "/bin", "/sbin",
            "/etc", "/var", "/opt", "/tmp", "/proc", "/dev", "/sys", "/run",
        )

        internal fun formatMem(bytes: Long): String =
            if (bytes >= 1_073_741_824L) String.format(Locale.US, "%.1f GiB", bytes / 1_073_741_824.0)
            else String.format(Locale.US, "%.0f MiB", bytes / 1_048_576.0)

        internal fun buildSystemdRunCommand(
            unitName: String,
            budget: SlotBudget,
            workingDir: String,
            env: Map<String, String>,
            innerCommand: List<String>,
            useElasticSlice: Boolean,
            maxCpuCores: Int = capacityConfig.maxCpuCores,
        ): List<String> {
            val effectiveMax = maxOf(budget.memoryMaxBytes, budget.memoryHighBytes)
            val wrapped = mutableListOf(
                "systemd-run",
                "--user",
                "--wait",
                "--pipe",
                "--collect",
                "--unit=$unitName",
                "--working-directory=$workingDir",
                "--property=KillMode=control-group",
            )
            if (useElasticSlice) {
                wrapped.add("--slice=$JOBS_SLICE_NAME")
                wrapped.add("--property=MemoryHigh=${budget.memoryHighBytes}")
                wrapped.add("--property=MemoryMax=$effectiveMax")
                wrapped.add("--property=MemorySwapMax=$JOB_SWAP_MAX_BYTES")
            } else {
                wrapped.add("--property=MemoryMax=${budget.memoryHighBytes}")
                wrapped.add("--property=MemorySwapMax=0")
            }
            wrapped.add("--property=TasksMax=4096")
            wrapped.add("--property=RuntimeMaxSec=${budget.maxSeconds}")
            if (maxCpuCores > 0) {
                wrapped.add("--property=CPUQuota=${maxCpuCores * 100}%")
            }
            for ((k, v) in env) {
                wrapped.add("--setenv=$k=$v")
            }
            wrapped.add("--")
            wrapped.addAll(innerCommand)
            return wrapped
        }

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
        val memoryHighBytes: Long,
        val memoryMaxBytes: Long,
        val threads: Int,
        val buildThreads: Int = threads,
        val maxSeconds: Long,
    ) {
        fun formatMemorySummary(): String =
            "MemoryHigh=${formatMem(memoryHighBytes)}, MemoryMax=${formatMem(memoryMaxBytes)}"
    }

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
            (totalMemoryBytes - capacityConfig.hostMemoryFloorBytes).coerceAtLeast(512L * 1024 * 1024),
        ).coerceAtLeast(512L * 1024 * 1024)
        val perSlotMem = (usable / slots).coerceAtLeast(512L * 1024 * 1024)
        val memThreads = ((perSlotMem - 1024L * 1024 * 1024) / (512L * 1024 * 1024)).toInt().coerceAtLeast(1)
        val buildMemThreads = (perSlotMem / (2L * 1024 * 1024 * 1024)).toInt().coerceAtLeast(1)
        val maxCpu = (if (capacityConfig.maxCpuCores > 0) minOf(cpuCores, capacityConfig.maxCpuCores) else cpuCores).coerceAtLeast(1)
        val cpuShare = ((maxCpu + busy - 1) / busy).coerceAtLeast(1)
        val threads = minOf(cpuShare, memThreads, 16).coerceAtLeast(1)
        val buildThreads = minOf(threads, buildMemThreads)
        return SlotBudget(
            memoryHighBytes = perSlotMem,
            memoryMaxBytes = maxOf(usable, perSlotMem),
            threads = threads,
            buildThreads = buildThreads,
            maxSeconds = maxSeconds.coerceAtMost(capacityConfig.maxJobSeconds),
        )
    }

    private val bwrapAvailable: Boolean by lazy {
        if (!HostOs.isLinux) return@lazy false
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
        if (!HostOs.isLinux) return@lazy false
        runCatching {
            val res = ProcessRunner.runQuick(listOf("systemd-run", "--user", "--wait", "--quiet", "true"), timeoutSeconds = 3)
            !res.timedOut && res.exitCode == 0
        }.getOrDefault(false)
    }

    private fun ensureJobsSliceConfigured(memoryMaxBytes: Long): Boolean = synchronized(sliceLock) {
        if (sliceSupported == false) return false
        if (sliceSupported == true && configuredSliceMemMax == memoryMaxBytes) return true
        val ok = runCatching {
            val res = ProcessRunner.runQuick(
                listOf(
                    "systemctl", "--user", "set-property", "--runtime",
                    JOBS_SLICE_NAME,
                    "MemoryMax=$memoryMaxBytes",
                    "MemorySwapMax=$JOB_SWAP_MAX_BYTES",
                ),
                timeoutSeconds = 5,
            )
            !res.timedOut && res.exitCode == 0
        }.getOrDefault(false)
        if (ok) {
            sliceSupported = true
            configuredSliceMemMax = memoryMaxBytes
        } else {
            sliceSupported = false
            logger.warning("systemd-run --user slice '$JOBS_SLICE_NAME' set-property unavailable; falling back to per-slot MemoryMax")
        }
        ok
    }

    private fun wrapWithSystemd(
        jobId: String,
        budget: SlotBudget,
        jobWorkDir: File,
        env: Map<String, String>,
        innerCommand: List<String>,
    ): Pair<List<String>, String> {
        val unitName = "voirilean-$jobId-${UUID.randomUUID().toString().take(8)}.service"
        val effectiveMax = maxOf(budget.memoryMaxBytes, budget.memoryHighBytes)
        val wrapped = buildSystemdRunCommand(
            unitName = unitName,
            budget = budget,
            workingDir = jobWorkDir.canonicalPath,
            env = env,
            innerCommand = innerCommand,
            useElasticSlice = ensureJobsSliceConfigured(effectiveMax),
        )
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
            isLinux = HostOs.isLinux,
            bwrapAvailable = bwrapAvailable,
            systemdAvailable = systemdAvailable,
            bwrapPath = runtimeConfig.bwrapPath,
        )
        return when (effectiveMode) {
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
                if (!bwrapAvailable) {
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

            IsolationMode.AUTO -> error("Unreachable")
        }
    }
}
