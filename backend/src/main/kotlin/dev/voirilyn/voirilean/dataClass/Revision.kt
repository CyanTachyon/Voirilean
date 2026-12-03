package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
data class FileEntry(
    val sha256: String,
    val size: Long,
)

@Serializable
data class TreeManifest(
    val treeHash: String,
    val files: Map<String, FileEntry>,
)

@Serializable
data class CurrentRevisionPointer(
    val revisionId: RevisionId,
    val seq: Long,
    val treeHash: String,
)

data class RevisionRecord(
    val id: RevisionId,
    val seq: Long,
    val parentId: RevisionId?,
    val cardId: CardId?,
    val sessionId: SessionId?,
    val acceptanceId: AcceptanceId?,
    val authorUserId: UserId?,
    val treeHash: String,
    val manifestPath: String,
    val changedPaths: List<String>,
    val summary: String,
    val createdAt: Instant,
)

@Serializable
data class CampaignGate(
    val id: String,
    val title: String,
    val taskIds: List<String>,
    val description: String,
    val status: String = "pending",
)

data class CampaignRecord(
    val id: String,
    val title: String,
    val goal: String,
    val documentPath: String?,
    val rootCardIds: List<String>,
    val gates: List<CampaignGate>,
    val isCurrent: Boolean,
    val createdAt: Instant,
    val updatedAt: Instant,
)

@Serializable
data class AdminCampaignRequest(
    val id: String,
    val title: String,
    val goal: String,
    val documentPath: String? = null,
    val rootCardIds: List<String>,
    val gates: List<CampaignGate> = emptyList(),
    val isCurrent: Boolean = false,
)
