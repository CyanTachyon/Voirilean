package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class CardStatus {
    PLANNED,
    READY,
    BLOCKED,
    ACTIVE,
    COMPLETED,
    DESIGN,
    ARCHIVED,
    PENDING_APPROVAL,
    NEEDS_HUMAN_REVIEW,
    ROLLED_BACK;

    fun isTerminalComplete(): Boolean = this == COMPLETED || this == DESIGN
    fun isVoided(): Boolean = this == ARCHIVED || this == ROLLED_BACK
}

@Serializable
enum class CardKind {
    GENESIS,
    TERMINAL,
    SPEC,
    PROOF,
    MATH,
    DESIGN,
    MAINTENANCE;
}

@Serializable
enum class SplitStatus {
    PENDING_TYPECHECK,
    APPLIED,
    FAILED,
    ROLLED_BACK;
}

@Serializable
enum class FeedbackKind {
    GIVE_UP,
    INVALID_STATEMENT,
    ROLLBACK_NOTICE,
    HUMAN_NOTE;
}

data class CardBrief(
    val id: CardId,
    val code: String,
    val title: String,
)

data class CardRecord(
    val id: CardId,
    val projectId: ProjectId,
    val code: String,
    val title: String,
    val kind: CardKind,
    val groupCode: String,
    val status: CardStatus,
    val priority: Int,
    val scope: String,
    val description: String,
    val dependsOn: List<String>,
    val ownedPaths: List<String>,
    val deliverables: List<String>,
    val targetPath: String?,
    val targetCode: String?,
    val splitDepth: Int,
    val createdBySplitId: SplitId?,
    val invalidStatementStreak: Int,
    val reviewSummary: String?,
    val resultRevisionId: RevisionId?,
    val createdBy: UserId?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    val notesPaths: List<String>
        get() = if (kind == CardKind.GENESIS) emptyList() else listOf("notes/$code.tex")
}

data class CardSplitRecord(
    val id: SplitId,
    val projectId: ProjectId,
    val parentCardId: CardId,
    val childCardIds: List<String>,
    val parentPrevDependsOn: List<String>,
    val status: SplitStatus,
    val createdAt: Instant,
)

data class CardFeedbackRecord(
    val id: String,
    val projectId: ProjectId,
    val cardId: CardId,
    val byUserId: UserId?,
    val splitId: SplitId?,
    val kind: FeedbackKind,
    val reason: String?,
    val message: String,
    val resolvedByRollback: Boolean,
    val createdAt: Instant,
)

@Serializable
data class CardFeedbackView(
    val id: String,
    val kind: FeedbackKind,
    val reason: String? = null,
    val message: String,
    val byUsername: String? = null,
    val resolvedByRollback: Boolean,
    val createdAt: Instant,
)

@Serializable
data class ActiveSessionBrief(
    val sessionId: SessionId,
    val userId: UserId,
    val username: String,
    val state: SessionState,
    val expiresAt: Instant,
)

@Serializable
data class CardSummary(
    val id: CardId,
    val projectId: ProjectId,
    val code: String,
    val title: String,
    val kind: CardKind,
    val groupCode: String,
    val status: CardStatus,
    val priority: Int,
    val dependsOn: List<String>,
    val ownedPaths: List<String>,
    val targetPath: String? = null,
    val splitDepth: Int = 0,
    val invalidStatementStreak: Int = 0,
    val claimable: Boolean,
    val activeSession: ActiveSessionBrief?,
    val updatedAt: Instant,
)

@Serializable
data class CardDependencyView(
    val id: CardId,
    val code: String,
    val title: String,
    val status: CardStatus,
)

@Serializable
data class CardDetail(
    val id: CardId,
    val projectId: ProjectId,
    val code: String,
    val title: String,
    val kind: CardKind,
    val groupCode: String,
    val status: CardStatus,
    val priority: Int,
    val scope: String,
    val description: String,
    val dependsOn: List<CardDependencyView>,
    val ownedPaths: List<String>,
    val deliverables: List<String>,
    val notesPaths: List<String>,
    val targetPath: String? = null,
    val targetCode: String? = null,
    val splitDepth: Int = 0,
    val createdBySplitId: SplitId? = null,
    val invalidStatementStreak: Int = 0,
    val claimable: Boolean,
    val unclaimableReason: String?,
    val activeSession: ActiveSessionBrief?,
    val feedbacks: List<CardFeedbackView> = emptyList(),
    val reviewSummary: String?,
    val resultRevisionId: RevisionId?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

@Serializable
data class AdminCreateCardRequest(
    val projectId: ProjectId,
    val code: String,
    val title: String,
    val kind: CardKind = CardKind.PROOF,
    val groupCode: String = "G",
    val status: CardStatus = CardStatus.READY,
    val priority: Int = 0,
    val scope: String = "",
    val description: String = "",
    val dependsOn: List<String> = emptyList(),
    val ownedPaths: List<String>,
    val deliverables: List<String>? = null,
    val notesPaths: List<String> = emptyList(),
    val targetCode: String? = null,
)

@Serializable
data class AdminUpdateCardRequest(
    val title: String? = null,
    val kind: CardKind? = null,
    val groupCode: String? = null,
    val status: CardStatus? = null,
    val priority: Int? = null,
    val scope: String? = null,
    val description: String? = null,
    val dependsOn: List<String>? = null,
    val ownedPaths: List<String>? = null,
    val deliverables: List<String>? = null,
    val notesPaths: List<String>? = null,
    val targetCode: String? = null,
)

@Serializable
data class SplitChildSpec(
    val code: String,
    val title: String,
    val kind: CardKind = CardKind.PROOF,
    val groupCode: String = "G",
    val priority: Int = 0,
    val scope: String = "",
    val description: String = "",
    val dependsOn: List<String> = emptyList(),
    val ownedPaths: List<String>,
    val targetCode: String,
)

@Serializable
data class SplitCardRequest(
    val children: List<SplitChildSpec>,
    val rewireParentDependsOn: List<String>,
    val specFiles: Map<String, String> = emptyMap(),
    val stubFiles: Map<String, String> = emptyMap(),
)

@Serializable
data class SplitCardResponse(
    val splitId: SplitId,
    val parentCardId: CardId,
    val status: SplitStatus,
    val typecheckJobId: JobId? = null,
    val childCardCodes: List<String>,
    val warning: String? = null,
    val message: String,
)

@Serializable
data class SubmitTerminalRequest(
    val title: String = "Ultimate Formalization Target",
    val description: String,
    val targetCode: String,
    val ownedPaths: List<String> = listOf("src/Impl/MainTheorem.lean"),
    val specFiles: Map<String, String> = emptyMap(),
    val stubFiles: Map<String, String> = emptyMap(),
    val review: String = "Submit terminal target specification",
)

@Serializable
data class SubmitTerminalResponse(
    val terminalCardId: CardId,
    val terminalCardCode: String,
    val status: CardStatus,
    val typecheckJobId: JobId? = null,
    val approvalRequired: Boolean,
    val warning: String? = null,
    val message: String,
)

@Serializable
data class AdminRollbackDecisionRequest(
    val action: String,
    val reason: String? = null,
    val targetCode: String? = null,
)

@Serializable
data class AdminApproveTerminalRequest(
    val approved: Boolean = true,
    val reason: String? = null,
)

@Serializable
data class ApprovalReviewFile(
    val path: String,
    val content: String,
    val sha256: String,
    val size: Long,
)

@Serializable
data class ApprovalSpecCardBrief(
    val code: String,
    val title: String,
    val status: CardStatus,
    val ownedPaths: List<String>,
    val targetPath: String? = null,
)

@Serializable
data class CardApprovalContextResponse(
    val card: CardDetail,
    val targetFile: ApprovalReviewFile? = null,
    val specFiles: List<ApprovalReviewFile> = emptyList(),
    val specCards: List<ApprovalSpecCardBrief> = emptyList(),
    val genesisReview: String? = null,
)

data class CardPatch(
    val title: String? = null,
    val kind: CardKind? = null,
    val groupCode: String? = null,
    val status: CardStatus? = null,
    val priority: Int? = null,
    val scope: String? = null,
    val description: String? = null,
    val dependsOn: List<String>? = null,
    val ownedPaths: List<String>? = null,
    val deliverables: List<String>? = null,
    val targetPath: String? = null,
    val targetCode: String? = null,
)

@Serializable
data class PendingSplitPayload(
    val splitId: SplitId,
    val projectId: ProjectId,
    val parentCardId: CardId,
    val sessionId: SessionId,
    val userId: UserId,
    val req: SplitCardRequest,
)

@Serializable
data class PendingTerminalPayload(
    val jobId: JobId,
    val projectId: ProjectId,
    val genesisCardId: CardId,
    val sessionId: SessionId,
    val userId: UserId,
    val req: SubmitTerminalRequest,
)
