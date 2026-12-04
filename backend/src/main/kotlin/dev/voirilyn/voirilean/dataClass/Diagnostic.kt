package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class DiagnosticKind {
    LEAN,
    CHECK,
    SOURCE,
    SPLIT_TYPECHECK;
}

@Serializable
enum class DiagnosticState {
    QUEUED,
    DISPATCHING,
    RUNNING,
    PASSED,
    FAILED,
    RESOURCE_FAILED,
    CANCELLED,
    STALE;

    fun isTerminal(): Boolean =
        this == PASSED || this == FAILED || this == RESOURCE_FAILED || this == CANCELLED || this == STALE
}

@Serializable
enum class JobPhase {
    QUEUED,
    MERGING,
    SYNCING,
    SEEDING,
    SOURCE_CHECK,
    COMPILING,
    FULL_BUILD,
    AXIOM_AUDIT,
    AUDITING,
    PUBLISHING,
    FINALIZING,
    FINISHED;
}

data class DiagnosticRecord(
    val id: DiagnosticId,
    val projectId: ProjectId,
    val sessionId: SessionId,
    val cardId: CardId,
    val userId: UserId,
    val splitId: SplitId?,
    val kind: DiagnosticKind,
    val targetPath: String?,
    val state: DiagnosticState,
    val phase: JobPhase,
    val workerNodeId: WorkerNodeId?,
    val slotIndex: Int?,
    val sourceTreeHash: String,
    val manifestPath: String,
    val attempt: Int,
    val exitCode: Int?,
    val failureReason: String?,
    val logPath: String,
    val logExcerpt: String,
    val buildSeedUsed: Boolean,
    val durationMs: Long?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
)

@Serializable
data class CheckRequest(
    val kind: DiagnosticKind? = null,
    val path: String? = null,
    val splitId: SplitId? = null,
)

@Serializable
data class CheckResponse(
    val diagnosticId: DiagnosticId,
    val projectId: ProjectId,
    val sessionId: SessionId,
    val kind: DiagnosticKind,
    val targetPath: String?,
    val state: DiagnosticState,
    val sourceTreeHash: String,
    val queuePosition: Int,
    val warning: String? = null,
    val createdAt: Instant,
)

@Serializable
data class DiagnosticView(
    val id: DiagnosticId,
    val projectId: ProjectId,
    val splitId: SplitId? = null,
    val kind: DiagnosticKind,
    val targetPath: String?,
    val state: DiagnosticState,
    val phase: JobPhase,
    val workerNodeId: WorkerNodeId?,
    val workerNodeName: String?,
    val slotIndex: Int?,
    val sourceTreeHash: String,
    val attempt: Int,
    val exitCode: Int?,
    val failureReason: String?,
    val buildSeedUsed: Boolean,
    val durationMs: Long?,
    val logExcerpt: String,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
)

@Serializable
data class JobLogSlice(
    val jobId: String,
    val state: String,
    val offset: Long,
    val nextOffset: Long,
    val eof: Boolean,
    val content: String,
)
