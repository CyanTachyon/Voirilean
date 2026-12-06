package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable

@Serializable
data class FileEntry(
    val sha256: String,
    val size: Long,
)

data class MainlineCommit(
    val seq: Long,
    val files: Map<String, FileEntry>,
)
