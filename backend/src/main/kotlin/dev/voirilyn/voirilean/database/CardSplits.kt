package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class CardSplits : SqlDao<CardSplits.CardSplitTable>(CardSplitTable) {
    private val stringListSerializer = ListSerializer(String.serializer())

    object CardSplitTable : IdTable<SplitId>("card_splits") {
        override val id = splitId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val parentCardId = cardId("parent_card_id").references(Cards.CardTable.id).index()
        val bySessionId = sessionId("by_session_id").nullable()
        val byUserId = userId("by_user_id").references(Users.UserTable.id)
        val childCardIds = jsonb("child_card_ids", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val specPaths = jsonb("spec_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val parentPrevDependsOn = jsonb("parent_prev_depends_on", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val parentPrevStatus = enumerationByName<CardStatus>("parent_prev_status", 24)
        val splitTypecheckJobId = diagnosticId("split_typecheck_job_id").nullable()
        val status = enumerationByName<SplitStatus>("status", 24).default(SplitStatus.PENDING_TYPECHECK).index()
        val rollbackReason = text("rollback_reason").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val appliedAt = timestamp("applied_at").nullable()
        val rolledBackAt = timestamp("rolled_back_at").nullable()
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = CardSplitRecord(
        id = row[CardSplitTable.id].value,
        projectId = row[CardSplitTable.projectId],
        parentCardId = row[CardSplitTable.parentCardId],
        bySessionId = row[CardSplitTable.bySessionId],
        byUserId = row[CardSplitTable.byUserId],
        childCardIds = row[CardSplitTable.childCardIds],
        specPaths = row[CardSplitTable.specPaths],
        parentPrevDependsOn = row[CardSplitTable.parentPrevDependsOn],
        parentPrevStatus = row[CardSplitTable.parentPrevStatus],
        splitTypecheckJobId = row[CardSplitTable.splitTypecheckJobId],
        status = row[CardSplitTable.status],
        rollbackReason = row[CardSplitTable.rollbackReason],
        createdAt = row[CardSplitTable.createdAt],
        appliedAt = row[CardSplitTable.appliedAt],
        rolledBackAt = row[CardSplitTable.rolledBackAt],
    )

    suspend fun create(
        id: SplitId,
        projectId: ProjectId,
        parentCardId: CardId,
        bySessionId: SessionId?,
        byUserId: UserId,
        childCardIds: List<String>,
        specPaths: List<String>,
        parentPrevDependsOn: List<String>,
        parentPrevStatus: CardStatus,
        splitTypecheckJobId: DiagnosticId? = null,
        status: SplitStatus = SplitStatus.PENDING_TYPECHECK,
    ): CardSplitRecord = query {
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.parentCardId] = parentCardId
            it[table.bySessionId] = bySessionId
            it[table.byUserId] = byUserId
            it[table.childCardIds] = childCardIds
            it[table.specPaths] = specPaths
            it[table.parentPrevDependsOn] = parentPrevDependsOn
            it[table.parentPrevStatus] = parentPrevStatus
            it[table.splitTypecheckJobId] = splitTypecheckJobId
            it[table.status] = status
            it[table.createdAt] = now
            if (status == SplitStatus.APPLIED) it[table.appliedAt] = now
        }
        selectAll().where { table.id eq id }.single().let(::deserialize)
    }

    suspend fun findById(id: SplitId): CardSplitRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findByTypecheckJobId(jobId: DiagnosticId): CardSplitRecord? = query {
        selectAll().where { table.splitTypecheckJobId eq jobId }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listByProject(projectId: ProjectId): List<CardSplitRecord> = query {
        selectAll().where { table.projectId eq projectId }
            .orderBy(table.createdAt to SortOrder.DESC)
            .map(::deserialize)
    }

    suspend fun listAppliedByParent(parentCardId: CardId): List<CardSplitRecord> = query {
        selectAll().where {
            (table.parentCardId eq parentCardId) and (table.status eq SplitStatus.APPLIED)
        }.orderBy(table.createdAt to SortOrder.DESC).map(::deserialize)
    }

    suspend fun attachTypecheckJob(id: SplitId, jobId: DiagnosticId): Boolean = query {
        update({ table.id eq id }) {
            it[table.splitTypecheckJobId] = jobId
        } > 0
    }

    suspend fun markApplied(id: SplitId): CardSplitRecord? = query {
        update({ table.id eq id }) {
            it[table.status] = SplitStatus.APPLIED
            it[table.appliedAt] = Clock.System.now()
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun markFailed(id: SplitId, reason: String): Boolean = query {
        update({ table.id eq id }) {
            it[table.status] = SplitStatus.FAILED
            it[table.rollbackReason] = reason
        } > 0
    }

    suspend fun markRolledBack(id: SplitId, reason: String): Boolean = query {
        update({ table.id eq id }) {
            it[table.status] = SplitStatus.ROLLED_BACK
            it[table.rollbackReason] = reason
            it[table.rolledBackAt] = Clock.System.now()
        } > 0
    }
}
