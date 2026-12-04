package dev.voirilyn.voirilean.dataClass

import io.ktor.server.auth.*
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
    val canSplitCard: Boolean = false,
    val canApproveTerminal: Boolean = false,
    val workUuid: String,
    val disabled: Boolean,
    val lastPasswordChange: Instant,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    fun toAuthUser() = AuthUser(
        id = id,
        username = username,
        displayName = displayName,
        email = email,
        permission = permission,
        canCreateCard = canCreateCard,
        canSplitCard = canSplitCard,
        canApproveTerminal = canApproveTerminal,
        workUuid = workUuid,
        createdAt = createdAt,
    )

    fun toPublicDto() = UserDto(
        id = id,
        username = username,
        displayName = displayName,
        email = email,
        permission = permission,
        canCreateCard = canCreateCard,
        canSplitCard = canSplitCard,
        canApproveTerminal = canApproveTerminal,
        workUuid = workUuid,
        createdAt = createdAt,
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
    val canSplitCard: Boolean = false,
    val canApproveTerminal: Boolean = false,
    val workUuid: String,
    val createdAt: Instant,
) : Principal

@Serializable
data class UserDto(
    val id: UserId,
    val username: String,
    val displayName: String,
    val email: String?,
    val permission: Permission,
    val canCreateCard: Boolean = false,
    val canSplitCard: Boolean = false,
    val canApproveTerminal: Boolean = false,
    val workUuid: String,
    val createdAt: Instant,
)

@Serializable
data class UserProfile(
    val id: UserId,
    val username: String,
    val displayName: String,
    val email: String?,
    val permission: Permission,
    val canCreateCard: Boolean = false,
    val canSplitCard: Boolean = false,
    val canApproveTerminal: Boolean = false,
    val workUuid: String,
    val activeSessionsCount: Int,
    val workerNodesCount: Int,
    val createdAt: Instant,
)

@Serializable
data class AdminUserView(
    val id: UserId,
    val username: String,
    val displayName: String,
    val email: String?,
    val permission: Permission,
    val canCreateCard: Boolean = false,
    val canSplitCard: Boolean = false,
    val canApproveTerminal: Boolean = false,
    val workUuid: String,
    val disabled: Boolean,
    val createdAt: Instant,
    val updatedAt: Instant,
)

@Serializable
data class AuthSiteConfig(
    val projectName: String,
    val allowSelfRegister: Boolean,
    val inviteCodeRequired: Boolean,
    val publicDashboardRead: Boolean,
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
    val expiresAt: Instant,
    val user: UserDto,
)

@Serializable
data class ChangePasswordRequest(
    val oldPassword: String,
    val newPassword: String,
)

@Serializable
data class ChangePasswordResponse(
    val token: String,
    val expiresAt: Instant,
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
    val displayName: String? = null,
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
)
