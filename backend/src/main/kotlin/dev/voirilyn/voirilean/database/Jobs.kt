package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.plus
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import org.jetbrains.exposed.sql.statements.StatementType

data class JobWindowStatsRow(
    val total: Int,
    val passed: Int,
    val waitCount: Int,
    val waitMeanSec: Double?,
    val waitP90Sec: Double?,
    val runCount: Int,
    val runMeanSec: Double?,
    val runP90Sec: Double?,
    val prepareMeanSec: Double?,
    val buildMeanSec: Double?,
    val auditMeanSec: Double?,
)

data class NodeJobThroughputRow(
    val workerNodeId: WorkerNodeId?,
    val total: Int,
    val passed: Int,
    val avgDurationSec: Double?,
    val p90DurationSec: Double?,
)

class Jobs : SqlDao<Jobs.JobTable>(JobTable) {
    object JobTable : IdTable<JobId>("jobs") {
        override val id = jobId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val sessionId = sessionId("session_id").references(Sessions.SessionTable.id).index()
        val cardId = cardId("card_id").references(Cards.CardTable.id).index()
        val userId = userId("user_id").references(Users.UserTable.id).index()
        val splitId = splitId("split_id").nullable().index()
        val kind = enumerationByName<JobKind>("kind", 24).index()
        val priority = integer("priority").default(10).index()
        val state = enumerationByName<JobState>("state", 24).default(JobState.QUEUED).index()
        val phase = enumerationByName<JobPhase>("phase", 24).default(JobPhase.QUEUED)
        val workerNodeId = workerNodeId("worker_node_id").references(WorkerNodes.WorkerNodeTable.id).nullable().index()
        val slotIndex = integer("slot_index").nullable()
        val targetPaths = jsonb("target_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val targetMainlineRevisionId = revisionId("target_mainline_revision_id").nullable()
        val publishedRevisionId = revisionId("published_revision_id").nullable()
        val manifestJson = jsonb("manifest_json", dataJson, MapSerializer(String.serializer(), FileEntry.serializer())).default(emptyMap())
        val payloadJson = text("payload_json").nullable()
        val changedFiles = jsonb("changed_files", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val reviewText = text("review_text").nullable()
        val auditPassed = bool("audit_passed").default(false)
        val auditedDeclarations = integer("audited_declarations").default(0)
        val buildSeedUsed = bool("build_seed_used").default(false)
        val attempt = integer("attempt").default(1)
        val rebaseAttempt = integer("rebase_attempt").default(0)
        val exitCode = integer("exit_code").nullable()
        val failureReason = text("failure_reason").nullable()
        val logExcerpt = text("log_excerpt").default("")
        val durationMs = long("duration_ms").nullable()
        val prepareMs = long("prepare_ms").nullable()
        val buildMs = long("build_ms").nullable()
        val auditMs = long("audit_ms").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp).index()
        val startedAt = timestamp("started_at").nullable()
        val finishedAt = timestamp("finished_at").nullable().index()
        override val primaryKey = PrimaryKey(id)
    }

    override fun Transaction.init() {
        exec(
            """
            CREATE INDEX IF NOT EXISTS ix_jobs_queued_order
            ON jobs (priority DESC, created_at ASC)
            WHERE state = 'QUEUED'
            """.trimIndent()
        )
        exec(
            """
            CREATE INDEX IF NOT EXISTS ix_jobs_active_session
            ON jobs (session_id)
            WHERE state IN ('QUEUED', 'DISPATCHING', 'RUNNING')
            """.trimIndent()
        )
    }

    private val activeStates = listOf(JobState.QUEUED, JobState.DISPATCHING, JobState.RUNNING)

    private val summaryColumns: List<Expression<*>> = listOf(
        JobTable.id,
        JobTable.projectId,
        JobTable.sessionId,
        JobTable.cardId,
        JobTable.userId,
        JobTable.splitId,
        JobTable.kind,
        JobTable.priority,
        JobTable.state,
        JobTable.phase,
        JobTable.workerNodeId,
        JobTable.slotIndex,
        JobTable.targetPaths,
        JobTable.targetMainlineRevisionId,
        JobTable.publishedRevisionId,
        JobTable.changedFiles,
        JobTable.auditPassed,
        JobTable.auditedDeclarations,
        JobTable.buildSeedUsed,
        JobTable.attempt,
        JobTable.rebaseAttempt,
        JobTable.exitCode,
        JobTable.failureReason,
        JobTable.logExcerpt,
        JobTable.durationMs,
        JobTable.prepareMs,
        JobTable.buildMs,
        JobTable.auditMs,
        JobTable.createdAt,
        JobTable.startedAt,
        JobTable.finishedAt,
    )

    private fun deserializeSummary(row: ResultRow) = JobSummary(
        id = row[JobTable.id].value,
        projectId = row[JobTable.projectId],
        sessionId = row[JobTable.sessionId],
        cardId = row[JobTable.cardId],
        userId = row[JobTable.userId],
        splitId = row[JobTable.splitId],
        kind = row[JobTable.kind],
        priority = row[JobTable.priority],
        state = row[JobTable.state],
        phase = row[JobTable.phase],
        workerNodeId = row[JobTable.workerNodeId],
        slotIndex = row[JobTable.slotIndex],
        targetPaths = row[JobTable.targetPaths],
        targetMainlineRevisionId = row[JobTable.targetMainlineRevisionId],
        publishedRevisionId = row[JobTable.publishedRevisionId],
        changedFiles = row[JobTable.changedFiles],
        auditPassed = row[JobTable.auditPassed],
        auditedDeclarations = row[JobTable.auditedDeclarations],
        buildSeedUsed = row[JobTable.buildSeedUsed],
        attempt = row[JobTable.attempt],
        rebaseAttempt = row[JobTable.rebaseAttempt],
        exitCode = row[JobTable.exitCode],
        failureReason = row[JobTable.failureReason],
        logExcerpt = row[JobTable.logExcerpt],
        durationMs = row[JobTable.durationMs],
        prepareMs = row[JobTable.prepareMs],
        buildMs = row[JobTable.buildMs],
        auditMs = row[JobTable.auditMs],
        createdAt = row[JobTable.createdAt],
        startedAt = row[JobTable.startedAt],
        finishedAt = row[JobTable.finishedAt],
    )

    private fun deserialize(row: ResultRow) = JobRecord(
        id = row[JobTable.id].value,
        projectId = row[JobTable.projectId],
        sessionId = row[JobTable.sessionId],
        cardId = row[JobTable.cardId],
        userId = row[JobTable.userId],
        splitId = row[JobTable.splitId],
        kind = row[JobTable.kind],
        priority = row[JobTable.priority],
        state = row[JobTable.state],
        phase = row[JobTable.phase],
        workerNodeId = row[JobTable.workerNodeId],
        slotIndex = row[JobTable.slotIndex],
        targetPaths = row[JobTable.targetPaths],
        targetMainlineRevisionId = row[JobTable.targetMainlineRevisionId],
        publishedRevisionId = row[JobTable.publishedRevisionId],
        manifestFiles = row[JobTable.manifestJson],
        payloadJson = row[JobTable.payloadJson],
        changedFiles = row[JobTable.changedFiles],
        reviewText = row[JobTable.reviewText],
        auditPassed = row[JobTable.auditPassed],
        auditedDeclarations = row[JobTable.auditedDeclarations],
        buildSeedUsed = row[JobTable.buildSeedUsed],
        attempt = row[JobTable.attempt],
        rebaseAttempt = row[JobTable.rebaseAttempt],
        exitCode = row[JobTable.exitCode],
        failureReason = row[JobTable.failureReason],
        logExcerpt = row[JobTable.logExcerpt],
        durationMs = row[JobTable.durationMs],
        prepareMs = row[JobTable.prepareMs],
        buildMs = row[JobTable.buildMs],
        auditMs = row[JobTable.auditMs],
        createdAt = row[JobTable.createdAt],
        startedAt = row[JobTable.startedAt],
        finishedAt = row[JobTable.finishedAt],
    )

    suspend fun create(
        id: JobId,
        projectId: ProjectId,
        sessionId: SessionId,
        cardId: CardId,
        userId: UserId,
        splitId: SplitId? = null,
        kind: JobKind,
        targetPaths: List<String> = emptyList(),
        targetMainlineRevisionId: RevisionId? = null,
        manifestFiles: Map<String, FileEntry>,
        payloadJson: String? = null,
        changedFiles: List<String> = emptyList(),
        reviewText: String? = null,
        rebaseAttempt: Int = 0,
    ): JobRecord = query {
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.sessionId] = sessionId
            it[table.cardId] = cardId
            it[table.userId] = userId
            it[table.splitId] = splitId
            it[table.kind] = kind
            it[table.priority] = kind.defaultPriority()
            it[table.state] = JobState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.targetPaths] = targetPaths
            it[table.targetMainlineRevisionId] = targetMainlineRevisionId
            it[table.manifestJson] = manifestFiles.toSortedMap()
            it[table.payloadJson] = payloadJson
            it[table.changedFiles] = changedFiles
            it[table.reviewText] = reviewText
            it[table.attempt] = 1
            it[table.rebaseAttempt] = rebaseAttempt
            it[table.createdAt] = now
        }
        selectAll().where { table.id eq id }.single().let(::deserialize)
    }

    suspend fun findById(id: JobId): JobRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findSummaryById(id: JobId): JobSummary? = query {
        select(summaryColumns).where { table.id eq id }.singleOrNull()?.let(::deserializeSummary)
    }

    suspend fun listQueued(): List<JobRecord> = query {
        selectAll().where { table.state eq JobState.QUEUED }
            .orderBy(table.priority to SortOrder.DESC, table.createdAt to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listQueuedSummaries(): List<JobSummary> = query {
        select(summaryColumns).where { table.state eq JobState.QUEUED }
            .orderBy(table.priority to SortOrder.DESC, table.createdAt to SortOrder.ASC)
            .map(::deserializeSummary)
    }

    suspend fun listQueuedByKindSummaries(acceptanceOnly: Boolean): List<JobSummary> = query {
        select(summaryColumns).where {
            if (acceptanceOnly) {
                (table.state eq JobState.QUEUED) and (table.kind eq JobKind.ACCEPTANCE)
            } else {
                (table.state eq JobState.QUEUED) and (table.kind neq JobKind.ACCEPTANCE)
            }
        }
            .orderBy(table.priority to SortOrder.DESC, table.createdAt to SortOrder.ASC)
            .map(::deserializeSummary)
    }

    suspend fun listInFlight(): List<JobRecord> = query {
        selectAll().where { table.state inList listOf(JobState.DISPATCHING, JobState.RUNNING) }
            .orderBy(table.priority to SortOrder.DESC, table.createdAt to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listInFlightByWorker(workerNodeId: WorkerNodeId): List<JobRecord> = query {
        selectAll().where {
            (table.workerNodeId eq workerNodeId) and (table.state inList listOf(JobState.DISPATCHING, JobState.RUNNING))
        }.map(::deserialize)
    }

    suspend fun listActiveSummaries(): List<JobSummary> = query {
        select(summaryColumns).where { table.state inList activeStates }
            .orderBy(table.priority to SortOrder.DESC, table.createdAt to SortOrder.ASC)
            .map(::deserializeSummary)
    }

    suspend fun listRecentFinishedSummaries(limit: Int = 80): List<JobSummary> = query {
        select(summaryColumns).where { table.state notInList activeStates }
            .orderBy(table.finishedAt to SortOrder.DESC_NULLS_LAST, table.createdAt to SortOrder.DESC)
            .limit(limit)
            .map(::deserializeSummary)
    }

    suspend fun listSlowestFinishedSummaries(windowHours: Int, acceptanceOnly: Boolean, limit: Int = 12): List<JobSummary> = transactionQuery {
        val kindClause = if (acceptanceOnly) "kind = 'ACCEPTANCE'" else "kind <> 'ACCEPTANCE'"
        val sql = """
            SELECT id
            FROM jobs
            WHERE $kindClause
              AND finished_at IS NOT NULL
              AND finished_at >= NOW() - (? * INTERVAL '1 hour')
            ORDER BY COALESCE(
              duration_ms / 1000.0,
              CASE WHEN started_at IS NOT NULL AND finished_at >= started_at
                   THEN EXTRACT(EPOCH FROM (finished_at - started_at))
                   ELSE EXTRACT(EPOCH FROM (finished_at - created_at)) END
            ) DESC NULLS LAST
            LIMIT ?
        """.trimIndent()
        val ids = mutableListOf<JobId>()
        exec(
            sql,
            args = listOf(IntegerColumnType() to windowHours, IntegerColumnType() to limit),
            explicitStatementType = StatementType.SELECT,
        ) { rs ->
            while (rs.next()) {
                rs.getString("id")?.let { ids += JobId(it) }
            }
        }
        if (ids.isEmpty()) return@transactionQuery emptyList()
        val byId = table.select(summaryColumns).where { table.id inList ids }.map(::deserializeSummary).associateBy { it.id }
        ids.mapNotNull { byId[it] }
    }

    suspend fun listActiveBySession(sessionId: SessionId): List<JobSummary> = query {
        select(summaryColumns).where { (table.sessionId eq sessionId) and (table.state inList activeStates) }
            .orderBy(table.createdAt to SortOrder.ASC)
            .map(::deserializeSummary)
    }

    suspend fun listSummariesBySession(sessionId: SessionId, limit: Int = 30): List<JobSummary> = query {
        select(summaryColumns).where { table.sessionId eq sessionId }
            .orderBy(table.createdAt to SortOrder.DESC)
            .limit(limit)
            .map(::deserializeSummary)
    }

    suspend fun markDispatching(id: JobId, workerNodeId: WorkerNodeId): Boolean = query {
        update({ (table.id eq id) and (table.state eq JobState.QUEUED) }) {
            it[table.state] = JobState.DISPATCHING
            it[table.phase] = JobPhase.SYNCING
            it[table.workerNodeId] = workerNodeId
        } > 0
    }

    suspend fun markRunning(id: JobId, workerNodeId: WorkerNodeId, slotIndex: Int): Boolean = query {
        update({ (table.id eq id) and (table.state inList listOf(JobState.QUEUED, JobState.DISPATCHING)) }) {
            it[table.state] = JobState.RUNNING
            it[table.phase] = JobPhase.SYNCING
            it[table.workerNodeId] = workerNodeId
            it[table.slotIndex] = slotIndex
            it[table.startedAt] = Clock.System.now()
        } > 0
    }

    suspend fun updateProgress(id: JobId, phase: JobPhase, logExcerpt: String) = query {
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.phase] = phase
            it[table.logExcerpt] = logExcerpt
        }
    }

    suspend fun requeue(id: JobId, reason: String? = null): Boolean = query {
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.state] = JobState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.workerNodeId] = null
            it[table.slotIndex] = null
            it[table.attempt] = table.attempt + 1
            it[table.failureReason] = reason
            it[table.startedAt] = null
            it[table.finishedAt] = null
        } > 0
    }

    suspend fun requeueForRebase(
        id: JobId,
        newTargetMainline: RevisionId,
        newManifestFiles: Map<String, FileEntry>,
    ): Boolean = query {
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.state] = JobState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.workerNodeId] = null
            it[table.slotIndex] = null
            it[table.targetMainlineRevisionId] = newTargetMainline
            it[table.manifestJson] = newManifestFiles.toSortedMap()
            it[table.attempt] = table.attempt + 1
            it[table.rebaseAttempt] = table.rebaseAttempt + 1
            it[table.startedAt] = null
            it[table.finishedAt] = null
        } > 0
    }

    suspend fun markFinished(
        id: JobId,
        state: JobState,
        exitCode: Int?,
        failureReason: String?,
        publishedRevisionId: RevisionId? = null,
        auditPassed: Boolean = false,
        auditedDeclarations: Int = 0,
        buildSeedUsed: Boolean = false,
        durationMs: Long? = null,
        prepareMs: Long? = null,
        buildMs: Long? = null,
        auditMs: Long? = null,
        logExcerpt: String? = null,
    ): Boolean = query {
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.state] = state
            it[table.phase] = JobPhase.FINISHED
            it[table.exitCode] = exitCode
            it[table.failureReason] = failureReason
            if (publishedRevisionId != null) it[table.publishedRevisionId] = publishedRevisionId
            it[table.auditPassed] = auditPassed
            it[table.auditedDeclarations] = auditedDeclarations
            it[table.buildSeedUsed] = buildSeedUsed
            if (durationMs != null) it[table.durationMs] = durationMs
            if (prepareMs != null) it[table.prepareMs] = prepareMs
            if (buildMs != null) it[table.buildMs] = buildMs
            if (auditMs != null) it[table.auditMs] = auditMs
            if (logExcerpt != null) it[table.logExcerpt] = logExcerpt
            it[table.manifestJson] = emptyMap()
            it[table.payloadJson] = null
            it[table.finishedAt] = Clock.System.now()
        } > 0
    }

    suspend fun listReferencedBlobsForActive(): Set<String> = query {
        val out = hashSetOf<String>()
        select(table.manifestJson)
            .where { table.state inList activeStates }
            .forEach { row -> row[table.manifestJson].values.forEach { out.add(it.sha256) } }
        out
    }

    /** Full PostgreSQL SQL aggregation for window wait/run/phase latency percentiles (no 500-row JVM truncation). */
    suspend fun queryWindowMetrics(windowHours: Int, acceptanceOnly: Boolean): JobWindowStatsRow = transactionQuery {
        val kindClause = if (acceptanceOnly) "kind = 'ACCEPTANCE'" else "kind <> 'ACCEPTANCE'"
        val sql = """
            WITH w AS (
              SELECT
                state,
                CASE WHEN started_at IS NOT NULL AND started_at >= created_at
                     THEN EXTRACT(EPOCH FROM (started_at - created_at)) ELSE NULL END AS wait_s,
                CASE
                  WHEN duration_ms IS NOT NULL THEN duration_ms / 1000.0
                  WHEN finished_at IS NOT NULL AND started_at IS NOT NULL AND finished_at >= started_at
                       THEN EXTRACT(EPOCH FROM (finished_at - started_at))
                  ELSE NULL
                END AS run_s,
                prepare_ms / 1000.0 AS prepare_s,
                build_ms / 1000.0 AS build_s,
                audit_ms / 1000.0 AS audit_s
              FROM jobs
              WHERE $kindClause
                AND finished_at IS NOT NULL
                AND finished_at >= NOW() - (? * INTERVAL '1 hour')
            )
            SELECT
              COUNT(*)::INT AS total,
              COUNT(*) FILTER (WHERE state = 'PASSED')::INT AS passed,
              COUNT(wait_s)::INT AS wait_n,
              AVG(wait_s) AS wait_mean,
              PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY wait_s) AS wait_p90,
              COUNT(run_s)::INT AS run_n,
              AVG(run_s) AS run_mean,
              PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY run_s) AS run_p90,
              AVG(prepare_s) AS prep_mean,
              AVG(build_s) AS build_mean,
              AVG(audit_s) AS audit_mean
            FROM w
        """.trimIndent()
        var out = JobWindowStatsRow(0, 0, 0, null, null, 0, null, null, null, null, null)
        exec(sql, args = listOf(IntegerColumnType() to windowHours), explicitStatementType = StatementType.SELECT) { rs ->
            if (rs.next()) {
                fun d(col: String): Double? = rs.getObject(col)?.let { (it as Number).toDouble() }
                out = JobWindowStatsRow(
                    total = rs.getInt("total"),
                    passed = rs.getInt("passed"),
                    waitCount = rs.getInt("wait_n"),
                    waitMeanSec = d("wait_mean"),
                    waitP90Sec = d("wait_p90"),
                    runCount = rs.getInt("run_n"),
                    runMeanSec = d("run_mean"),
                    runP90Sec = d("run_p90"),
                    prepareMeanSec = d("prep_mean"),
                    buildMeanSec = d("build_mean"),
                    auditMeanSec = d("audit_mean"),
                )
            }
        }
        out
    }

    suspend fun queryNodeThroughput(windowHours: Int): List<NodeJobThroughputRow> = transactionQuery {
        val sql = """
            SELECT
              worker_node_id,
              COUNT(*)::INT AS total,
              COUNT(*) FILTER (WHERE state = 'PASSED')::INT AS passed,
              AVG(COALESCE(duration_ms / 1000.0,
                CASE WHEN finished_at >= started_at THEN EXTRACT(EPOCH FROM (finished_at - started_at)) ELSE NULL END
              )) AS avg_s,
              PERCENTILE_CONT(0.9) WITHIN GROUP (
                ORDER BY COALESCE(duration_ms / 1000.0,
                  CASE WHEN finished_at >= started_at THEN EXTRACT(EPOCH FROM (finished_at - started_at)) ELSE NULL END
                )
              ) AS p90_s
            FROM jobs
            WHERE finished_at IS NOT NULL
              AND finished_at >= NOW() - (? * INTERVAL '1 hour')
            GROUP BY worker_node_id
            ORDER BY total DESC
        """.trimIndent()
        val list = mutableListOf<NodeJobThroughputRow>()
        exec(sql, args = listOf(IntegerColumnType() to windowHours), explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val wid = rs.getObject("worker_node_id")?.toString()?.let(::WorkerNodeId)
                fun d(col: String): Double? = rs.getObject(col)?.let { (it as Number).toDouble() }
                list += NodeJobThroughputRow(
                    workerNodeId = wid,
                    total = rs.getInt("total"),
                    passed = rs.getInt("passed"),
                    avgDurationSec = d("avg_s"),
                    p90DurationSec = d("p90_s"),
                )
            }
        }
        list
    }
}
