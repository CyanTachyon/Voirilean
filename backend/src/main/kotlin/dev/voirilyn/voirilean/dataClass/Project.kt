package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class ProjectStatus {
    INITIALIZING,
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
    val autoGenerateImports: Boolean = true,
    val allowSorryPaths: List<String> = emptyList(),
)

data class ProjectRecord(
    val id: ProjectId,
    val slug: String,
    val title: String,
    val goal: String,
    val overviewPath: String,
    val status: ProjectStatus,
    val leanToolchain: String,
    val runtimeLockSha256: String,
    val config: ProjectPolicyConfig,
    val genesisCardId: CardId?,
    val terminalCardId: CardId?,
    val headRevisionId: RevisionId?,
    val headRevisionSeq: Long,
    val headLeanRevisionSeq: Long,
    val stateVersion: Long,
    val createdByUserId: UserId?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

@Serializable
data class ProjectSummary(
    val id: ProjectId,
    val slug: String,
    val title: String,
    val goal: String,
    val overviewPath: String,
    val status: ProjectStatus,
    val leanToolchain: String,
    val runtimeLockSha256: String,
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
data class ProjectDocEntry(
    val path: String,
    val size: Long,
    val sha256: String,
    val updatedAt: Instant? = null,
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
data class ProjectDocBatchUploadRequest(
    val files: Map<String, String>,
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
    val autoGenerateImports: Boolean? = null,
    val allowSorryPaths: List<String>? = null,
)

@Serializable
data class UpdateProjectOverviewRequest(
    val content: String,
)

@Serializable
data class ProjectListResponse(
    val projects: List<ProjectSummary>,
)
