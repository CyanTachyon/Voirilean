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

class Acceptances : SqlDao<Acceptances.AcceptanceTable>(AcceptanceTable) {
    object AcceptanceTable : IdTable<AcceptanceId>("acceptances") {
        override val id = acceptanceId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val sessionId = sessionId("session_id").references(Sessions.SessionTable.id).index()
        val cardId = cardId("card_id").references(Cards.CardTable.id).index()
        val userId = userId("user_id").references(Users.UserTable.id)
        val state = enumerationByName<AcceptanceState>("state", 24).default(AcceptanceState.QUEUED).index()
        val phase = enumerationByName<JobPhase>("phase", 32).default(JobPhase.QUEUED)
        val workerNodeId = workerNodeId("worker_node_id").references(WorkerNodes.WorkerNodeTable.id).nullable()
        val slotIndex = integer("slot_index").nullable()
        val baseRevisionId = revisionId("base_revision_id")
        val targetMainlineRevisionId = revisionId("target_mainline_revision_id")
        val candidateTreeHash = char("candidate_tree_hash", 64)
        val manifestPath = varchar("manifest_path", 512)
        val publishedRevisionId = revisionId("published_revision_id").nullable()
        val reviewText = text("review_text")
        val changedFiles = jsonb("changed_files", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val conflictFiles = jsonb("conflict_files", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val auditPassed = bool("audit_passed").default(false)
        val auditedDeclarations = integer("audited_declarations").default(0)
        val rebaseAttempt = integer("rebase_attempt").default(1)
        val attempt = integer("attempt").default(1)
        val exitCode = integer("exit_code").nullable()
        val failureReason = text("failure_reason").nullable()
        val logPath = varchar("log_path", 512)
        val logExcerpt = text("log_excerpt").default("")
        val durationMs = long("duration_ms").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val startedAt = timestamp("started_at").nullable()
        val finishedAt = timestamp("finished_at").nullable()
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = AcceptanceRecord(
        id = row[AcceptanceTable.id].value,
        projectId = row[AcceptanceTable.projectId],
        sessionId = row[AcceptanceTable.sessionId],
        cardId = row[AcceptanceTable.cardId],
        userId = row[AcceptanceTable.userId],
        state = row[AcceptanceTable.state],
        phase = row[AcceptanceTable.phase],
        workerNodeId = row[AcceptanceTable.workerNodeId],
        slotIndex = row[AcceptanceTable.slotIndex],
        baseRevisionId = row[AcceptanceTable.baseRevisionId],
        targetMainlineRevisionId = row[AcceptanceTable.targetMainlineRevisionId],
        candidateTreeHash = row[AcceptanceTable.candidateTreeHash],
        manifestPath = row[AcceptanceTable.manifestPath],
        publishedRevisionId = row[AcceptanceTable.publishedRevisionId],
        reviewText = row[AcceptanceTable.reviewText],
        changedFiles = row[AcceptanceTable.changedFiles],
        conflictFiles = row[AcceptanceTable.conflictFiles],
        auditPassed = row[AcceptanceTable.auditPassed],
        auditedDeclarations = row[AcceptanceTable.auditedDeclarations],
        rebaseAttempt = row[AcceptanceTable.rebaseAttempt],
        attempt = row[AcceptanceTable.attempt],
        exitCode = row[AcceptanceTable.exitCode],
        failureReason = row[AcceptanceTable.failureReason],
        logPath = row[AcceptanceTable.logPath],
        logExcerpt = row[AcceptanceTable.logExcerpt],
        durationMs = row[AcceptanceTable.durationMs],
        createdAt = row[AcceptanceTable.createdAt],
        startedAt = row[AcceptanceTable.startedAt],
        finishedAt = row[AcceptanceTable.finishedAt],
    )

    private val activeStates = listOf(
        AcceptanceState.QUEUED,
        AcceptanceState.PREPARING,
        AcceptanceState.DISPATCHING,
        AcceptanceState.RUNNING,
        AcceptanceState.PUBLISHING,
    )

    suspend fun create(
        id: AcceptanceId,
        projectId: ProjectId,
        sessionId: SessionId,
        cardId: CardId,
        userId: UserId,
        baseRevisionId: RevisionId,
        targetMainlineRevisionId: RevisionId,
        candidateTreeHash: String,
        manifestPath: String,
        reviewText: String,
        changedFiles: List<String>,
        logPath: String,
        rebaseAttempt: Int = 1,
    ): AcceptanceRecord = query {
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.sessionId] = sessionId
            it[table.cardId] = cardId
            it[table.userId] = userId
            it[table.state] = AcceptanceState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.baseRevisionId] = baseRevisionId
            it[table.targetMainlineRevisionId] = targetMainlineRevisionId
            it[table.candidateTreeHash] = candidateTreeHash
            it[table.manifestPath] = manifestPath
            it[table.reviewText] = reviewText
            it[table.changedFiles] = changedFiles
            it[table.logPath] = logPath
            it[table.rebaseAttempt] = rebaseAttempt
            it[table.createdAt] = now
        }
        selectAll().where { table.id eq id }.single().let(::deserialize)
    }

    suspend fun findById(id: AcceptanceId): AcceptanceRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listBySession(sessionId: SessionId, limit: Int = 20): List<AcceptanceRecord> = query {
        selectAll().where { table.sessionId eq sessionId }
            .orderBy(table.createdAt to SortOrder.DESC)
            .limit(limit)
            .map(::deserialize)
    }

    suspend fun listActiveBySession(sessionId: SessionId): List<AcceptanceRecord> = query {
        selectAll().where { (table.sessionId eq sessionId) and (table.state inList activeStates) }.map(::deserialize)
    }

    suspend fun listQueued(): List<AcceptanceRecord> = query {
        selectAll().where { table.state eq AcceptanceState.QUEUED }
            .orderBy(table.createdAt to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listActiveAndRecent(limit: Int = 100): List<AcceptanceRecord> = query {
        selectAll().orderBy(table.createdAt to SortOrder.DESC).limit(limit).map(::deserialize)
    }

    suspend fun markDispatching(id: AcceptanceId, workerNodeId: WorkerNodeId): Boolean = query {
        update({ (table.id eq id) and (table.state eq AcceptanceState.QUEUED) }) {
            it[table.state] = AcceptanceState.DISPATCHING
            it[table.workerNodeId] = workerNodeId
            it[table.phase] = JobPhase.SYNCING
        } > 0
    }

    suspend fun markRunning(id: AcceptanceId, workerNodeId: WorkerNodeId, slotIndex: Int): Boolean = query {
        update({ table.id eq id }) {
            it[table.state] = AcceptanceState.RUNNING
            it[table.workerNodeId] = workerNodeId
            it[table.slotIndex] = slotIndex
            it[table.startedAt] = Clock.System.now()
        } > 0
    }

    suspend fun updateProgress(id: AcceptanceId, phase: JobPhase, logExcerpt: String): Boolean = query {
        update({ table.id eq id }) {
            it[table.phase] = phase
            it[table.logExcerpt] = logExcerpt
        } > 0
    }

    suspend fun requeueForRebase(
        id: AcceptanceId,
        newTargetMainline: RevisionId,
        newCandidateTreeHash: String,
        newManifestPath: String,
        newRebaseAttempt: Int,
    ): Boolean = query {
        update({ table.id eq id }) {
            it[table.state] = AcceptanceState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.workerNodeId] = null
            it[table.slotIndex] = null
            it[table.targetMainlineRevisionId] = newTargetMainline
            it[table.candidateTreeHash] = newCandidateTreeHash
            it[table.manifestPath] = newManifestPath
            it[table.rebaseAttempt] = newRebaseAttempt
            it[table.attempt] = 1
            it[table.failureReason] = null
        } > 0
    }

    suspend fun requeueResourceFailure(id: AcceptanceId, reason: String?): Boolean = query {
        val cur = selectAll().where { table.id eq id }.singleOrNull() ?: return@query false
        update({ table.id eq id }) {
            it[table.state] = AcceptanceState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.workerNodeId] = null
            it[table.slotIndex] = null
            it[table.attempt] = cur[table.attempt] + 1
            it[table.failureReason] = reason
        } > 0
    }

    suspend fun markFinished(
        id: AcceptanceId,
        state: AcceptanceState,
        exitCode: Int?,
        failureReason: String?,
        auditPassed: Boolean = false,
        auditedDeclarations: Int = 0,
        publishedRevisionId: RevisionId? = null,
        conflictFiles: List<String> = emptyList(),
        durationMs: Long? = null,
        logExcerpt: String? = null,
    ): Boolean = query {
        update({ table.id eq id }) {
            it[table.state] = state
            it[table.phase] = JobPhase.FINISHED
            it[table.exitCode] = exitCode
            it[table.failureReason] = failureReason
            it[table.auditPassed] = auditPassed
            it[table.auditedDeclarations] = auditedDeclarations
            if (publishedRevisionId != null) it[table.publishedRevisionId] = publishedRevisionId
            if (conflictFiles.isNotEmpty()) it[table.conflictFiles] = conflictFiles
            if (durationMs != null) it[table.durationMs] = durationMs
            if (logExcerpt != null) it[table.logExcerpt] = logExcerpt
            it[table.finishedAt] = Clock.System.now()
        } > 0
    }
}
