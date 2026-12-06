package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class ProjectStatus {
    ACTIVE,
    COMPLETED,
    ARCHIVED,
}

@Serializable
data class ProjectPolicyConfig(
    val maxChildrenPerSplit: Int = 32,
    val maxSplitDepth: Int = 10,
    val invalidStatementThreshold: Int = 3,
    val deduplicateInvalidBySameUser: Boolean = false,
    val requireTerminalApproval: Boolean = true,
    val autoRollbackGenesis: Boolean = false,
    val requireCardNotes: Boolean = true,
)

const val OVERVIEW_PATH = "OVERVIEW.md"

data class ProjectRecord(
    val id: ProjectId,
    val title: String,
    val goal: String,
    val status: ProjectStatus,
    val leanToolchain: String,
    val runtimeEnvHash: String,
    val config: ProjectPolicyConfig,
    val terminalCardId: CardId?,
    val headRevisionSeq: Long,
    val headLeanRevisionSeq: Long,
    val stateVersion: Long,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    val slug: String get() = id.value
    val overviewPath: String get() = OVERVIEW_PATH
    val genesisCardId: CardId get() = CardId.of(id, "GENESIS")
}

@Serializable
data class ProjectSummary(
    val id: ProjectId,
    val slug: String,
    val title: String,
    val goal: String,
    val overviewPath: String,
    val status: ProjectStatus,
    val leanToolchain: String,
    val runtimeEnvHash: String,
    val config: ProjectPolicyConfig,
    val genesisCardId: CardId? = null,
    val terminalCardId: CardId? = null,
    val headRevisionSeq: Long = 0,
    val completedCards: Int = 0,
    val totalCards: Int = 0,
    val activeSessions: Int = 0,
    val readyWorkers: Int = 0,
    val createdAt: Instant,
    val updatedAt: Instant,
)

@Serializable
data class ProjectDocReadResponse(
    val projectId: ProjectId,
    val path: String,
    val content: String,
    val sha256: String,
    val size: Long,
)

@Serializable
data class ProjectDocUploadRequest(
    val path: String,
    val content: String,
)

@Serializable
data class ProjectDocRenameRequest(
    val fromPath: String,
    val toPath: String,
)

@Serializable
data class CreateProjectRequest(
    val slug: String,
    val title: String,
    val goal: String,
    val leanToolchain: String = "leanprover/lean4:v4.16.0",
    val overviewMarkdown: String? = null,
    val genesisDescription: String? = null,
    val useMathlib: Boolean = false,
    val mathlibRev: String? = null,
    val lakefileToml: String? = null,
    val lakeManifestJson: String? = null,
    val seedFiles: Map<String, String> = emptyMap(),
    val docs: Map<String, String> = emptyMap(),
    val config: ProjectPolicyConfig? = null,
)

@Serializable
data class UpdateProjectConfigRequest(
    val title: String? = null,
    val goal: String? = null,
    val status: ProjectStatus? = null,
    val leanToolchain: String? = null,
    val maxChildrenPerSplit: Int? = null,
    val maxSplitDepth: Int? = null,
    val invalidStatementThreshold: Int? = null,
    val deduplicateInvalidBySameUser: Boolean? = null,
    val requireTerminalApproval: Boolean? = null,
    val autoRollbackGenesis: Boolean? = null,
    val requireCardNotes: Boolean? = null,
)

@Serializable
data class UpdateProjectOverviewRequest(
    val content: String,
)

@Serializable
data class ProjectListResponse(
    val projects: List<ProjectSummary>,
)

@Serializable
data class RevisionCommitResponse(
    val revisionSeq: Long,
)

@Serializable
data class DocUploadResponse(
    val path: String,
    val revisionSeq: Long,
)

@Serializable
data class DocsBatchUploadResponse(
    val count: Int,
    val paths: List<String>,
    val revisionSeq: Long,
)

@Serializable
data class DocRenameResponse(
    val fromPath: String,
    val toPath: String,
    val revisionSeq: Long,
)

@Serializable
data class DocDeleteResponse(
    val deletedCount: Int,
    val revisionSeq: Long,
)
