package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.json.jsonb

class CardSplits : SqlDao<CardSplits.CardSplitTable>(CardSplitTable) {
    object CardSplitTable : IdTable<SplitId>("card_splits") {
        override val id = splitId("id").entityId()
        val parentCardId = cardId("parent_card_id").references(Cards.CardTable.id).index()
        val parentPrevDependsOn = jsonb("parent_prev_depends_on", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val status = enumerationByName<SplitStatus>("status", 24).default(SplitStatus.APPLIED)
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = CardSplitRecord(
        id = row[CardSplitTable.id].value,
        parentCardId = row[CardSplitTable.parentCardId],
        parentPrevDependsOn = row[CardSplitTable.parentPrevDependsOn],
        status = row[CardSplitTable.status],
    )

    suspend fun create(
        id: SplitId,
        parentCardId: CardId,
        parentPrevDependsOn: List<String>,
        status: SplitStatus = SplitStatus.APPLIED,
    ): CardSplitRecord = query {
        insert {
            it[table.id] = id
            it[table.parentCardId] = parentCardId
            it[table.parentPrevDependsOn] = parentPrevDependsOn
            it[table.status] = status
        }
        CardSplitRecord(
            id = id,
            parentCardId = parentCardId,
            parentPrevDependsOn = parentPrevDependsOn,
            status = status,
        )
    }

    suspend fun findById(id: SplitId): CardSplitRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listByProject(projectId: ProjectId): List<CardSplitRecord> = query {
        CardSplitTable
            .innerJoin(Cards.CardTable, { CardSplitTable.parentCardId }, { Cards.CardTable.id })
            .select(CardSplitTable.columns)
            .where { Cards.CardTable.projectId eq projectId }
            .map(::deserialize)
    }

    suspend fun listByParentCard(parentCardId: CardId): List<CardSplitRecord> = query {
        selectAll().where { table.parentCardId eq parentCardId }.map(::deserialize)
    }

    suspend fun markRolledBack(id: SplitId): Boolean = query {
        update({ table.id eq id }) {
            it[table.status] = SplitStatus.ROLLED_BACK
        } > 0
    }
}
