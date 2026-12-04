package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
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
    val readyLocks: List<String>,
    val preparingLocks: List<String>,
    val failedLocks: Map<String, String>,
    val lockVersions: Map<String, String>,
    val hostname: String?,
    val remoteAddress: String?,
    val cpuCores: Int?,
    val memoryTotalBytes: Long?,
    val diskTotalBytes: Long?,
    val sandboxed: Boolean,
    val lastSeenAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

@Serializable
data class WorkerRuntimeEntryView(
    val runtimeLockSha256: String,
    val leanToolchain: String,
    val state: String,
    val errorMessage: String? = null,
    val updatedAt: Instant? = null,
)

@Serializable
data class WorkerNodeView(
    val id: WorkerNodeId,
    val ownerUserId: UserId? = null,
    val ownerUsername: String,
    val nodeName: String,
    val label: String,
    val isBuiltinCentral: Boolean = false,
    val online: Boolean,
    val enabled: Boolean,
    val configuredSlots: Int,
    val hardwareMaxSlots: Int,
    val busySlots: Int,
    val allowDiagnostic: Boolean,
    val allowAcceptance: Boolean,
    val preferRemoteForDiagnostic: Boolean = true,
    val runtimeMatched: Boolean,
    val readyLocks: List<String> = emptyList(),
    val preparingLocks: List<String> = emptyList(),
    val failedLocks: Map<String, String> = emptyMap(),
    val lockVersions: Map<String, String> = emptyMap(),
    val leanVersion: String?,
    val hostname: String?,
    val remoteAddress: String?,
    val sandboxed: Boolean,
    val cpuCores: Int?,
    val memoryTotalBytes: Long?,
    val diskTotalBytes: Long?,
    val canEditSlots: Boolean,
    val canEditRoles: Boolean,
    val lastSeenAt: Instant?,
)

@Serializable
data class UpdateWorkerSlotsRequest(
    val configuredSlots: Int,
)

@Serializable
data class UpdateWorkerRolesRequest(
    val allowDiagnostic: Boolean? = null,
    val allowAcceptance: Boolean? = null,
    val preferRemoteForDiagnostic: Boolean? = null,
    val enabled: Boolean? = null,
    val label: String? = null,
)

@Serializable
data class WorkerDeleteResponse(
    val id: String,
    val deleted: Boolean,
)

@Serializable
data class WorkerProvisionRequest(
    val projectId: ProjectId? = null,
    val runtimeLockSha256: String? = null,
    val leanToolchain: String? = null,
)
