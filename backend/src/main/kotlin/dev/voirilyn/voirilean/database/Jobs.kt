package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.Slice
import dev.voirilyn.voirilean.database.utils.asSlice
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.jobs.JobAttemptProgressTracker
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.plus
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.KotlinInstantColumnType
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import org.jetbrains.exposed.sql.statements.StatementType

data class CreatedJobInfo(
    val id: JobId,
    val state: JobState,
    val targetMainlineRevisionSeq: Long?,
    val createdAt: Instant,
)

class Jobs : SqlDao<Jobs.JobTable>(JobTable) {
    object JobTable : IdTable<JobId>("jobs") {
        override val id = jobId("id").entityId()
        val sessionId = sessionId("session_id").references(Sessions.SessionTable.id).nullable()
        val projectId = projectId("project_id")
            .references(Projects.ProjectTable.id, onDelete = ReferenceOption.CASCADE)
            .nullable()
        val triggeredByUserId = userId("triggered_by_user_id")
            .references(Users.UserTable.id, onDelete = ReferenceOption.SET_NULL)
            .nullable()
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
        val attemptHistoryJson = jsonb("attempt_history_json", dataJson, ListSerializer(JobAttemptRecord.serializer())).default(emptyList())
        override val primaryKey = PrimaryKey(id)

        init {
            index("ix_jobs_active", false, state, createdAt) {
                state inList listOf(JobState.QUEUED, JobState.DISPATCHING, JobState.RUNNING)
            }
            index("ix_jobs_active_session", false, sessionId) {
                state inList listOf(JobState.QUEUED, JobState.DISPATCHING, JobState.RUNNING)
            }
            index("ix_jobs_session_created", false, sessionId, createdAt)
            index("ix_jobs_project_kind_created", false, projectId, kind, createdAt)
        }
    }

    override fun onTableInitialized(tx: Transaction) {
        tx.exec("ALTER TABLE jobs ALTER COLUMN session_id DROP NOT NULL")
        tx.exec("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS attempt_history_json JSONB NOT NULL DEFAULT '[]'::jsonb")
        tx.exec(
            """
            UPDATE jobs j
            SET project_id = s.project_id,
                triggered_by_user_id = COALESCE(j.triggered_by_user_id, s.user_id)
            FROM sessions s
            WHERE j.session_id = s.id AND j.project_id IS NULL
            """.trimIndent()
        )
    }

    private val activeStates = listOf(JobState.QUEUED, JobState.DISPATCHING, JobState.RUNNING)

    private val jobsWithSession: Join =
        JobTable.leftJoin(Sessions.SessionTable, { JobTable.sessionId }, { Sessions.SessionTable.id })

    private val summaryColumnsNoLog: List<Expression<*>> = listOf(
        JobTable.id,
        JobTable.projectId,
        JobTable.triggeredByUserId,
        Sessions.SessionTable.projectId,
        JobTable.sessionId,
        Sessions.SessionTable.cardId,
        Sessions.SessionTable.userId,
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
        JobTable.durationMs,
        JobTable.prepareMs,
        JobTable.buildMs,
        JobTable.auditMs,
        JobTable.createdAt,
        JobTable.startedAt,
        JobTable.finishedAt,
    )

    private val summaryColumns: List<Expression<*>> = summaryColumnsNoLog + JobTable.logExcerpt

    private val recordJobColumns: List<Expression<*>> = listOf(
        JobTable.id,
        JobTable.projectId,
        JobTable.triggeredByUserId,
        JobTable.sessionId,
        JobTable.kind,
        JobTable.state,
        JobTable.workerNodeId,
        JobTable.targetPaths,
        JobTable.targetMainlineRevisionSeq,
        JobTable.manifestJson,
        JobTable.payloadJson,
        JobTable.reviewText,
        JobTable.attempt,
        JobTable.rebaseAttempt,
    )

    private val recordColumns: List<Expression<*>> =
        recordJobColumns + listOf(
            Sessions.SessionTable.projectId,
            Sessions.SessionTable.cardId,
            Sessions.SessionTable.userId,
        )

    private fun deserializeSummary(row: ResultRow, includeLog: Boolean = true): JobSummary {
        val sessId = row[JobTable.sessionId]
        val projectId = row[JobTable.projectId]
            ?: if (sessId != null) row[Sessions.SessionTable.projectId]
            else error("Job ${row[JobTable.id].value} missing project_id")
        val cardId = if (sessId != null) row[Sessions.SessionTable.cardId] else null
        val userId = row[JobTable.triggeredByUserId]
            ?: if (sessId != null) row[Sessions.SessionTable.userId] else null
        return JobSummary(
            id = row[JobTable.id].value,
            projectId = projectId,
            sessionId = sessId,
            cardId = cardId,
            userId = userId,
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
            logExcerpt = if (includeLog) row[JobTable.logExcerpt] else "",
            durationMs = row[JobTable.durationMs],
            prepareMs = row[JobTable.prepareMs],
            buildMs = row[JobTable.buildMs],
            auditMs = row[JobTable.auditMs],
            createdAt = row[JobTable.createdAt],
            startedAt = row[JobTable.startedAt],
            finishedAt = row[JobTable.finishedAt],
        )
    }

    private fun deserializeRecordFromParts(
        jobRow: ResultRow,
        projectId: ProjectId,
        cardId: CardId?,
        userId: UserId?,
    ) = JobRecord(
        id = jobRow[JobTable.id].value,
        projectId = projectId,
        sessionId = jobRow[JobTable.sessionId],
        cardId = cardId,
        userId = userId,
        kind = jobRow[JobTable.kind],
        state = jobRow[JobTable.state],
        workerNodeId = jobRow[JobTable.workerNodeId],
        targetPaths = jobRow[JobTable.targetPaths],
        targetMainlineRevisionSeq = jobRow[JobTable.targetMainlineRevisionSeq],
        manifestFiles = jobRow[JobTable.manifestJson],
        payloadJson = jobRow[JobTable.payloadJson],
        reviewText = jobRow[JobTable.reviewText],
        attempt = jobRow[JobTable.attempt],
        rebaseAttempt = jobRow[JobTable.rebaseAttempt],
    )

    private fun deserialize(row: ResultRow): JobRecord {
        val sessId = row[JobTable.sessionId]
        val projectId = row[JobTable.projectId]
            ?: if (sessId != null) row[Sessions.SessionTable.projectId]
            else error("Job ${row[JobTable.id].value} missing project_id")
        val cardId = if (sessId != null) row[Sessions.SessionTable.cardId] else null
        val userId = row[JobTable.triggeredByUserId]
            ?: if (sessId != null) row[Sessions.SessionTable.userId] else null
        return deserializeRecordFromParts(
            jobRow = row,
            projectId = projectId,
            cardId = cardId,
            userId = userId,
        )
    }

    suspend fun create(
        id: JobId,
        projectId: ProjectId,
        sessionId: SessionId? = null,
        userId: UserId? = null,
        kind: JobKind,
        targetPaths: List<String> = emptyList(),
        targetMainlineRevisionSeq: Long? = null,
        manifestFiles: Map<String, FileEntry> = emptyMap(),
        payloadJson: String? = null,
        reviewText: String? = null,
        rebaseAttempt: Int = 0,
    ): CreatedJobInfo = query {
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.sessionId] = sessionId
            it[table.triggeredByUserId] = userId
            it[table.kind] = kind
            it[table.state] = JobState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.targetPaths] = targetPaths
            it[table.targetMainlineRevisionSeq] = targetMainlineRevisionSeq
            it[table.manifestJson] = manifestFiles
            it[table.payloadJson] = payloadJson
            it[table.reviewText] = reviewText
            it[table.attempt] = 1
            it[table.rebaseAttempt] = rebaseAttempt
            it[table.createdAt] = now
            it[table.attemptHistoryJson] = listOf(
                JobAttemptRecord(
                    attempt = 1,
                    rebaseAttempt = rebaseAttempt,
                    state = "queued",
                    phase = "queued",
                    createdAt = now.epochSeconds,
                    steps = JobAttemptProgressTracker.defaultStepsForKind(kind, now.epochSeconds),
                )
            )
        }
        CreatedJobInfo(
            id = id,
            state = JobState.QUEUED,
            targetMainlineRevisionSeq = targetMainlineRevisionSeq,
            createdAt = now,
        )
    }

    suspend fun findById(id: JobId): JobRecord? = query {
        jobsWithSession.select(recordColumns).where { JobTable.id eq id }.singleOrNull()?.let(::deserialize)
    }

    /** Locks ONLY the `jobs` row (preserving `projects -> jobs -> sessions` lock order), then reads immutable session keys if present. */
    suspend fun lockForUpdate(id: JobId): JobRecord? = query {
        val jobRow = select(recordJobColumns).where { table.id eq id }.forUpdate().singleOrNull() ?: return@query null
        val sessId = jobRow[JobTable.sessionId]
        val sessRow = sessId?.let { sid ->
            Sessions.SessionTable
                .select(Sessions.SessionTable.projectId, Sessions.SessionTable.cardId, Sessions.SessionTable.userId)
                .where { Sessions.SessionTable.id eq sid }
                .singleOrNull()
        }
        val projectId = jobRow[JobTable.projectId]
            ?: sessRow?.get(Sessions.SessionTable.projectId)
            ?: error("Job ${id.value} missing project_id")
        val cardId = sessRow?.get(Sessions.SessionTable.cardId)
        val userId = jobRow[JobTable.triggeredByUserId] ?: sessRow?.get(Sessions.SessionTable.userId)
        deserializeRecordFromParts(
            jobRow = jobRow,
            projectId = projectId,
            cardId = cardId,
            userId = userId,
        )
    }

    suspend fun findSummaryById(id: JobId, includeLog: Boolean = true): JobSummary? = query {
        val cols = if (includeLog) summaryColumns else summaryColumnsNoLog
        jobsWithSession.select(cols).where { JobTable.id eq id }.singleOrNull()?.let { deserializeSummary(it, includeLog = includeLog) }
    }

    suspend fun listQueuedSummaries(): List<JobSummary> = query {
        jobsWithSession.select(summaryColumnsNoLog).where { JobTable.state eq JobState.QUEUED }
            .map { deserializeSummary(it, includeLog = false) }
            .sortedWith(compareByDescending<JobSummary> { it.kind.defaultPriority() }.thenBy { it.createdAt })
    }

    suspend fun listInFlightSummaries(): List<JobSummary> = query {
        jobsWithSession.select(summaryColumnsNoLog).where { JobTable.state inList listOf(JobState.DISPATCHING, JobState.RUNNING) }
            .map { deserializeSummary(it, includeLog = false) }
            .sortedWith(compareByDescending<JobSummary> { it.kind.defaultPriority() }.thenBy { it.createdAt })
    }

    suspend fun listInFlightSummariesByWorker(workerNodeId: WorkerNodeId): List<JobSummary> = query {
        jobsWithSession.select(summaryColumnsNoLog).where {
            (JobTable.workerNodeId eq workerNodeId) and (JobTable.state inList listOf(JobState.DISPATCHING, JobState.RUNNING))
        }.map { deserializeSummary(it, includeLog = false) }
    }

    suspend fun listInFlightAcceptanceProjectIds(): Set<ProjectId> = query {
        jobsWithSession
            .select(JobTable.projectId, JobTable.sessionId, Sessions.SessionTable.projectId)
            .where {
                (JobTable.kind eq JobKind.ACCEPTANCE) and
                    (JobTable.state inList listOf(JobState.DISPATCHING, JobState.RUNNING))
            }
            .mapNotNullTo(hashSetOf()) { row ->
                row[JobTable.projectId] ?: if (row[JobTable.sessionId] != null) row[Sessions.SessionTable.projectId] else null
            }
    }

    suspend fun hasInFlightAcceptanceForProject(
        projectId: ProjectId,
        excludeJobId: JobId? = null,
    ): Boolean = query {
        jobsWithSession
            .select(JobTable.id)
            .where {
                val base = ((JobTable.projectId eq projectId) or (Sessions.SessionTable.projectId eq projectId)) and
                    (JobTable.kind eq JobKind.ACCEPTANCE) and
                    (JobTable.state inList listOf(JobState.DISPATCHING, JobState.RUNNING))
                if (excludeJobId != null) base and (JobTable.id neq excludeJobId) else base
            }
            .limit(1)
            .any()
    }

    suspend fun findActiveRebuildForProject(projectId: ProjectId): JobSummary? = query {
        jobsWithSession
            .select(summaryColumnsNoLog)
            .where {
                (JobTable.projectId eq projectId) and
                    (JobTable.kind eq JobKind.REBUILD) and
                    (JobTable.state inList activeStates)
            }
            .orderBy(JobTable.createdAt to SortOrder.DESC)
            .limit(1)
            .singleOrNull()
            ?.let { deserializeSummary(it, includeLog = false) }
    }

    /**
     * Returns `(activeRebuild, latestFinishedRebuild)` per project across all projects
     * in a single lightweight query without loading log excerpts.
     */
    suspend fun findRebuildStatusByProjectMap(projectId: ProjectId? = null): Map<ProjectId, Pair<JobSummary?, JobSummary?>> = query {
        val activeByProject = linkedMapOf<ProjectId, JobSummary>()
        val latestFinishedByProject = linkedMapOf<ProjectId, JobSummary>()
        val rows = jobsWithSession
            .select(summaryColumnsNoLog)
            .where {
                if (projectId != null) {
                    (JobTable.kind eq JobKind.REBUILD) and (JobTable.projectId eq projectId)
                } else {
                    JobTable.kind eq JobKind.REBUILD
                }
            }
            .orderBy(JobTable.createdAt to SortOrder.DESC)
        for (row in rows) {
            val summary = deserializeSummary(row, includeLog = false)
            if (!summary.state.isTerminal()) {
                activeByProject.putIfAbsent(summary.projectId, summary)
            } else {
                latestFinishedByProject.putIfAbsent(summary.projectId, summary)
            }
        }
        val allKeys = activeByProject.keys + latestFinishedByProject.keys
        allKeys.associateWith { pid -> activeByProject[pid] to latestFinishedByProject[pid] }
    }

    suspend fun listActiveIds(): Set<String> = query {
        select(table.id)
            .where { table.state inList activeStates }
            .mapTo(hashSetOf()) { it[table.id].value.value }
    }

    suspend fun listActiveSummaries(includeLog: Boolean = true): List<JobSummary> = query {
        val cols = if (includeLog) summaryColumns else summaryColumnsNoLog
        jobsWithSession.select(cols).where { JobTable.state inList activeStates }
            .map { deserializeSummary(it, includeLog = includeLog) }
            .sortedWith(compareByDescending<JobSummary> { it.kind.defaultPriority() }.thenBy { it.createdAt })
    }

    suspend fun listFinishedSummariesSlice(
        begin: Long = 0L,
        count: Int = 50,
        projectId: ProjectId? = null,
    ): Slice<JobSummary> = query {
        jobsWithSession.select(summaryColumnsNoLog)
            .where {
                val base = (JobTable.state notInList activeStates) and JobTable.finishedAt.isNotNull()
                if (projectId != null) base and ((JobTable.projectId eq projectId) or (Sessions.SessionTable.projectId eq projectId)) else base
            }
            .orderBy(JobTable.finishedAt to SortOrder.DESC, JobTable.id to SortOrder.DESC)
            .asSlice(begin, count)
            .map { deserializeSummary(it, includeLog = false) }
    }

    suspend fun listSlowestFinishedSummaries(
        windowHours: Int,
        acceptanceOnly: Boolean,
        limit: Int = 12,
        now: Instant = Clock.System.now(),
    ): List<JobSummary> = query {
        val cutoff = now - windowHours.hours
        jobsWithSession.select(summaryColumnsNoLog)
            .where {
                val kindPred = if (acceptanceOnly) (JobTable.kind eq JobKind.ACCEPTANCE) else (JobTable.kind neq JobKind.ACCEPTANCE)
                kindPred and JobTable.finishedAt.isNotNull() and (JobTable.finishedAt greaterEq cutoff)
            }
            .orderBy(JobTable.durationMs to SortOrder.DESC_NULLS_LAST, JobTable.finishedAt to SortOrder.DESC)
            .limit(limit)
            .map { deserializeSummary(it, includeLog = false) }
    }

    suspend fun hasActiveBySession(sessionId: SessionId): Boolean = query {
        select(table.id)
            .where { (table.sessionId eq sessionId) and (table.state inList activeStates) }
            .limit(1)
            .any()
    }

    suspend fun listActiveBySession(sessionId: SessionId): List<JobSummary> = query {
        jobsWithSession.select(summaryColumnsNoLog).where { (JobTable.sessionId eq sessionId) and (JobTable.state inList activeStates) }
            .orderBy(JobTable.createdAt to SortOrder.ASC)
            .map { deserializeSummary(it, includeLog = false) }
    }

    suspend fun listSummariesBySession(sessionId: SessionId, limit: Int = 30): List<JobSummary> = query {
        jobsWithSession.select(summaryColumns).where { JobTable.sessionId eq sessionId }
            .orderBy(JobTable.createdAt to SortOrder.DESC)
            .limit(limit)
            .map { deserializeSummary(it, includeLog = true) }
    }

    suspend fun findAttemptHistory(id: JobId): List<JobAttemptRecord> = query {
        select(table.attemptHistoryJson)
            .where { table.id eq id }
            .singleOrNull()
            ?.get(table.attemptHistoryJson)
            .orEmpty()
    }

    private fun readHistoryMetaInTx(id: JobId): Triple<JobKind, Pair<Int, Int>, Pair<Instant, List<JobAttemptRecord>>>? {
        val row = JobTable.select(JobTable.kind, JobTable.attempt, JobTable.rebaseAttempt, JobTable.createdAt, JobTable.attemptHistoryJson)
            .where { JobTable.id eq id }
            .singleOrNull() ?: return null
        return Triple(
            row[JobTable.kind],
            row[JobTable.attempt] to row[JobTable.rebaseAttempt],
            row[JobTable.createdAt] to row[JobTable.attemptHistoryJson],
        )
    }

    private fun ensureCurrentAttempt(
        history: List<JobAttemptRecord>,
        kind: JobKind,
        attempt: Int,
        rebaseAttempt: Int,
        createdAtSec: Long,
    ): MutableList<JobAttemptRecord> {
        val list = history.toMutableList()
        if (list.none { it.attempt == attempt }) {
            list.add(
                JobAttemptRecord(
                    attempt = attempt,
                    rebaseAttempt = rebaseAttempt,
                    state = "queued",
                    phase = "queued",
                    createdAt = createdAtSec,
                    steps = JobAttemptProgressTracker.defaultStepsForKind(kind, createdAtSec),
                )
            )
        }
        return list
    }

    suspend fun markDispatching(id: JobId, workerNodeId: WorkerNodeId, workerNodeName: String? = null): Boolean = query {
        val meta = readHistoryMetaInTx(id)
        val updatedHistory = meta?.let { (kind, attempts, rest) ->
            val (attemptNo, rebaseNo) = attempts
            val (createdAt, history) = rest
            val list = ensureCurrentAttempt(history, kind, attemptNo, rebaseNo, createdAt.epochSeconds)
            val idx = list.indexOfLast { it.attempt == attemptNo }
            if (idx >= 0) {
                list[idx] = list[idx].copy(
                    state = "dispatching",
                    phase = "syncing",
                    workerNodeId = workerNodeId.value,
                    workerNodeName = workerNodeName ?: list[idx].workerNodeName,
                )
            }
            list
        }
        update({ (table.id eq id) and (table.state eq JobState.QUEUED) }) {
            it[table.state] = JobState.DISPATCHING
            it[table.phase] = JobPhase.SYNCING
            it[table.workerNodeId] = workerNodeId
            if (updatedHistory != null) it[table.attemptHistoryJson] = updatedHistory
        } > 0
    }

    suspend fun markDispatchingWithCandidate(
        id: JobId,
        workerNodeId: WorkerNodeId,
        newTargetMainlineSeq: Long? = null,
        newManifestFiles: Map<String, FileEntry>? = null,
        newPayloadJson: String? = null,
        updatePayload: Boolean = false,
        workerNodeName: String? = null,
    ): Boolean = query {
        val meta = readHistoryMetaInTx(id)
        val updatedHistory = meta?.let { (kind, attempts, rest) ->
            val (attemptNo, rebaseNo) = attempts
            val (createdAt, history) = rest
            val list = ensureCurrentAttempt(history, kind, attemptNo, rebaseNo, createdAt.epochSeconds)
            val idx = list.indexOfLast { it.attempt == attemptNo }
            if (idx >= 0) {
                list[idx] = list[idx].copy(
                    state = "dispatching",
                    phase = "syncing",
                    workerNodeId = workerNodeId.value,
                    workerNodeName = workerNodeName ?: list[idx].workerNodeName,
                )
            }
            list
        }
        update({ (table.id eq id) and (table.state eq JobState.QUEUED) }) {
            it[table.state] = JobState.DISPATCHING
            it[table.phase] = JobPhase.SYNCING
            it[table.workerNodeId] = workerNodeId
            if (newTargetMainlineSeq != null) {
                it[table.targetMainlineRevisionSeq] = newTargetMainlineSeq
            }
            if (newManifestFiles != null) {
                it[table.manifestJson] = newManifestFiles
            }
            if (updatePayload) {
                it[table.payloadJson] = newPayloadJson
            }
            if (updatedHistory != null) it[table.attemptHistoryJson] = updatedHistory
        } > 0
    }

    suspend fun markRunning(
        id: JobId,
        workerNodeId: WorkerNodeId,
        slotIndex: Int,
        workerNodeName: String? = null,
        logStartOffset: Long = 0L,
        initialSteps: List<JobStepRecord>? = null,
    ): Boolean = query {
        val now = Clock.System.now()
        val meta = readHistoryMetaInTx(id)
        val updatedHistory = meta?.let { (kind, attempts, rest) ->
            val (attemptNo, rebaseNo) = attempts
            val (createdAt, history) = rest
            val list = ensureCurrentAttempt(history, kind, attemptNo, rebaseNo, createdAt.epochSeconds)
            val idx = list.indexOfLast { it.attempt == attemptNo }
            if (idx >= 0) {
                val cur = list[idx]
                val nextSteps = initialSteps ?: cur.steps.map { step ->
                    if (step.key == "queue" && step.status != "passed") {
                        val started = step.startedAt ?: cur.createdAt
                        step.copy(
                            status = "passed",
                            finishedAt = now.epochSeconds,
                            durationMs = ((now.epochSeconds - started) * 1000L).coerceAtLeast(0L),
                        )
                    } else step
                }
                list[idx] = cur.copy(
                    state = "running",
                    phase = "syncing",
                    workerNodeId = workerNodeId.value,
                    workerNodeName = workerNodeName ?: cur.workerNodeName,
                    slotIndex = slotIndex,
                    startedAt = now.epochSeconds,
                    logStartOffset = if (logStartOffset > 0L) logStartOffset else cur.logStartOffset,
                    steps = nextSteps,
                )
            }
            list
        }
        update({ (table.id eq id) and (table.state inList listOf(JobState.QUEUED, JobState.DISPATCHING)) }) {
            it[table.state] = JobState.RUNNING
            it[table.phase] = JobPhase.SYNCING
            it[table.workerNodeId] = workerNodeId
            it[table.slotIndex] = slotIndex
            it[table.startedAt] = now
            if (updatedHistory != null) it[table.attemptHistoryJson] = updatedHistory
        } > 0
    }

    suspend fun updateProgress(
        id: JobId,
        phase: JobPhase,
        logExcerpt: String,
        attemptSteps: List<JobStepRecord>? = null,
    ) = query {
        val updatedHistory = if (attemptSteps != null) {
            readHistoryMetaInTx(id)?.let { (kind, attempts, rest) ->
                val (attemptNo, rebaseNo) = attempts
                val (createdAt, history) = rest
                val list = ensureCurrentAttempt(history, kind, attemptNo, rebaseNo, createdAt.epochSeconds)
                val idx = list.indexOfLast { it.attempt == attemptNo }
                if (idx >= 0) {
                    list[idx] = list[idx].copy(
                        phase = phase.name.lowercase(),
                        steps = attemptSteps,
                    )
                }
                list
            }
        } else null
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.phase] = phase
            it[table.logExcerpt] = logExcerpt
            if (updatedHistory != null) it[table.attemptHistoryJson] = updatedHistory
        }
    }

    suspend fun requeue(
        id: JobId,
        reason: String? = null,
        logEndOffset: Long? = null,
        attemptSteps: List<JobStepRecord>? = null,
    ): Boolean = query {
        val now = Clock.System.now()
        val meta = readHistoryMetaInTx(id)
        val updatedHistory = meta?.let { (kind, attempts, rest) ->
            val (attemptNo, rebaseNo) = attempts
            val (createdAt, history) = rest
            val list = ensureCurrentAttempt(history, kind, attemptNo, rebaseNo, createdAt.epochSeconds)
            val idx = list.indexOfLast { it.attempt == attemptNo }
            if (idx >= 0) {
                val cur = list[idx]
                val finalSteps = JobAttemptProgressTracker.finalizeRequeuedSteps(
                    steps = attemptSteps ?: cur.steps,
                    reason = reason,
                    isRebase = false,
                    nowSec = now.epochSeconds,
                )
                val durMs = cur.startedAt?.let { ((now.epochSeconds - it) * 1000L).coerceAtLeast(0L) }
                list[idx] = cur.copy(
                    state = "requeued",
                    finishedAt = now.epochSeconds,
                    durationMs = cur.durationMs ?: durMs,
                    failureReason = reason ?: cur.failureReason,
                    logEndOffset = logEndOffset ?: cur.logEndOffset,
                    steps = finalSteps,
                )
            }
            list.add(
                JobAttemptRecord(
                    attempt = attemptNo + 1,
                    rebaseAttempt = rebaseNo,
                    state = "queued",
                    phase = "queued",
                    logStartOffset = logEndOffset ?: 0L,
                    createdAt = now.epochSeconds,
                    steps = JobAttemptProgressTracker.defaultStepsForKind(kind, now.epochSeconds),
                )
            )
            list
        }
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.state] = JobState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.workerNodeId] = null
            it[table.slotIndex] = null
            it[table.attempt] = table.attempt + 1
            it[table.failureReason] = reason
            it[table.logExcerpt] = ""
            it[table.startedAt] = null
            it[table.finishedAt] = null
            if (updatedHistory != null) it[table.attemptHistoryJson] = updatedHistory
        } > 0
    }

    suspend fun requeueForRebase(
        id: JobId,
        newTargetMainlineSeq: Long,
        newManifestFiles: Map<String, FileEntry>,
        newPayloadJson: String? = null,
        updatePayload: Boolean = false,
        logEndOffset: Long? = null,
        attemptSteps: List<JobStepRecord>? = null,
    ): Boolean = query {
        val now = Clock.System.now()
        val rebaseReason = "主线代码已推进至 Rev #$newTargetMainlineSeq，自动重新变基重验"
        val meta = readHistoryMetaInTx(id)
        val updatedHistory = meta?.let { (kind, attempts, rest) ->
            val (attemptNo, rebaseNo) = attempts
            val (createdAt, history) = rest
            val list = ensureCurrentAttempt(history, kind, attemptNo, rebaseNo, createdAt.epochSeconds)
            val idx = list.indexOfLast { it.attempt == attemptNo }
            if (idx >= 0) {
                val cur = list[idx]
                val finalSteps = JobAttemptProgressTracker.finalizeRequeuedSteps(
                    steps = attemptSteps ?: cur.steps,
                    reason = rebaseReason,
                    isRebase = true,
                    nowSec = now.epochSeconds,
                )
                val durMs = cur.startedAt?.let { ((now.epochSeconds - it) * 1000L).coerceAtLeast(0L) }
                list[idx] = cur.copy(
                    state = "requeued",
                    finishedAt = now.epochSeconds,
                    durationMs = cur.durationMs ?: durMs,
                    failureReason = rebaseReason,
                    logEndOffset = logEndOffset ?: cur.logEndOffset,
                    steps = finalSteps,
                )
            }
            list.add(
                JobAttemptRecord(
                    attempt = attemptNo + 1,
                    rebaseAttempt = rebaseNo + 1,
                    state = "queued",
                    phase = "queued",
                    logStartOffset = logEndOffset ?: 0L,
                    createdAt = now.epochSeconds,
                    steps = JobAttemptProgressTracker.defaultStepsForKind(kind, now.epochSeconds),
                )
            )
            list
        }
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.state] = JobState.QUEUED
            it[table.phase] = JobPhase.QUEUED
            it[table.workerNodeId] = null
            it[table.slotIndex] = null
            it[table.targetMainlineRevisionSeq] = newTargetMainlineSeq
            it[table.manifestJson] = newManifestFiles
            if (updatePayload) {
                it[table.payloadJson] = newPayloadJson
            }
            it[table.attempt] = table.attempt + 1
            it[table.rebaseAttempt] = table.rebaseAttempt + 1
            it[table.logExcerpt] = ""
            it[table.startedAt] = null
            it[table.finishedAt] = null
            if (updatedHistory != null) it[table.attemptHistoryJson] = updatedHistory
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
        logEndOffset: Long? = null,
        attemptSteps: List<JobStepRecord>? = null,
    ): Boolean = query {
        val now = Clock.System.now()
        val effectiveDurationMs = durationMs ?: select(table.startedAt)
            .where { (table.id eq id) and (table.state inList activeStates) }
            .singleOrNull()
            ?.get(table.startedAt)
            ?.let { start -> (now - start).inWholeMilliseconds.coerceAtLeast(0L) }
        val meta = readHistoryMetaInTx(id)
        val updatedHistory = meta?.let { (kind, attempts, rest) ->
            val (attemptNo, rebaseNo) = attempts
            val (createdAt, history) = rest
            val list = ensureCurrentAttempt(history, kind, attemptNo, rebaseNo, createdAt.epochSeconds)
            val idx = list.indexOfLast { it.attempt == attemptNo }
            if (idx >= 0) {
                val cur = list[idx]
                val finalStateLabel = when (state) {
                    JobState.PASSED -> if (kind.isFormalAcceptance()) "integrated" else "passed"
                    JobState.FAILED -> "failed"
                    JobState.RESOURCE_FAILED -> "resource_failed"
                    JobState.CANCELLED -> "cancelled"
                    else -> state.name.lowercase()
                }
                val finalSteps = JobAttemptProgressTracker.finalizeSteps(
                    steps = attemptSteps ?: cur.steps,
                    finalState = state,
                    failureReason = failureReason,
                    nowSec = now.epochSeconds,
                )
                list[idx] = cur.copy(
                    state = finalStateLabel,
                    phase = "finished",
                    buildSeedUsed = buildSeedUsed,
                    exitCode = exitCode,
                    failureReason = failureReason,
                    logEndOffset = logEndOffset ?: cur.logEndOffset,
                    finishedAt = now.epochSeconds,
                    durationMs = effectiveDurationMs ?: cur.durationMs,
                    prepareMs = prepareMs ?: cur.prepareMs,
                    buildMs = buildMs ?: cur.buildMs,
                    auditMs = auditMs ?: cur.auditMs,
                    steps = finalSteps,
                )
            }
            list
        }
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
            if (updatedHistory != null) it[table.attemptHistoryJson] = updatedHistory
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
        val payloadSql = """
            SELECT payload_json
            FROM jobs
            WHERE state IN ('QUEUED', 'DISPATCHING', 'RUNNING')
              AND payload_json IS NOT NULL
        """.trimIndent()
        exec(payloadSql, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val raw = rs.getString("payload_json") ?: continue
                runCatching { dataJson.decodeFromString<PendingMaintenancePayload>(raw) }.getOrNull()?.let { payload ->
                    payload.stagedTargets.values.forEach { out.add(it.sha256) }
                    payload.stagedStubs.values.forEach { out.add(it.sha256) }
                }
            }
        }
        out
    }

    /** Single-scan PostgreSQL SQL aggregation for requested window wait/run/phase latency percentiles using app clock. */
    suspend fun queryWindowMetricsAll(windowHours: List<Int>, now: Instant = Clock.System.now()): Map<Int, Pair<JobWindowStatsRow, JobWindowStatsRow>> = transactionQuery {
        val validWindows = windowHours.filter { it > 0 }.distinct()
        val empty = JobWindowStatsRow(0, 0, 0, null, null, 0, null, null, null, null, null)
        if (validWindows.isEmpty()) return@transactionQuery emptyMap()
        val maxHours = validWindows.max()
        val maxCutoff = now - maxHours.hours
        val winValuesSql = validWindows.joinToString(", ") { "(CAST(? AS INT), CAST(? AS TIMESTAMP))" }
        val sql = """
            WITH base AS (
              SELECT
                (kind = 'ACCEPTANCE') AS is_formal,
                state,
                finished_at,
                CASE WHEN started_at IS NOT NULL AND started_at >= created_at
                     THEN EXTRACT(EPOCH FROM (started_at - created_at)) ELSE NULL END AS wait_s,
                duration_ms / 1000.0 AS run_s,
                prepare_ms / 1000.0 AS prepare_s,
                build_ms / 1000.0 AS build_s,
                audit_ms / 1000.0 AS audit_s
              FROM jobs
              WHERE finished_at IS NOT NULL
                AND finished_at >= ?
            ),
            win(h, cutoff) AS (VALUES $winValuesSql)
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
            JOIN base ON base.finished_at >= win.cutoff
            GROUP BY win.h, base.is_formal
        """.trimIndent()
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>(KotlinInstantColumnType() to maxCutoff)
        for (h in validWindows) {
            args += IntegerColumnType() to h
            args += KotlinInstantColumnType() to (now - h.hours)
        }
        val out = validWindows.associateWith { empty to empty }.toMutableMap()
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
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

    /** Single-scan PostgreSQL SQL aggregation for node throughput across requested windows using app clock. */
    suspend fun queryNodeThroughputAll(windowHours: List<Int>, now: Instant = Clock.System.now()): Map<Int, List<NodeJobThroughputRow>> = transactionQuery {
        val validWindows = windowHours.filter { it > 0 }.distinct()
        if (validWindows.isEmpty()) return@transactionQuery emptyMap()
        val maxHours = validWindows.max()
        val maxCutoff = now - maxHours.hours
        val winValuesSql = validWindows.joinToString(", ") { "(CAST(? AS INT), CAST(? AS TIMESTAMP))" }
        val sql = """
            WITH base AS (
              SELECT
                worker_node_id,
                state,
                finished_at,
                duration_ms / 1000.0 AS eff_s
              FROM jobs
              WHERE finished_at IS NOT NULL
                AND finished_at >= ?
            ),
            win(h, cutoff) AS (VALUES $winValuesSql)
            SELECT
              win.h AS h,
              base.worker_node_id,
              COUNT(*)::INT AS total,
              COUNT(*) FILTER (WHERE base.state = 'PASSED')::INT AS passed,
              AVG(base.eff_s) AS avg_s,
              PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY base.eff_s) AS p90_s
            FROM win
            JOIN base ON base.finished_at >= win.cutoff
            GROUP BY win.h, base.worker_node_id
            ORDER BY win.h, total DESC
        """.trimIndent()
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>(KotlinInstantColumnType() to maxCutoff)
        for (h in validWindows) {
            args += IntegerColumnType() to h
            args += KotlinInstantColumnType() to (now - h.hours)
        }
        val out = validWindows.associateWith { mutableListOf<NodeJobThroughputRow>() }
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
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

    data class SessionJobRollup(
        val count: Int,
        val lastKind: JobKind?,
        val lastState: JobState?,
    )

    suspend fun summarizeBySessions(sessionIds: Collection<SessionId>): Map<SessionId, SessionJobRollup> {
        if (sessionIds.isEmpty()) return emptyMap()
        return query {
            val counts = linkedMapOf<SessionId, Int>()
            val latest = linkedMapOf<SessionId, Pair<JobKind, JobState>>()
            select(table.sessionId, table.kind, table.state)
                .where { table.sessionId inList sessionIds.toList() }
                .orderBy(table.createdAt to SortOrder.DESC, table.id to SortOrder.DESC)
                .forEach { row ->
                    val sid = row[table.sessionId] ?: return@forEach
                    counts[sid] = (counts[sid] ?: 0) + 1
                    latest.putIfAbsent(sid, row[table.kind] to row[table.state])
                }
            counts.mapValues { (sid, cnt) ->
                val pair = latest[sid]
                SessionJobRollup(count = cnt, lastKind = pair?.first, lastState = pair?.second)
            }
        }
    }
}
