package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

data class UserRecord(
    val id: UserId,
    val username: String,
    val displayName: String,
    val email: String?,
    val passwordHash: String,
    val permission: Permission,
    val canCreateCard: Boolean = false,
    val canSplitCard: Boolean = true,
    val canApproveTerminal: Boolean = false,
    val workUuid: String,
    val disabled: Boolean,
    val lastPasswordChange: Instant,
    val createdAt: Instant,
) {
    fun toAuthUser(adminProjectIds: List<ProjectId> = emptyList()) = AuthUser(
        id = id,
        username = username,
        displayName = displayName,
        email = email,
        permission = permission,
        canCreateCard = canCreateCard,
        canSplitCard = canSplitCard,
        canApproveTerminal = canApproveTerminal,
        workUuid = workUuid,
        adminProjectIds = adminProjectIds,
    )

    fun toAdminView(adminProjectIds: List<ProjectId> = emptyList()) = AdminUserView(
        id = id,
        username = username,
        displayName = displayName,
        permission = permission,
        canCreateCard = canCreateCard,
        canSplitCard = canSplitCard,
        canApproveTerminal = canApproveTerminal,
        disabled = disabled,
        adminProjectIds = adminProjectIds,
    )
}

@Serializable
data class AuthUser(
    val id: UserId,
    val username: String,
    val displayName: String,
    val email: String?,
    val permission: Permission,
    val canCreateCard: Boolean = false,
    val canSplitCard: Boolean = true,
    val canApproveTerminal: Boolean = false,
    val workUuid: String,
    val adminProjectIds: List<ProjectId> = emptyList(),
)

@Serializable
data class UserProfile(
    val id: UserId,
    val username: String,
    val displayName: String,
    val email: String?,
    val permission: Permission,
    val canCreateCard: Boolean = false,
    val canSplitCard: Boolean = true,
    val canApproveTerminal: Boolean = false,
    val workUuid: String,
    val activeSessionsCount: Int,
    val workerNodesCount: Int,
    val adminProjectIds: List<ProjectId> = emptyList(),
)

@Serializable
data class AdminUserView(
    val id: UserId,
    val username: String,
    val displayName: String,
    val permission: Permission,
    val canCreateCard: Boolean = false,
    val canSplitCard: Boolean = true,
    val canApproveTerminal: Boolean = false,
    val disabled: Boolean,
    val adminProjectIds: List<ProjectId> = emptyList(),
)

@Serializable
data class AuthSiteConfig(
    val allowSelfRegister: Boolean,
    val inviteCodeRequired: Boolean,
)

@Serializable
data class RegisterRequest(
    val username: String,
    val password: String,
    val displayName: String? = null,
    val email: String? = null,
    val inviteCode: String? = null,
)

@Serializable
data class LoginRequest(
    val username: String,
    val password: String,
)

@Serializable
data class AuthResponse(
    val token: String,
    val user: AuthUser,
)

@Serializable
data class ChangePasswordRequest(
    val oldPassword: String,
    val newPassword: String,
)

@Serializable
data class ChangePasswordResponse(
    val token: String,
)

@Serializable
data class ResetUuidResponse(
    val workUuid: String,
)

@Serializable
data class AdminUpdateUserRequest(
    val permission: Permission? = null,
    val canCreateCard: Boolean? = null,
    val canSplitCard: Boolean? = null,
    val canApproveTerminal: Boolean? = null,
    val disabled: Boolean? = null,
)

@Serializable
data class AgentActiveSessionBrief(
    val sessionId: SessionId,
    val projectId: ProjectId,
    val cardId: CardId,
    val cardCode: String,
    val state: SessionState,
    val expiresAt: Instant,
)

@Serializable
data class AgentWhoAmIResponse(
    val username: String,
    val displayName: String,
    val permission: Permission,
    val canCreateCard: Boolean,
    val canSplitCard: Boolean,
    val canApproveTerminal: Boolean,
    val activeSessions: List<AgentActiveSessionBrief>,
    val projects: List<ProjectSummary>,
    val adminProjectIds: List<ProjectId> = emptyList(),
)

@Serializable
data class WorkerBundlePlatformView(
    val id: String,
    val label: String,
    val osFamily: String,
    val includesJre: Boolean,
    val status: String,
    val jreVersion: String? = null,
    val jreSizeBytes: Long? = null,
    val estimatedBundleBytes: Long? = null,
    val error: String? = null,
)

@Serializable
data class WorkerBundleStatusResponse(
    val enabled: Boolean,
    val jarAvailable: Boolean,
    val jarSizeBytes: Long? = null,
    val serverUrl: String,
    val suggestedNodeName: String,
    val platforms: List<WorkerBundlePlatformView>,
)
