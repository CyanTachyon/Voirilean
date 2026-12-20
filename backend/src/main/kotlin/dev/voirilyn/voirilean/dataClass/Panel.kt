package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable

@Serializable
data class LeanDeclaration(
    val name: String,
    val shortName: String,
    val kind: String,
    val signature: String,
    val line: Int,
    val context: List<String> = emptyList(),
)

@Serializable
data class DeclarationIndexEntry(
    val name: String,
    val line: Int,
)

@Serializable
data class LeanModule(
    val id: String,
    val path: String,
    val imports: List<String>,
    val declarations: List<LeanDeclaration>,
    val taskIds: List<String>,
    val blobHash: String = "",
    val declarationCount: Int,
    val declarationIndex: List<DeclarationIndexEntry>,
)

@Serializable
data class ProgressNode(
    val id: String,
    val title: String,
    val cardKind: CardKind,
    val status: String,
    val dependsOn: List<String>,
    val notes: List<String>,
    val review: String? = null,
    val description: String,
    val modules: List<String>,
    val sessionIds: List<String>,
    val priority: Int = 0,
    val targetPath: String? = null,
    val splitDepth: Int = 0,
    val invalidStatementStreak: Int = 0,
    val feedbacks: List<CardFeedbackView> = emptyList(),
    val parentCardCode: String? = null,
    val createdBySplitId: String? = null,
    val splitRolledBack: Boolean = false,
    val completedByUsername: String? = null,
    val completionDurationMs: Long? = null,
)

@Serializable
data class ProjectCardItem(
    val code: String,
    val title: String,
    val cardKind: CardKind,
    val status: String,
    val description: String,
    val dependsOn: List<String>,
    val ownedPaths: List<String>,
    val targetPath: String? = null,
    val updatedAt: Long,
)

@Serializable
data class SessionSummary(
    val id: String,
    val task: String,
    val state: String,
    val username: String? = null,
    val displayName: String? = null,
    val email: String? = null,
    val expiresAt: String? = null,
)

@Serializable
data class ActiveClaimRow(
    val sessionId: String,
    val projectId: String,
    val cardCode: String,
    val cardTitle: String,
    val state: String,
    val ownerUsername: String,
    val ownerDisplayName: String,
    val createdAt: Long,
)

@Serializable
data class SnapshotProject(
    val id: String,
    val slug: String,
    val moduleRoot: String = "",
    val title: String,
    val goal: String,
    val status: ProjectStatus,
    val leanToolchain: String,
    val headRevisionSeq: Long,
    val dependencyCount: Int = 0,
    val pendingDependencyRequests: Int = 0,
    val dependencies: List<ProjectDependencyBrief> = emptyList(),
)

@Serializable
data class SnapshotEdge(
    val source: String,
    val target: String,
)

@Serializable
data class Snapshot(
    val stateVersion: Long,
    val generatedAt: String,
    val project: SnapshotProject,
    val nodes: List<ProgressNode>,
    val edges: List<SnapshotEdge>,
    val modules: List<LeanModule>,
    val sessions: List<SessionSummary>,
    val warnings: List<String>,
    val codeStats: ProjectCodeStats = ProjectCodeStats(),
)

@Serializable
data class ProjectDocument(
    val path: String,
    val kind: String,
    val content: String,
    val totalLines: Int,
    val contentHash: String,
)

@Serializable
data class ModuleSearchResponse(
    val ids: List<String>,
)

@Serializable
data class OpsJobRow(
    val id: String,
    val projectId: String,
    val cardCode: String,
    val cardTitle: String,
    val sessionId: String? = null,
    val kind: JobKind,
    val state: String,
    val phase: String,
    val ownerUsername: String? = null,
    val ownerDisplayName: String? = null,
    val workerNodeId: String? = null,
    val workerNodeName: String? = null,
    val slotIndex: Int? = null,
    val targetPath: String? = null,
    val attempt: Int = 1,
    val rebaseAttempt: Int = 0,
    val exitCode: Int? = null,
    val failureReason: String? = null,
    val buildSeedUsed: Boolean = false,
    val publishedRevisionSeq: Long? = null,
    val logExcerpt: String? = null,
    val waitMs: Long? = null,
    val prepareMs: Long? = null,
    val buildMs: Long? = null,
    val auditMs: Long? = null,
    val durationMs: Long? = null,
    val createdAt: Long,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val activeStepLabel: String? = null,
    val activeStepProgressCurrent: Long? = null,
    val activeStepProgressTotal: Long? = null,
    val activeStepProgressUnit: String? = null,
)

@Serializable
data class PanelJobDetailResponse(
    val id: String,
    val projectId: String,
    val projectSlug: String,
    val projectTitle: String,
    val cardCode: String,
    val cardTitle: String,
    val sessionId: String? = null,
    val kind: JobKind,
    val state: String,
    val phase: String,
    val ownerUsername: String? = null,
    val ownerDisplayName: String? = null,
    val workerNodeId: String? = null,
    val workerNodeName: String? = null,
    val slotIndex: Int? = null,
    val targetPaths: List<String> = emptyList(),
    val targetMainlineRevisionSeq: Long? = null,
    val publishedRevisionSeq: Long? = null,
    val buildSeedUsed: Boolean = false,
    val attempt: Int = 1,
    val rebaseAttempt: Int = 0,
    val exitCode: Int? = null,
    val failureReason: String? = null,
    val waitMs: Long? = null,
    val prepareMs: Long? = null,
    val buildMs: Long? = null,
    val auditMs: Long? = null,
    val durationMs: Long? = null,
    val createdAt: Long,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val attempts: List<JobAttemptRecord> = emptyList(),
)

@Serializable
data class OperationsSnapshot(
    val observedAt: Long,
    val totalSlots: Int,
    val onlineWorkers: Int,
    val warnings: List<String>,
    val formalActive: List<OpsJobRow>,
    val formalRecent: List<OpsJobRow>,
    val ordinaryActive: List<OpsJobRow>,
    val ordinaryRecent: List<OpsJobRow>,
    val claims: List<ActiveClaimRow>,
)

@Serializable
data class MonitorPoint @JvmOverloads constructor(
    val t: Long,
    val cpu: Double? = null,
    val memory: Double? = null,
    val disk: Double? = null,
    val rx: Double? = null,
    val tx: Double? = null,
)

@Serializable
data class MonitorCurrent(
    val cpu: Double? = null,
    val memory: Double? = null,
    val disk: Double? = null,
    val rx: Double? = null,
    val tx: Double? = null,
)

@Serializable
data class MonitorNetworkTotals(
    val rxBytes: Long,
    val txBytes: Long,
    val totalBytes: Long,
    val coveredSeconds: Long,
    val periodSeconds: Long,
)

@Serializable
data class MonitorCapacity(
    val cpus: Int = 0,
    val memoryTotal: Long = 0,
    val memoryAvailable: Long = 0,
    val diskUsed: Long = 0,
    val diskTotal: Long = 0,
)

@Serializable
data class MonitorNode(
    val id: String,
    val nodeName: String,
    val label: String,
    val isBuiltinCentral: Boolean,
    val ip: String? = null,
    val hostname: String? = null,
    val online: Boolean,
    val enabled: Boolean,
    val allowDiagnostic: Boolean,
    val allowAcceptance: Boolean,
    val configuredSlots: Int,
    val busySlots: Int,
    val lastSeenAt: Long? = null,
    val current: MonitorCurrent,
    val capacity: MonitorCapacity,
    val networkTotals: MonitorNetworkTotals? = null,
    val history: List<MonitorPoint>,
    val activeJobs: List<OpsJobRow> = emptyList(),
    val recentJobs: List<OpsJobRow> = emptyList(),
)

@Serializable
data class MonitorSnapshot(
    val now: Long,
    val range: String,
    val bucket: Long,
    val totalSlots: Int,
    val queuedAcceptanceCount: Int,
    val queuedDiagnosticCount: Int,
    val nodes: List<MonitorNode>,
    val unassignedJobs: List<OpsJobRow> = emptyList(),
    val idleClaims: List<ActiveClaimRow> = emptyList(),
)

@Serializable
data class AdminCardStateView(
    val id: String,
    val status: String,
)

@Serializable
data class PanelCardRef(
    val code: String,
    val title: String,
    val kind: CardKind,
    val status: String,
)

@Serializable
data class CardGiveUpStats(
    val totalSessions: Int = 0,
    val activeSessions: Int = 0,
    val completedSessions: Int = 0,
    val givenUpSessions: Int = 0,
    val timedOutSessions: Int = 0,
    val rolledBackSessions: Int = 0,
    val invalidStatementTotal: Int = 0,
    val invalidStatementUnresolved: Int = 0,
    val invalidStatementThreshold: Int = 3,
    val deduplicateInvalidBySameUser: Boolean = false,
    val tooHardCount: Int = 0,
    val otherGiveUpCount: Int = 0,
)

@Serializable
data class PanelCardSessionItem(
    val id: String,
    val state: String,
    val username: String? = null,
    val displayName: String? = null,
    val email: String? = null,
    val failureReason: String? = null,
    val jobCount: Int = 0,
    val lastJobKind: String? = null,
    val lastJobState: String? = null,
    val createdAt: String,
    val expiresAt: String,
    val endedAt: String? = null,
    val durationMs: Long? = null,
)

@Serializable
data class PanelSessionJobItem(
    val id: String,
    val kind: JobKind,
    val state: String,
    val phase: String,
    val targetPaths: List<String> = emptyList(),
    val workerNodeId: String? = null,
    val workerNodeName: String? = null,
    val slotIndex: Int? = null,
    val buildSeedUsed: Boolean = false,
    val publishedRevisionSeq: Long? = null,
    val attempt: Int = 1,
    val rebaseAttempt: Int = 0,
    val exitCode: Int? = null,
    val failureReason: String? = null,
    val waitMs: Long? = null,
    val prepareMs: Long? = null,
    val buildMs: Long? = null,
    val auditMs: Long? = null,
    val durationMs: Long? = null,
    val totalMs: Long? = null,
    val createdAt: String,
    val startedAt: String? = null,
    val finishedAt: String? = null,
)

@Serializable
data class PanelSessionDetailResponse(
    val id: String,
    val projectId: String,
    val cardCode: String,
    val cardTitle: String,
    val cardKind: CardKind,
    val state: String,
    val username: String? = null,
    val displayName: String? = null,
    val email: String? = null,
    val failureReason: String? = null,
    val createdAt: String,
    val expiresAt: String,
    val endedAt: String? = null,
    val durationMs: Long? = null,
    val jobs: List<PanelSessionJobItem> = emptyList(),
)

@Serializable
data class PanelCardDetailResponse(
    val id: String,
    val projectId: String,
    val code: String,
    val title: String,
    val kind: CardKind,
    val status: String,
    val priority: Int,
    val splitDepth: Int,
    val description: String,
    val ownedPaths: List<String>,
    val notesPaths: List<String>,
    val targetPath: String? = null,
    val createdBySplitId: String? = null,
    val parentCard: PanelCardRef? = null,
    val siblings: List<PanelCardRef> = emptyList(),
    val dependsOn: List<PanelCardRef> = emptyList(),
    val dependents: List<PanelCardRef> = emptyList(),
    val completedByUsername: String? = null,
    val completedByDisplayName: String? = null,
    val completedAt: String? = null,
    val completionDurationMs: Long? = null,
    val reviewSummary: String? = null,
    val updatedAt: String,
    val giveUpStats: CardGiveUpStats,
    val sessions: List<PanelCardSessionItem> = emptyList(),
    val feedbacks: List<CardFeedbackView> = emptyList(),
)

@Serializable
data class LeaderboardEntry(
    val rank: Int,
    val userId: Int,
    val username: String,
    val displayName: String,
    val email: String? = null,
    val completedCount: Int,
    val timedCount: Int,
    val totalDurationMs: Long,
    val avgDurationMs: Long? = null,
    val lastCompletedAt: String? = null,
    val kindCounts: Map<String, Int> = emptyMap(),
)

@Serializable
data class LeaderboardResponse(
    val scope: String,
    val projectId: String? = null,
    val projectTitle: String? = null,
    val generatedAt: String,
    val totalCompleted: Int,
    val entries: List<LeaderboardEntry>,
)

@Serializable
data class LeaderboardTaskItem(
    val projectId: String,
    val cardCode: String,
    val title: String,
    val kind: String,
    val durationMs: Long? = null,
    val completedAt: String? = null,
)

@Serializable
data class LeaderboardUserTasksResponse(
    val page: Int,
    val total: Int,
    val totalPages: Int,
    val items: List<LeaderboardTaskItem>,
)

@Serializable
data class QueueMeasure(
    val n: Int,
    val mean: Double? = null,
    val p90: Double? = null,
)

@Serializable
data class QueueWindowSummary(
    val total: Int,
    val success: Int,
    val wait: QueueMeasure,
    val run: QueueMeasure,
    val prepareMean: Double? = null,
    val buildMean: Double? = null,
    val auditMean: Double? = null,
)

@Serializable
data class NodeThroughputStats(
    val nodeId: String? = null,
    val nodeName: String,
    val total: Int,
    val passed: Int,
    val failed: Int,
    val avgDurationSec: Double? = null,
    val p90DurationSec: Double? = null,
)

@Serializable
data class SlowJobEntry(
    val id: String,
    val projectId: String,
    val cardCode: String,
    val state: String,
    val ownerUsername: String? = null,
    val workerNodeName: String? = null,
    val targetPath: String? = null,
    val retried: Boolean = false,
    val finishedAt: Long,
    val waitSec: Double? = null,
    val runSec: Double? = null,
    val totalSec: Double? = null,
    val prepareSec: Double? = null,
    val buildSec: Double? = null,
    val auditSec: Double? = null,
)

@Serializable
data class ActiveJobBrief(
    val projectId: String,
    val cardCode: String,
    val state: String,
    val phase: String,
    val createdAt: Long,
    val startedAt: Long? = null,
)

@Serializable
data class QueueMetricsWindow(
    val formal: QueueWindowSummary,
    val ordinary: QueueWindowSummary,
    val formalSlowJobs: List<SlowJobEntry>,
    val ordinarySlowJobs: List<SlowJobEntry>,
    val nodeStats: List<NodeThroughputStats>,
)

@Serializable
data class QueueMetricsResponse(
    val at: Long,
    val formalActive: List<ActiveJobBrief>,
    val ordinaryActive: List<ActiveJobBrief>,
    val windows: Map<String, QueueMetricsWindow>,
)
