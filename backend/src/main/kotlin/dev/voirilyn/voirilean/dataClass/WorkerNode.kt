package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable

data class WorkerNodeRecord(
    val id: WorkerNodeId,
    val ownerUserId: UserId?,
    val nodeName: String,
    val label: String,
    val isBuiltinCentral: Boolean = false,
    val enabled: Boolean,
    val configuredSlots: Int,
    val hardwareMaxSlots: Int,
    val allowDiagnostic: Boolean,
    val allowAcceptance: Boolean,
    val preferRemoteForDiagnostic: Boolean = true,
    val readyEnvs: List<String>,
    val failedEnvs: Map<String, String>,
    val envVersions: Map<String, String>,
    val remoteAddress: String?,
    val osPlatform: String? = null,
    val cpuCores: Int?,
    val memoryTotalBytes: Long?,
    val diskTotalBytes: Long?,
)

@Serializable
data class UpdateWorkerConfigRequest(
    val configuredSlots: Int? = null,
    val allowDiagnostic: Boolean? = null,
    val allowAcceptance: Boolean? = null,
    val preferRemoteForDiagnostic: Boolean? = null,
    val enabled: Boolean? = null,
)

@Serializable
data class WorkerProvisionRequest(
    val projectId: ProjectId? = null,
)
