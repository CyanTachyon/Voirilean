package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.AuthUser
import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.dataClass.UserId
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

data class ProjectAdminRecord(
    val projectId: ProjectId,
    val userId: UserId,
    val grantedByUserId: UserId?,
    val createdAt: Instant,
)

class ProjectAdmins : SqlDao<ProjectAdmins.ProjectAdminTable>(ProjectAdminTable) {
    object ProjectAdminTable : Table("project_admins") {
        val projectId = projectId("project_id").references(Projects.ProjectTable.id, onDelete = ReferenceOption.CASCADE)
        val userId = userId("user_id").references(Users.UserTable.id, onDelete = ReferenceOption.CASCADE)
        val grantedByUserId = userId("granted_by_user_id").references(Users.UserTable.id, onDelete = ReferenceOption.SET_NULL).nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(projectId, userId)

        init {
            index("ix_project_admins_user", false, userId)
        }
    }

    private fun deserialize(row: ResultRow) = ProjectAdminRecord(
        projectId = row[ProjectAdminTable.projectId],
        userId = row[ProjectAdminTable.userId],
        grantedByUserId = row[ProjectAdminTable.grantedByUserId],
        createdAt = row[ProjectAdminTable.createdAt],
    )

    suspend fun isProjectAdmin(projectId: ProjectId, userId: UserId): Boolean = query {
        select(table.userId)
            .where { (table.projectId eq projectId) and (table.userId eq userId) }
            .limit(1)
            .any()
    }

    suspend fun canManageProject(user: AuthUser, projectId: ProjectId): Boolean =
        user.permission.isAdmin() || isProjectAdmin(projectId, user.id)

    suspend fun requireProjectAdmin(user: AuthUser, projectId: ProjectId) {
        if (!canManageProject(user, projectId)) {
            finishCall(HttpStatus.AdminRequired.subStatus("需要全局管理员或项目 ${projectId.value} 的项目管理员权限"))
        }
    }

    suspend fun listProjectIdsByUser(userId: UserId): List<ProjectId> = query {
        innerJoin(Projects.ProjectTable, { table.projectId }, { Projects.ProjectTable.id })
            .select(table.projectId, Projects.ProjectTable.status, Projects.ProjectTable.createdAt)
            .where { table.userId eq userId }
            .map { Triple(it[table.projectId], it[Projects.ProjectTable.status], it[Projects.ProjectTable.createdAt]) }
            .sortedWith(compareBy({ it.second.displayOrder() }, { it.third }, { it.first.value }))
            .map { it.first }
    }

    suspend fun listProjectIdsByUsers(userIds: Collection<UserId>): Map<UserId, List<ProjectId>> {
        if (userIds.isEmpty()) return emptyMap()
        return query {
            val grouped = hashMapOf<UserId, MutableList<Triple<ProjectId, dev.voirilyn.voirilean.dataClass.ProjectStatus, Instant>>>()
            innerJoin(Projects.ProjectTable, { table.projectId }, { Projects.ProjectTable.id })
                .select(table.userId, table.projectId, Projects.ProjectTable.status, Projects.ProjectTable.createdAt)
                .where { table.userId inList userIds }
                .forEach { row ->
                    grouped.getOrPut(row[table.userId]) { mutableListOf() }
                        .add(Triple(row[table.projectId], row[Projects.ProjectTable.status], row[Projects.ProjectTable.createdAt]))
                }
            grouped.mapValues { (_, list) ->
                list.sortedWith(compareBy({ it.second.displayOrder() }, { it.third }, { it.first.value }))
                    .map { it.first }
            }
        }
    }

    suspend fun listByProject(projectId: ProjectId): List<ProjectAdminRecord> = query {
        selectAll()
            .where { table.projectId eq projectId }
            .orderBy(table.createdAt to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun addProjectAdmin(
        projectId: ProjectId,
        userId: UserId,
        grantedByUserId: UserId,
    ): Boolean = query {
        val inserted = insertIgnore {
            it[table.projectId] = projectId
            it[table.userId] = userId
            it[table.grantedByUserId] = grantedByUserId
        }
        inserted.insertedCount > 0
    }

    suspend fun removeProjectAdmin(projectId: ProjectId, userId: UserId): Boolean = query {
        deleteWhere { (table.projectId eq projectId) and (table.userId eq userId) } > 0
    }
}
