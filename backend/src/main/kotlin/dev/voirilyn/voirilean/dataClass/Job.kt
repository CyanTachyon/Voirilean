package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class JobKind {
    LEAN,
    CHECK,
    ACCEPTANCE,
    REBUILD,
    SPLIT_TYPECHECK,
    TERMINAL_TYPECHECK;

    fun isFormalAcceptance(): Boolean = this == ACCEPTANCE
    fun isRebuild(): Boolean = this == REBUILD
    fun canPublishArtifacts(): Boolean = this == ACCEPTANCE || this == REBUILD
    fun isTypecheck(): Boolean = this == SPLIT_TYPECHECK || this == TERMINAL_TYPECHECK
    fun requiresTrustedWorker(): Boolean = this == ACCEPTANCE || this == REBUILD || isTypecheck()
    fun defaultPriority(): Int = when (this) {
        ACCEPTANCE -> 100
        REBUILD -> 60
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

    fun isTerminal(): Boolean =
        this == PASSED || this == FAILED || this == RESOURCE_FAILED || this == CANCELLED

    fun toPanelState(kind: JobKind): String = when (this) {
        PASSED -> if (kind.isFormalAcceptance()) "integrated" else "passed"
        else -> name.lowercase()
    }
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
    val sessionId: SessionId?,
    val cardId: CardId?,
    val userId: UserId?,
    val kind: JobKind,
    val state: JobState,
    val phase: JobPhase,
    val workerNodeId: WorkerNodeId?,
    val slotIndex: Int?,
    val targetPaths: List<String>,
    val targetMainlineRevisionSeq: Long?,
    val publishedRevisionSeq: Long?,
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
)

data class JobRecord(
    val id: JobId,
    val projectId: ProjectId,
    val sessionId: SessionId?,
    val cardId: CardId?,
    val userId: UserId?,
    val kind: JobKind,
    val state: JobState,
    val workerNodeId: WorkerNodeId?,
    val targetPaths: List<String>,
    val targetMainlineRevisionSeq: Long?,
    val manifestFiles: Map<String, FileEntry>,
    val payloadJson: String?,
    val reviewText: String?,
    val attempt: Int,
    val rebaseAttempt: Int,
)

@Serializable
data class CheckRequest(
    val kind: String? = null,
    val path: String? = null,
    val stubFiles: Map<String, String> = emptyMap(),
)

@Serializable
data class CheckResponse(
    val jobId: JobId? = null,
    val projectId: ProjectId,
    val sessionId: SessionId,
    val kind: String,
    val targetPath: String? = null,
    val state: JobState,
    val warning: String? = null,
    val logExcerpt: String? = null,
    val createdAt: Instant,
)

@Serializable
data class FinishRequest(
    val review: String,
    val stubFiles: Map<String, String> = emptyMap(),
)

@Serializable
data class FinishResponse(
    val jobId: JobId,
    val projectId: ProjectId,
    val sessionId: SessionId,
    val state: JobState,
    val targetMainlineRevisionSeq: Long,
    val changedFiles: List<String>,
    val warning: String? = null,
    val createdAt: Instant,
)

@Serializable
data class JobView(
    val id: JobId,
    val projectId: ProjectId,
    val kind: JobKind,
    val targetPaths: List<String> = emptyList(),
    val state: JobState,
    val phase: JobPhase,
    val workerNodeId: WorkerNodeId? = null,
    val workerNodeName: String? = null,
    val slotIndex: Int? = null,
    val targetMainlineRevisionSeq: Long? = null,
    val publishedRevisionSeq: Long? = null,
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
    val eof: Boolean,
    val content: String,
)

@Serializable
data class CancelJobResponse(
    val jobId: JobId,
    val projectId: ProjectId,
    val sessionId: SessionId? = null,
    val kind: JobKind,
    val state: JobState,
    val sessionState: SessionState? = null,
    val workerNotified: Boolean,
    val reason: String,
)

@Serializable
data class PendingRebuildPayload(
    val clean: Boolean = false,
)

@Serializable
data class RebuildProjectResponse(
    val jobId: JobId,
    val projectId: ProjectId,
    val moduleRoot: String,
    val targetLeanRevisionSeq: Long,
    val clean: Boolean = false,
    val state: JobState,
    val warning: String? = null,
    val createdAt: Instant,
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

@Serializable
data class JobStepRecord(
    val key: String,
    val label: String,
    val status: String, // "pending" | "running" | "passed" | "failed" | "skipped" | "cancelled"
    val detail: String? = null,
    val progressCurrent: Long? = null,
    val progressTotal: Long? = null,
    val progressUnit: String? = null, // "blobs" | "modules" | "batches" | "files"
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val durationMs: Long? = null,
)

@Serializable
data class JobAttemptRecord(
    val attempt: Int,
    val rebaseAttempt: Int = 0,
    val state: String, // "queued" | "dispatching" | "running" | "passed" | "integrated" | "failed" | "resource_failed" | "cancelled" | "requeued"
    val phase: String,
    val workerNodeId: String? = null,
    val workerNodeName: String? = null,
    val slotIndex: Int? = null,
    val buildSeedUsed: Boolean = false,
    val exitCode: Int? = null,
    val failureReason: String? = null,
    val logStartOffset: Long = 0L,
    val logEndOffset: Long? = null,
    val createdAt: Long,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val durationMs: Long? = null,
    val prepareMs: Long? = null,
    val buildMs: Long? = null,
    val auditMs: Long? = null,
    val steps: List<JobStepRecord> = emptyList(),
)
