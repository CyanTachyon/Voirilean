package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
data class FileEntry(
    val sha256: String,
    val size: Long,
)

data class RevisionRecord(
    val id: RevisionId,
    val projectId: ProjectId,
    val seq: Long,
    val files: Map<String, FileEntry>,
    val createdAt: Instant,
)
