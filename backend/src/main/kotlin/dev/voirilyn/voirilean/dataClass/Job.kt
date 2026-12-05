package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class JobKind {
    LEAN,
    CHECK,
    ACCEPTANCE,
    SPLIT_TYPECHECK,
    TERMINAL_TYPECHECK;

    fun isFormalAcceptance(): Boolean = this == ACCEPTANCE
    fun isTypecheck(): Boolean = this == SPLIT_TYPECHECK || this == TERMINAL_TYPECHECK
    fun defaultPriority(): Int = when (this) {
        ACCEPTANCE -> 100
        SPLIT_TYPECHECK, TERMINAL_TYPECHECK -> 50
        CHECK, LEAN -> 10
    }
}

@Serializable
enum class JobState {
    QUEUED,
    DISPATCHING,
    RUNNING,
    PASSED,
    FAILED,
    RESOURCE_FAILED,
    CANCELLED;

    fun isActive(): Boolean = this == QUEUED || this == DISPATCHING || this == RUNNING
    fun isTerminal(): Boolean =
        this == PASSED || this == FAILED || this == RESOURCE_FAILED || this == CANCELLED
}

@Serializable
enum class JobPhase {
    QUEUED,
    SYNCING,
    SEEDING,
    SOURCE_CHECK,
    COMPILING,
    FULL_BUILD,
    AXIOM_AUDIT,
    FINISHED;
}

data class JobSummary(
    val id: JobId,
    val projectId: ProjectId,
    val sessionId: SessionId,
    val cardId: CardId,
    val userId: UserId,
    val splitId: SplitId?,
    val kind: JobKind,
    val priority: Int,
    val state: JobState,
    val phase: JobPhase,
    val workerNodeId: WorkerNodeId?,
    val slotIndex: Int?,
    val targetPaths: List<String>,
    val targetMainlineRevisionId: RevisionId?,
    val publishedRevisionId: RevisionId?,
    val changedFiles: List<String>,
    val auditPassed: Boolean,
    val auditedDeclarations: Int,
    val buildSeedUsed: Boolean,
    val attempt: Int,
    val rebaseAttempt: Int,
    val exitCode: Int?,
    val failureReason: String?,
    val logExcerpt: String,
    val durationMs: Long?,
    val prepareMs: Long?,
    val buildMs: Long?,
    val auditMs: Long?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
) {
    val logPath: String get() = "jobs/${id.value}.log"
}

data class JobRecord(
    val id: JobId,
    val projectId: ProjectId,
    val sessionId: SessionId,
    val cardId: CardId,
    val userId: UserId,
    val splitId: SplitId?,
    val kind: JobKind,
    val priority: Int,
    val state: JobState,
    val phase: JobPhase,
    val workerNodeId: WorkerNodeId?,
    val slotIndex: Int?,
    val targetPaths: List<String>,
    val targetMainlineRevisionId: RevisionId?,
    val publishedRevisionId: RevisionId?,
    val manifestFiles: Map<String, FileEntry>,
    val payloadJson: String?,
    val changedFiles: List<String>,
    val reviewText: String?,
    val auditPassed: Boolean,
    val auditedDeclarations: Int,
    val buildSeedUsed: Boolean,
    val attempt: Int,
    val rebaseAttempt: Int,
    val exitCode: Int?,
    val failureReason: String?,
    val logExcerpt: String,
    val durationMs: Long?,
    val prepareMs: Long?,
    val buildMs: Long?,
    val auditMs: Long?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
) {
    val logPath: String get() = "jobs/${id.value}.log"
}

@Serializable
data class CheckRequest(
    val kind: String? = null,
    val path: String? = null,
)

@Serializable
data class CheckResponse(
    val jobId: JobId? = null,
    val projectId: ProjectId,
    val sessionId: SessionId,
    val kind: String,
    val targetPath: String? = null,
    val state: JobState,
    val queuePosition: Int,
    val warning: String? = null,
    val logExcerpt: String? = null,
    val createdAt: Instant,
)

@Serializable
data class FinishRequest(
    val review: String,
)

@Serializable
data class FinishResponse(
    val jobId: JobId,
    val projectId: ProjectId,
    val sessionId: SessionId,
    val state: JobState,
    val baseRevisionId: RevisionId,
    val targetMainlineRevisionId: RevisionId,
    val changedFiles: List<String>,
    val queuePosition: Int,
    val warning: String? = null,
    val createdAt: Instant,
)

@Serializable
data class JobView(
    val id: JobId,
    val projectId: ProjectId,
    val splitId: SplitId? = null,
    val kind: JobKind,
    val targetPaths: List<String> = emptyList(),
    val state: JobState,
    val phase: JobPhase,
    val workerNodeId: WorkerNodeId? = null,
    val workerNodeName: String? = null,
    val slotIndex: Int? = null,
    val baseRevisionId: RevisionId? = null,
    val targetMainlineRevisionId: RevisionId? = null,
    val publishedRevisionId: RevisionId? = null,
    val changedFiles: List<String> = emptyList(),
    val auditPassed: Boolean = false,
    val auditedDeclarations: Int = 0,
    val buildSeedUsed: Boolean = false,
    val attempt: Int = 1,
    val rebaseAttempt: Int = 0,
    val exitCode: Int? = null,
    val failureReason: String? = null,
    val durationMs: Long? = null,
    val prepareMs: Long? = null,
    val buildMs: Long? = null,
    val auditMs: Long? = null,
    val logExcerpt: String = "",
    val createdAt: Instant,
    val startedAt: Instant? = null,
    val finishedAt: Instant? = null,
)

@Serializable
data class JobLogSlice(
    val jobId: String,
    val state: String,
    val phase: JobPhase? = null,
    val offset: Long,
    val nextOffset: Long,
    val totalBytes: Long = 0L,
    val eof: Boolean,
    val content: String,
)

data class JobWindowStatsRow(
    val total: Int,
    val passed: Int,
    val waitCount: Int,
    val waitMeanSec: Double?,
    val waitP90Sec: Double?,
    val runCount: Int,
    val runMeanSec: Double?,
    val runP90Sec: Double?,
    val prepareMeanSec: Double?,
    val buildMeanSec: Double?,
    val auditMeanSec: Double?,
)

data class NodeJobThroughputRow(
    val workerNodeId: WorkerNodeId?,
    val total: Int,
    val passed: Int,
    val avgDurationSec: Double?,
    val p90DurationSec: Double?,
)
