package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class ProjectStatus {
    ACTIVE,
    COMPLETED,
    ARCHIVED;

    fun displayOrder(): Int = when (this) {
        ACTIVE -> 0
        COMPLETED -> 1
        ARCHIVED -> 2
    }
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

data class ProjectRecord(
    val id: ProjectId,
    val title: String,
    val goal: String,
    val status: ProjectStatus,
    val leanToolchain: String,
    val runtimeEnvHash: String,
    val config: ProjectPolicyConfig,
    val headRevisionSeq: Long,
    val headLeanRevisionSeq: Long,
    val stateVersion: Long,
    val createdAt: Instant = Instant.fromEpochMilliseconds(0L),
) {
    val slug: String get() = id.value
    val genesisCardId: CardId get() = CardId.of(id, "GENESIS")
}

@Serializable
data class ProjectCodeStats(
    val leanFiles: Int = 0,
    val leanTotalLines: Int = 0,
    val leanCodeLines: Int = 0,
    val specLines: Int = 0,
    val implLines: Int = 0,
    val targetLines: Int = 0,
    val declarations: Int = 0,
    val theorems: Int = 0,
    val definitions: Int = 0,
    val noteFiles: Int = 0,
    val noteLines: Int = 0,
    val docFiles: Int = 0,
    val docBytes: Long = 0L,
)

@Serializable
data class ProjectSummary(
    val id: ProjectId,
    val slug: String,
    val title: String,
    val goal: String,
    val status: ProjectStatus,
    val leanToolchain: String,
    val config: ProjectPolicyConfig,
    val headRevisionSeq: Long = 0,
    val completedCards: Int = 0,
    val totalCards: Int = 0,
    val activeSessions: Int = 0,
    val readyWorkers: Int = 0,
    val codeStats: ProjectCodeStats = ProjectCodeStats(),
    val createdAt: String = "",
)

@Serializable
data class ProjectAdminMemberView(
    val userId: UserId,
    val username: String,
    val displayName: String,
    val grantedByUsername: String? = null,
    val createdAt: String,
)

@Serializable
data class ProjectGlobalAdminBrief(
    val userId: UserId,
    val username: String,
    val displayName: String,
)

@Serializable
data class ProjectAdminListResponse(
    val projectId: ProjectId,
    val admins: List<ProjectAdminMemberView>,
    val globalAdmins: List<ProjectGlobalAdminBrief>,
)

@Serializable
data class ProjectAdminCandidateView(
    val userId: UserId,
    val username: String,
    val displayName: String,
)

@Serializable
data class AddProjectAdminRequest(
    val userId: UserId? = null,
    val username: String? = null,
)

@Serializable
data class ProjectDocReadResponse(
    val projectId: ProjectId,
    val path: String,
    val content: String,
    val startLine: Int,
    val endLine: Int,
    val totalLines: Int,
    val truncated: Boolean,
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
