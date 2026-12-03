package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.Slice
import dev.voirilyn.voirilean.database.utils.asSlice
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

class Cards : SqlDao<Cards.CardTable>(CardTable) {
    private val stringListSerializer = ListSerializer(String.serializer())

    object CardTable : IdTable<CardId>("cards") {
        override val id = cardId("id").entityId()
        val title = varchar("title", 256)
        val kind = enumerationByName<CardKind>("kind", 24).default(CardKind.PROOF)
        val groupCode = varchar("group_code", 32).default("G")
        val status = enumerationByName<CardStatus>("status", 24).default(CardStatus.READY).index()
        val priority = integer("priority").default(0)
        val campaignId = varchar("campaign_id", 64).nullable().index()
        val scope = text("scope").default("")
        val description = text("description").default("")
        val dependsOn = jsonb("depends_on", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val ownedPaths = jsonb("owned_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val deliverables = jsonb("deliverables", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val notesPaths = jsonb("notes_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val reviewSummary = text("review_summary").nullable()
        val resultRevisionId = revisionId("result_revision_id").nullable()
        val createdBy = userId("created_by").references(Users.UserTable.id).nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = CardRecord(
        id = row[CardTable.id].value,
        title = row[CardTable.title],
        kind = row[CardTable.kind],
        groupCode = row[CardTable.groupCode],
        status = row[CardTable.status],
        priority = row[CardTable.priority],
        campaignId = row[CardTable.campaignId],
        scope = row[CardTable.scope],
        description = row[CardTable.description],
        dependsOn = row[CardTable.dependsOn],
        ownedPaths = row[CardTable.ownedPaths],
        deliverables = row[CardTable.deliverables],
        notesPaths = row[CardTable.notesPaths],
        reviewSummary = row[CardTable.reviewSummary],
        resultRevisionId = row[CardTable.resultRevisionId],
        createdBy = row[CardTable.createdBy],
        createdAt = row[CardTable.createdAt],
        updatedAt = row[CardTable.updatedAt],
    )

    suspend fun create(
        req: AdminCreateCardRequest,
        initialStatus: CardStatus,
        createdBy: UserId?,
    ): CardRecord = query {
        val now = Clock.System.now()
        val deliverables = req.deliverables ?: req.ownedPaths.filterNot { it.startsWith("notes/") || it.startsWith("docs/tasks/") }
        insert {
            it[table.id] = CardId(req.id)
            it[table.title] = req.title
            it[table.kind] = req.kind
            it[table.groupCode] = req.groupCode
            it[table.status] = initialStatus
            it[table.priority] = req.priority
            it[table.campaignId] = req.campaignId
            it[table.scope] = req.scope
            it[table.description] = req.description
            it[table.dependsOn] = req.dependsOn
            it[table.ownedPaths] = req.ownedPaths
            it[table.deliverables] = deliverables
            it[table.notesPaths] = req.notesPaths
            it[table.createdBy] = createdBy
            it[table.createdAt] = now
            it[table.updatedAt] = now
        }
        selectAll().where { table.id eq CardId(req.id) }.single().let(::deserialize)
    }

    suspend fun findById(id: CardId): CardRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listAll(): List<CardRecord> = query {
        selectAll()
            .orderBy(table.priority to SortOrder.DESC, table.id to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listCards(
        statuses: Set<CardStatus>? = null,
        kind: CardKind? = null,
        groupCode: String? = null,
        campaignId: String? = null,
        search: String? = null,
        begin: Long,
        count: Int,
    ): Slice<CardRecord> = query {
        val query = selectAll()
        if (!statuses.isNullOrEmpty()) query.andWhere { table.status inList statuses.toList() }
        if (kind != null) query.andWhere { table.kind eq kind }
        if (!groupCode.isNullOrBlank()) query.andWhere { table.groupCode eq groupCode }
        if (!campaignId.isNullOrBlank()) query.andWhere { table.campaignId eq campaignId }
        if (!search.isNullOrBlank()) {
            val pattern = "%${search.trim().lowercase()}%"
            query.andWhere { (table.id.castTo<String>(VarCharColumnType(64)).lowerCase() like pattern) or (table.title.lowerCase() like pattern) }
        }
        query.orderBy(table.priority to SortOrder.DESC, table.id to SortOrder.ASC)
            .asSlice(begin, count)
            .map(::deserialize)
    }

    suspend fun updateCard(id: CardId, req: AdminUpdateCardRequest): CardRecord? = query {
        update({ table.id eq id }) {
            if (req.title != null) it[table.title] = req.title
            if (req.kind != null) it[table.kind] = req.kind
            if (req.groupCode != null) it[table.groupCode] = req.groupCode
            if (req.status != null) it[table.status] = req.status
            if (req.priority != null) it[table.priority] = req.priority
            if (req.campaignId != null) it[table.campaignId] = req.campaignId
            if (req.scope != null) it[table.scope] = req.scope
            if (req.description != null) it[table.description] = req.description
            if (req.dependsOn != null) it[table.dependsOn] = req.dependsOn
            if (req.ownedPaths != null) it[table.ownedPaths] = req.ownedPaths
            if (req.deliverables != null) it[table.deliverables] = req.deliverables
            if (req.notesPaths != null) it[table.notesPaths] = req.notesPaths
            it[table.updatedAt] = Clock.System.now()
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun updateStatus(
        id: CardId,
        status: CardStatus,
        reviewSummary: String? = null,
        resultRevisionId: RevisionId? = null,
    ): Boolean = query {
        update({ table.id eq id }) {
            it[table.status] = status
            if (reviewSummary != null) it[table.reviewSummary] = reviewSummary
            if (resultRevisionId != null) it[table.resultRevisionId] = resultRevisionId
            it[table.updatedAt] = Clock.System.now()
        } > 0
    }

    suspend fun refreshBlockedToReady(): Int = query {
        val all = selectAll().map(::deserialize)
        val completedIds = all.filter { it.status.isTerminalComplete() }.map { it.id.value }.toSet()
        var changed = 0
        for (card in all) {
            if (card.status == CardStatus.BLOCKED && card.dependsOn.all { it in completedIds }) {
                update({ table.id eq card.id }) {
                    it[table.status] = CardStatus.READY
                    it[table.updatedAt] = Clock.System.now()
                }
                changed++
            }
        }
        changed
    }
}
