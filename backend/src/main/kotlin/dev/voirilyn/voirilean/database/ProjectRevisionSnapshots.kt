package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import org.jetbrains.exposed.sql.statements.StatementType

class ProjectRevisionSnapshots :
    SqlDao<ProjectRevisionSnapshots.ProjectRevisionSnapshotTable>(ProjectRevisionSnapshotTable) {

    object ProjectRevisionSnapshotTable : Table("project_revision_snapshots") {
        val projectId = projectId("project_id")
            .references(Projects.ProjectTable.id, onDelete = ReferenceOption.CASCADE)
        val leanRevisionSeq = long("lean_revision_seq")
        val moduleRoot = varchar("module_root", 64)
        val runtimeEnvHash = char("runtime_env_hash", 64)
        val exportedManifestJson = jsonb(
            "exported_manifest_json",
            dataJson,
            MapSerializer(String.serializer(), FileEntry.serializer()),
        ).default(emptyMap())
        val overviewEntryJson = jsonb(
            "overview_entry_json",
            dataJson,
            FileEntry.serializer(),
        ).nullable()
        val directDependenciesJson = jsonb(
            "direct_dependencies_json",
            dataJson,
            ListSerializer(PinnedDependencyRef.serializer()),
        ).default(emptyList())
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(projectId, leanRevisionSeq)
    }

    private fun deserialize(row: ResultRow) = ProjectRevisionSnapshotRecord(
        projectId = row[ProjectRevisionSnapshotTable.projectId],
        leanRevisionSeq = row[ProjectRevisionSnapshotTable.leanRevisionSeq],
        moduleRoot = row[ProjectRevisionSnapshotTable.moduleRoot],
        runtimeEnvHash = row[ProjectRevisionSnapshotTable.runtimeEnvHash],
        exportedManifest = row[ProjectRevisionSnapshotTable.exportedManifestJson],
        overviewEntry = row[ProjectRevisionSnapshotTable.overviewEntryJson],
        directDependencies = row[ProjectRevisionSnapshotTable.directDependenciesJson],
        createdAt = row[ProjectRevisionSnapshotTable.createdAt],
    )

    suspend fun find(projectId: ProjectId, leanRevisionSeq: Long): ProjectRevisionSnapshotRecord? = query {
        selectAll()
            .where { (table.projectId eq projectId) and (table.leanRevisionSeq eq leanRevisionSeq) }
            .singleOrNull()
            ?.let(::deserialize)
    }

    suspend fun upsertSnapshot(record: ProjectRevisionSnapshotRecord) = query {
        upsert(table.projectId, table.leanRevisionSeq) {
            it[table.projectId] = record.projectId
            it[table.leanRevisionSeq] = record.leanRevisionSeq
            it[table.moduleRoot] = record.moduleRoot
            it[table.runtimeEnvHash] = record.runtimeEnvHash
            it[table.exportedManifestJson] = record.exportedManifest
            it[table.overviewEntryJson] = record.overviewEntry
            it[table.directDependenciesJson] = record.directDependencies
            it[table.createdAt] = Clock.System.now()
        }
    }

    /** Raw SQL required: Exposed DSL cannot express PostgreSQL lateral set-returning `jsonb_each(...)` with `UNION`. */
    suspend fun listAllReferencedBlobs(): Set<String> = transactionQuery {
        val out = hashSetOf<String>()
        val sql = """
            SELECT DISTINCT sha FROM (
                SELECT e.value->>'sha256' AS sha
                FROM project_revision_snapshots, jsonb_each(exported_manifest_json) AS e
                WHERE e.value->>'sha256' IS NOT NULL
                UNION
                SELECT overview_entry_json->>'sha256' AS sha
                FROM project_revision_snapshots
                WHERE overview_entry_json IS NOT NULL
                  AND overview_entry_json->>'sha256' IS NOT NULL
            ) t
        """.trimIndent()
        exec(sql, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                rs.getString("sha")?.let { out.add(it) }
            }
        }
        out
    }

    /**
     * Returns all (projectId, leanRevisionSeq) snapshot keys transitively reachable from
     * active `project_dependencies` edges and `PENDING` `project_dependency_requests`.
     */
    suspend fun listActiveReferencedKeys(): Set<Pair<ProjectId, Long>> = query {
        val seeds = linkedSetOf<Pair<ProjectId, Long>>()

        ProjectDependencies.ProjectDependencyTable
            .select(
                ProjectDependencies.ProjectDependencyTable.dependsOnProjectId,
                ProjectDependencies.ProjectDependencyTable.pinnedLeanRevisionSeq,
            )
            .forEach { row ->
                seeds += row[ProjectDependencies.ProjectDependencyTable.dependsOnProjectId] to
                    row[ProjectDependencies.ProjectDependencyTable.pinnedLeanRevisionSeq]
            }

        ProjectDependencyRequests.ProjectDependencyRequestTable
            .select(
                ProjectDependencyRequests.ProjectDependencyRequestTable.dependsOnProjectId,
                ProjectDependencyRequests.ProjectDependencyRequestTable.requestedLeanRevisionSeq,
            )
            .where {
                (ProjectDependencyRequests.ProjectDependencyRequestTable.status eq DependencyRequestStatus.PENDING) and
                    ProjectDependencyRequests.ProjectDependencyRequestTable.requestedLeanRevisionSeq.isNotNull()
            }
            .forEach { row ->
                val seq = row[ProjectDependencyRequests.ProjectDependencyRequestTable.requestedLeanRevisionSeq]
                if (seq != null) {
                    seeds += row[ProjectDependencyRequests.ProjectDependencyRequestTable.dependsOnProjectId] to seq
                }
            }

        if (seeds.isEmpty()) return@query emptySet()

        val allEdgesBySnapshot = hashMapOf<Pair<ProjectId, Long>, List<PinnedDependencyRef>>()
        select(table.projectId, table.leanRevisionSeq, table.directDependenciesJson).forEach { row ->
            allEdgesBySnapshot[row[table.projectId] to row[table.leanRevisionSeq]] =
                row[table.directDependenciesJson]
        }

        val visited = linkedSetOf<Pair<ProjectId, Long>>()
        val queue = ArrayDeque<Pair<ProjectId, Long>>()
        for (seed in seeds) {
            if (visited.add(seed)) queue.addLast(seed)
        }
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (dep in allEdgesBySnapshot[cur].orEmpty()) {
                val next = dep.projectId to dep.leanRevisionSeq
                if (visited.add(next)) queue.addLast(next)
            }
        }
        visited
    }

    suspend fun deleteUnreferencedSnapshots(keepKeys: Set<Pair<ProjectId, Long>>): Int = query {
        val toDeleteByProject = select(table.projectId, table.leanRevisionSeq)
            .map { it[table.projectId] to it[table.leanRevisionSeq] }
            .filterNot { it in keepKeys }
            .groupBy({ it.first }, { it.second })
        var deleted = 0
        for ((pid, seqs) in toDeleteByProject) {
            deleted += deleteWhere { (table.projectId eq pid) and (table.leanRevisionSeq inList seqs) }
        }
        deleted
    }
}
