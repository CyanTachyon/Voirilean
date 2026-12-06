package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlin.time.Duration.Companion.hours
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

class Jobs : SqlDao<Jobs.JobTable>(JobTable) {
    object JobTable : IdTable<JobId>("jobs") {
        override val id = jobId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id)
        val sessionId = sessionId("session_id").references(Sessions.SessionTable.id)
        val cardId = cardId("card_id").references(Cards.CardTable.id)
        val userId = userId("user_id").references(Users.UserTable.id)
        val kind = enumerationByName<JobKind>("kind", 24)
        val state = enumerationByName<JobState>("state", 24).default(JobState.QUEUED)
        val phase = enumerationByName<JobPhase>("phase", 24).default(JobPhase.QUEUED)
        val workerNodeId = workerNodeId("worker_node_id").references(WorkerNodes.WorkerNodeTable.id).nullable().index()
        val slotIndex = integer("slot_index").nullable()
        val targetPaths = jsonb("target_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val targetMainlineRevisionSeq = long("target_mainline_revision_seq").nullable()
        val publishedRevisionSeq = long("published_revision_seq").nullable()
        val manifestJson = jsonb("manifest_json", dataJson, MapSerializer(String.serializer(), FileEntry.serializer())).default(emptyMap())
        val payloadJson = text("payload_json").nullable()
        val reviewText = text("review_text").nullable()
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
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val startedAt = timestamp("started_at").nullable()
        val finishedAt = timestamp("finished_at").nullable().index()
        override val primaryKey = PrimaryKey(id)

        init {
            index("ix_jobs_active", false, state, createdAt) {
                state inList listOf(JobState.QUEUED, JobState.DISPATCHING, JobState.RUNNING)
            }
            index("ix_jobs_active_session", false, sessionId) {
                state inList listOf(JobState.QUEUED, JobState.DISPATCHING, JobState.RUNNING)
            }
            index("ix_jobs_session_created", false, sessionId, createdAt)
        }
    }

    private val activeStates = listOf(JobState.QUEUED, JobState.DISPATCHING, JobState.RUNNING)

    private val summaryColumns: List<Expression<*>> = listOf(
        JobTable.id,
        JobTable.projectId,
        JobTable.sessionId,
        JobTable.cardId,
        JobTable.userId,
        JobTable.kind,
        JobTable.state,
        JobTable.phase,
        JobTable.workerNodeId,
        JobTable.slotIndex,
        JobTable.targetPaths,
        JobTable.targetMainlineRevisionSeq,
        JobTable.publishedRevisionSeq,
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
        kind = row[JobTable.kind],
        state = row[JobTable.state],
        phase = row[JobTable.phase],
        workerNodeId = row[JobTable.workerNodeId],
        slotIndex = row[JobTable.slotIndex],
        targetPaths = row[JobTable.targetPaths],
        targetMainlineRevisionSeq = row[JobTable.targetMainlineRevisionSeq],
        publishedRevisionSeq = row[JobTable.publishedRevisionSeq],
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
        kind = row[JobTable.kind],
        state = row[JobTable.state],
        phase = row[JobTable.phase],
        workerNodeId = row[JobTable.workerNodeId],
        slotIndex = row[JobTable.slotIndex],
        targetPaths = row[JobTable.targetPaths],
        targetMainlineRevisionSeq = row[JobTable.targetMainlineRevisionSeq],
        publishedRevisionSeq = row[JobTable.publishedRevisionSeq],
        manifestFiles = row[JobTable.manifestJson],
        payloadJson = row[JobTable.payloadJson],
        reviewText = row[JobTable.reviewText],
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
        kind: JobKind,
        targetPaths: List<String> = emptyList(),
        targetMainlineRevisionSeq: Long? = null,
        manifestFiles: Map<String, FileEntry>,
        payloadJson: String? = null,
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
            it[table.kind] = kind
            it[table.state] = JobState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.targetPaths] = targetPaths
            it[table.targetMainlineRevisionSeq] = targetMainlineRevisionSeq
            it[table.manifestJson] = manifestFiles.toSortedMap()
            it[table.payloadJson] = payloadJson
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

    suspend fun lockForUpdate(id: JobId): JobRecord? = query {
        selectAll().where { table.id eq id }.forUpdate().singleOrNull()?.let(::deserialize)
    }

    suspend fun findSummaryById(id: JobId): JobSummary? = query {
        select(summaryColumns).where { table.id eq id }.singleOrNull()?.let(::deserializeSummary)
    }

    suspend fun listQueuedSummaries(): List<JobSummary> = query {
        select(summaryColumns).where { table.state eq JobState.QUEUED }
            .map(::deserializeSummary)
            .sortedWith(compareByDescending<JobSummary> { it.kind.defaultPriority() }.thenBy { it.createdAt })
    }

    suspend fun listQueuedIdsByKind(acceptanceOnly: Boolean): List<JobId> = query {
        select(table.id, table.kind, table.createdAt).where {
            if (acceptanceOnly) {
                (table.state eq JobState.QUEUED) and (table.kind eq JobKind.ACCEPTANCE)
            } else {
                (table.state eq JobState.QUEUED) and (table.kind neq JobKind.ACCEPTANCE)
            }
        }
            .map { Triple(it[table.id].value, it[table.kind], it[table.createdAt]) }
            .sortedWith(compareByDescending<Triple<JobId, JobKind, kotlinx.datetime.Instant>> { it.second.defaultPriority() }.thenBy { it.third })
            .map { it.first }
    }

    suspend fun listInFlightSummaries(): List<JobSummary> = query {
        select(summaryColumns).where { table.state inList listOf(JobState.DISPATCHING, JobState.RUNNING) }
            .map(::deserializeSummary)
            .sortedWith(compareByDescending<JobSummary> { it.kind.defaultPriority() }.thenBy { it.createdAt })
    }

    suspend fun listInFlightSummariesByWorker(workerNodeId: WorkerNodeId): List<JobSummary> = query {
        select(summaryColumns).where {
            (table.workerNodeId eq workerNodeId) and (table.state inList listOf(JobState.DISPATCHING, JobState.RUNNING))
        }.map(::deserializeSummary)
    }

    suspend fun listActiveIds(): Set<String> = query {
        select(table.id)
            .where { table.state inList activeStates }
            .mapTo(hashSetOf()) { it[table.id].value.value }
    }

    suspend fun listActiveSummaries(): List<JobSummary> = query {
        select(summaryColumns).where { table.state inList activeStates }
            .map(::deserializeSummary)
            .sortedWith(compareByDescending<JobSummary> { it.kind.defaultPriority() }.thenBy { it.createdAt })
    }

    suspend fun listRecentFinishedSummaries(limit: Int = 80): List<JobSummary> = query {
        select(summaryColumns).where { table.state notInList activeStates }
            .orderBy(table.finishedAt to SortOrder.DESC_NULLS_LAST, table.createdAt to SortOrder.DESC)
            .limit(limit)
            .map(::deserializeSummary)
    }

    suspend fun listSlowestFinishedSummaries(windowHours: Int, acceptanceOnly: Boolean, limit: Int = 12): List<JobSummary> = query {
        val cutoff = Clock.System.now() - windowHours.hours
        select(summaryColumns)
            .where {
                val kindPred = if (acceptanceOnly) (table.kind eq JobKind.ACCEPTANCE) else (table.kind neq JobKind.ACCEPTANCE)
                kindPred and table.finishedAt.isNotNull() and (table.finishedAt greaterEq cutoff)
            }
            .orderBy(table.durationMs to SortOrder.DESC_NULLS_LAST, table.finishedAt to SortOrder.DESC)
            .limit(limit)
            .map(::deserializeSummary)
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
        newTargetMainlineSeq: Long,
        newManifestFiles: Map<String, FileEntry>,
    ): Boolean = query {
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.state] = JobState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.workerNodeId] = null
            it[table.slotIndex] = null
            it[table.targetMainlineRevisionSeq] = newTargetMainlineSeq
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
        publishedRevisionSeq: Long? = null,
        buildSeedUsed: Boolean = false,
        durationMs: Long? = null,
        prepareMs: Long? = null,
        buildMs: Long? = null,
        auditMs: Long? = null,
        logExcerpt: String? = null,
    ): Boolean = query {
        val now = Clock.System.now()
        val effectiveDurationMs = durationMs ?: select(table.startedAt)
            .where { (table.id eq id) and (table.state inList activeStates) }
            .singleOrNull()
            ?.get(table.startedAt)
            ?.let { start -> (now - start).inWholeMilliseconds.coerceAtLeast(0L) }
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.state] = state
            it[table.phase] = JobPhase.FINISHED
            it[table.exitCode] = exitCode
            it[table.failureReason] = failureReason
            if (publishedRevisionSeq != null) it[table.publishedRevisionSeq] = publishedRevisionSeq
            it[table.buildSeedUsed] = buildSeedUsed
            if (effectiveDurationMs != null) it[table.durationMs] = effectiveDurationMs
            if (prepareMs != null) it[table.prepareMs] = prepareMs
            if (buildMs != null) it[table.buildMs] = buildMs
            if (auditMs != null) it[table.auditMs] = auditMs
            if (logExcerpt != null) it[table.logExcerpt] = logExcerpt
            it[table.manifestJson] = emptyMap()
            it[table.payloadJson] = null
            it[table.reviewText] = null
            it[table.finishedAt] = now
        } > 0
    }

    suspend fun listReferencedBlobsForActive(): Set<String> = transactionQuery {
        val out = hashSetOf<String>()
        val sql = """
            SELECT DISTINCT e.value->>'sha256' AS sha
            FROM jobs, jsonb_each(manifest_json) AS e
            WHERE state IN ('QUEUED', 'DISPATCHING', 'RUNNING')
              AND e.value->>'sha256' IS NOT NULL
        """.trimIndent()
        exec(sql, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                rs.getString("sha")?.let { out.add(it) }
            }
        }
        out
    }

    /** Single-scan PostgreSQL SQL aggregation for all (1h, 24h, 168h) window wait/run/phase latency percentiles. */
    suspend fun queryWindowMetricsAll(windowHours: List<Int>): Map<Int, Pair<JobWindowStatsRow, JobWindowStatsRow>> = transactionQuery {
        val maxHours = windowHours.maxOrNull() ?: 168
        val sql = """
            WITH base AS (
              SELECT
                (kind = 'ACCEPTANCE') AS is_formal,
                state,
                finished_at,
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
              WHERE finished_at IS NOT NULL
                AND finished_at >= NOW() - (? * INTERVAL '1 hour')
            ),
            win(h) AS (VALUES (1), (24), (168))
            SELECT
              win.h AS h,
              base.is_formal AS is_formal,
              COUNT(*)::INT AS total,
              COUNT(*) FILTER (WHERE base.state = 'PASSED')::INT AS passed,
              COUNT(base.wait_s)::INT AS wait_n,
              AVG(base.wait_s) AS wait_mean,
              PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY base.wait_s) AS wait_p90,
              COUNT(base.run_s)::INT AS run_n,
              AVG(base.run_s) AS run_mean,
              PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY base.run_s) AS run_p90,
              AVG(base.prepare_s) AS prep_mean,
              AVG(base.build_s) AS build_mean,
              AVG(base.audit_s) AS audit_mean
            FROM win
            JOIN base ON base.finished_at >= NOW() - (win.h * INTERVAL '1 hour')
            GROUP BY win.h, base.is_formal
        """.trimIndent()
        val empty = JobWindowStatsRow(0, 0, 0, null, null, 0, null, null, null, null, null)
        val out = windowHours.associateWith { empty to empty }.toMutableMap()
        exec(sql, args = listOf(IntegerColumnType() to maxHours), explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val h = rs.getInt("h")
                if (h !in out) continue
                fun d(col: String): Double? = rs.getObject(col)?.let { (it as Number).toDouble() }
                val row = JobWindowStatsRow(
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
                val prev = out[h]!!
                out[h] = if (rs.getBoolean("is_formal")) row to prev.second else prev.first to row
            }
        }
        out
    }

    /** Single-scan PostgreSQL SQL aggregation for node throughput across all (1h, 24h, 168h) windows. */
    suspend fun queryNodeThroughputAll(windowHours: List<Int>): Map<Int, List<NodeJobThroughputRow>> = transactionQuery {
        val maxHours = windowHours.maxOrNull() ?: 168
        val sql = """
            WITH base AS (
              SELECT
                worker_node_id,
                state,
                finished_at,
                COALESCE(duration_ms / 1000.0,
                  CASE WHEN finished_at >= started_at THEN EXTRACT(EPOCH FROM (finished_at - started_at)) ELSE NULL END
                ) AS eff_s
              FROM jobs
              WHERE finished_at IS NOT NULL
                AND finished_at >= NOW() - (? * INTERVAL '1 hour')
            ),
            win(h) AS (VALUES (1), (24), (168))
            SELECT
              win.h AS h,
              base.worker_node_id,
              COUNT(*)::INT AS total,
              COUNT(*) FILTER (WHERE base.state = 'PASSED')::INT AS passed,
              AVG(base.eff_s) AS avg_s,
              PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY base.eff_s) AS p90_s
            FROM win
            JOIN base ON base.finished_at >= NOW() - (win.h * INTERVAL '1 hour')
            GROUP BY win.h, base.worker_node_id
            ORDER BY win.h, total DESC
        """.trimIndent()
        val out = windowHours.associateWith { mutableListOf<NodeJobThroughputRow>() }
        exec(sql, args = listOf(IntegerColumnType() to maxHours), explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val h = rs.getInt("h")
                val bucket = out[h] ?: continue
                val wid = rs.getObject("worker_node_id")?.toString()?.let(::WorkerNodeId)
                fun d(col: String): Double? = rs.getObject(col)?.let { (it as Number).toDouble() }
                bucket += NodeJobThroughputRow(
                    workerNodeId = wid,
                    total = rs.getInt("total"),
                    passed = rs.getInt("passed"),
                    avgDurationSec = d("avg_s"),
                    p90DurationSec = d("p90_s"),
                )
            }
        }
        out
    }
}
