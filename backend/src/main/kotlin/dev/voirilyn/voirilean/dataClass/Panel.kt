package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable

@Serializable
data class LeanDeclaration(
    val name: String,
    val shortName: String,
    val kind: String,
    val signature: String,
    val line: Int,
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
    val notePaths: List<String> = emptyList(),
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
    val priority: Int = 0,
    val splitDepth: Int = 0,
    val parentCardCode: String? = null,
    val splitRolledBack: Boolean = false,
)

@Serializable
data class ProjectCardItem(
    val code: String,
    val title: String,
    val cardKind: CardKind,
    val status: String,
    val dependsOn: List<String>,
    val ownedPaths: List<String>,
    val targetPath: String? = null,
    val updatedAt: Long,
)

@Serializable
data class ActiveClaimRow(
    val sessionId: String,
    val projectId: String,
    val cardCode: String,
    val cardTitle: String,
    val state: String,
    val ownerUserId: Int,
    val ownerUsername: String,
    val ownerDisplayName: String,
    val createdAt: Long,
    val agentRunId: String? = null,
    val agentModel: String? = null,
)

@Serializable
data class SnapshotProject(
    val id: String,
    val title: String,
    val pendingDependencyRequests: Int = 0,
)

@Serializable
data class SnapshotEdge(
    val source: String,
    val target: String,
)

@Serializable
data class Snapshot(
    val stateVersion: Long,
    val project: SnapshotProject,
    val nodes: List<ProgressNode>,
    val edges: List<SnapshotEdge>,
    val modules: List<LeanModule>,
    val warnings: List<String>,
    val codeStats: ProjectCodeStats = ProjectCodeStats(),
)

@Serializable
data class ProjectDocument(
    val path: String,
    val kind: String,
    val content: String,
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
    val workerNodeName: String? = null,
    val targetPath: String? = null,
    val attempt: Int = 1,
    val exitCode: Int? = null,
    val failureReason: String? = null,
    val publishedRevisionSeq: Long? = null,
    val autoDomino: Boolean = false,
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
    val activeStepStartedAt: Long? = null,
    val agentRunId: String? = null,
    val agentModel: String? = null,
)

@Serializable
data class PanelJobDetailResponse(
    val job: OpsJobRow,
    val targetPaths: List<String> = emptyList(),
    val attempts: List<JobAttemptRecord> = emptyList(),
)

@Serializable
data class JobProgressSseEvent(
    val jobId: String,
    val attempt: Int,
    val phase: String,
    val activeStepLabel: String? = null,
    val activeStepProgressCurrent: Long? = null,
    val activeStepProgressTotal: Long? = null,
    val activeStepProgressUnit: String? = null,
    val activeStepStartedAt: Long? = null,
    val steps: List<JobStepRecord> = emptyList(),
    val hasNewLog: Boolean = false,
)

@Serializable
data class ReadyCardRow(
    val projectId: String,
    val code: String,
    val title: String,
    val cardKind: CardKind,
    val targetPath: String? = null,
    val ownedPaths: List<String> = emptyList(),
    val dependsOnCount: Int = 0,
    val updatedAt: Long,
)

@Serializable
data class OperationsSnapshot(
    val observedAt: Long,
    val totalSlots: Int,
    val onlineWorkers: Int,
    val warnings: List<String>,
    val activeJobs: List<OpsJobRow>,
    val claims: List<ActiveClaimRow>,
    val readyCards: List<ReadyCardRow> = emptyList(),
    val finishedJobsCount: Long = 0L,
)

@Serializable
data class FrontierCardPulse(
    val code: String,
    val title: String,
    val kind: String,
    val status: String,
)

@Serializable
data class ProjectPulseSummary(
    val projectId: String,
    val activeWeight: Double,
    val activeSessions: Int,
    val activeJobs: Int,
    val frontierCards: List<FrontierCardPulse> = emptyList(),
)

@Serializable
data class GlobalPulseResponse(
    val totalTokens: Long,
    val tokensPerHour: Long,
    val activeAgentsCount: Int,
    val onlineWorkersCount: Int,
    val activeJobsCount: Int,
    val totalCompletedCards: Int,
    val totalCards: Int,
    val projects: List<ProjectPulseSummary> = emptyList(),
)

@Serializable
data class MonitorPoint(
    val t: Long? = null,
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
data class MonitorActiveJob(
    val id: String,
    val projectId: String,
    val cardCode: String,
    val kind: JobKind,
    val phase: String,
)

@Serializable
data class MonitorNode(
    val id: String,
    val nodeName: String,
    val label: String,
    val isBuiltinCentral: Boolean,
    val ownerUsername: String? = null,
    val ownerDisplayName: String? = null,
    val osPlatform: String? = null,
    val ip: String? = null,
    val online: Boolean,
    val enabled: Boolean,
    val trusted: Boolean,
    val allowDiagnostic: Boolean,
    val allowTypecheck: Boolean,
    val allowAcceptance: Boolean,
    val preferRemoteForDiagnostic: Boolean = true,
    val allowAgentSandbox: Boolean = false,
    val agentSandboxSlots: Int = 2,
    val agentSandboxMemoryMb: Int = 1536,
    val agentSandboxCpuCores: Double = 1.5,
    val agentSandboxPidsLimit: Int = 256,
    val sandbox: AgentSandboxSnapshot? = null,
    val configuredSlots: Int,
    val capacityConfig: WorkerCapacityConfig = WorkerCapacityConfig(),
    val busySlots: Int,
    val runtimeMatched: Boolean = true,
    val readyEnvs: List<String> = emptyList(),
    val preparingEnvs: List<String> = emptyList(),
    val failedEnvs: Map<String, String> = emptyMap(),
    val envVersions: Map<String, String> = emptyMap(),
    val canEditSlots: Boolean = false,
    val canEditRoles: Boolean = false,
    val current: MonitorPoint,
    val capacity: MonitorCapacity,
    val networkTotals: MonitorNetworkTotals? = null,
    val history: List<MonitorPoint>,
    val activeJobs: List<MonitorActiveJob> = emptyList(),
)

@Serializable
data class MonitorSnapshot(
    val now: Long,
    val bucket: Long,
    val totalSlots: Int,
    val queuedAcceptanceCount: Int,
    val queuedDiagnosticCount: Int,
    val nodes: List<MonitorNode>,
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
    val abortedSessions: Int = 0,
    val invalidStatementUnresolved: Int = 0,
    val invalidStatementThreshold: Int = 3,
)

@Serializable
data class PanelCardSessionItem(
    val id: String,
    val state: String,
    val username: String? = null,
    val displayName: String? = null,
    val failureReason: String? = null,
    val jobCount: Int = 0,
    val lastJobKind: String? = null,
    val lastJobState: String? = null,
    val createdAt: String,
    val endedAt: String? = null,
    val durationMs: Long? = null,
    val feedbackId: String? = null,
    val feedbackKind: String? = null,
    val feedbackReason: String? = null,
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
    val failureReason: String? = null,
    val createdAt: String,
    val endedAt: String? = null,
    val durationMs: Long? = null,
    val jobs: List<OpsJobRow> = emptyList(),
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
    val parentCard: PanelCardRef? = null,
    val siblings: List<PanelCardRef> = emptyList(),
    val dependsOn: List<PanelCardRef> = emptyList(),
    val dependents: List<PanelCardRef> = emptyList(),
    val completedByUsername: String? = null,
    val completedByDisplayName: String? = null,
    val completedAt: String? = null,
    val completionDurationMs: Long? = null,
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
data class ComputeLeaderboardEntry(
    val rank: Int,
    val userId: Int,
    val username: String,
    val displayName: String,
    val leanJobCount: Int,
    val leanDurationMs: Long,
    val sandboxRoundCount: Int,
    val sandboxDurationMs: Long,
    val totalDurationMs: Long,
)

@Serializable
data class ComputeLeaderboardResponse(
    val generatedAt: String,
    val entries: List<ComputeLeaderboardEntry>,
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
    val sessionId: String? = null,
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
    val windows: Map<String, QueueMetricsWindow>,
)

@Serializable
data class TokenUsage(val prompt: Long = 0L, val cached: Long = 0L, val cacheWrite: Long = 0L, val completion: Long = 0L) {
    val total: Long get() = prompt + cached + cacheWrite + completion
    operator fun plus(o: TokenUsage) = TokenUsage(prompt + o.prompt, cached + o.cached, cacheWrite + o.cacheWrite, completion + o.completion)
}

@Serializable
data class PlatformOverviewStats(
    val code: ProjectCodeStats = ProjectCodeStats(),
    val projectsTotal: Int = 0, val projectsActive: Int = 0, val projectsCompleted: Int = 0, val projectsArchived: Int = 0,
    val cardsTotal: Int = 0, val cardsCompleted: Int = 0, val cardsActive: Int = 0, val cardsReady: Int = 0,
    val tokens: TokenUsage = TokenUsage(),
    val totalSteps: Long = 0L, val totalAgentRuns: Long = 0L,
    val totalJobsFinished: Long = 0L, val totalJobDurationMs: Long = 0L,
    val activeContributors: Int = 0,
)

@Serializable
data class UsageWindowMeta(val granularity: String, val range: String, val from: Long, val to: Long, val tzOffset: Int, val isLatest: Boolean)

@Serializable
data class UsageWindowSummary(
    val cardsCompleted: Int = 0, val cardsByKind: Map<String, Int> = emptyMap(),
    val cardsDomino: Int = 0, val cardsExternal: Int = 0, val splitsApplied: Int = 0, val refutationsPassed: Int = 0,
    val tokens: TokenUsage = TokenUsage(), val stepCount: Long = 0L,
    val jobsPassed: Int = 0, val jobsFailed: Int = 0, val jobsCancelled: Int = 0, val jobDurationMs: Long = 0L,
)

@Serializable
data class UsageBucketPoint(
    val bucketStart: Long, val cardsCompleted: Int = 0, val cardsDomino: Int = 0, val cardsByKind: Map<String, Int> = emptyMap(),
    val jobsPassed: Int = 0, val jobsFailed: Int = 0, val stepCount: Long = 0L,
    val tokens: TokenUsage = TokenUsage(), val tokensByModel: Map<String, Long> = emptyMap(),
)

@Serializable
data class UsageModelBreakdown(val model: String, val cardsCompleted: Int = 0, val stepCount: Long = 0L, val tokens: TokenUsage = TokenUsage())

@Serializable
data class UsageUserBreakdown(val userId: Int, val username: String, val displayName: String, val cardsCompleted: Int = 0, val stepCount: Long = 0L, val totalTokens: Long = 0L, val jobsPassed: Int = 0)

@Serializable
data class UsageProjectBreakdown(val projectId: String, val projectTitle: String, val projectStatus: String, val cardsCompleted: Int = 0, val totalTokens: Long = 0L, val leanCodeLines: Int = 0)

@Serializable
data class UsageFilterUserOption(val id: Int, val username: String, val displayName: String)

@Serializable
data class UsageStatsResponse(
    val generatedAt: Long, val overview: PlatformOverviewStats, val window: UsageWindowMeta,
    val summary: UsageWindowSummary, val prevSummary: UsageWindowSummary, val topModels: List<String>,
    val buckets: List<UsageBucketPoint>, val byModel: List<UsageModelBreakdown>,
    val byUser: List<UsageUserBreakdown>, val byProject: List<UsageProjectBreakdown>,
    val availableUsers: List<UsageFilterUserOption>, val availableModels: List<String>,
)

@Serializable
data class AdminInboxCardItem(
    val projectId: String,
    val projectTitle: String,
    val cardCode: String,
    val title: String,
    val kind: CardKind,
    val status: CardStatus,
    val updatedAt: String,
)

@Serializable
data class AdminInboxDepRequestItem(
    val id: String,
    val projectId: String,
    val projectTitle: String,
    val dependsOnProjectId: String,
    val reason: String,
    val requestedByUsername: String? = null,
    val createdAt: String,
)

@Serializable
data class AdminInboxResponse(
    val totalPendingCount: Int = 0,
    val pendingCards: List<AdminInboxCardItem> = emptyList(),
    val dependencyRequests: List<AdminInboxDepRequestItem> = emptyList(),
)
