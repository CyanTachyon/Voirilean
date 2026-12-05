package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class Revisions : SqlDao<Revisions.RevisionTable>(RevisionTable) {
    object RevisionTable : IdTable<RevisionId>("revisions") {
        override val id = revisionId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val seq = long("seq").autoIncrement().uniqueIndex()
        val parentId = revisionId("parent_id").nullable()
        val cardId = cardId("card_id").references(Cards.CardTable.id).nullable()
        val sessionId = sessionId("session_id").references(Sessions.SessionTable.id).nullable()
        val acceptanceId = acceptanceId("acceptance_id").references(Acceptances.AcceptanceTable.id).nullable()
        val authorUserId = userId("author_user_id").references(Users.UserTable.id).nullable()
        val leanChanged = bool("lean_changed").default(true)
        val manifestJson = jsonb("manifest_json", dataJson, MapSerializer(String.serializer(), FileEntry.serializer())).default(emptyMap())
        val changedPaths = jsonb("changed_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val summary = text("summary").default("")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = RevisionRecord(
        id = row[RevisionTable.id].value,
        projectId = row[RevisionTable.projectId],
        seq = row[RevisionTable.seq],
        parentId = row[RevisionTable.parentId],
        cardId = row[RevisionTable.cardId],
        sessionId = row[RevisionTable.sessionId],
        acceptanceId = row[RevisionTable.acceptanceId],
        authorUserId = row[RevisionTable.authorUserId],
        leanChanged = row[RevisionTable.leanChanged],
        files = row[RevisionTable.manifestJson],
        changedPaths = row[RevisionTable.changedPaths],
        summary = row[RevisionTable.summary],
        createdAt = row[RevisionTable.createdAt],
    )

    suspend fun insertRevision(
        id: RevisionId,
        projectId: ProjectId,
        parentId: RevisionId?,
        cardId: CardId?,
        sessionId: SessionId?,
        acceptanceId: AcceptanceId?,
        authorUserId: UserId?,
        leanChanged: Boolean,
        files: Map<String, FileEntry>,
        changedPaths: List<String>,
        summary: String,
    ): RevisionRecord = query {
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.parentId] = parentId
            it[table.cardId] = cardId
            it[table.sessionId] = sessionId
            it[table.acceptanceId] = acceptanceId
            it[table.authorUserId] = authorUserId
            it[table.leanChanged] = leanChanged
            it[table.manifestJson] = files.toSortedMap()
            it[table.changedPaths] = changedPaths
            it[table.summary] = summary
            it[table.createdAt] = Clock.System.now()
        }
        selectAll().where { table.id eq id }.single().let(::deserialize)
    }

    suspend fun findLatest(projectId: ProjectId): RevisionRecord? = query {
        selectAll().where { table.projectId eq projectId }
            .orderBy(table.seq to SortOrder.DESC)
            .limit(1)
            .singleOrNull()
            ?.let(::deserialize)
    }

    suspend fun findById(id: RevisionId): RevisionRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listRecent(projectId: ProjectId, limit: Int = 50): List<RevisionRecord> = query {
        selectAll().where { table.projectId eq projectId }
            .orderBy(table.seq to SortOrder.DESC)
            .limit(limit)
            .map(::deserialize)
    }

    suspend fun listAllReferencedBlobs(): Set<String> = query {
        val out = hashSetOf<String>()
        select(table.manifestJson).forEach { row ->
            row[table.manifestJson].values.forEach { out.add(it.sha256) }
        }
        out
    }
}
