package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

data class WorkerNodeRecord(
    val id: WorkerNodeId,
    val ownerUserId: UserId,
    val nodeName: String,
    val label: String,
    val enabled: Boolean,
    val configuredSlots: Int,
    val hardwareMaxSlots: Int,
    val allowDiagnostic: Boolean,
    val allowAcceptance: Boolean,
    val runtimeLockSha256: String?,
    val leanVersion: String?,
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
data class WorkerNodeView(
    val id: WorkerNodeId,
    val ownerUserId: UserId,
    val ownerUsername: String,
    val nodeName: String,
    val label: String,
    val online: Boolean,
    val enabled: Boolean,
    val configuredSlots: Int,
    val hardwareMaxSlots: Int,
    val busySlots: Int,
    val allowDiagnostic: Boolean,
    val allowAcceptance: Boolean,
    val runtimeMatched: Boolean,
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
    val enabled: Boolean? = null,
    val label: String? = null,
)

@Serializable
data class WorkerDeleteResponse(
    val id: String,
    val deleted: Boolean,
)
