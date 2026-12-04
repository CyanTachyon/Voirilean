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
    TIMED_OUT,
    ROLLED_BACK;

    fun isActive(): Boolean = this == ACTIVE || this == REVIEW || this == VALIDATION_FAILED || this == CONFLICT
    fun isEditable(): Boolean = this == ACTIVE || this == VALIDATION_FAILED || this == CONFLICT
    fun isTerminal(): Boolean =
        this == COMPLETED || this == GIVEN_UP || this == TIMED_OUT || this == ROLLED_BACK
}

@Serializable
enum class GiveUpReason {
    TOO_HARD,
    NEED_SPLIT,
    INVALID_STATEMENT,
    OTHER;
}

data class SessionRecord(
    val id: SessionId,
    val projectId: ProjectId,
    val cardId: CardId,
    val userId: UserId,
    val state: SessionState,
    val baseRevisionId: RevisionId,
    val publishedRevisionId: RevisionId?,
    val workspacePath: String?,
    val lastActivityAt: Instant,
    val expiresAt: Instant,
    val failureReason: String?,
    val giveUpReason: GiveUpReason?,
    val giveUpDetail: String?,
    val giveUpEvidence: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val finishedAt: Instant?,
)

@Serializable
data class CreateSessionRequest(
    val projectId: ProjectId,
    val cardId: String,
)

@Serializable
data class CreateSessionResponse(
    val sessionId: SessionId,
    val projectId: ProjectId,
    val cardId: CardId,
    val cardCode: String,
    val cardTitle: String,
    val cardKind: CardKind,
    val userId: UserId,
    val username: String,
    val state: SessionState,
    val baseRevisionId: RevisionId,
    val runtimeLockSha256: String,
    val leanToolchain: String,
    val ownedPaths: List<String>,
    val targetPath: String? = null,
    val targetCode: String? = null,
    val notesPaths: List<String> = emptyList(),
    val deliverables: List<String>,
    val feedbacks: List<CardFeedbackView> = emptyList(),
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
    val reasonType: GiveUpReason = GiveUpReason.OTHER,
    val reason: String? = null,
    val evidence: String? = null,
)

@Serializable
data class GiveUpResponse(
    val sessionId: SessionId,
    val projectId: ProjectId,
    val cardId: CardId,
    val state: SessionState,
    val reasonType: GiveUpReason,
    val workspaceDeleted: Boolean,
    val cancelledJobs: Int,
    val rollbackTriggered: Boolean = false,
    val rolledBackSplitId: SplitId? = null,
    val revertedCardIds: List<String> = emptyList(),
    val needsHumanReview: Boolean = false,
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
    val projectId: ProjectId,
    val cardId: CardId,
    val cardCode: String,
    val cardTitle: String,
    val cardKind: CardKind,
    val userId: UserId,
    val username: String,
    val state: SessionState,
    val baseRevisionId: RevisionId,
    val latestMainlineRevisionId: RevisionId,
    val publishedRevisionId: RevisionId?,
    val ownedPaths: List<String>,
    val targetPath: String? = null,
    val notesPaths: List<String> = emptyList(),
    val changedFiles: List<String>,
    val feedbacks: List<CardFeedbackView> = emptyList(),
    val lastActivityAt: Instant,
    val expiresAt: Instant,
    val remainingSeconds: Long,
    val failureReason: String?,
    val createdAt: Instant,
    val finishedAt: Instant?,
    val diagnostics: List<DiagnosticView>,
    val acceptances: List<AcceptanceView>,
)
