package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.statements.StatementType

class ProjectManifests : SqlDao<ProjectManifests.ProjectManifestTable>(ProjectManifestTable) {
    object ProjectManifestTable : IdTable<ProjectId>("project_manifests") {
        override val id = projectId("project_id")
            .references(Projects.ProjectTable.id, onDelete = ReferenceOption.CASCADE)
            .entityId()
        val manifestJson = jsonb(
            "manifest_json",
            dataJson,
            MapSerializer(String.serializer(), FileEntry.serializer()),
        ).default(emptyMap())
        override val primaryKey = PrimaryKey(id)
    }

    suspend fun upsertManifest(
        projectId: ProjectId,
        files: Map<String, FileEntry>,
    ) = query {
        upsert(table.id) {
            it[table.id] = projectId
            it[table.manifestJson] = files
        }
    }

    suspend fun findFiles(projectId: ProjectId): Map<String, FileEntry>? = query {
        select(table.manifestJson)
            .where { table.id eq projectId }
            .singleOrNull()
            ?.get(table.manifestJson)
    }

    suspend fun findFileEntry(projectId: ProjectId, path: String): FileEntry? =
        findFileEntries(projectId, listOf(path))[path]

    suspend fun findFileEntries(projectId: ProjectId, paths: List<String>): Map<String, FileEntry> = query {
        val distinctPaths = paths.distinct()
        if (distinctPaths.isEmpty()) return@query emptyMap()
        val nullableText = TextColumnType().apply { nullable = true }
        val out = linkedMapOf<String, FileEntry>()
        for (chunk in distinctPaths.chunked(200)) {
            val exprByPath = chunk.map { path ->
                path to CustomFunction<String?>(
                    "jsonb_extract_path_text",
                    nullableText,
                    table.manifestJson,
                    stringParam(path),
                )
            }
            val row = select(exprByPath.map { it.second })
                .where { table.id eq projectId }
                .singleOrNull()
                ?: break
            for ((path, expr) in exprByPath) {
                val raw = row[expr] ?: continue
                out[path] = dataJson.decodeFromString(FileEntry.serializer(), raw)
            }
        }
        out
    }

    /** Raw SQL required: Exposed DSL cannot express PostgreSQL lateral set-returning `jsonb_each(...)`. */
    suspend fun listAllReferencedBlobs(): Set<String> = transactionQuery {
        val out = hashSetOf<String>()
        val sql = """
            SELECT DISTINCT e.value->>'sha256' AS sha
            FROM project_manifests, jsonb_each(manifest_json) AS e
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
