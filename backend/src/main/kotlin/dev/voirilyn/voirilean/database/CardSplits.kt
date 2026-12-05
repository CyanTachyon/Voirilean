package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class CardSplits : SqlDao<CardSplits.CardSplitTable>(CardSplitTable) {
    object CardSplitTable : IdTable<SplitId>("card_splits") {
        override val id = splitId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val parentCardId = cardId("parent_card_id").references(Cards.CardTable.id).index()
        val childCardIds = jsonb("child_card_ids", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val parentPrevDependsOn = jsonb("parent_prev_depends_on", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val status = enumerationByName<SplitStatus>("status", 24).default(SplitStatus.PENDING_TYPECHECK).index()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = CardSplitRecord(
        id = row[CardSplitTable.id].value,
        projectId = row[CardSplitTable.projectId],
        parentCardId = row[CardSplitTable.parentCardId],
        childCardIds = row[CardSplitTable.childCardIds],
        parentPrevDependsOn = row[CardSplitTable.parentPrevDependsOn],
        status = row[CardSplitTable.status],
        createdAt = row[CardSplitTable.createdAt],
    )

    suspend fun create(
        id: SplitId,
        projectId: ProjectId,
        parentCardId: CardId,
        childCardIds: List<String>,
        parentPrevDependsOn: List<String>,
        status: SplitStatus = SplitStatus.PENDING_TYPECHECK,
    ): CardSplitRecord = query {
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.parentCardId] = parentCardId
            it[table.childCardIds] = childCardIds
            it[table.parentPrevDependsOn] = parentPrevDependsOn
            it[table.status] = status
            it[table.createdAt] = now
        }
        selectAll().where { table.id eq id }.single().let(::deserialize)
    }

    suspend fun findById(id: SplitId): CardSplitRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listByProject(projectId: ProjectId): List<CardSplitRecord> = query {
        selectAll().where { table.projectId eq projectId }
            .orderBy(table.createdAt to SortOrder.DESC)
            .map(::deserialize)
    }

    suspend fun markApplied(id: SplitId): CardSplitRecord? = query {
        update({ table.id eq id }) {
            it[table.status] = SplitStatus.APPLIED
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun markFailed(id: SplitId): Boolean = query {
        update({ table.id eq id }) {
            it[table.status] = SplitStatus.FAILED
        } > 0
    }

    suspend fun markRolledBack(id: SplitId): Boolean = query {
        update({ table.id eq id }) {
            it[table.status] = SplitStatus.ROLLED_BACK
        } > 0
    }
}
