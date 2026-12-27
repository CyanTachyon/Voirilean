package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.json.jsonb

class CardSplits : SqlDao<CardSplits.CardSplitTable>(CardSplitTable) {
    object CardSplitTable : IdTable<SplitId>("card_splits") {
        override val id = splitId("id").entityId()
        val parentCardId = cardId("parent_card_id").references(Cards.CardTable.id).index()
        val sessionId = sessionId("session_id").references(Sessions.SessionTable.id).nullable()
        val status = enumerationByName<SplitStatus>("status", 24).default(SplitStatus.APPLIED)
        val reductionFilesJson = jsonb(
            "reduction_files_json",
            dataJson,
            MapSerializer(String.serializer(), FileEntry.serializer()),
        ).nullable()
        val dominoAttempted = bool("domino_attempted").default(false)
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = CardSplitRecord(
        id = row[CardSplitTable.id].value,
        parentCardId = row[CardSplitTable.parentCardId],
        sessionId = row[CardSplitTable.sessionId],
        status = row[CardSplitTable.status],
        reductionFiles = row[CardSplitTable.reductionFilesJson],
        dominoAttempted = row[CardSplitTable.dominoAttempted],
    )

    suspend fun create(
        id: SplitId,
        parentCardId: CardId,
        sessionId: SessionId? = null,
        status: SplitStatus = SplitStatus.APPLIED,
        reductionFiles: Map<String, FileEntry>? = null,
        dominoAttempted: Boolean = false,
    ) = query {
        insert {
            it[table.id] = id
            it[table.parentCardId] = parentCardId
            it[table.sessionId] = sessionId
            it[table.status] = status
            it[table.reductionFilesJson] = reductionFiles
            it[table.dominoAttempted] = dominoAttempted
        }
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

    suspend fun listPendingDominoByProject(projectId: ProjectId): List<CardSplitRecord> = query {
        CardSplitTable
            .innerJoin(Cards.CardTable, { CardSplitTable.parentCardId }, { Cards.CardTable.id })
            .select(CardSplitTable.columns)
            .where {
                (Cards.CardTable.projectId eq projectId) and
                    (CardSplitTable.status eq SplitStatus.APPLIED) and
                    (CardSplitTable.dominoAttempted eq false) and
                    CardSplitTable.reductionFilesJson.isNotNull()
            }
            .map(::deserialize)
    }

    suspend fun findLatestDominoDraft(parentCardId: CardId): CardSplitRecord? = query {
        selectAll().where {
            (table.parentCardId eq parentCardId) and
                (table.status eq SplitStatus.APPLIED) and
                (table.dominoAttempted eq true) and
                table.reductionFilesJson.isNotNull()
        }.map(::deserialize).lastOrNull()
    }

    suspend fun listByParentCard(parentCardId: CardId): List<CardSplitRecord> = query {
        selectAll().where { table.parentCardId eq parentCardId }.map(::deserialize)
    }

    suspend fun markRolledBack(id: SplitId): Boolean = query {
        update({ table.id eq id }) {
            it[table.status] = SplitStatus.ROLLED_BACK
        } > 0
    }

    suspend fun markDominoAttempted(id: SplitId): Boolean = query {
        update({ (table.id eq id) and (table.dominoAttempted eq false) }) {
            it[table.dominoAttempted] = true
        } > 0
    }

    suspend fun listAllReferencedBlobs(): Set<String> = query {
        buildSet {
            select(table.reductionFilesJson)
                .where { (table.status eq SplitStatus.APPLIED) and table.reductionFilesJson.isNotNull() }
                .forEach { row ->
                    row[table.reductionFilesJson]?.values?.forEach { add(it.sha256) }
                }
        }
    }
}
