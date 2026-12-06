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

    suspend fun findFileEntry(projectId: ProjectId, path: String): FileEntry? = transactionQuery {
        val sql = """
            SELECT (manifest_json -> ?)::text AS entry
            FROM project_manifests
            WHERE project_id = ?
        """.trimIndent()
        var raw: String? = null
        exec(
            sql,
            args = listOf(VarCharColumnType() to path, ProjectIdColumnType() to projectId),
            explicitStatementType = StatementType.SELECT,
        ) { rs ->
            if (rs.next()) raw = rs.getString("entry")
        }
        raw?.let { dataJson.decodeFromString(FileEntry.serializer(), it) }
    }

    suspend fun findFileEntries(projectId: ProjectId, paths: List<String>): Map<String, FileEntry> = transactionQuery {
        val distinctPaths = paths.distinct()
        if (distinctPaths.isEmpty()) return@transactionQuery emptyMap()
        val keyValues = distinctPaths.joinToString(", ") { "(CAST(? AS TEXT))" }
        val sql = """
            SELECT keys.k AS k, (pm.manifest_json -> keys.k)::text AS v
            FROM project_manifests pm
            CROSS JOIN (VALUES $keyValues) AS keys(k)
            WHERE pm.project_id = ?
              AND (pm.manifest_json -> keys.k) IS NOT NULL
        """.trimIndent()
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>()
        for (p in distinctPaths) args += VarCharColumnType() to p
        args += ProjectIdColumnType() to projectId
        val out = linkedMapOf<String, FileEntry>()
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val k = rs.getString("k") ?: continue
                val v = rs.getString("v") ?: continue
                out[k] = dataJson.decodeFromString(FileEntry.serializer(), v)
            }
        }
        out
    }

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
