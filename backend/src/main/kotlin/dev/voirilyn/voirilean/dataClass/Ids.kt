@file:Suppress("unused")

package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable
import java.util.UUID

@JvmInline
@Serializable
value class UserId(val value: Int) : Comparable<UserId> {
    override fun compareTo(other: UserId): Int = value.compareTo(other.value)
    override fun toString(): String = value.toString()

    companion object {
        fun String.toUserIdOrNull() = toIntOrNull()?.let(::UserId)
    }
}

@JvmInline
@Serializable
value class CardId(val value: String) : Comparable<CardId> {
    override fun compareTo(other: CardId): Int = value.compareTo(other.value)
    override fun toString(): String = value
}

@JvmInline
@Serializable
value class SessionId(val value: String) : Comparable<SessionId> {
    override fun compareTo(other: SessionId): Int = value.compareTo(other.value)
    override fun toString(): String = value
    fun toUuid(): UUID = UUID.fromString(value)

    companion object {
        fun random() = SessionId(UUID.randomUUID().toString())
        fun String.toSessionIdOrNull() = runCatching { UUID.fromString(this).toString() }.getOrNull()?.let(::SessionId)
    }
}

@JvmInline
@Serializable
value class DiagnosticId(val value: String) : Comparable<DiagnosticId> {
    override fun compareTo(other: DiagnosticId): Int = value.compareTo(other.value)
    override fun toString(): String = value
    fun toUuid(): UUID = UUID.fromString(value)

    companion object {
        fun random() = DiagnosticId(UUID.randomUUID().toString())
        fun String.toDiagnosticIdOrNull() = runCatching { UUID.fromString(this).toString() }.getOrNull()?.let(::DiagnosticId)
    }
}

@JvmInline
@Serializable
value class AcceptanceId(val value: String) : Comparable<AcceptanceId> {
    override fun compareTo(other: AcceptanceId): Int = value.compareTo(other.value)
    override fun toString(): String = value
    fun toUuid(): UUID = UUID.fromString(value)

    companion object {
        fun random() = AcceptanceId(UUID.randomUUID().toString())
        fun String.toAcceptanceIdOrNull() = runCatching { UUID.fromString(this).toString() }.getOrNull()?.let(::AcceptanceId)
    }
}

@JvmInline
@Serializable
value class WorkerNodeId(val value: String) : Comparable<WorkerNodeId> {
    override fun compareTo(other: WorkerNodeId): Int = value.compareTo(other.value)
    override fun toString(): String = value
    fun toUuid(): UUID = UUID.fromString(value)

    companion object {
        fun random() = WorkerNodeId(UUID.randomUUID().toString())
        fun String.toWorkerNodeIdOrNull() = runCatching { UUID.fromString(this).toString() }.getOrNull()?.let(::WorkerNodeId)
    }
}

@JvmInline
@Serializable
value class RevisionId(val value: String) : Comparable<RevisionId> {
    override fun compareTo(other: RevisionId): Int = value.compareTo(other.value)
    override fun toString(): String = value
    fun toUuid(): UUID = UUID.fromString(value)

    companion object {
        fun random() = RevisionId(UUID.randomUUID().toString())
        fun String.toRevisionIdOrNull() = runCatching { UUID.fromString(this).toString() }.getOrNull()?.let(::RevisionId)
    }
}
