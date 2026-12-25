package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

data class UserRecord(
    val id: UserId,
    val username: String,
    val displayName: String,
    val email: String,
    val passwordHash: String,
    val permission: Permission,
    val canCreateProject: Boolean = false,
    val workUuid: String,
    val mcpToken: String,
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
        canCreateProject = permission.isAdmin() || canCreateProject,
        workUuid = workUuid,
        adminProjectIds = adminProjectIds,
    )

    fun toAdminView(adminProjectIds: List<ProjectId> = emptyList()) = AdminUserView(
        id = id,
        username = username,
        displayName = displayName,
        email = email,
        permission = permission,
        canCreateProject = permission.isAdmin() || canCreateProject,
        disabled = disabled,
        adminProjectIds = adminProjectIds,
    )
}

@Serializable
data class UserMcpProfile(
    val mcpUrl: String,
    val secretUrl: String,
)

@Serializable
data class AuthUser(
    val id: UserId,
    val username: String,
    val displayName: String,
    val email: String,
    val permission: Permission,
    val canCreateProject: Boolean = false,
    val workUuid: String,
    val activeSessionsCount: Int? = null,
    val workerNodesCount: Int? = null,
    val adminProjectIds: List<ProjectId> = emptyList(),
    val mcp: UserMcpProfile? = null,
)

@Serializable
data class AdminUserView(
    val id: UserId,
    val username: String,
    val displayName: String,
    val email: String,
    val permission: Permission,
    val canCreateProject: Boolean = false,
    val disabled: Boolean,
    val adminProjectIds: List<ProjectId> = emptyList(),
)

@Serializable
data class AuthSiteConfig(
    val allowSelfRegister: Boolean,
    val inviteCodeRequired: Boolean,
)

@Serializable enum class EmailCodePurpose { REGISTER, RESET_PASSWORD, CHANGE_EMAIL }
@Serializable data class SendAuthEmailCodeRequest(val email: String, val purpose: EmailCodePurpose, val inviteCode: String? = null)
@Serializable data class EmailCodeSentResponse(val cooldownSeconds: Int, val message: String)
@Serializable data class RegisterRequest(val username: String, val password: String, val email: String, val emailCode: String, val displayName: String? = null, val inviteCode: String? = null)
@Serializable data class LoginRequest(val username: String, val password: String)
@Serializable data class ResetPasswordRequest(val email: String, val code: String, val newPassword: String)
@Serializable data class UpdateProfileRequest(val displayName: String)
@Serializable data class SendChangeEmailCodeRequest(val newEmail: String, val password: String)
@Serializable data class ChangeEmailRequest(val newEmail: String, val code: String, val password: String)
@Serializable data class AuthResponse(val token: String, val user: AuthUser)
@Serializable data class ChangePasswordRequest(val oldPassword: String, val newPassword: String)
@Serializable data class AdminUpdateUserRequest(val permission: Permission? = null, val canCreateProject: Boolean? = null, val disabled: Boolean? = null, val email: String? = null, val newPassword: String? = null)
@Serializable data class AdminTestMailRequest(val to: String)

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
data class AgentProjectBrief(
    val id: ProjectId,
    val moduleRoot: String,
    val title: String,
    val status: ProjectStatus,
    val completedCards: Int = 0,
    val totalCards: Int = 0,
)

@Serializable
data class AgentWhoAmIResponse(
    val username: String,
    val displayName: String,
    val permission: Permission,
    val canCreateProject: Boolean = false,
    val activeSessionsCount: Int = 0,
    val activeSessions: List<AgentActiveSessionBrief>? = null,
    val projects: List<AgentProjectBrief>,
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
    val estimatedBundleBytes: Long? = null,
    val error: String? = null,
)

@Serializable
data class WorkerBundleStatusResponse(
    val enabled: Boolean,
    val jarAvailable: Boolean,
    val serverUrl: String,
    val suggestedNodeName: String,
    val platforms: List<WorkerBundlePlatformView>,
)
