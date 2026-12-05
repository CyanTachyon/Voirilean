package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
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
        val projectId = projectId("project_id").references(Projects.ProjectTable.id)
        val seq = long("seq").autoIncrement().uniqueIndex()
        val manifestJson = jsonb("manifest_json", dataJson, MapSerializer(String.serializer(), FileEntry.serializer())).default(emptyMap())
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)

        init {
            index("ix_revisions_project_seq", false, projectId, seq)
        }
    }

    private fun deserialize(row: ResultRow) = RevisionRecord(
        id = row[RevisionTable.id].value,
        projectId = row[RevisionTable.projectId],
        seq = row[RevisionTable.seq],
        files = row[RevisionTable.manifestJson],
        createdAt = row[RevisionTable.createdAt],
    )

    suspend fun insertRevision(
        id: RevisionId,
        projectId: ProjectId,
        files: Map<String, FileEntry>,
    ): RevisionRecord = query {
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.manifestJson] = files.toSortedMap()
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
