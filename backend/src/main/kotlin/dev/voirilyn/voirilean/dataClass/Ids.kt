package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable
import java.util.UUID

val PROJECT_ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{1,47}$")
val CARD_CODE_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
val MODULE_ROOT_REGEX = Regex("^[A-Z][A-Za-z0-9_]{1,47}$")
val NODE_NAME_REGEX = Regex("^[A-Za-z0-9_.-]{1,64}$")

@JvmInline
@Serializable
value class ProjectId(val value: String) : Comparable<ProjectId> {
    init {
        require(PROJECT_ID_REGEX.matches(value)) { "Invalid ProjectId: '$value' (must match ^[a-z0-9][a-z0-9_-]{1,47}$)" }
    }

    override fun compareTo(other: ProjectId): Int = value.compareTo(other.value)
    override fun toString(): String = value
}

@JvmInline
@Serializable
value class UserId(val value: Int) {
    override fun toString(): String = value.toString()
}

@JvmInline
@Serializable
value class CardId(val value: String) : Comparable<CardId> {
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
    override fun toString(): String = value

    companion object {
        fun random(): SplitId = SplitId(UUID.randomUUID().toString())
    }
}

@JvmInline
@Serializable
value class SessionId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun random(): SessionId = SessionId(UUID.randomUUID().toString())
    }
}

@JvmInline
@Serializable
value class JobId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun random(): JobId = JobId(UUID.randomUUID().toString())
    }
}

@JvmInline
@Serializable
value class WorkerNodeId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun random(): WorkerNodeId = WorkerNodeId(UUID.randomUUID().toString())
    }
}

@JvmInline
@Serializable
value class DependencyRequestId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun random(): DependencyRequestId = DependencyRequestId(UUID.randomUUID().toString())
    }
}

fun UUID.toSessionId(): SessionId = SessionId(toString())
fun UUID.toJobId(): JobId = JobId(toString())
fun UUID.toWorkerNodeId(): WorkerNodeId = WorkerNodeId(toString())
fun UUID.toDependencyRequestId(): DependencyRequestId = DependencyRequestId(toString())

fun String.toUserIdOrNull(): UserId? = toIntOrNull()?.let(::UserId)
fun String.toProjectIdOrNull(): ProjectId? = if (PROJECT_ID_REGEX.matches(this)) ProjectId(this) else null
fun String.toSessionIdOrNull(): SessionId? = runCatching { UUID.fromString(this).toSessionId() }.getOrNull()
fun String.toJobIdOrNull(): JobId? = runCatching { UUID.fromString(this).toJobId() }.getOrNull()
fun String.toWorkerNodeIdOrNull(): WorkerNodeId? = runCatching { UUID.fromString(this).toWorkerNodeId() }.getOrNull()
fun String.toDependencyRequestIdOrNull(): DependencyRequestId? = runCatching { UUID.fromString(this).toDependencyRequestId() }.getOrNull()
