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
import org.jetbrains.exposed.sql.statements.StatementType

class Revisions : SqlDao<Revisions.RevisionTable>(RevisionTable) {
    object RevisionTable : IdTable<RevisionId>("revisions") {
        override val id = revisionId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val seq = long("seq").autoIncrement().uniqueIndex()
        val parentId = revisionId("parent_id").nullable()
        val cardId = cardId("card_id").references(Cards.CardTable.id).nullable()
        val sessionId = sessionId("session_id").references(Sessions.SessionTable.id).nullable()
        val jobId = jobId("job_id").references(Jobs.JobTable.id).nullable()
        val authorUserId = userId("author_user_id").references(Users.UserTable.id).nullable()
        val leanChanged = bool("lean_changed").default(true)
        val manifestJson = jsonb("manifest_json", dataJson, MapSerializer(String.serializer(), FileEntry.serializer())).default(emptyMap())
        val changedPaths = jsonb("changed_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val summary = text("summary").default("")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)
    }

    override fun Transaction.init() {
        exec(
            """
            CREATE INDEX IF NOT EXISTS ix_revisions_project_seq
            ON revisions (project_id, seq DESC)
            """.trimIndent()
        )
    }

    private fun deserialize(row: ResultRow) = RevisionRecord(
        id = row[RevisionTable.id].value,
        projectId = row[RevisionTable.projectId],
        seq = row[RevisionTable.seq],
        parentId = row[RevisionTable.parentId],
        cardId = row[RevisionTable.cardId],
        sessionId = row[RevisionTable.sessionId],
        jobId = row[RevisionTable.jobId],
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
        jobId: JobId?,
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
            it[table.jobId] = jobId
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

    suspend fun findSeqById(id: RevisionId): Long? = query {
        select(table.seq).where { table.id eq id }.singleOrNull()?.get(table.seq)
    }

    suspend fun listAllReferencedBlobs(): Set<String> = transactionQuery {
        val out = hashSetOf<String>()
        val sql = """
            SELECT DISTINCT e.value->>'sha256' AS sha
            FROM revisions, jsonb_each(manifest_json) AS e
            WHERE e.value->>'sha256' IS NOT NULL
        """.trimIndent()
        exec(sql, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                rs.getString("sha")?.let { out.add(it) }
            }
        }
        out
    }
}
