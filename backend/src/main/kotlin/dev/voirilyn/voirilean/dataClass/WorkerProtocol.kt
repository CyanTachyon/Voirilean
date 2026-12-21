package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Internal value object grouping a worker's runtime environment status maps (JSON wire format stays flat). */
data class RuntimeEnvSnapshot(
    val readyEnvs: List<String> = emptyList(),
    val preparingEnvs: List<String> = emptyList(),
    val failedEnvs: Map<String, String> = emptyMap(),
    val envVersions: Map<String, String> = emptyMap(),
)

@Serializable
sealed interface WorkerFrame {

    @Serializable
    data class HardwareProfile(
        val cpuCores: Int,
        val memoryTotalBytes: Long,
        val diskTotalBytes: Long,
        val diskFreeBytes: Long? = null,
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
        val netRxBytesPerSec: Double? = null,
        val netTxBytesPerSec: Double? = null,
        val netRxDeltaBytes: Long? = null,
        val netTxDeltaBytes: Long? = null,
    )

    @Serializable
    @SerialName("worker.hello")
    data class WorkerHello(
        val protocolVersion: Int,
        val nodeName: String,
        val hostname: String,
        val readyEnvs: List<String> = emptyList(),
        val preparingEnvs: List<String> = emptyList(),
        val failedEnvs: Map<String, String> = emptyMap(),
        val envVersions: Map<String, String> = emptyMap(),
        val hardware: HardwareProfile,
        val runningJobs: List<RunningJobBrief> = emptyList(),
        val pendingResultJobIds: List<String> = emptyList(),
        val jarSha256: String? = null,
    ) : WorkerFrame {
        fun runtimeSnapshot() = RuntimeEnvSnapshot(readyEnvs, preparingEnvs, failedEnvs, envVersions)
    }

    @Serializable
    @SerialName("central.welcome")
    data class CentralWelcome(
        val nodeId: String,
        val requiredEnvs: List<RuntimeSourceSpec> = emptyList(),
        val enabled: Boolean,
        val configuredSlots: Int,
        val allowDiagnostic: Boolean,
        val allowAcceptance: Boolean,
        val heartbeatIntervalSeconds: Long,
    ) : WorkerFrame

    @Serializable
    @SerialName("central.update_required")
    data class CentralUpdateRequired(
        val expectedJarSha256: String,
        val jarSizeBytes: Long,
    ) : WorkerFrame

    @Serializable
    @SerialName("central.config_update")
    data class CentralConfigUpdate(
        val enabled: Boolean,
        val configuredSlots: Int,
        val allowDiagnostic: Boolean,
        val allowAcceptance: Boolean,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.heartbeat")
    data class WorkerHeartbeat(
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
        val spec: RuntimeSourceSpec,
        val force: Boolean = false,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.runtime_progress")
    data class WorkerRuntimeProgress(
        val runtimeEnvHash: String,
        val leanToolchain: String,
        val stage: String,
        val message: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.runtime_ready")
    data class WorkerRuntimeReady(
        val runtimeEnvHash: String,
        val leanToolchain: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.runtime_failed")
    data class WorkerRuntimeFailed(
        val runtimeEnvHash: String,
        val leanToolchain: String,
        val reason: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("central.job_assign")
    data class CentralJobAssign(
        val jobId: String,
        val attempt: Int,
        val kind: JobKind,
        val projectId: ProjectId,
        val moduleRoot: String,
        val targetPaths: List<String> = emptyList(),
        val allowSorryPaths: List<String> = emptyList(),
        val runtimeEnvHash: String,
        val forbiddenTokens: List<String>,
        val maxSeconds: Long,
        val manifest: Map<String, FileEntry>,
        val stagedTargets: Map<String, FileEntry> = emptyMap(),
        val stagedStubs: Map<String, FileEntry> = emptyMap(),
        val artifactCacheCompatibilityKey: String? = null,
        val dependencies: List<AssignedProjectDependency> = emptyList(),
        val depsFingerprint: String = "",
        val forceClean: Boolean = false,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_accepted")
    data class WorkerJobAccepted(
        val jobId: String,
        val slotIndex: Int,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_rejected")
    data class WorkerJobRejected(
        val jobId: String,
        val reason: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_progress")
    data class WorkerJobProgress(
        val jobId: String,
        val phase: JobPhase,
        val logChunk: String = "",
        val stepUpdates: List<JobStepUpdate> = emptyList(),
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_result")
    data class WorkerJobResult(
        val jobId: String,
        val attempt: Int,
        val state: String,
        val exitCode: Int?,
        val runtimeEnvHash: String?,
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
        val jobId: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.cancel_ack")
    data class WorkerCancelAck(
        val jobId: String,
    ) : WorkerFrame
}

@Serializable
data class JobStepUpdate(
    val key: String,
    val status: String, // "running" | "passed" | "skipped" | "failed"
    val detail: String? = null,
    val progressCurrent: Long? = null,
    val progressTotal: Long? = null,
    val progressUnit: String? = null,
    val durationMs: Long? = null,
    val isLakeBuild: Boolean = false,
)

@Serializable
data class AssignedProjectDependency(
    val projectId: ProjectId,
    val moduleRoot: String,
    val lakePackageName: String,
    val leanRevisionSeq: Long,
    val directDepSlugs: List<String> = emptyList(),
    val depCacheKey: String,
    val portableCompatKey: String,
    val artifactCacheCompatibilityKey: String? = null,
    val manifest: Map<String, FileEntry>,
)

@Serializable
data class RuntimeSourceSpec(
    val runtimeEnvHash: String,
    val leanToolchain: String,
    val lakefileToml: String,
    val lakeManifestJson: String? = null,
)
