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

@Serializable
data class GitRemoteConfig(
    val name: String,
    val url: String,
    val branch: String? = null,
    val username: String = "git",
    val token: String? = null,
    val hasToken: Boolean = false,
    val clearToken: Boolean = false,
    val forcePush: Boolean = false,
    val enabled: Boolean = true,
) {
    fun redacted() = copy(token = null, hasToken = !token.isNullOrBlank(), clearToken = false)
    fun forStorage(resolvedToken: String?) = copy(token = resolvedToken, hasToken = false, clearToken = false)
}

@Serializable
data class ProjectGitConfig(
    val enabled: Boolean = false,
    val branch: String = "main",
    val systemUserName: String = "Voirilean",
    val systemUserEmail: String = "voirilean@localhost",
    val remotes: List<GitRemoteConfig> = emptyList(),
) {
    fun toView(state: ProjectGitState) = ProjectGitView(copy(remotes = remotes.map { it.redacted() }), state)
}

@Serializable
data class GitRemotePushState(
    val lastPushedCommitSha: String? = null,
    val lastPushedAt: String? = null,
    val lastError: String? = null,
)

@Serializable
data class ProjectGitState(
    val lastCommittedRevisionSeq: Long = 0L,
    val lastCommitSha: String? = null,
    val lastCommittedAt: String? = null,
    val lastCommitError: String? = null,
    val remoteStates: Map<String, GitRemotePushState> = emptyMap(),
)

@Serializable
data class ProjectGitView(val config: ProjectGitConfig, val state: ProjectGitState)

data class ProjectRecord(
    val id: ProjectId,
    val moduleRoot: String,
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
    val gitConfig: ProjectGitConfig = ProjectGitConfig(),
    val gitState: ProjectGitState = ProjectGitState(),
) {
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
data class ProjectBuildCacheStatus(
    val cached: Boolean = false,
    val cachedLeanRevisionSeq: Long? = null,
    val cachedModules: Int = 0,
    val upToDate: Boolean = false,
    val activeRebuildJobId: String? = null,
    val activeRebuildState: String? = null,
    val activeRebuildPhase: String? = null,
    val lastRebuildJobId: String? = null,
    val lastRebuildState: String? = null,
    val lastRebuildFinishedAt: Long? = null,
    val lastRebuildDurationMs: Long? = null,
    val lastRebuildFailureReason: String? = null,
)

@Serializable
data class ProjectSummary(
    val id: ProjectId,
    val moduleRoot: String,
    val title: String,
    val goal: String,
    val status: ProjectStatus,
    val leanToolchain: String,
    val runtimeEnvHash: String = "",
    val config: ProjectPolicyConfig,
    val headRevisionSeq: Long = 0,
    val headLeanRevisionSeq: Long = 0,
    val completedCards: Int = 0,
    val totalCards: Int = 0,
    val activeSessions: Int = 0,
    val readyWorkers: Int = 0,
    val dependencyCount: Int = 0,
    val pendingDependencyRequests: Int = 0,
    val dependencies: List<ProjectDependencyBrief> = emptyList(),
    val codeStats: ProjectCodeStats = ProjectCodeStats(),
    val buildCache: ProjectBuildCacheStatus = ProjectBuildCacheStatus(),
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
data class ProjectAdminUserBrief(
    val userId: UserId,
    val username: String,
    val displayName: String,
)

@Serializable
data class ProjectAdminListResponse(
    val projectId: ProjectId,
    val admins: List<ProjectAdminMemberView>,
    val globalAdmins: List<ProjectAdminUserBrief>,
)

@Serializable
data class AddProjectAdminRequest(
    val userId: UserId? = null,
    val username: String? = null,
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
data class ExternalLakeDependency(
    val name: String,
    val git: String,
    val rev: String,
    val subDir: String? = null,
)

@Serializable
data class CreateProjectRequest(
    val slug: String,
    val moduleRoot: String? = null,
    val title: String,
    val goal: String,
    val leanToolchain: String = "leanprover/lean4:v4.16.0",
    val externalDependencies: List<ExternalLakeDependency> = emptyList(),
    val dependencies: List<ProjectDependencyInput> = emptyList(),
    val seedFiles: Map<String, String> = emptyMap(),
    val docs: Map<String, String> = emptyMap(),
    val config: ProjectPolicyConfig? = null,
    val gitConfig: ProjectGitConfig? = null,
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

@Serializable
enum class DependencyRequestAction {
    ADD,
    UPGRADE,
    REMOVE,
}

@Serializable
enum class DependencyRequestStatus {
    PENDING,
    APPROVED,
    REJECTED,
    CANCELED,
}

@Serializable
data class PinnedDependencyRef(
    val projectId: ProjectId,
    val leanRevisionSeq: Long,
)

data class ProjectRevisionSnapshotRecord(
    val projectId: ProjectId,
    val leanRevisionSeq: Long,
    val moduleRoot: String,
    val runtimeEnvHash: String,
    val exportedManifest: Map<String, FileEntry>,
    val overviewEntry: FileEntry? = null,
    val directDependencies: List<PinnedDependencyRef> = emptyList(),
    val createdAt: Instant = Instant.fromEpochMilliseconds(0L),
)

data class ProjectDependencyRecord(
    val projectId: ProjectId,
    val dependsOnProjectId: ProjectId,
    val pinnedLeanRevisionSeq: Long,
    val addedByUserId: UserId? = null,
    val createdAt: Instant = Instant.fromEpochMilliseconds(0L),
    val updatedAt: Instant = Instant.fromEpochMilliseconds(0L),
)

data class ProjectDependencyRequestRecord(
    val id: DependencyRequestId,
    val projectId: ProjectId,
    val dependsOnProjectId: ProjectId,
    val action: DependencyRequestAction,
    val requestedLeanRevisionSeq: Long? = null,
    val appliedLeanRevisionSeq: Long? = null,
    val status: DependencyRequestStatus,
    val reason: String,
    val requestedByUserId: UserId? = null,
    val sessionId: SessionId? = null,
    val cardCode: String? = null,
    val reviewedByUserId: UserId? = null,
    val reviewNote: String? = null,
    val createdAt: Instant = Instant.fromEpochMilliseconds(0L),
    val reviewedAt: Instant? = null,
)

@Serializable
data class ProjectDependencyBrief(
    val dependsOnProjectId: ProjectId,
    val dependsOnModuleRoot: String,
    val pinnedLeanRevisionSeq: Long,
)

@Serializable
data class ProjectDependencyView(
    val dependsOnProjectId: ProjectId,
    val dependsOnTitle: String,
    val dependsOnModuleRoot: String,
    val dependsOnStatus: ProjectStatus,
    val pinnedLeanRevisionSeq: Long,
    val latestLeanRevisionSeq: Long,
    val updateAvailable: Boolean,
    val direct: Boolean,
    val viaProjectIds: List<ProjectId> = emptyList(),
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class ProjectDependentBrief(
    val projectId: ProjectId,
    val title: String,
    val moduleRoot: String,
    val status: ProjectStatus,
    val pinnedLeanRevisionSeq: Long,
)

@Serializable
data class ProjectDependencyRequestView(
    val id: DependencyRequestId,
    val projectId: ProjectId,
    val dependsOnProjectId: ProjectId,
    val dependsOnTitle: String,
    val dependsOnModuleRoot: String,
    val action: DependencyRequestAction,
    val requestedLeanRevisionSeq: Long? = null,
    val appliedLeanRevisionSeq: Long? = null,
    val status: DependencyRequestStatus,
    val reason: String,
    val requestedByUserId: UserId? = null,
    val requestedByUsername: String? = null,
    val requestedByDisplayName: String? = null,
    val sessionId: SessionId? = null,
    val cardCode: String? = null,
    val reviewedByUserId: UserId? = null,
    val reviewedByUsername: String? = null,
    val reviewNote: String? = null,
    val createdAt: String,
    val reviewedAt: String? = null,
)

@Serializable
data class ProjectDependenciesResponse(
    val projectId: ProjectId,
    val moduleRoot: String,
    val runtimeEnvHash: String,
    val headLeanRevisionSeq: Long,
    val dependencies: List<ProjectDependencyView>,
    val transitiveDependencies: List<ProjectDependencyView>,
    val dependents: List<ProjectDependentBrief>,
    val requests: List<ProjectDependencyRequestView>,
)

@Serializable
data class ProjectDependencyInput(
    val dependsOnProjectId: ProjectId,
    val pinnedLeanRevisionSeq: Long? = null,
)

@Serializable
data class SubmitDependencyRequestBody(
    val action: DependencyRequestAction,
    val dependsOnProjectId: ProjectId,
    val targetLeanRevisionSeq: Long? = null,
    val reason: String,
    val sessionId: SessionId? = null,
    val cardCode: String? = null,
)

@Serializable
data class ReviewDependencyRequestBody(
    val approved: Boolean,
    val reviewNote: String? = null,
    val overrideLeanRevisionSeq: Long? = null,
    val force: Boolean = false,
)

@Serializable
data class DeclarationSearchHit(
    val projectId: ProjectId,
    val moduleRoot: String,
    val moduleId: String,
    val path: String,
    val declarationName: String,
    val shortName: String,
    val kind: String,
    val signature: String,
    val line: Int,
    val isDependency: Boolean,
)

@Serializable
data class ProjectDeclarationSearchResponse(
    val query: String,
    val hits: List<DeclarationSearchHit>,
)
