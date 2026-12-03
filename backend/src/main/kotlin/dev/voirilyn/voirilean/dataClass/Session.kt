package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class SessionState {
    ACTIVE,
    REVIEW,
    VALIDATION_FAILED,
    CONFLICT,
    COMPLETED,
    GIVEN_UP,
    TIMED_OUT;

    fun isActive(): Boolean = this == ACTIVE || this == REVIEW || this == VALIDATION_FAILED || this == CONFLICT
    fun isEditable(): Boolean = this == ACTIVE || this == VALIDATION_FAILED || this == CONFLICT
    fun isTerminal(): Boolean = this == COMPLETED || this == GIVEN_UP || this == TIMED_OUT
}

data class SessionRecord(
    val id: SessionId,
    val cardId: CardId,
    val userId: UserId,
    val state: SessionState,
    val baseRevisionId: RevisionId,
    val publishedRevisionId: RevisionId?,
    val workspacePath: String?,
    val lastActivityAt: Instant,
    val expiresAt: Instant,
    val failureReason: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val finishedAt: Instant?,
)

@Serializable
data class CreateSessionRequest(
    val cardId: String,
)

@Serializable
data class CreateSessionResponse(
    val sessionId: SessionId,
    val cardId: CardId,
    val cardTitle: String,
    val userId: UserId,
    val username: String,
    val state: SessionState,
    val baseRevisionId: RevisionId,
    val ownedPaths: List<String>,
    val deliverables: List<String>,
    val inactivityTimeoutSeconds: Long,
    val lastActivityAt: Instant,
    val expiresAt: Instant,
    val createdAt: Instant,
)

@Serializable
data class HeartbeatResponse(
    val sessionId: SessionId,
    val state: SessionState,
    val serverTime: Instant,
    val lastActivityAt: Instant,
    val expiresAt: Instant,
    val remainingSeconds: Long,
)

@Serializable
data class GiveUpRequest(
    val reason: String? = null,
)

@Serializable
data class GiveUpResponse(
    val sessionId: SessionId,
    val cardId: CardId,
    val state: SessionState,
    val workspaceDeleted: Boolean,
    val cancelledJobs: Int,
    val finishedAt: Instant,
)

@Serializable
data class RefreshResponse(
    val sessionId: SessionId,
    val baseRevisionId: RevisionId,
    val updatedFiles: List<String>,
    val removedFiles: List<String>,
)

@Serializable
data class SessionStatusView(
    val sessionId: SessionId,
    val cardId: CardId,
    val cardTitle: String,
    val userId: UserId,
    val username: String,
    val state: SessionState,
    val baseRevisionId: RevisionId,
    val latestMainlineRevisionId: RevisionId,
    val publishedRevisionId: RevisionId?,
    val ownedPaths: List<String>,
    val changedFiles: List<String>,
    val lastActivityAt: Instant,
    val expiresAt: Instant,
    val remainingSeconds: Long,
    val failureReason: String?,
    val createdAt: Instant,
    val finishedAt: Instant?,
    val diagnostics: List<DiagnosticView>,
    val acceptances: List<AcceptanceView>,
)
