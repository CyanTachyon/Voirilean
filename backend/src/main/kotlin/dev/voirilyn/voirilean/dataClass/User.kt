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
    val canCreateProject: Boolean = false,
    val workUuid: String,
    val mcpToken: String? = null,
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
        permission = permission,
        canCreateProject = permission.isAdmin() || canCreateProject,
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
    val canCreateProject: Boolean = false,
    val workUuid: String,
    val adminProjectIds: List<ProjectId> = emptyList(),
)

@Serializable
data class UserMcpProfile(
    val enabled: Boolean,
    val allowOAuth: Boolean,
    val allowSecretUrl: Boolean,
    val oauthUrl: String? = null,
    val secretUrl: String? = null,
    val mcpToken: String? = null,
)

@Serializable
data class UserProfile(
    val id: UserId,
    val username: String,
    val displayName: String,
    val email: String?,
    val permission: Permission,
    val canCreateProject: Boolean = false,
    val workUuid: String,
    val activeSessionsCount: Int,
    val workerNodesCount: Int,
    val adminProjectIds: List<ProjectId> = emptyList(),
    val mcp: UserMcpProfile? = null,
)

@Serializable
data class AdminUserView(
    val id: UserId,
    val username: String,
    val displayName: String,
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
data class ResetMcpTokenResponse(
    val mcpToken: String,
    val secretUrl: String?,
)

@Serializable
data class RevokeMcpOAuthResponse(
    val revokedCount: Int,
)

@Serializable
data class AdminUpdateUserRequest(
    val permission: Permission? = null,
    val canCreateProject: Boolean? = null,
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
    val canCreateProject: Boolean = false,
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
