package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class CardStatus {
    READY,
    BLOCKED,
    ACTIVE,
    COMPLETED,
    PENDING_APPROVAL,
    NEEDS_HUMAN_REVIEW,
    ERROR,
    CANCELED;

    fun isTerminalComplete(): Boolean = this == COMPLETED
    fun isDependencySatisfied(): Boolean =
        this == COMPLETED || this == ERROR || this == CANCELED
    fun isVoided(): Boolean =
        this == ERROR || this == CANCELED

    companion object {
        val voidedStatuses: List<CardStatus> = listOf(ERROR, CANCELED)
    }
}

@Serializable
enum class CardKind {
    GENESIS,
    TERMINAL,
    MILESTONE,
    SPEC,
    PROOF,
    MAINTENANCE;
}

@Serializable
enum class SplitStatus {
    APPLIED,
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
    val code: String,
    val title: String,
)

data class CardGraphRow(
    val id: CardId,
    val code: String,
    val title: String,
    val kind: CardKind,
    val status: CardStatus,
    val priority: Int,
    val splitDepth: Int,
    val dependsOn: List<String>,
    val ownedPaths: List<String>,
    val createdBySplitId: SplitId?,
)

data class CardRecord(
    val id: CardId,
    val projectId: ProjectId,
    val code: String,
    val title: String,
    val kind: CardKind,
    val status: CardStatus,
    val priority: Int,
    val description: String,
    val dependsOn: List<String>,
    val ownedPaths: List<String>,
    val targetCode: String?,
    val splitDepth: Int,
    val createdBySplitId: SplitId?,
    val reviewSummary: String?,
    val completedAt: Instant?,
    val updatedAt: Instant,
    val hasTargetCode: Boolean = targetCode != null,
    val completedByUserId: UserId? = null,
    val completionDurationMs: Long? = null,
) {
    val derivedGroup: String
        get() = when (kind) {
            CardKind.GENESIS, CardKind.TERMINAL -> "ROOT"
            CardKind.MILESTONE -> "MS"
            CardKind.SPEC -> "S"
            CardKind.MAINTENANCE -> "M"
            CardKind.PROOF -> code.firstOrNull()?.uppercaseChar()?.toString() ?: "G"
        }
    val targetPath: String?
        get() = if (hasTargetCode) "src/Targets/$code.lean" else null
    val deliverables: List<String>
        get() = if (kind == CardKind.MAINTENANCE) emptyList() else dev.voirilyn.voirilean.jobs.CardGraphValidator.ownedCodePaths(ownedPaths)
    val notesPaths: List<String>
        get() = if (kind == CardKind.GENESIS) emptyList() else listOf("notes/$code.tex")
}

data class CardSplitRecord(
    val id: SplitId,
    val parentCardId: CardId,
    val sessionId: SessionId? = null,
    val status: SplitStatus,
    val reductionFiles: Map<String, FileEntry>? = null,
    val dominoAttempted: Boolean = false,
) {
    val projectId: ProjectId get() = ProjectId(parentCardId.value.substringBefore(':'))
}

data class CardFeedbackRecord(
    val id: String,
    val cardId: CardId,
    val sessionId: SessionId? = null,
    val byUserId: UserId?,
    val kind: FeedbackKind,
    val reason: String?,
    val message: String,
    val resolvedByRollback: Boolean,
    val createdAt: Instant,
) {
    fun toView(users: Map<UserId, UserRecord>): CardFeedbackView = CardFeedbackView(
        id = id,
        kind = kind,
        reason = reason,
        message = message,
        byUsername = byUserId?.let { users[it]?.username },
        resolvedByRollback = resolvedByRollback,
        createdAt = createdAt,
    )
}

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
    val status: CardStatus,
    val priority: Int,
    val description: String,
    val dependsOn: List<CardDependencyView>,
    val ownedPaths: List<String>,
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
    val splitReductionDraft: Map<String, String>? = null,
    val updatedAt: Instant,
)

@Serializable
data class AdminCreateCardRequest(
    val projectId: ProjectId,
    val code: String,
    val title: String,
    val kind: CardKind = CardKind.PROOF,
    val priority: Int = 0,
    val description: String = "",
    val dependsOn: List<String> = emptyList(),
    val ownedPaths: List<String>,
    val targetCode: String? = null,
)

@Serializable
data class SplitChildSpec(
    val code: String,
    val title: String,
    val kind: CardKind = CardKind.PROOF,
    val priority: Int = 0,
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
    val reductionFiles: Map<String, String> = emptyMap(),
)

@Serializable
data class SplitCardResponse(
    val parentCardId: CardId,
    val status: String = "PENDING_TYPECHECK",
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
    val ownedPaths: List<String> = emptyList(),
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
)

@Serializable
data class AdminMarkCardStatusRequest(
    val status: CardStatus,
    val reason: String? = null,
)

@Serializable
data class AdminMarkCardStatusResponse(
    val id: String,
    val code: String,
    val status: CardStatus,
    val affectedCardCodes: List<String> = emptyList(),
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
)

@Serializable
data class ApprovalSpecCardBrief(
    val code: String,
    val status: CardStatus,
    val ownedPaths: List<String>,
)

@Serializable
data class ApprovalCardBrief(
    val description: String,
    val targetPath: String? = null,
    val feedbacks: List<CardFeedbackView> = emptyList(),
)

@Serializable
data class CardApprovalContextResponse(
    val card: ApprovalCardBrief,
    val targetFile: ApprovalReviewFile? = null,
    val specFiles: List<ApprovalReviewFile> = emptyList(),
    val specCards: List<ApprovalSpecCardBrief> = emptyList(),
    val genesisReview: String? = null,
)

@Serializable
data class PendingSplitPayload(
    val children: List<SplitChildSpec>,
    val rewireParentDependsOn: List<String>,
    val specPaths: List<String> = emptyList(),
    val stubPaths: List<String> = emptyList(),
    val reductionPaths: List<String> = emptyList(),
)

@Serializable
data class AutoDominoPayload(
    val splitId: SplitId,
)

@Serializable
data class PendingTerminalPayload(
    val title: String,
    val description: String,
    val targetCode: String,
    val ownedPaths: List<String>,
    val specPaths: List<String> = emptyList(),
    val stubPaths: List<String> = emptyList(),
    val review: String,
)

@Serializable
data class PendingMaintenancePayload(
    val stagedTargets: Map<String, FileEntry> = emptyMap(),
    val stagedStubs: Map<String, FileEntry> = emptyMap(),
    val editedTargetCodes: List<String> = emptyList(),
    val targetBaseShas: Map<String, String> = emptyMap(),
)

@Serializable
data class RefuteCardRequest(val refutationCode: String, val summary: String = "", val stubFiles: Map<String, String> = emptyMap())

@Serializable
data class RefuteCardResponse(val cardId: CardId, val cardCode: String, val jobId: JobId, val status: String = "PENDING_REFUTATION_CHECK", val warning: String? = null, val message: String)

@Serializable
data class PendingRefutationPayload(val summary: String, val refutationCode: String, val stubPaths: List<String> = emptyList())
