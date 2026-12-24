package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import kotlinx.datetime.Clock
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import java.util.UUID

class CardFeedbacks : SqlDao<CardFeedbacks.CardFeedbackTable>(CardFeedbackTable) {
    object CardFeedbackTable : IdTable<UUID>("card_feedbacks") {
        override val id = uuid("id").entityId()
        val cardId = cardId("card_id").references(Cards.CardTable.id)
        val sessionId = sessionId("session_id")
            .references(Sessions.SessionTable.id, onDelete = ReferenceOption.SET_NULL)
            .nullable()
        val byUserId = userId("by_user_id").references(Users.UserTable.id).nullable()
        val kind = enumerationByName<FeedbackKind>("kind", 32)
        val reason = varchar("reason", 64).nullable()
        val message = text("message")
        val resolvedByRollback = bool("resolved_by_rollback").default(false)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)

        init {
            index("ix_feedbacks_card_kind_resolved", false, cardId, kind, resolvedByRollback)
        }
    }

    private fun deserialize(row: ResultRow) = CardFeedbackRecord(
        id = row[CardFeedbackTable.id].value.toString(),
        cardId = row[CardFeedbackTable.cardId],
        sessionId = row[CardFeedbackTable.sessionId],
        byUserId = row[CardFeedbackTable.byUserId],
        kind = row[CardFeedbackTable.kind],
        reason = row[CardFeedbackTable.reason],
        message = row[CardFeedbackTable.message],
        resolvedByRollback = row[CardFeedbackTable.resolvedByRollback],
        createdAt = row[CardFeedbackTable.createdAt],
    )

    suspend fun create(
        cardId: CardId,
        byUserId: UserId?,
        kind: FeedbackKind,
        reason: String?,
        message: String,
        sessionId: SessionId? = null,
    ) = query {
        val id = UUID.randomUUID()
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.cardId] = cardId
            it[table.sessionId] = sessionId
            it[table.byUserId] = byUserId
            it[table.kind] = kind
            it[table.reason] = reason
            it[table.message] = message
            it[table.resolvedByRollback] = false
            it[table.createdAt] = now
        }
    }

    suspend fun listByCard(cardId: CardId, limit: Int = 50): List<CardFeedbackRecord> = query {
        selectAll().where { table.cardId eq cardId }
            .orderBy(table.createdAt to SortOrder.DESC)
            .limit(limit)
            .map(::deserialize)
    }

    suspend fun findLatestBySession(sessionId: SessionId): CardFeedbackRecord? = query {
        selectAll().where { table.sessionId eq sessionId }
            .orderBy(table.createdAt to SortOrder.DESC)
            .limit(1)
            .firstOrNull()
            ?.let(::deserialize)
    }

    suspend fun listUnresolvedInvalidForCard(cardId: CardId): List<CardFeedbackRecord> = query {
        selectAll().where {
            (table.cardId eq cardId) and
                (table.kind eq FeedbackKind.INVALID_STATEMENT) and
                (table.resolvedByRollback eq false)
        }.orderBy(table.createdAt to SortOrder.DESC).map(::deserialize)
    }

    suspend fun countUnresolvedInvalidByProject(projectId: ProjectId, deduplicateByUser: Boolean): Map<CardId, Int> = query {
        val countExpr = if (deduplicateByUser) table.byUserId.countDistinct() else table.id.count()
        table.innerJoin(Cards.CardTable, { table.cardId }, { Cards.CardTable.id })
            .select(table.cardId, countExpr)
            .where {
                (Cards.CardTable.projectId eq projectId) and
                    (table.kind eq FeedbackKind.INVALID_STATEMENT) and
                    (table.resolvedByRollback eq false)
            }
            .groupBy(table.cardId)
            .associate { row -> row[table.cardId] to row[countExpr].toInt() }
    }

    suspend fun countUnresolvedInvalidForCard(cardId: CardId, deduplicateByUser: Boolean): Int = query {
        val countExpr = if (deduplicateByUser) table.byUserId.countDistinct() else table.id.count()
        select(countExpr)
            .where {
                (table.cardId eq cardId) and
                    (table.kind eq FeedbackKind.INVALID_STATEMENT) and
                    (table.resolvedByRollback eq false)
            }
            .single()[countExpr]
            .toInt()
    }

    suspend fun markResolvedForCard(cardId: CardId): Int = query {
        update({ (table.cardId eq cardId) and (table.resolvedByRollback eq false) }) {
            it[table.resolvedByRollback] = true
        }
    }
}
