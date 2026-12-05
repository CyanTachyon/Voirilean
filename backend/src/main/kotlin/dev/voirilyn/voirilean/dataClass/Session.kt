package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class SessionState {
    ACTIVE,
    REVIEW,
    COMPLETED,
    GIVEN_UP,
    TIMED_OUT,
    ROLLED_BACK;

    fun isActive(): Boolean = this == ACTIVE || this == REVIEW
    fun isEditable(): Boolean = this == ACTIVE
    fun isTerminal(): Boolean =
        this == COMPLETED || this == GIVEN_UP || this == TIMED_OUT || this == ROLLED_BACK
}

@Serializable
enum class GiveUpReason {
    TOO_HARD,
    INVALID_STATEMENT,
    OTHER;
}

@Serializable
data class ReasonRequest(
    val reason: String? = null,
)

data class SessionRecord(
    val id: SessionId,
    val projectId: ProjectId,
    val cardId: CardId,
    val userId: UserId,
    val state: SessionState,
    val expiresAt: Instant,
    val failureReason: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val finishedAt: Instant?,
)

data class SessionFileRecord(
    val sessionId: SessionId,
    val path: String,
    val blobSha256: String?,
    val size: Long,
) {
    val deleted: Boolean get() = blobSha256 == null
}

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
    val runtimeEnvHash: String,
    val leanToolchain: String,
    val ownedPaths: List<String>,
    val targetPath: String? = null,
    val targetCode: String? = null,
    val notesPaths: List<String> = emptyList(),
    val deliverables: List<String>,
    val feedbacks: List<CardFeedbackView> = emptyList(),
    val inactivityTimeoutSeconds: Long,
    val expiresAt: Instant,
    val createdAt: Instant,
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
    val ownedPaths: List<String>,
    val targetPath: String? = null,
    val notesPaths: List<String> = emptyList(),
    val changedFiles: List<String>,
    val feedbacks: List<CardFeedbackView> = emptyList(),
    val expiresAt: Instant,
    val remainingSeconds: Long,
    val failureReason: String?,
    val createdAt: Instant,
    val finishedAt: Instant?,
    val jobs: List<JobView>,
)
