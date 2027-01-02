package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
data class WorkerCapacityConfig(
    val memoryFraction: Double = 0.90,
    val hostMemoryFloorBytes: Long = 512L * 1024 * 1024,
    val maxCpuCores: Int = 0,
    val maxJobSeconds: Long = 7200,
    val diagnosticCacheMaxBytes: Long = 4L * 1024 * 1024 * 1024,
    val verifiedSeedMaxBytes: Long = 4L * 1024 * 1024 * 1024,
    val blobCacheMaxBytes: Long = 2L * 1024 * 1024 * 1024,
    val dependencyCacheMaxBytes: Long = 8L * 1024 * 1024 * 1024,
    val remoteCacheSyncMinGapModules: Int = 5,
) {
    fun validate() {
        require(memoryFraction.isFinite() && memoryFraction > 0.0 && memoryFraction <= 1.0) {
            "memoryFraction 必须在 (0, 1] 之间"
        }
        require(
            hostMemoryFloorBytes >= 0L && maxCpuCores >= 0 && maxJobSeconds >= 1L &&
                diagnosticCacheMaxBytes >= 0L && verifiedSeedMaxBytes >= 0L &&
                blobCacheMaxBytes >= 0L && dependencyCacheMaxBytes >= 0L &&
                remoteCacheSyncMinGapModules >= 0,
        ) { "节点容量配置数值不能小于允许的最小值" }
    }
}

data class WorkerNodeRecord(
    val id: WorkerNodeId,
    val ownerUserId: UserId?,
    val nodeName: String,
    val authToken: String? = null,
    val isBuiltinCentral: Boolean = false,
    val enabled: Boolean,
    val configuredSlots: Int,
    val trusted: Boolean = false,
    val allowDiagnostic: Boolean,
    val allowTypecheck: Boolean = false,
    val allowAcceptance: Boolean,
    val preferRemoteForDiagnostic: Boolean = true,
    val allowAgentSandbox: Boolean = false,
    val agentSandboxSlots: Int = 2,
    val agentSandboxMemoryMb: Int = 1536,
    val agentSandboxCpuCores: Double = 1.5,
    val agentSandboxPidsLimit: Int = 256,
    val capacity: WorkerCapacityConfig = WorkerCapacityConfig(),
    val readyEnvs: List<String>,
    val failedEnvs: Map<String, String>,
    val envVersions: Map<String, String>,
    val remoteAddress: String?,
    val osPlatform: String? = null,
    val cpuCores: Int?,
    val memoryTotalBytes: Long?,
    val diskTotalBytes: Long?,
    val deletedAt: Instant? = null,
) {
    fun allowsJobKind(kind: JobKind): Boolean =
        allowsJobKind(kind, trusted, allowDiagnostic, allowTypecheck, allowAcceptance)

    fun toConfigUpdate() = WorkerFrame.CentralConfigUpdate(
        enabled, configuredSlots, trusted, allowDiagnostic, allowTypecheck, allowAcceptance,
        allowAgentSandbox, agentSandboxSlots, agentSandboxMemoryMb, agentSandboxCpuCores, agentSandboxPidsLimit,
        capacity,
    )

    companion object {
        fun allowsJobKind(
            kind: JobKind,
            trusted: Boolean,
            allowDiagnostic: Boolean,
            allowTypecheck: Boolean,
            allowAcceptance: Boolean,
        ): Boolean = when {
            kind.canPublishArtifacts() -> trusted && allowAcceptance
            kind.isTypecheck() -> trusted && allowTypecheck
            else -> allowDiagnostic
        }
    }
}

@Serializable
data class UpdateWorkerConfigRequest(
    val nodeName: String? = null,
    val configuredSlots: Int? = null,
    val trusted: Boolean? = null,
    val allowDiagnostic: Boolean? = null,
    val allowTypecheck: Boolean? = null,
    val allowAcceptance: Boolean? = null,
    val preferRemoteForDiagnostic: Boolean? = null,
    val enabled: Boolean? = null,
    val allowAgentSandbox: Boolean? = null,
    val agentSandboxSlots: Int? = null,
    val agentSandboxMemoryMb: Int? = null,
    val agentSandboxCpuCores: Double? = null,
    val agentSandboxPidsLimit: Int? = null,
    val capacity: WorkerCapacityConfig? = null,
)

@Serializable
data class WorkerProvisionRequest(
    val projectId: ProjectId? = null,
)
