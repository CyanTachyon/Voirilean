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
    PARTIAL,
    DESIGN,
    ARCHIVED;

    fun isTerminalComplete(): Boolean = this == COMPLETED || this == DESIGN
}

@Serializable
enum class CardKind {
    PROOF,
    MATH,
    DESIGN,
    MAINTENANCE;
}

data class CardRecord(
    val id: CardId,
    val title: String,
    val kind: CardKind,
    val groupCode: String,
    val status: CardStatus,
    val priority: Int,
    val campaignId: String?,
    val scope: String,
    val description: String,
    val dependsOn: List<String>,
    val ownedPaths: List<String>,
    val deliverables: List<String>,
    val notesPaths: List<String>,
    val reviewSummary: String?,
    val resultRevisionId: RevisionId?,
    val createdBy: UserId?,
    val createdAt: Instant,
    val updatedAt: Instant,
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
    val title: String,
    val kind: CardKind,
    val groupCode: String,
    val status: CardStatus,
    val priority: Int,
    val campaignId: String?,
    val dependsOn: List<String>,
    val ownedPaths: List<String>,
    val claimable: Boolean,
    val activeSession: ActiveSessionBrief?,
    val updatedAt: Instant,
)

@Serializable
data class CardDependencyView(
    val id: CardId,
    val title: String,
    val status: CardStatus,
)

@Serializable
data class CardDetail(
    val id: CardId,
    val title: String,
    val kind: CardKind,
    val groupCode: String,
    val status: CardStatus,
    val priority: Int,
    val campaignId: String?,
    val scope: String,
    val description: String,
    val dependsOn: List<CardDependencyView>,
    val ownedPaths: List<String>,
    val deliverables: List<String>,
    val notesPaths: List<String>,
    val claimable: Boolean,
    val unclaimableReason: String?,
    val activeSession: ActiveSessionBrief?,
    val reviewSummary: String?,
    val resultRevisionId: RevisionId?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

@Serializable
data class AdminCreateCardRequest(
    val id: String,
    val title: String,
    val kind: CardKind = CardKind.PROOF,
    val groupCode: String = "G",
    val status: CardStatus = CardStatus.READY,
    val priority: Int = 0,
    val campaignId: String? = null,
    val scope: String = "",
    val description: String = "",
    val dependsOn: List<String> = emptyList(),
    val ownedPaths: List<String>,
    val deliverables: List<String>? = null,
    val notesPaths: List<String> = emptyList(),
)

@Serializable
data class AdminUpdateCardRequest(
    val title: String? = null,
    val kind: CardKind? = null,
    val groupCode: String? = null,
    val status: CardStatus? = null,
    val priority: Int? = null,
    val campaignId: String? = null,
    val scope: String? = null,
    val description: String? = null,
    val dependsOn: List<String>? = null,
    val ownedPaths: List<String>? = null,
    val deliverables: List<String>? = null,
    val notesPaths: List<String>? = null,
)
