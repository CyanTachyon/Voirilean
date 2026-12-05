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
    val files: Map<String, FileEntry>,
)

data class RevisionRecord(
    val id: RevisionId,
    val projectId: ProjectId,
    val seq: Long,
    val parentId: RevisionId?,
    val cardId: CardId?,
    val sessionId: SessionId?,
    val acceptanceId: AcceptanceId?,
    val authorUserId: UserId?,
    val leanChanged: Boolean,
    val files: Map<String, FileEntry>,
    val changedPaths: List<String>,
    val summary: String,
    val createdAt: Instant,
)
