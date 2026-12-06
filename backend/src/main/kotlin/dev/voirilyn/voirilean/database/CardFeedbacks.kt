package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import kotlinx.datetime.Clock
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import java.util.UUID

class CardFeedbacks : SqlDao<CardFeedbacks.CardFeedbackTable>(CardFeedbackTable) {
    object CardFeedbackTable : IdTable<UUID>("card_feedbacks") {
        override val id = uuid("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val cardId = cardId("card_id").references(Cards.CardTable.id)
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
        projectId = row[CardFeedbackTable.projectId],
        cardId = row[CardFeedbackTable.cardId],
        byUserId = row[CardFeedbackTable.byUserId],
        kind = row[CardFeedbackTable.kind],
        reason = row[CardFeedbackTable.reason],
        message = row[CardFeedbackTable.message],
        resolvedByRollback = row[CardFeedbackTable.resolvedByRollback],
        createdAt = row[CardFeedbackTable.createdAt],
    )

    suspend fun create(
        projectId: ProjectId,
        cardId: CardId,
        byUserId: UserId?,
        kind: FeedbackKind,
        reason: String?,
        message: String,
    ): CardFeedbackRecord = query {
        val id = UUID.randomUUID()
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.cardId] = cardId
            it[table.byUserId] = byUserId
            it[table.kind] = kind
            it[table.reason] = reason
            it[table.message] = message
            it[table.resolvedByRollback] = false
            it[table.createdAt] = now
        }
        selectAll().where { table.id eq id }.single().let(::deserialize)
    }

    suspend fun listByCard(cardId: CardId, limit: Int = 50): List<CardFeedbackRecord> = query {
        selectAll().where { table.cardId eq cardId }
            .orderBy(table.createdAt to SortOrder.DESC)
            .limit(limit)
            .map(::deserialize)
    }

    suspend fun listByProject(projectId: ProjectId): List<CardFeedbackRecord> = query {
        selectAll().where { table.projectId eq projectId }
            .orderBy(table.createdAt to SortOrder.DESC)
            .map(::deserialize)
    }

    suspend fun listUnresolvedInvalidForCard(cardId: CardId): List<CardFeedbackRecord> = query {
        selectAll().where {
            (table.cardId eq cardId) and
                (table.kind eq FeedbackKind.INVALID_STATEMENT) and
                (table.resolvedByRollback eq false)
        }.orderBy(table.createdAt to SortOrder.DESC).map(::deserialize)
    }

    suspend fun countUnresolvedInvalidByProject(projectId: ProjectId, deduplicateByUser: Boolean): Map<CardId, Int> = query {
        val rows = select(table.cardId, table.byUserId)
            .where {
                (table.projectId eq projectId) and
                    (table.kind eq FeedbackKind.INVALID_STATEMENT) and
                    (table.resolvedByRollback eq false)
            }
            .toList()
        rows.groupBy { it[table.cardId] }.mapValues { (_, list) ->
            if (deduplicateByUser) list.mapNotNull { it[table.byUserId] }.distinct().size else list.size
        }
    }

    suspend fun countUnresolvedInvalidForCard(cardId: CardId, deduplicateByUser: Boolean): Int = query {
        val rows = select(table.byUserId)
            .where {
                (table.cardId eq cardId) and
                    (table.kind eq FeedbackKind.INVALID_STATEMENT) and
                    (table.resolvedByRollback eq false)
            }
            .toList()
        if (deduplicateByUser) rows.mapNotNull { it[table.byUserId] }.distinct().size else rows.size
    }

    suspend fun markResolvedForCard(cardId: CardId): Int = query {
        update({ (table.cardId eq cardId) and (table.resolvedByRollback eq false) }) {
            it[table.resolvedByRollback] = true
        }
    }
}
