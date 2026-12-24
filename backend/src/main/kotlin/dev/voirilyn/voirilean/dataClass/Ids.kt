package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable
import java.util.UUID

private val PROJECT_ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{1,47}$")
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
    companion object { fun random() = SplitId(UUID.randomUUID().toString()) }
}

@JvmInline
@Serializable
value class SessionId(val value: String) {
    override fun toString(): String = value
    companion object { fun random() = SessionId(UUID.randomUUID().toString()) }
}

@JvmInline
@Serializable
value class JobId(val value: String) {
    override fun toString(): String = value
    companion object { fun random() = JobId(UUID.randomUUID().toString()) }
}

@JvmInline
@Serializable
value class WorkerNodeId(val value: String) {
    override fun toString(): String = value
    companion object { fun random() = WorkerNodeId(UUID.randomUUID().toString()) }
}

@JvmInline
@Serializable
value class DependencyRequestId(val value: String) {
    override fun toString(): String = value
    companion object { fun random() = DependencyRequestId(UUID.randomUUID().toString()) }
}

private inline fun <T> String.parseUuid(wrap: (String) -> T): T? =
    runCatching { wrap(UUID.fromString(this).toString()) }.getOrNull()

fun String.toUserIdOrNull(): UserId? = toIntOrNull()?.let(::UserId)
fun String.toProjectIdOrNull(): ProjectId? = if (PROJECT_ID_REGEX.matches(this)) ProjectId(this) else null
fun String.toSessionIdOrNull(): SessionId? = parseUuid(::SessionId)
fun String.toJobIdOrNull(): JobId? = parseUuid(::JobId)
fun String.toWorkerNodeIdOrNull(): WorkerNodeId? = parseUuid(::WorkerNodeId)
fun String.toDependencyRequestIdOrNull(): DependencyRequestId? = parseUuid(::DependencyRequestId)
