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
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class Campaigns : SqlDao<Campaigns.CampaignTable>(CampaignTable) {
    object CampaignTable : IdTable<String>("campaigns") {
        override val id = varchar("id", 64).entityId()
        val title = varchar("title", 256)
        val goal = text("goal")
        val documentPath = varchar("document_path", 512).nullable()
        val rootCardIds = jsonb("root_card_ids", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val gates = jsonb("gates", dataJson, ListSerializer(CampaignGate.serializer())).default(emptyList())
        val isCurrent = bool("is_current").default(false)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = CampaignRecord(
        id = row[CampaignTable.id].value,
        title = row[CampaignTable.title],
        goal = row[CampaignTable.goal],
        documentPath = row[CampaignTable.documentPath],
        rootCardIds = row[CampaignTable.rootCardIds],
        gates = row[CampaignTable.gates],
        isCurrent = row[CampaignTable.isCurrent],
        createdAt = row[CampaignTable.createdAt],
        updatedAt = row[CampaignTable.updatedAt],
    )

    suspend fun upsert(req: AdminCampaignRequest): CampaignRecord = query {
        val now = Clock.System.now()
        if (req.isCurrent) {
            update({ table.isCurrent eq true }) { it[table.isCurrent] = false }
        }
        val exists = selectAll().where { table.id eq req.id }.singleOrNull() != null
        if (!exists) {
            insert {
                it[table.id] = req.id
                it[table.title] = req.title
                it[table.goal] = req.goal
                it[table.documentPath] = req.documentPath
                it[table.rootCardIds] = req.rootCardIds
                it[table.gates] = req.gates
                it[table.isCurrent] = req.isCurrent
                it[table.createdAt] = now
                it[table.updatedAt] = now
            }
        } else {
            update({ table.id eq req.id }) {
                it[table.title] = req.title
                it[table.goal] = req.goal
                it[table.documentPath] = req.documentPath
                it[table.rootCardIds] = req.rootCardIds
                it[table.gates] = req.gates
                it[table.isCurrent] = req.isCurrent
                it[table.updatedAt] = now
            }
        }
        selectAll().where { table.id eq req.id }.single().let(::deserialize)
    }

    suspend fun findCurrent(): CampaignRecord? = query {
        selectAll().where { table.isCurrent eq true }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findById(id: String): CampaignRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listAll(): List<CampaignRecord> = query {
        selectAll()
            .orderBy(table.isCurrent to SortOrder.DESC, table.updatedAt to SortOrder.DESC)
            .map(::deserialize)
    }

    suspend fun deleteById(id: String): Boolean = query {
        deleteWhere { table.id eq id } > 0
    }
}
