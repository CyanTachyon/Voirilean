package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable

@Serializable
data class ListFilesRequest(
    val path: String = "",
    val recursive: Boolean = false,
    val maxDepth: Int? = null,
)

@Serializable
enum class WorkspaceEntryType {
    FILE,
    DIRECTORY,
}

@Serializable
data class WorkspaceFileEntry(
    val path: String,
    val name: String,
    val type: WorkspaceEntryType,
    val size: Long,
    val owned: Boolean,
)

@Serializable
data class ListFilesResponse(
    val path: String,
    val truncated: Boolean,
    val entries: List<WorkspaceFileEntry>,
)

@Serializable
data class ReadFileRequest(
    val path: String,
    val startLine: Int? = null,
    val endLine: Int? = null,
)

@Serializable
data class ReadFileResponse(
    val projectId: ProjectId? = null,
    val path: String,
    val content: String,
    val startLine: Int,
    val endLine: Int,
    val totalLines: Int,
    val truncated: Boolean,
    val size: Long,
    val sha256: String,
    val owned: Boolean = false,
)

@Serializable
data class WriteFileRequest(
    val path: String,
    val content: String,
    val expectedSha256: String? = null,
)

@Serializable
data class WriteFileResponse(
    val path: String,
    val created: Boolean,
    val size: Long,
    val totalLines: Int,
    val sha256: String,
)

@Serializable
data class DeleteFileRequest(
    val path: String,
    val expectedSha256: String? = null,
)

@Serializable
data class DeleteFileResponse(
    val path: String,
    val deleted: Boolean,
)

@Serializable
data class ReplaceFileRequest(
    val path: String,
    val oldText: String,
    val newText: String,
    val replaceAll: Boolean = false,
    val expectedOccurrences: Int = 1,
    val expectedSha256: String? = null,
)

@Serializable
data class ReplaceFileResponse(
    val path: String,
    val replacements: Int,
    val size: Long,
    val totalLines: Int,
    val sha256: String,
)
