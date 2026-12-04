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
    object CardFeedbackTable : IdTable<String>("card_feedbacks") {
        override val id = varchar("id", 64).entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val cardId = cardId("card_id").references(Cards.CardTable.id).index()
        val fromSessionId = sessionId("from_session_id").nullable()
        val byUserId = userId("by_user_id").references(Users.UserTable.id).nullable()
        val splitId = splitId("split_id").nullable()
        val kind = enumerationByName<FeedbackKind>("kind", 32).index()
        val reason = varchar("reason", 64).nullable()
        val message = text("message")
        val resolvedByRollback = bool("resolved_by_rollback").default(false)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = CardFeedbackRecord(
        id = row[CardFeedbackTable.id].value,
        projectId = row[CardFeedbackTable.projectId],
        cardId = row[CardFeedbackTable.cardId],
        fromSessionId = row[CardFeedbackTable.fromSessionId],
        byUserId = row[CardFeedbackTable.byUserId],
        splitId = row[CardFeedbackTable.splitId],
        kind = row[CardFeedbackTable.kind],
        reason = row[CardFeedbackTable.reason],
        message = row[CardFeedbackTable.message],
        resolvedByRollback = row[CardFeedbackTable.resolvedByRollback],
        createdAt = row[CardFeedbackTable.createdAt],
    )

    suspend fun create(
        projectId: ProjectId,
        cardId: CardId,
        fromSessionId: SessionId?,
        byUserId: UserId?,
        splitId: SplitId?,
        kind: FeedbackKind,
        reason: String?,
        message: String,
    ): CardFeedbackRecord = query {
        val id = UUID.randomUUID().toString()
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.cardId] = cardId
            it[table.fromSessionId] = fromSessionId
            it[table.byUserId] = byUserId
            it[table.splitId] = splitId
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

    suspend fun markResolvedForCard(cardId: CardId): Int = query {
        update({ (table.cardId eq cardId) and (table.resolvedByRollback eq false) }) {
            it[table.resolvedByRollback] = true
        }
    }
}
