package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class AcceptanceState {
    QUEUED,
    PREPARING,
    DISPATCHING,
    RUNNING,
    PUBLISHING,
    PASSED,
    FAILED,
    CONFLICT,
    RESOURCE_FAILED,
    CANCELLED,
    STALE;

    fun isTerminal(): Boolean =
        this == PASSED || this == FAILED || this == CONFLICT || this == RESOURCE_FAILED || this == CANCELLED || this == STALE
}

data class AcceptanceRecord(
    val id: AcceptanceId,
    val projectId: ProjectId,
    val sessionId: SessionId,
    val cardId: CardId,
    val userId: UserId,
    val state: AcceptanceState,
    val phase: JobPhase,
    val workerNodeId: WorkerNodeId?,
    val slotIndex: Int?,
    val baseRevisionId: RevisionId,
    val targetMainlineRevisionId: RevisionId,
    val candidateTreeHash: String,
    val manifestPath: String,
    val publishedRevisionId: RevisionId?,
    val reviewText: String,
    val changedFiles: List<String>,
    val conflictFiles: List<String>,
    val auditPassed: Boolean,
    val auditedDeclarations: Int,
    val rebaseAttempt: Int,
    val attempt: Int,
    val exitCode: Int?,
    val failureReason: String?,
    val logPath: String,
    val logExcerpt: String,
    val durationMs: Long?,
    val prepareMs: Long? = null,
    val buildMs: Long? = null,
    val auditMs: Long? = null,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
)

@Serializable
data class FinishRequest(
    val review: String,
)

@Serializable
data class FinishResponse(
    val acceptanceId: AcceptanceId,
    val projectId: ProjectId,
    val sessionId: SessionId,
    val state: AcceptanceState,
    val baseRevisionId: RevisionId,
    val targetMainlineRevisionId: RevisionId,
    val candidateTreeHash: String,
    val changedFiles: List<String>,
    val queuePosition: Int,
    val warning: String? = null,
    val createdAt: Instant,
)

@Serializable
data class MergeConflictDetail(
    val conflictFiles: List<String>,
)

@Serializable
data class AcceptanceView(
    val id: AcceptanceId,
    val projectId: ProjectId,
    val state: AcceptanceState,
    val phase: JobPhase,
    val workerNodeId: WorkerNodeId?,
    val workerNodeName: String?,
    val slotIndex: Int?,
    val baseRevisionId: RevisionId,
    val targetMainlineRevisionId: RevisionId,
    val candidateTreeHash: String,
    val publishedRevisionId: RevisionId?,
    val changedFiles: List<String>,
    val conflictFiles: List<String>,
    val auditPassed: Boolean,
    val auditedDeclarations: Int,
    val rebaseAttempt: Int,
    val attempt: Int,
    val exitCode: Int?,
    val failureReason: String?,
    val durationMs: Long?,
    val logExcerpt: String,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
)
