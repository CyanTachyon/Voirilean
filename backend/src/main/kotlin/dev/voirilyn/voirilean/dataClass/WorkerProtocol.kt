package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Internal value object grouping a worker's runtime environment status maps (JSON wire format stays flat). */
data class RuntimeEnvSnapshot(
    val readyEnvs: List<String> = emptyList(),
    val preparingEnvs: List<String> = emptyList(),
    val failedEnvs: Map<String, String> = emptyMap(),
    val envVersions: Map<String, String> = emptyMap(),
)

fun WorkerNodeRecord.runtimeSnapshot(): RuntimeEnvSnapshot =
    RuntimeEnvSnapshot(readyEnvs, preparingEnvs, failedEnvs, envVersions)

@Serializable
sealed interface WorkerFrame {
    val ts: Instant

    @Serializable
    data class HardwareProfile(
        val cpuCores: Int,
        val memoryTotalBytes: Long,
        val diskTotalBytes: Long,
        val recommendedSlots: Int,
        val hardwareMaxSlots: Int,
    )

    @Serializable
    data class RunningJobBrief(
        val jobId: String,
        val slotIndex: Int,
    )

    @Serializable
    data class TelemetryMetrics(
        val cpuPercent: Double,
        val memoryUsedBytes: Long,
        val memoryTotalBytes: Long,
        val diskUsedBytes: Long,
        val diskFreeBytes: Long,
        val diskTotalBytes: Long,
    )

    @Serializable
    @SerialName("worker.hello")
    data class WorkerHello(
        override val ts: Instant,
        val protocolVersion: Int,
        val nodeName: String,
        val hostname: String,
        val readyEnvs: List<String> = emptyList(),
        val preparingEnvs: List<String> = emptyList(),
        val failedEnvs: Map<String, String> = emptyMap(),
        val envVersions: Map<String, String> = emptyMap(),
        val sandboxed: Boolean,
        val hardware: HardwareProfile,
        val runningJobs: List<RunningJobBrief> = emptyList(),
    ) : WorkerFrame {
        fun runtimeSnapshot() = RuntimeEnvSnapshot(readyEnvs, preparingEnvs, failedEnvs, envVersions)
    }

    @Serializable
    @SerialName("central.welcome")
    data class CentralWelcome(
        override val ts: Instant,
        val nodeId: String,
        val requiredEnvs: List<RuntimeSourceSpec> = emptyList(),
        val enabled: Boolean,
        val configuredSlots: Int,
        val allowDiagnostic: Boolean,
        val allowAcceptance: Boolean,
        val heartbeatIntervalSeconds: Long,
    ) : WorkerFrame

    @Serializable
    @SerialName("central.config_update")
    data class CentralConfigUpdate(
        override val ts: Instant,
        val enabled: Boolean,
        val configuredSlots: Int,
        val allowDiagnostic: Boolean,
        val allowAcceptance: Boolean,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.heartbeat")
    data class WorkerHeartbeat(
        override val ts: Instant,
        val metrics: TelemetryMetrics,
        val busySlots: List<Int>,
        val runningJobIds: List<String>,
        val readyEnvs: List<String> = emptyList(),
        val preparingEnvs: List<String> = emptyList(),
        val failedEnvs: Map<String, String> = emptyMap(),
        val envVersions: Map<String, String> = emptyMap(),
    ) : WorkerFrame {
        fun runtimeSnapshot() = RuntimeEnvSnapshot(readyEnvs, preparingEnvs, failedEnvs, envVersions)
    }

    @Serializable
    @SerialName("central.prepare_runtime")
    data class CentralPrepareRuntime(
        override val ts: Instant,
        val spec: RuntimeSourceSpec,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.runtime_progress")
    data class WorkerRuntimeProgress(
        override val ts: Instant,
        val runtimeEnvHash: String,
        val leanToolchain: String,
        val stage: String,
        val message: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.runtime_ready")
    data class WorkerRuntimeReady(
        override val ts: Instant,
        val runtimeEnvHash: String,
        val leanToolchain: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.runtime_failed")
    data class WorkerRuntimeFailed(
        override val ts: Instant,
        val runtimeEnvHash: String,
        val leanToolchain: String,
        val reason: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("central.job_assign")
    data class CentralJobAssign(
        override val ts: Instant,
        val jobId: String,
        val attempt: Int,
        val kind: JobKind,
        val projectId: ProjectId,
        val targetPaths: List<String> = emptyList(),
        val allowSorryPaths: List<String> = emptyList(),
        val runtimeEnvHash: String,
        val leanToolchain: String,
        val forbiddenTokens: List<String>,
        val maxSeconds: Long,
        val manifest: Map<String, FileEntry>,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_accepted")
    data class WorkerJobAccepted(
        override val ts: Instant,
        val jobId: String,
        val slotIndex: Int,
        val missingBlobs: List<String> = emptyList(),
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_rejected")
    data class WorkerJobRejected(
        override val ts: Instant,
        val jobId: String,
        val reason: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_progress")
    data class WorkerJobProgress(
        override val ts: Instant,
        val jobId: String,
        val phase: JobPhase,
        val logChunk: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_result")
    data class WorkerJobResult(
        override val ts: Instant,
        val jobId: String,
        val attempt: Int,
        val state: String,
        val exitCode: Int?,
        val runtimeEnvHash: String?,
        val auditPassed: Boolean,
        val auditedDeclarations: Int,
        val buildSeedUsed: Boolean,
        val retryable: Boolean,
        val durationMs: Long,
        val reason: String?,
        val prepareMs: Long? = null,
        val buildMs: Long? = null,
        val auditMs: Long? = null,
    ) : WorkerFrame

    @Serializable
    @SerialName("central.job_cancel")
    data class CentralJobCancel(
        override val ts: Instant,
        val jobId: String,
        val reason: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.cancel_ack")
    data class WorkerCancelAck(
        override val ts: Instant,
        val jobId: String,
    ) : WorkerFrame
}

@Serializable
data class RuntimeSourceSpec(
    val runtimeEnvHash: String,
    val leanToolchain: String,
    val lakefileToml: String,
    val lakeManifestJson: String? = null,
)
