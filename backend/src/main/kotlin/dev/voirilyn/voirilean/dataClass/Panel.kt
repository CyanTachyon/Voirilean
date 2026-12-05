package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable

@Serializable
data class LeanDeclaration(
    val name: String,
    val shortName: String,
    val kind: String,
    val signature: String,
    val line: Int,
    val endLine: Int,
    val `private`: Boolean,
    val docstring: String? = null,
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
    val blobHash: String? = null,
    val declarationCount: Int? = null,
    val declarationIndex: List<DeclarationIndexEntry>? = null,
)

@Serializable
data class ValidationSummary(
    val exitCode: Int? = null,
    val checkedAt: String? = null,
)

@Serializable
data class ProgressNode(
    val id: String,
    val title: String,
    val cardKind: CardKind,
    val group: String,
    val status: String,
    val dependsOn: List<String>,
    val paths: List<String>,
    val notes: List<String>,
    val review: String? = null,
    val validation: ValidationSummary? = null,
    val scope: String,
    val modules: List<String>,
    val sessionIds: List<String>,
    val priority: Int = 0,
    val targetPath: String? = null,
    val splitDepth: Int = 0,
    val invalidStatementStreak: Int = 0,
    val feedbackCount: Int = 0,
    val feedbacks: List<CardFeedbackView> = emptyList(),
)

@Serializable
data class ProjectCardItem(
    val code: String,
    val title: String,
    val cardKind: CardKind,
    val group: String,
    val status: String,
    val scope: String,
    val priority: Int,
    val dependsOn: List<String>,
    val ownedPaths: List<String>,
    val targetPath: String? = null,
    val splitDepth: Int = 0,
    val invalidStatementStreak: Int = 0,
)

@Serializable
data class SessionSummary(
    val id: String,
    val task: String,
    val title: String,
    val state: String,
    val participantId: String? = null,
    val username: String? = null,
    val displayName: String? = null,
    val email: String? = null,
    val projectId: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val lastActivityAt: String? = null,
    val expiresAt: String? = null,
)

@Serializable
data class ActiveClaimRow(
    val sessionId: String,
    val projectId: String,
    val projectTitle: String,
    val cardCode: String,
    val cardTitle: String,
    val cardKind: String,
    val state: String,
    val ownerUsername: String,
    val ownerDisplayName: String,
    val ownerEmail: String? = null,
    val createdAt: String,
    val updatedAt: String,
    val expiresAt: String,
)

@Serializable
data class SnapshotProject(
    val id: String,
    val slug: String,
    val title: String,
    val goal: String,
    val status: ProjectStatus,
    val leanToolchain: String,
    val runtimeEnvHash: String,
    val headRevisionSeq: Long,
)

@Serializable
data class SnapshotEdge(
    val source: String,
    val target: String,
    val kind: String,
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
)

@Serializable
data class ProjectDocument(
    val path: String,
    val kind: String,
    val content: String,
    val line: Int,
    val totalLines: Int,
    val contentHash: String,
)

@Serializable
data class TaskDetailResponse(
    val revision: String,
    val node: ProgressNode,
)

@Serializable
data class ModuleSearchResponse(
    val revision: String,
    val query: String,
    val ids: List<String>,
)

@Serializable
data class OpsJobRow(
    val id: String,
    val projectId: String,
    val cardCode: String,
    val cardTitle: String,
    val sessionId: String,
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
    val publishedRevisionId: String? = null,
    val logExcerpt: String? = null,
    val createdAt: Long,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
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
data class MonitorPoint(
    val t: Long,
    val cpu: Double? = null,
    val memory: Double? = null,
    val disk: Double? = null,
)

@Serializable
data class MonitorCurrent(
    val cpu: Double? = null,
    val memory: Double? = null,
    val disk: Double? = null,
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
    val sampledAt: Long,
    val lastSeenAt: Long? = null,
    val current: MonitorCurrent,
    val capacity: MonitorCapacity,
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
data class AdminCancelJobView(
    val jobId: String,
    val state: String,
)

@Serializable
data class LeaderboardEntry(
    val rank: Int,
    val userId: Long,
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
    val unattributedCount: Int,
    val entries: List<LeaderboardEntry>,
)

@Serializable
data class LeaderboardTaskItem(
    val projectId: String,
    val projectTitle: String,
    val cardCode: String,
    val title: String,
    val kind: String,
    val status: String,
    val durationMs: Long? = null,
    val completedAt: String? = null,
)

@Serializable
data class LeaderboardUserTasksResponse(
    val userId: Long,
    val username: String,
    val displayName: String,
    val email: String? = null,
    val scope: String,
    val projectId: String? = null,
    val page: Int,
    val pageSize: Int,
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
    val kind: JobKind,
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
    val formalActive: List<OpsJobRow>,
    val ordinaryActive: List<OpsJobRow>,
    val windows: Map<String, QueueMetricsWindow>,
)
