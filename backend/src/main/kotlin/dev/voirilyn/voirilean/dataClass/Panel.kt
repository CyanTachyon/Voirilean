@file:Suppress("PropertyName")

package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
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
    val sourceFingerprint: String? = null,
    val declarationCount: Int? = null,
    val declarationIndex: List<DeclarationIndexEntry>? = null,
)

@Serializable
data class ValidationSummary(
    val exitCode: Int? = null,
    val checkedAt: String? = null,
    val command: List<String> = emptyList(),
)

@Serializable
data class ProgressNode(
    val id: String,
    val title: String,
    val kind: String,
    val cardKind: CardKind? = null,
    val group: String,
    val status: String,
    val dependsOn: List<String>,
    val paths: List<String>,
    val card: String? = null,
    val notes: List<String>,
    val review: String? = null,
    val resultPath: String? = null,
    val validation: ValidationSummary? = null,
    val scope: String,
    val modules: List<String>,
    val sessionIds: List<String>,
    val children: List<String>,
    val evidence: List<String>,
    val priority: Int? = null,
    val campaign: String? = null,
    val targetPath: String? = null,
    val targetSha256: String? = null,
    val splitDepth: Int = 0,
    val invalidStatementStreak: Int = 0,
    val feedbackCount: Int = 0,
    val feedbacks: List<CardFeedbackView> = emptyList(),
)

@Serializable
data class SessionAuthor(
    val name: String,
    val email: String = "",
)

@Serializable
data class SessionSummary(
    val id: String,
    val task: String,
    val title: String,
    val state: String,
    val platform: String = "voirilean",
    val author: SessionAuthor? = null,
    val participantId: String? = null,
    val username: String? = null,
    val displayName: String? = null,
    val projectId: String? = null,
    val clientId: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val lastActivityAt: String? = null,
    val expiresAt: String? = null,
    val commit: String? = null,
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
data class ProgressEvent(
    val id: String,
    val task: String,
    val title: String,
    val type: String,
    val at: String,
    val detail: String,
    val commit: String? = null,
)

@Serializable
data class CampaignSummaryGate(
    val id: String,
    val title: String,
    val task_ids: List<String>,
    val description: String,
    val status: String,
)

@Serializable
data class CampaignSummary(
    val id: String,
    val title: String,
    val goal: String,
    val document: String,
    val taskIds: List<String>,
    val phaseIds: List<String>,
    val readyTaskIds: List<String>,
    val blockedTaskIds: List<String>,
    val activeTaskIds: List<String>,
    val pendingTaskIds: List<String>,
    val gates: List<CampaignSummaryGate>,
)

@Serializable
data class SnapshotProject(
    val id: String,
    val slug: String,
    val name: String,
    val title: String,
    val goal: String,
    val status: ProjectStatus,
    val root: String,
    val leanToolchain: String,
    val runtimeLockSha256: String,
    val head: String,
    val scope: String,
)

@Serializable
data class SnapshotConsistency(
    val state: String,
    val message: String,
    val lastStableAt: String? = null,
)

@Serializable
data class SnapshotStats(
    val tasks: Int,
    val completed: Int,
    val active: Int,
    val ready: Int,
    val blocked: Int,
    val planned: Int,
    val design: Int,
    val modules: Int,
    val declarations: Int,
)

@Serializable
data class SnapshotEdge(
    val source: String,
    val target: String,
    val kind: String,
)

@Serializable
data class Snapshot(
    val version: Int = 1,
    val fingerprint: String,
    val sourceFingerprint: String? = null,
    val generatedAt: String,
    val project: SnapshotProject,
    val consistency: SnapshotConsistency,
    val stats: SnapshotStats,
    val nodes: List<ProgressNode>,
    val edges: List<SnapshotEdge>,
    val modules: List<LeanModule>,
    val sessions: List<SessionSummary>,
    val events: List<ProgressEvent>,
    val warnings: List<String>,
    val campaign: CampaignSummary? = null,
)

@Serializable
data class ProjectDocument(
    val path: String,
    val kind: String,
    val content: String,
    val line: Int,
    val totalLines: Int,
    val fingerprint: String,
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
data class OperationsPolicy(
    val mode: String,
    val label: String,
    val agent_wip_limit: Int? = null,
    val helper_slots: Int = 0,
    val central_threads: Int = 1,
)

@Serializable
data class OperationsJobWorker(
    val reason: String? = null,
    val build_seed: String? = null,
    val build_cache: String? = null,
)

@Serializable
data class OperationsJob(
    val id: String,
    val session: String,
    val task: String? = null,
    val kind: String,
    val path: String? = null,
    val state: String,
    val phase: String? = null,
    val node: String? = null,
    val slot: Int? = null,
    val attempt: Int? = null,
    val next_action: String,
    val source_key: String,
    val exit_code: Int? = null,
    val submitted_at: String? = null,
    val started_at: String? = null,
    val finished_at: String? = null,
    val worker: OperationsJobWorker? = null,
)

@Serializable
data class OperationsSession(
    val id: String,
    val task: String,
    val title: String? = null,
    val author: String? = null,
    val state: String,
    val phase: String,
    val phase_label: String,
    val next_action: String,
    val validation_log: String? = null,
    val commit: String? = null,
    val finish_job: String? = null,
    val finish_state: String? = null,
    val queue_position: Int? = null,
    val submitted_at: String? = null,
    val validation_updated_at: String? = null,
    val validation_bytes: Long? = null,
    val progress_line: String? = null,
)

@Serializable
data class OperationsNode(
    val id: String,
    val active_jobs: List<String>,
    val policy_transition: Boolean = false,
)

@Serializable
data class FinishCounts(
    val queued: Int,
    val running: Int,
    val attention: Int,
)

@Serializable
data class OperationsSnapshot(
    val revision: String,
    val observed_at: String,
    val at: Long = 0L,
    val policy: OperationsPolicy,
    val counts: Map<String, Int>,
    val finish_queue: Int,
    val jobs: List<OperationsJob>,
    val sessions: List<OperationsSession>,
    val finish_counts: FinishCounts,
    val nodes: List<OperationsNode>,
    val warnings: List<String>,
    val formal_active: List<QueueRow> = emptyList(),
    val formal_recent: List<QueueRow> = emptyList(),
    val ordinary_active: List<QueueRow> = emptyList(),
    val ordinary_recent: List<QueueRow> = emptyList(),
    val claims: List<ActiveClaimRow> = emptyList(),
)

@Serializable
data class MonitorPoint(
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
data class MonitorCapacity(
    val cpus: Int = 0,
    val memory_total: Long = 0,
    val memory_available: Long = 0,
    val disk_used: Long = 0,
    val disk_total: Long = 0,
)

@Serializable
data class MonitorNetworkTotals(
    val total_bytes: Long? = null,
    val rx_bytes: Long? = null,
    val tx_bytes: Long? = null,
    val partial: Boolean = false,
    val estimated: Boolean = false,
    val period_seconds: Long = 0,
    val covered_seconds: Long = 0,
)

@Serializable
data class MonitorNode(
    val id: String,
    val label: String,
    val ip: String,
    val hostname: String? = null,
    val addresses: List<String> = emptyList(),
    val online: Boolean,
    val enabled: Boolean,
    val role: String? = null,
    val sampled_at: Long,
    val last_seen: Long? = null,
    val local: Boolean = false,
    val current: MonitorCurrent,
    val capacity: MonitorCapacity,
    val history: List<MonitorPoint>,
    val network_totals: MonitorNetworkTotals? = null,
)

@Serializable
data class MonitorSnapshot(
    val now: Long,
    val range: String,
    val bucket: Long,
    val nodes: List<MonitorNode>,
    val operations: OperationsSnapshot,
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
data class QueueRow(
    val id: String,
    val task: String? = null,
    val projectId: String? = null,
    val cardCode: String? = null,
    val session: String,
    val owner: String? = null,
    val state: String,
    val phase: String? = null,
    val sequence: Long? = null,
    val enter: Long? = null,
    val submitted: Long? = null,
    val start: Long? = null,
    val end: Long? = null,
    val node: String? = null,
    val slot: Int? = null,
    val path: String? = null,
    val commit: String? = null,
    val exit: Int? = null,
    val source: String? = null,
)

@Serializable
data class QueueMeasure(
    val n: Int,
    val mean: Double? = null,
    val p90: Double? = null,
)

@Serializable
data class QueueWindowStats(
    val total: Int,
    val success: Int,
    val wait: QueueMeasure,
    val run: QueueMeasure,
)

@Serializable
data class QueueLane(
    val active: List<QueueRow>,
    val recent: List<QueueRow>,
    val windows: Map<String, QueueWindowStats>,
)

@Serializable
data class QueueView(
    val at: Long,
    val historyAt: Long? = null,
    val formal: QueueLane,
    val ordinary: QueueLane,
)

@Serializable
data class PerfJob(
    val id: String,
    val task: String? = null,
    val state: String,
    val node: String? = null,
    val owner: String? = null,
    val path: String? = null,
    val end: Long,
    val retried: Boolean = false,
    val values: Map<String, Double>,
    val trace: String? = null,
    val extra: Map<String, Double> = emptyMap(),
)

@Serializable
data class PerfFormalBatch(
    val seen: Int,
    val expected: Int? = null,
    val complete: Int,
    val stages: Map<String, QueueMeasure>,
    val rank: Map<String, List<String>>,
    val jobs: Map<String, PerfJob>,
)

@Serializable
data class PerfNodeStats(
    val name: String,
    val total: Int,
    val failed: Int,
    val retried: Int,
    val wait: QueueMeasure,
    val run: QueueMeasure,
)

@Serializable
data class PerfOrdinaryBatch(
    val seen: Int,
    val expected: Int? = null,
    val rank: Map<String, List<String>>,
    val jobs: Map<String, PerfJob>,
    val nodes: List<PerfNodeStats>,
)

@Serializable
data class PerfPeriod(
    val formal: PerfFormalBatch,
    val ordinary: PerfOrdinaryBatch,
)

@Serializable
data class PerformanceReport(
    val version: Int = 1,
    val at: Long,
    val windows: Map<String, PerfPeriod>,
)
