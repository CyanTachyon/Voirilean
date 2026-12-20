package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.ProjectDependencyRecord
import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.dataClass.UserId
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.datetime.Clock
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class ProjectDependencies : SqlDao<ProjectDependencies.ProjectDependencyTable>(ProjectDependencyTable) {
    object ProjectDependencyTable : Table("project_dependencies") {
        val projectId = projectId("project_id")
            .references(Projects.ProjectTable.id, onDelete = ReferenceOption.CASCADE)
        val dependsOnProjectId = projectId("depends_on_project_id")
            .references(Projects.ProjectTable.id, onDelete = ReferenceOption.CASCADE)
        val pinnedLeanRevisionSeq = long("pinned_lean_revision_seq")
        val addedByUserId = userId("added_by_user_id")
            .references(Users.UserTable.id, onDelete = ReferenceOption.SET_NULL)
            .nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(projectId, dependsOnProjectId)

        init {
            index("ix_project_dependencies_upstream", false, dependsOnProjectId)
        }
    }

    private fun deserialize(row: ResultRow) = ProjectDependencyRecord(
        projectId = row[ProjectDependencyTable.projectId],
        dependsOnProjectId = row[ProjectDependencyTable.dependsOnProjectId],
        pinnedLeanRevisionSeq = row[ProjectDependencyTable.pinnedLeanRevisionSeq],
        addedByUserId = row[ProjectDependencyTable.addedByUserId],
        createdAt = row[ProjectDependencyTable.createdAt],
        updatedAt = row[ProjectDependencyTable.updatedAt],
    )

    suspend fun listByProject(projectId: ProjectId): List<ProjectDependencyRecord> = query {
        selectAll()
            .where { table.projectId eq projectId }
            .orderBy(table.dependsOnProjectId to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listByUpstream(dependsOnProjectId: ProjectId): List<ProjectDependencyRecord> = query {
        selectAll()
            .where { table.dependsOnProjectId eq dependsOnProjectId }
            .orderBy(table.projectId to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listAll(): List<ProjectDependencyRecord> = query {
        selectAll()
            .orderBy(table.projectId to SortOrder.ASC, table.dependsOnProjectId to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun find(projectId: ProjectId, dependsOnProjectId: ProjectId): ProjectDependencyRecord? = query {
        selectAll()
            .where { (table.projectId eq projectId) and (table.dependsOnProjectId eq dependsOnProjectId) }
            .singleOrNull()
            ?.let(::deserialize)
    }

    suspend fun upsert(
        projectId: ProjectId,
        dependsOnProjectId: ProjectId,
        pinnedLeanRevisionSeq: Long,
        addedByUserId: UserId?,
    ) = query {
        val now = Clock.System.now()
        val existing = select(table.projectId)
            .where { (table.projectId eq projectId) and (table.dependsOnProjectId eq dependsOnProjectId) }
            .limit(1)
            .any()
        if (existing) {
            update({ (table.projectId eq projectId) and (table.dependsOnProjectId eq dependsOnProjectId) }) {
                it[table.pinnedLeanRevisionSeq] = pinnedLeanRevisionSeq
                it[table.addedByUserId] = addedByUserId
                it[table.updatedAt] = now
            }
        } else {
            insert {
                it[table.projectId] = projectId
                it[table.dependsOnProjectId] = dependsOnProjectId
                it[table.pinnedLeanRevisionSeq] = pinnedLeanRevisionSeq
                it[table.addedByUserId] = addedByUserId
                it[table.createdAt] = now
                it[table.updatedAt] = now
            }
        }
    }

    suspend fun delete(projectId: ProjectId, dependsOnProjectId: ProjectId): Boolean = query {
        deleteWhere { (table.projectId eq projectId) and (table.dependsOnProjectId eq dependsOnProjectId) } > 0
    }

    suspend fun countByProjectMap(): Map<ProjectId, Int> = query {
        val out = hashMapOf<ProjectId, Int>()
        select(table.projectId).forEach { row ->
            val pid = row[table.projectId]
            out[pid] = (out[pid] ?: 0) + 1
        }
        out
    }

    suspend fun listByProjectMap(): Map<ProjectId, List<ProjectDependencyRecord>> = query {
        val out = linkedMapOf<ProjectId, MutableList<ProjectDependencyRecord>>()
        selectAll()
            .orderBy(table.projectId to SortOrder.ASC, table.dependsOnProjectId to SortOrder.ASC)
            .forEach { row ->
                val rec = deserialize(row)
                out.getOrPut(rec.projectId) { mutableListOf() }.add(rec)
            }
        out
    }
}
