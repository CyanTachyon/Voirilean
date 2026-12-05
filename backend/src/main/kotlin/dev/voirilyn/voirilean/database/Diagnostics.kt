package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.datetime.Clock
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import org.jetbrains.exposed.sql.statements.StatementType

class Diagnostics : SqlDao<Diagnostics.DiagnosticTable>(DiagnosticTable) {
    object DiagnosticTable : IdTable<DiagnosticId>("diagnostics") {
        override val id = diagnosticId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val sessionId = sessionId("session_id").references(Sessions.SessionTable.id).index()
        val cardId = cardId("card_id").references(Cards.CardTable.id).index()
        val userId = userId("user_id").references(Users.UserTable.id)
        val splitId = splitId("split_id").nullable()
        val kind = enumerationByName<DiagnosticKind>("kind", 24)
        val targetPath = varchar("target_path", 512).nullable()
        val state = enumerationByName<DiagnosticState>("state", 24).default(DiagnosticState.QUEUED).index()
        val phase = enumerationByName<JobPhase>("phase", 32).default(JobPhase.QUEUED)
        val workerNodeId = workerNodeId("worker_node_id").references(WorkerNodes.WorkerNodeTable.id).nullable()
        val slotIndex = integer("slot_index").nullable()
        val sourceTreeHash = char("source_tree_hash", 64)
        val manifestPath = varchar("manifest_path", 512)
        val attempt = integer("attempt").default(1)
        val exitCode = integer("exit_code").nullable()
        val failureReason = text("failure_reason").nullable()
        val logPath = varchar("log_path", 512)
        val logExcerpt = text("log_excerpt").default("")
        val buildSeedUsed = bool("build_seed_used").default(false)
        val durationMs = long("duration_ms").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val startedAt = timestamp("started_at").nullable()
        val finishedAt = timestamp("finished_at").nullable()
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = DiagnosticRecord(
        id = row[DiagnosticTable.id].value,
        projectId = row[DiagnosticTable.projectId],
        sessionId = row[DiagnosticTable.sessionId],
        cardId = row[DiagnosticTable.cardId],
        userId = row[DiagnosticTable.userId],
        splitId = row[DiagnosticTable.splitId],
        kind = row[DiagnosticTable.kind],
        targetPath = row[DiagnosticTable.targetPath],
        state = row[DiagnosticTable.state],
        phase = row[DiagnosticTable.phase],
        workerNodeId = row[DiagnosticTable.workerNodeId],
        slotIndex = row[DiagnosticTable.slotIndex],
        sourceTreeHash = row[DiagnosticTable.sourceTreeHash],
        manifestPath = row[DiagnosticTable.manifestPath],
        attempt = row[DiagnosticTable.attempt],
        exitCode = row[DiagnosticTable.exitCode],
        failureReason = row[DiagnosticTable.failureReason],
        logPath = row[DiagnosticTable.logPath],
        logExcerpt = row[DiagnosticTable.logExcerpt],
        buildSeedUsed = row[DiagnosticTable.buildSeedUsed],
        durationMs = row[DiagnosticTable.durationMs],
        createdAt = row[DiagnosticTable.createdAt],
        startedAt = row[DiagnosticTable.startedAt],
        finishedAt = row[DiagnosticTable.finishedAt],
    )

    private val activeStates = listOf(DiagnosticState.QUEUED, DiagnosticState.DISPATCHING, DiagnosticState.RUNNING)

    suspend fun create(
        id: DiagnosticId,
        projectId: ProjectId,
        sessionId: SessionId,
        cardId: CardId,
        userId: UserId,
        splitId: SplitId? = null,
        kind: DiagnosticKind,
        targetPath: String?,
        sourceTreeHash: String,
        manifestPath: String,
        logPath: String,
    ): DiagnosticRecord = query {
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.sessionId] = sessionId
            it[table.cardId] = cardId
            it[table.userId] = userId
            it[table.splitId] = splitId
            it[table.kind] = kind
            it[table.targetPath] = targetPath
            it[table.state] = DiagnosticState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.sourceTreeHash] = sourceTreeHash
            it[table.manifestPath] = manifestPath
            it[table.logPath] = logPath
            it[table.createdAt] = now
        }
        selectAll().where { table.id eq id }.single().let(::deserialize)
    }

    suspend fun findById(id: DiagnosticId): DiagnosticRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listBySession(sessionId: SessionId, limit: Int = 20): List<DiagnosticRecord> = query {
        selectAll().where { table.sessionId eq sessionId }
            .orderBy(table.createdAt to SortOrder.DESC)
            .limit(limit)
            .map(::deserialize)
    }

    suspend fun listActiveBySession(sessionId: SessionId): List<DiagnosticRecord> = query {
        selectAll().where { (table.sessionId eq sessionId) and (table.state inList activeStates) }.map(::deserialize)
    }

    suspend fun listQueued(): List<DiagnosticRecord> = query {
        selectAll().where { table.state eq DiagnosticState.QUEUED }
            .orderBy(table.createdAt to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listInFlight(): List<DiagnosticRecord> = query {
        selectAll().where { table.state inList listOf(DiagnosticState.DISPATCHING, DiagnosticState.RUNNING) }
            .map(::deserialize)
    }

    suspend fun listInFlightByWorker(workerNodeId: WorkerNodeId): List<DiagnosticRecord> = query {
        selectAll().where {
            (table.workerNodeId eq workerNodeId) and
                (table.state inList listOf(DiagnosticState.DISPATCHING, DiagnosticState.RUNNING))
        }.map(::deserialize)
    }

    suspend fun listActiveAndRecent(limit: Int = 100): List<DiagnosticRecord> = query {
        selectAll().orderBy(table.createdAt to SortOrder.DESC).limit(limit).map(::deserialize)
    }

    suspend fun markDispatching(id: DiagnosticId, workerNodeId: WorkerNodeId): Boolean = query {
        update({ (table.id eq id) and (table.state eq DiagnosticState.QUEUED) }) {
            it[table.state] = DiagnosticState.DISPATCHING
            it[table.workerNodeId] = workerNodeId
            it[table.phase] = JobPhase.SYNCING
        } > 0
    }

    suspend fun markRunning(id: DiagnosticId, workerNodeId: WorkerNodeId, slotIndex: Int): Boolean = query {
        update({ table.id eq id }) {
            it[table.state] = DiagnosticState.RUNNING
            it[table.workerNodeId] = workerNodeId
            it[table.slotIndex] = slotIndex
            it[table.startedAt] = Clock.System.now()
        } > 0
    }

    suspend fun updateProgress(id: DiagnosticId, phase: JobPhase, logExcerpt: String): Boolean = query {
        update({ table.id eq id }) {
            it[table.phase] = phase
            it[table.logExcerpt] = logExcerpt
        } > 0
    }

    suspend fun requeue(id: DiagnosticId, reason: String?): Boolean = query {
        val current = selectAll().where { table.id eq id }.singleOrNull() ?: return@query false
        update({ table.id eq id }) {
            it[table.state] = DiagnosticState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.workerNodeId] = null
            it[table.slotIndex] = null
            it[table.attempt] = current[table.attempt] + 1
            it[table.failureReason] = reason
        } > 0
    }

    suspend fun markFinished(
        id: DiagnosticId,
        state: DiagnosticState,
        exitCode: Int?,
        failureReason: String?,
        buildSeedUsed: Boolean,
        durationMs: Long?,
        logExcerpt: String,
    ): Boolean = query {
        update({ table.id eq id }) {
            it[table.state] = state
            it[table.phase] = JobPhase.FINISHED
            it[table.exitCode] = exitCode
            it[table.failureReason] = failureReason
            it[table.buildSeedUsed] = buildSeedUsed
            it[table.durationMs] = durationMs
            it[table.logExcerpt] = logExcerpt
            it[table.finishedAt] = Clock.System.now()
        } > 0
    }

    suspend fun queryWindowStats(hours: List<Int>): Map<String, QueueWindowStats> = transactionQuery {
        val sql = """
            SELECT
              COUNT(*)::INT AS total_cnt,
              COUNT(*) FILTER (WHERE state = 'PASSED')::INT AS success_cnt,
              COUNT(CASE WHEN attempt <= 1 AND started_at IS NOT NULL AND started_at >= created_at THEN 1 END)::INT AS wait_n,
              AVG(CASE WHEN attempt <= 1 AND started_at IS NOT NULL AND started_at >= created_at THEN EXTRACT(EPOCH FROM (started_at - created_at)) ELSE NULL END) AS wait_mean,
              PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY CASE WHEN attempt <= 1 AND started_at IS NOT NULL AND started_at >= created_at THEN EXTRACT(EPOCH FROM (started_at - created_at)) ELSE NULL END) AS wait_p90,
              COUNT(CASE WHEN attempt <= 1 AND finished_at IS NOT NULL AND started_at IS NOT NULL AND finished_at >= started_at THEN 1 END)::INT AS run_n,
              AVG(CASE WHEN attempt <= 1 AND finished_at IS NOT NULL AND started_at IS NOT NULL AND finished_at >= started_at THEN EXTRACT(EPOCH FROM (finished_at - started_at)) ELSE NULL END) AS run_mean,
              PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY CASE WHEN attempt <= 1 AND finished_at IS NOT NULL AND started_at IS NOT NULL AND finished_at >= started_at THEN EXTRACT(EPOCH FROM (finished_at - started_at)) ELSE NULL END) AS run_p90
            FROM diagnostics
            WHERE finished_at IS NOT NULL AND finished_at >= NOW() - (? * INTERVAL '1 hour')
        """.trimIndent()

        hours.associate { h ->
            val stats = exec(sql, args = listOf(IntegerColumnType() to h), explicitStatementType = StatementType.SELECT) { rs ->
                if (rs.next()) {
                    QueueWindowStats(
                        total = rs.getInt("total_cnt"),
                        success = rs.getInt("success_cnt"),
                        wait = QueueMeasure(
                            n = rs.getInt("wait_n"),
                            mean = if (rs.getObject("wait_mean") != null) rs.getDouble("wait_mean") else null,
                            p90 = if (rs.getObject("wait_p90") != null) rs.getDouble("wait_p90") else null,
                        ),
                        run = QueueMeasure(
                            n = rs.getInt("run_n"),
                            mean = if (rs.getObject("run_mean") != null) rs.getDouble("run_mean") else null,
                            p90 = if (rs.getObject("run_p90") != null) rs.getDouble("run_p90") else null,
                        ),
                    )
                } else {
                    QueueWindowStats(0, 0, QueueMeasure(0), QueueMeasure(0))
                }
            } ?: QueueWindowStats(0, 0, QueueMeasure(0), QueueMeasure(0))
            h.toString() to stats
        }
    }
}
