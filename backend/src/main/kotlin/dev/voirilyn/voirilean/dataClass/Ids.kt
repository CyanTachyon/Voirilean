package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable
import java.util.UUID

val PROJECT_ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{1,47}$")
val CARD_CODE_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")

@JvmInline
@Serializable
value class ProjectId(val value: String) : Comparable<ProjectId> {
    init {
        require(PROJECT_ID_REGEX.matches(value)) { "Invalid ProjectId: '$value' (must match ^[a-z0-9][a-z0-9_-]{1,47}$)" }
    }

    override fun compareTo(other: ProjectId): Int = value.compareTo(other.value)
    override fun toString(): String = value

    companion object {
        fun String.toProjectIdOrNull(): ProjectId? = if (PROJECT_ID_REGEX.matches(this)) ProjectId(this) else null
    }
}

@JvmInline
@Serializable
value class UserId(val value: Int) {
    override fun toString(): String = value.toString()

    companion object {
        fun String.toUserIdOrNull(): UserId? = toIntOrNull()?.let(::UserId)
    }
}

@JvmInline
@Serializable
value class CardId(val value: String) : Comparable<CardId> {
    fun projectSlugOrNull(): String? = value.substringBefore(':', "").takeIf { it.isNotEmpty() && value.contains(':') }
    fun cardCode(): String = value.substringAfter(':', value)

    override fun compareTo(other: CardId): Int = value.compareTo(other.value)
    override fun toString(): String = value

    companion object {
        fun of(projectId: ProjectId, code: String): CardId {
            require(CARD_CODE_REGEX.matches(code)) { "Invalid card code: '$code'" }
            return CardId("${projectId.value}:$code")
        }
    }
}

@JvmInline
@Serializable
value class SplitId(val value: String) {
    fun toUuid(): UUID = UUID.fromString(value)
    override fun toString(): String = value

    companion object {
        fun random(): SplitId = SplitId(UUID.randomUUID().toString())
        fun String.toSplitIdOrNull(): SplitId? = runCatching { UUID.fromString(this).toSplitId() }.getOrNull()
    }
}

@JvmInline
@Serializable
value class SessionId(val value: String) {
    fun toUuid(): UUID = UUID.fromString(value)
    override fun toString(): String = value

    companion object {
        fun random(): SessionId = SessionId(UUID.randomUUID().toString())
        fun String.toSessionIdOrNull(): SessionId? = runCatching { UUID.fromString(this).toSessionId() }.getOrNull()
    }
}

@JvmInline
@Serializable
value class DiagnosticId(val value: String) {
    fun toUuid(): UUID = UUID.fromString(value)
    override fun toString(): String = value

    companion object {
        fun random(): DiagnosticId = DiagnosticId(UUID.randomUUID().toString())
        fun String.toDiagnosticIdOrNull(): DiagnosticId? = runCatching { UUID.fromString(this).toDiagnosticId() }.getOrNull()
    }
}

@JvmInline
@Serializable
value class AcceptanceId(val value: String) {
    fun toUuid(): UUID = UUID.fromString(value)
    override fun toString(): String = value

    companion object {
        fun random(): AcceptanceId = AcceptanceId(UUID.randomUUID().toString())
        fun String.toAcceptanceIdOrNull(): AcceptanceId? = runCatching { UUID.fromString(this).toAcceptanceId() }.getOrNull()
    }
}

@JvmInline
@Serializable
value class WorkerNodeId(val value: String) {
    fun toUuid(): UUID = UUID.fromString(value)
    override fun toString(): String = value

    companion object {
        fun random(): WorkerNodeId = WorkerNodeId(UUID.randomUUID().toString())
        fun String.toWorkerNodeIdOrNull(): WorkerNodeId? = runCatching { UUID.fromString(this).toWorkerNodeId() }.getOrNull()
    }
}

@JvmInline
@Serializable
value class RevisionId(val value: String) {
    fun toUuid(): UUID = UUID.fromString(value)
    override fun toString(): String = value

    companion object {
        fun random(): RevisionId = RevisionId(UUID.randomUUID().toString())
        fun String.toRevisionIdOrNull(): RevisionId? = runCatching { UUID.fromString(this).toRevisionId() }.getOrNull()
    }
}

fun UUID.toSplitId(): SplitId = SplitId(toString())
fun UUID.toSessionId(): SessionId = SessionId(toString())
fun UUID.toDiagnosticId(): DiagnosticId = DiagnosticId(toString())
fun UUID.toAcceptanceId(): AcceptanceId = AcceptanceId(toString())
fun UUID.toWorkerNodeId(): WorkerNodeId = WorkerNodeId(toString())
fun UUID.toRevisionId(): RevisionId = RevisionId(toString())

fun String.toUserIdOrNull(): UserId? = toIntOrNull()?.let(::UserId)
fun String.toProjectIdOrNull(): ProjectId? = if (PROJECT_ID_REGEX.matches(this)) ProjectId(this) else null
fun String.toSplitIdOrNull(): SplitId? = runCatching { UUID.fromString(this).toSplitId() }.getOrNull()
fun String.toSessionIdOrNull(): SessionId? = runCatching { UUID.fromString(this).toSessionId() }.getOrNull()
fun String.toDiagnosticIdOrNull(): DiagnosticId? = runCatching { UUID.fromString(this).toDiagnosticId() }.getOrNull()
fun String.toAcceptanceIdOrNull(): AcceptanceId? = runCatching { UUID.fromString(this).toAcceptanceId() }.getOrNull()
fun String.toWorkerNodeIdOrNull(): WorkerNodeId? = runCatching { UUID.fromString(this).toWorkerNodeId() }.getOrNull()
fun String.toRevisionIdOrNull(): RevisionId? = runCatching { UUID.fromString(this).toRevisionId() }.getOrNull()
