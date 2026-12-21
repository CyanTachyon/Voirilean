package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.datetime.Clock
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class ProjectDependencyRequests :
    SqlDao<ProjectDependencyRequests.ProjectDependencyRequestTable>(ProjectDependencyRequestTable) {

    object ProjectDependencyRequestTable : IdTable<DependencyRequestId>("project_dependency_requests") {
        override val id = dependencyRequestId("id").entityId()
        val projectId = projectId("project_id")
            .references(Projects.ProjectTable.id, onDelete = ReferenceOption.CASCADE)
        val dependsOnProjectId = projectId("depends_on_project_id")
            .references(Projects.ProjectTable.id, onDelete = ReferenceOption.CASCADE)
        val action = enumerationByName<DependencyRequestAction>("action", 16)
        val requestedLeanRevisionSeq = long("requested_lean_revision_seq").nullable()
        val appliedLeanRevisionSeq = long("applied_lean_revision_seq").nullable()
        val status = enumerationByName<DependencyRequestStatus>("status", 16)
            .default(DependencyRequestStatus.PENDING)
        val reason = text("reason")
        val requestedByUserId = userId("requested_by_user_id")
            .references(Users.UserTable.id, onDelete = ReferenceOption.SET_NULL)
            .nullable()
        val sessionId = sessionId("session_id")
            .references(Sessions.SessionTable.id, onDelete = ReferenceOption.SET_NULL)
            .nullable()
        val cardCode = varchar("card_code", 64).nullable()
        val reviewedByUserId = userId("reviewed_by_user_id")
            .references(Users.UserTable.id, onDelete = ReferenceOption.SET_NULL)
            .nullable()
        val reviewNote = text("review_note").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val reviewedAt = timestamp("reviewed_at").nullable()
        override val primaryKey = PrimaryKey(id)

        init {
            index("ix_dep_requests_project_status", false, projectId, status, createdAt)
            uniqueIndex("ux_dep_requests_pending", projectId, dependsOnProjectId, action) {
                status eq DependencyRequestStatus.PENDING
            }
        }
    }

    private fun deserialize(row: ResultRow) = ProjectDependencyRequestRecord(
        id = row[ProjectDependencyRequestTable.id].value,
        projectId = row[ProjectDependencyRequestTable.projectId],
        dependsOnProjectId = row[ProjectDependencyRequestTable.dependsOnProjectId],
        action = row[ProjectDependencyRequestTable.action],
        requestedLeanRevisionSeq = row[ProjectDependencyRequestTable.requestedLeanRevisionSeq],
        appliedLeanRevisionSeq = row[ProjectDependencyRequestTable.appliedLeanRevisionSeq],
        status = row[ProjectDependencyRequestTable.status],
        reason = row[ProjectDependencyRequestTable.reason],
        requestedByUserId = row[ProjectDependencyRequestTable.requestedByUserId],
        sessionId = row[ProjectDependencyRequestTable.sessionId],
        cardCode = row[ProjectDependencyRequestTable.cardCode],
        reviewedByUserId = row[ProjectDependencyRequestTable.reviewedByUserId],
        reviewNote = row[ProjectDependencyRequestTable.reviewNote],
        createdAt = row[ProjectDependencyRequestTable.createdAt],
        reviewedAt = row[ProjectDependencyRequestTable.reviewedAt],
    )

    suspend fun create(record: ProjectDependencyRequestRecord) = query {
        insert {
            it[table.id] = record.id
            it[table.projectId] = record.projectId
            it[table.dependsOnProjectId] = record.dependsOnProjectId
            it[table.action] = record.action
            it[table.requestedLeanRevisionSeq] = record.requestedLeanRevisionSeq
            it[table.appliedLeanRevisionSeq] = record.appliedLeanRevisionSeq
            it[table.status] = record.status
            it[table.reason] = record.reason
            it[table.requestedByUserId] = record.requestedByUserId
            it[table.sessionId] = record.sessionId
            it[table.cardCode] = record.cardCode
            it[table.reviewedByUserId] = record.reviewedByUserId
            it[table.reviewNote] = record.reviewNote
            it[table.createdAt] = Clock.System.now()
            it[table.reviewedAt] = record.reviewedAt
        }
    }

    suspend fun findById(id: DependencyRequestId): ProjectDependencyRequestRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun lockForUpdate(id: DependencyRequestId): ProjectDependencyRequestRecord? = query {
        selectAll().where { table.id eq id }.forUpdate().singleOrNull()?.let(::deserialize)
    }

    suspend fun listByProject(
        projectId: ProjectId,
        status: DependencyRequestStatus? = null,
    ): List<ProjectDependencyRequestRecord> = query {
        val base = selectAll().where {
            if (status != null) (table.projectId eq projectId) and (table.status eq status)
            else table.projectId eq projectId
        }
        base.orderBy(table.createdAt to SortOrder.DESC).map(::deserialize)
    }

    suspend fun hasPending(
        projectId: ProjectId,
        dependsOnProjectId: ProjectId,
        action: DependencyRequestAction,
    ): Boolean = query {
        select(table.id)
            .where {
                (table.projectId eq projectId) and
                    (table.dependsOnProjectId eq dependsOnProjectId) and
                    (table.action eq action) and
                    (table.status eq DependencyRequestStatus.PENDING)
            }
            .limit(1)
            .any()
    }

    suspend fun countPendingByProject(projectId: ProjectId): Int = query {
        select(table.id)
            .where { (table.projectId eq projectId) and (table.status eq DependencyRequestStatus.PENDING) }
            .count()
            .toInt()
    }

    suspend fun countPendingByProjectMap(): Map<ProjectId, Int> = query {
        val cnt = table.id.count()
        select(table.projectId, cnt)
            .where { table.status eq DependencyRequestStatus.PENDING }
            .groupBy(table.projectId)
            .associate { row -> row[table.projectId] to row[cnt].toInt() }
    }

    suspend fun updateReview(
        id: DependencyRequestId,
        status: DependencyRequestStatus,
        appliedLeanRevisionSeq: Long?,
        reviewedByUserId: UserId,
        reviewNote: String?,
    ): Boolean = query {
        update({ (table.id eq id) and (table.status eq DependencyRequestStatus.PENDING) }) {
            it[table.status] = status
            it[table.appliedLeanRevisionSeq] = appliedLeanRevisionSeq
            it[table.reviewedByUserId] = reviewedByUserId
            it[table.reviewNote] = reviewNote
            it[table.reviewedAt] = Clock.System.now()
        } > 0
    }

    suspend fun markCanceled(id: DependencyRequestId): Boolean = query {
        update({ (table.id eq id) and (table.status eq DependencyRequestStatus.PENDING) }) {
            it[table.status] = DependencyRequestStatus.CANCELED
            it[table.reviewedAt] = Clock.System.now()
        } > 0
    }
}
