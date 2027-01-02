package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.Slice
import dev.voirilyn.voirilean.database.utils.asSlice
import dev.voirilyn.voirilean.database.utils.likePattern
import dev.voirilyn.voirilean.database.utils.lowerTextLike
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.jobs.JobAttemptProgressTracker
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.builtins.ListSerializer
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
    val createdAt: Instant,
)

data class RebuildJobStatus(
    val id: JobId,
    val projectId: ProjectId,
    val state: JobState,
    val finishedAt: Instant?,
    val durationMs: Long?,
    val failureReason: String?,
)

class Jobs : SqlDao<Jobs.JobTable>(JobTable) {
    object JobTable : IdTable<JobId>("jobs") {
        override val id = jobId("id").entityId()
        val sessionId = sessionId("session_id").references(Sessions.SessionTable.id).nullable()
        val projectId = projectId("project_id")
            .references(Projects.ProjectTable.id, onDelete = ReferenceOption.CASCADE)
        val kind = enumerationByName<JobKind>("kind", 24)
        val state = enumerationByName<JobState>("state", 24).default(JobState.QUEUED)
        val workerNodeId = workerNodeId("worker_node_id").references(WorkerNodes.WorkerNodeTable.id).nullable().index()
        val targetPaths = jsonb("target_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val publishedRevisionSeq = long("published_revision_seq").nullable()
        val payloadJson = text("payload_json").nullable()
        val autoDomino = bool("auto_domino").default(false)
        val attempt = integer("attempt").default(1)
        val exitCode = integer("exit_code").nullable()
        val failureReason = text("failure_reason").nullable()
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
            index("ix_jobs_history_state_kind_finished", false, state, kind, finishedAt, id) {
                finishedAt.isNotNull()
            }
            index("ix_jobs_history_project_finished", false, projectId, finishedAt, id) { finishedAt.isNotNull() }
            index("ix_jobs_stats_finished", false, finishedAt, state, kind, durationMs, projectId, sessionId) { finishedAt.isNotNull() }
            index("ix_jobs_domino_passed", false, finishedAt, sessionId) { (state eq JobState.PASSED) and (kind eq JobKind.ACCEPTANCE) and (autoDomino eq true) and finishedAt.isNotNull() }
        }
    }

    private val activeStates = listOf(JobState.QUEUED, JobState.DISPATCHING, JobState.RUNNING)
    private val inFlightStates = listOf(JobState.DISPATCHING, JobState.RUNNING)

    private val jobsWithSession: Join =
        JobTable.leftJoin(Sessions.SessionTable, { JobTable.sessionId }, { Sessions.SessionTable.id })

    private val summaryColumns: List<Expression<*>> = listOf(
        JobTable.id,
        JobTable.projectId,
        JobTable.sessionId,
        Sessions.SessionTable.cardId,
        Sessions.SessionTable.userId,
        JobTable.kind,
        JobTable.state,
        JobTable.workerNodeId,
        JobTable.targetPaths,
        JobTable.publishedRevisionSeq,
        JobTable.autoDomino,
        JobTable.attempt,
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

    private val recordJobColumns: List<Expression<*>> = listOf(
        JobTable.id,
        JobTable.projectId,
        JobTable.sessionId,
        JobTable.kind,
        JobTable.state,
        JobTable.workerNodeId,
        JobTable.targetPaths,
        JobTable.payloadJson,
        JobTable.autoDomino,
        JobTable.attempt,
    )

    private val recordColumns: List<Expression<*>> =
        recordJobColumns + listOf(
            Sessions.SessionTable.cardId,
            Sessions.SessionTable.userId,
        )

    private fun deserializeSummary(row: ResultRow): JobSummary {
        val sessId = row[JobTable.sessionId]
        val projectId = row[JobTable.projectId]
        val cardId = if (sessId != null) row[Sessions.SessionTable.cardId] else null
        val userId = if (sessId != null) row[Sessions.SessionTable.userId] else null
        return JobSummary(
            id = row[JobTable.id].value,
            projectId = projectId,
            sessionId = sessId,
            cardId = cardId,
            userId = userId,
            kind = row[JobTable.kind],
            state = row[JobTable.state],
            workerNodeId = row[JobTable.workerNodeId],
            targetPaths = row[JobTable.targetPaths],
            publishedRevisionSeq = row[JobTable.publishedRevisionSeq],
            autoDomino = row[JobTable.autoDomino],
            attempt = row[JobTable.attempt],
            exitCode = row[JobTable.exitCode],
            failureReason = row[JobTable.failureReason],
            durationMs = row[JobTable.durationMs],
            prepareMs = row[JobTable.prepareMs],
            buildMs = row[JobTable.buildMs],
            auditMs = row[JobTable.auditMs],
            createdAt = row[JobTable.createdAt],
            startedAt = row[JobTable.startedAt],
            finishedAt = row[JobTable.finishedAt],
        )
    }

    private fun deserializeRecord(
        jobRow: ResultRow,
        cardId: CardId? = if (jobRow[JobTable.sessionId] != null) jobRow[Sessions.SessionTable.cardId] else null,
        userId: UserId? = if (jobRow[JobTable.sessionId] != null) jobRow[Sessions.SessionTable.userId] else null,
    ) = JobRecord(
        id = jobRow[JobTable.id].value,
        projectId = jobRow[JobTable.projectId],
        sessionId = jobRow[JobTable.sessionId],
        cardId = cardId,
        userId = userId,
        kind = jobRow[JobTable.kind],
        state = jobRow[JobTable.state],
        workerNodeId = jobRow[JobTable.workerNodeId],
        targetPaths = jobRow[JobTable.targetPaths],
        payloadJson = jobRow[JobTable.payloadJson],
        autoDomino = jobRow[JobTable.autoDomino],
        attempt = jobRow[JobTable.attempt],
    )

    suspend fun create(
        id: JobId,
        projectId: ProjectId,
        sessionId: SessionId? = null,
        kind: JobKind,
        targetPaths: List<String> = emptyList(),
        payloadJson: String? = null,
        autoDomino: Boolean = false,
    ): CreatedJobInfo = query {
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.sessionId] = sessionId
            it[table.kind] = kind
            it[table.state] = JobState.QUEUED
            it[table.targetPaths] = targetPaths
            it[table.payloadJson] = payloadJson
            it[table.autoDomino] = autoDomino
            it[table.attempt] = 1
            it[table.createdAt] = now
            it[table.attemptHistoryJson] = listOf(
                JobAttemptRecord(
                    attempt = 1,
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
            createdAt = now,
        )
    }

    suspend fun findById(id: JobId): JobRecord? = query {
        jobsWithSession.select(recordColumns).where { JobTable.id eq id }.singleOrNull()?.let { deserializeRecord(it) }
    }

    /** Locks ONLY the `jobs` row (preserving `projects -> jobs -> sessions` lock order), then reads immutable session keys if present. */
    suspend fun lockForUpdate(id: JobId): JobRecord? = query {
        val jobRow = select(recordJobColumns).where { table.id eq id }.forUpdate().singleOrNull() ?: return@query null
        val sessRow = jobRow[JobTable.sessionId]?.let { sid ->
            Sessions.SessionTable
                .select(Sessions.SessionTable.cardId, Sessions.SessionTable.userId)
                .where { Sessions.SessionTable.id eq sid }
                .singleOrNull()
        }
        deserializeRecord(
            jobRow = jobRow,
            cardId = sessRow?.get(Sessions.SessionTable.cardId),
            userId = sessRow?.get(Sessions.SessionTable.userId),
        )
    }

    suspend fun findSummaryById(id: JobId): JobSummary? = query {
        jobsWithSession.select(summaryColumns).where { JobTable.id eq id }.singleOrNull()?.let(::deserializeSummary)
    }

    private suspend fun listSummaries(
        orderBy: Pair<Expression<*>, SortOrder>? = null,
        limit: Int? = null,
        where: SqlExpressionBuilder.() -> Op<Boolean>,
    ): List<JobSummary> = query {
        var q = jobsWithSession.select(summaryColumns).where(where)
        if (orderBy != null) q = q.orderBy(orderBy)
        if (limit != null) q = q.limit(limit)
        q.map(::deserializeSummary)
    }

    private suspend fun listSummariesByStates(states: List<JobState>): List<JobSummary> =
        listSummaries { JobTable.state inList states }
            .sortedWith(compareByDescending<JobSummary> { it.kind.defaultPriority() }.thenBy { it.createdAt }.thenBy { it.id.value })

    suspend fun listQueuedSummaries(): List<JobSummary> = listSummariesByStates(listOf(JobState.QUEUED))

    suspend fun listInFlightSummaries(): List<JobSummary> = listSummariesByStates(inFlightStates)

    suspend fun listInFlightSummariesByWorker(workerNodeId: WorkerNodeId): List<JobSummary> =
        listSummaries { (JobTable.workerNodeId eq workerNodeId) and (JobTable.state inList inFlightStates) }

    companion object {
        private val lockTrackedKinds = listOf(
            JobKind.ACCEPTANCE, JobKind.TERMINAL_TYPECHECK, JobKind.SPLIT_TYPECHECK, JobKind.REFUTATION_CHECK, JobKind.REBUILD,
        )

        /** Classifies a job's per-project RW lock mode without extra DB columns. */
        fun projectLockMode(kind: JobKind, payloadJson: String?): ProjectLockMode = when (kind) {
            JobKind.ACCEPTANCE, JobKind.TERMINAL_TYPECHECK -> ProjectLockMode.WRITE
            JobKind.SPLIT_TYPECHECK ->
                if (payloadJson?.let { runCatching { dataJson.decodeFromString<PendingSplitPayload>(it).specPaths.isNotEmpty() }.getOrDefault(false) } == true) {
                    ProjectLockMode.WRITE
                } else ProjectLockMode.READ
            JobKind.REFUTATION_CHECK, JobKind.REBUILD -> ProjectLockMode.READ
            JobKind.LEAN, JobKind.CHECK -> ProjectLockMode.NONE
        }

        fun isQueuedBefore(otherCreatedAt: Instant, otherId: JobId, selfCreatedAt: Instant, selfId: JobId): Boolean =
            otherCreatedAt < selfCreatedAt || (otherCreatedAt == selfCreatedAt && otherId.value < selfId.value)

        fun isLockDeferred(
            mode: ProjectLockMode,
            hasInFlightWrite: Boolean,
            hasInFlightRead: Boolean,
            hasEarlierQueuedWrite: Boolean,
            hasEarlierQueuedRead: Boolean = false,
        ): Boolean = when (mode) {
            ProjectLockMode.NONE -> false
            ProjectLockMode.WRITE -> hasInFlightWrite || hasInFlightRead || hasEarlierQueuedWrite || hasEarlierQueuedRead
            ProjectLockMode.READ -> hasInFlightWrite || hasEarlierQueuedWrite
        }
    }

    /** Authoritative FIFO-fair per-project RW lock check (caller holds project lock). */
    suspend fun isProjectLockDeferred(
        projectId: ProjectId,
        selfId: JobId,
        selfCreatedAt: Instant,
        mode: ProjectLockMode,
    ): Boolean =
        if (mode == ProjectLockMode.NONE) false else query {
            var inFlightWrite = false; var inFlightRead = false
            var earlierQueuedWrite = false; var earlierQueuedRead = false
            select(JobTable.id, JobTable.kind, JobTable.state, JobTable.payloadJson, JobTable.createdAt)
                .where { (JobTable.projectId eq projectId) and (JobTable.id neq selfId) and (JobTable.state inList activeStates) and (JobTable.kind inList lockTrackedKinds) }
                .forEach { row ->
                    if (row[JobTable.state] == JobState.QUEUED) {
                        if (isQueuedBefore(row[JobTable.createdAt], row[JobTable.id].value, selfCreatedAt, selfId)) {
                            when (projectLockMode(row[JobTable.kind], row[JobTable.payloadJson])) {
                                ProjectLockMode.WRITE -> earlierQueuedWrite = true
                                ProjectLockMode.READ -> earlierQueuedRead = true
                                ProjectLockMode.NONE -> Unit
                            }
                        }
                    } else when (projectLockMode(row[JobTable.kind], row[JobTable.payloadJson])) {
                        ProjectLockMode.WRITE -> inFlightWrite = true
                        ProjectLockMode.READ -> inFlightRead = true
                        ProjectLockMode.NONE -> Unit
                    }
                }
            isLockDeferred(mode, inFlightWrite, inFlightRead, earlierQueuedWrite, earlierQueuedRead)
        }

    /**
     * Returns `(activeRebuild, latestFinishedRebuild)` per project across all projects
     * in a single lightweight `jobs`-only query without joining sessions or loading log excerpts.
     */
    suspend fun findRebuildStatusByProjectMap(projectId: ProjectId? = null): Map<ProjectId, Pair<RebuildJobStatus?, RebuildJobStatus?>> = query {
        val activeByProject = linkedMapOf<ProjectId, RebuildJobStatus>()
        val latestFinishedByProject = linkedMapOf<ProjectId, RebuildJobStatus>()
        val rows = select(
            table.id,
            table.projectId,
            table.state,
            table.finishedAt,
            table.durationMs,
            table.failureReason,
        )
            .where {
                if (projectId != null) (table.kind eq JobKind.REBUILD) and (table.projectId eq projectId)
                else table.kind eq JobKind.REBUILD
            }
            .orderBy(table.createdAt to SortOrder.DESC)
        for (row in rows) {
            val status = RebuildJobStatus(
                id = row[table.id].value,
                projectId = row[table.projectId],
                state = row[table.state],
                finishedAt = row[table.finishedAt],
                durationMs = row[table.durationMs],
                failureReason = row[table.failureReason],
            )
            if (!status.state.isTerminal()) {
                activeByProject.putIfAbsent(status.projectId, status)
            } else {
                latestFinishedByProject.putIfAbsent(status.projectId, status)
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

    suspend fun listActiveSummaries(): List<JobSummary> =
        listSummariesByStates(activeStates)

    suspend fun countFinished(projectId: ProjectId? = null): Long = query {
        select(JobTable.id).where {
            val base = (JobTable.state notInList activeStates) and JobTable.finishedAt.isNotNull()
            if (projectId != null) base and (JobTable.projectId eq projectId) else base
        }.count()
    }

    suspend fun listRecentTerminalOutcomes(
        since: Instant,
        projectId: ProjectId? = null,
        limit: Int = 64,
    ): Map<String, String> = query {
        select(JobTable.id, JobTable.state)
            .where {
                var cond: Op<Boolean> = (JobTable.state notInList activeStates) and
                    JobTable.finishedAt.isNotNull() and
                    (JobTable.finishedAt greaterEq since)
                if (projectId != null) cond = cond and (JobTable.projectId eq projectId)
                cond
            }
            .orderBy(JobTable.finishedAt to SortOrder.DESC, JobTable.id to SortOrder.DESC)
            .limit(limit)
            .associate { row -> row[JobTable.id].value.value to row[JobTable.state].name.lowercase() }
    }

    suspend fun listFinishedSummariesSlice(
        begin: Long = 0L,
        count: Int = 50,
        projectId: ProjectId? = null,
        lane: String = "all",
        stateFilter: String = "all",
        domino: Boolean? = null,
        searchQuery: String? = null,
    ): Slice<JobSummary> = query {
        val pattern = likePattern(searchQuery)
        val source: ColumnSet = if (pattern != null) {
            jobsWithSession
                .leftJoin(Cards.CardTable, { Sessions.SessionTable.cardId }, { Cards.CardTable.id })
                .leftJoin(WorkerNodes.WorkerNodeTable, { JobTable.workerNodeId }, { WorkerNodes.WorkerNodeTable.id })
                .leftJoin(Users.UserTable, { Sessions.SessionTable.userId }, { Users.UserTable.id })
        } else {
            jobsWithSession
        }
        source.select(summaryColumns)
            .where {
                var cond: Op<Boolean> = (JobTable.state notInList activeStates) and JobTable.finishedAt.isNotNull()
                if (projectId != null) cond = cond and (JobTable.projectId eq projectId)
                when (lane) {
                    "acceptance" -> cond = cond and (JobTable.kind inList listOf(JobKind.ACCEPTANCE, JobKind.REBUILD))
                    "typecheck" -> cond = cond and (JobTable.kind inList listOf(JobKind.SPLIT_TYPECHECK, JobKind.TERMINAL_TYPECHECK, JobKind.REFUTATION_CHECK))
                    "diagnostic" -> cond = cond and (JobTable.kind inList listOf(JobKind.CHECK, JobKind.LEAN))
                }
                if (domino != null) cond = cond and (JobTable.autoDomino eq domino)
                when (stateFilter) {
                    "succeeded" -> cond = cond and (JobTable.state eq JobState.PASSED)
                    "failed" -> cond = cond and (JobTable.state inList listOf(JobState.FAILED, JobState.RESOURCE_FAILED))
                    "cancelled" -> cond = cond and (JobTable.state eq JobState.CANCELLED)
                }
                if (pattern != null) {
                    cond = cond and (
                        JobTable.id.lowerTextLike(pattern) or
                            JobTable.projectId.lowerTextLike(pattern) or
                            JobTable.kind.lowerTextLike(pattern) or
                            JobTable.targetPaths.lowerTextLike(pattern) or
                            (Cards.CardTable.code.lowerCase() like pattern) or
                            (Cards.CardTable.title.lowerCase() like pattern) or
                            (WorkerNodes.WorkerNodeTable.nodeName.lowerCase() like pattern) or
                            (Users.UserTable.username.lowerCase() like pattern) or
                            (Users.UserTable.displayName.lowerCase() like pattern)
                    )
                }
                cond
            }
            .orderBy(JobTable.finishedAt to SortOrder.DESC, JobTable.id to SortOrder.DESC)
            .asSlice(begin, count)
            .map(::deserializeSummary)
    }

    suspend fun listSlowestFinishedSummariesAll(
        windowHours: List<Int>,
        limitPerBucket: Int = 12,
        now: Instant = Clock.System.now(),
    ): Map<Int, Pair<List<JobSummary>, List<JobSummary>>> = query {
        val validWindows = windowHours.filter { it > 0 }.distinct()
        if (validWindows.isEmpty()) return@query emptyMap()
        val maxCutoff = now - validWindows.max().hours
        val cutoffs = validWindows.associateWith { now - it.hours }
        val formalBuckets = validWindows.associateWith { ArrayList<JobSummary>(limitPerBucket) }
        val ordinaryBuckets = validWindows.associateWith { ArrayList<JobSummary>(limitPerBucket) }

        jobsWithSession.select(summaryColumns)
            .where { JobTable.finishedAt.isNotNull() and (JobTable.finishedAt greaterEq maxCutoff) }
            .orderBy(JobTable.durationMs to SortOrder.DESC_NULLS_LAST, JobTable.finishedAt to SortOrder.DESC)
            .forEach { row ->
                val finishedAt = row[JobTable.finishedAt] ?: return@forEach
                val buckets = if (row[JobTable.kind] == JobKind.ACCEPTANCE) formalBuckets else ordinaryBuckets
                var summary: JobSummary? = null
                for (h in validWindows) {
                    val list = buckets.getValue(h)
                    if (list.size < limitPerBucket && finishedAt >= cutoffs.getValue(h)) {
                        val item = summary ?: deserializeSummary(row).also { summary = it }
                        list.add(item)
                    }
                }
            }

        validWindows.associateWith { h ->
            formalBuckets.getValue(h).toList() to ordinaryBuckets.getValue(h).toList()
        }
    }

    suspend fun hasActiveBySession(sessionId: SessionId): Boolean = query {
        select(table.id)
            .where { (table.sessionId eq sessionId) and (table.state inList activeStates) }
            .limit(1)
            .any()
    }

    suspend fun listActiveBySession(sessionId: SessionId): List<JobSummary> =
        listSummaries(orderBy = JobTable.createdAt to SortOrder.ASC) {
            (JobTable.sessionId eq sessionId) and (JobTable.state inList activeStates)
        }

    suspend fun listActiveByCard(cardId: CardId): List<JobSummary> =
        listSummaries(orderBy = JobTable.createdAt to SortOrder.ASC) {
            (Sessions.SessionTable.cardId eq cardId) and (JobTable.state inList activeStates)
        }

    suspend fun listSummariesBySession(sessionId: SessionId, limit: Int = 30): List<JobSummary> =
        listSummaries(orderBy = JobTable.createdAt to SortOrder.DESC, limit = limit) {
            JobTable.sessionId eq sessionId
        }

    suspend fun findAttemptHistory(id: JobId): List<JobAttemptRecord> = query {
        select(table.attemptHistoryJson)
            .where { table.id eq id }
            .singleOrNull()
            ?.get(table.attemptHistoryJson)
            .orEmpty()
    }

    private fun mutateCurrentAttemptInTx(
        id: JobId,
        appendNext: ((kind: JobKind, attemptNo: Int) -> JobAttemptRecord)? = null,
        mutate: (kind: JobKind, startedAt: Instant?, current: JobAttemptRecord) -> JobAttemptRecord,
    ): Pair<Instant?, List<JobAttemptRecord>>? {
        val row = JobTable.select(JobTable.kind, JobTable.attempt, JobTable.startedAt, JobTable.attemptHistoryJson)
            .where { JobTable.id eq id }
            .singleOrNull() ?: return null
        val kind = row[JobTable.kind]
        val attemptNo = row[JobTable.attempt]
        val startedAt = row[JobTable.startedAt]
        val list = row[JobTable.attemptHistoryJson].toMutableList()
        val idx = list.indexOfLast { it.attempt == attemptNo }.takeIf { it >= 0 } ?: return startedAt to list
        list[idx] = mutate(kind, startedAt, list[idx])
        if (appendNext != null) {
            list.add(appendNext(kind, attemptNo))
        }
        return startedAt to list
    }

    suspend fun markDispatching(
        id: JobId,
        workerNodeId: WorkerNodeId,
        workerNodeName: String? = null,
    ): Boolean = query {
        val updatedHistory = mutateCurrentAttemptInTx(id) { _, _, cur ->
            cur.copy(
                state = "dispatching",
                phase = "syncing",
                workerNodeId = workerNodeId.value,
                workerNodeName = workerNodeName ?: cur.workerNodeName,
            )
        }?.second
        update({ (table.id eq id) and (table.state eq JobState.QUEUED) }) {
            it[table.state] = JobState.DISPATCHING
            it[table.workerNodeId] = workerNodeId
            if (updatedHistory != null) it[table.attemptHistoryJson] = updatedHistory
        } > 0
    }

    suspend fun markRunning(
        id: JobId,
        workerNodeId: WorkerNodeId,
        workerNodeName: String? = null,
        logStartOffset: Long = 0L,
        initialSteps: List<JobStepRecord>,
    ): Boolean = query {
        val now = Clock.System.now()
        val updatedHistory = mutateCurrentAttemptInTx(id) { _, _, cur ->
            cur.copy(
                state = "running",
                phase = "syncing",
                workerNodeId = workerNodeId.value,
                workerNodeName = workerNodeName ?: cur.workerNodeName,
                startedAt = now.epochSeconds,
                logStartOffset = if (logStartOffset > 0L) logStartOffset else cur.logStartOffset,
                steps = initialSteps,
            )
        }?.second
        update({ (table.id eq id) and (table.state inList listOf(JobState.QUEUED, JobState.DISPATCHING)) }) {
            it[table.state] = JobState.RUNNING
            it[table.workerNodeId] = workerNodeId
            it[table.startedAt] = now
            if (updatedHistory != null) it[table.attemptHistoryJson] = updatedHistory
        } > 0
    }

    suspend fun updateProgress(
        id: JobId,
        phase: JobPhase,
        attemptSteps: List<JobStepRecord>? = null,
    ) = query {
        val updatedHistory = mutateCurrentAttemptInTx(id) { _, _, cur ->
            cur.copy(phase = phase.name.lowercase(), steps = attemptSteps ?: cur.steps)
        }?.second ?: return@query
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.attemptHistoryJson] = updatedHistory
        }
    }

    suspend fun requeue(
        id: JobId,
        reason: String? = null,
        logEndOffset: Long? = null,
        attemptSteps: List<JobStepRecord>? = null,
    ): Boolean = query {
        val now = Clock.System.now()
        val updatedHistory = mutateCurrentAttemptInTx(
            id = id,
            appendNext = { kind, attemptNo ->
                JobAttemptRecord(
                    attempt = attemptNo + 1,
                    state = "queued",
                    phase = "queued",
                    logStartOffset = logEndOffset ?: 0L,
                    createdAt = now.epochSeconds,
                    steps = JobAttemptProgressTracker.defaultStepsForKind(kind, now.epochSeconds),
                )
            },
        ) { _, _, cur ->
            val finalSteps = JobAttemptProgressTracker.finalizeRequeuedSteps(
                steps = attemptSteps ?: cur.steps,
                reason = reason,
                nowSec = now.epochSeconds,
            )
            val durMs = cur.startedAt?.let { ((now.epochSeconds - it) * 1000L).coerceAtLeast(0L) }
            cur.copy(
                state = "requeued",
                finishedAt = now.epochSeconds,
                durationMs = cur.durationMs ?: durMs,
                failureReason = reason ?: cur.failureReason,
                logEndOffset = logEndOffset ?: cur.logEndOffset,
                steps = finalSteps,
            )
        }?.second
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.state] = JobState.QUEUED
            it[table.workerNodeId] = null
            it[table.failureReason] = reason
            it[table.attempt] = table.attempt + 1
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
        durationMs: Long? = null,
        prepareMs: Long? = null,
        buildMs: Long? = null,
        auditMs: Long? = null,
        logEndOffset: Long? = null,
        attemptSteps: List<JobStepRecord>? = null,
    ): Boolean = query {
        val now = Clock.System.now()
        var effectiveDurationMs: Long? = durationMs
        val updatedHistory = mutateCurrentAttemptInTx(id) { kind, startedAt, cur ->
            if (effectiveDurationMs == null && startedAt != null) {
                effectiveDurationMs = (now - startedAt).inWholeMilliseconds.coerceAtLeast(0L)
            }
            val finalSteps = JobAttemptProgressTracker.finalizeSteps(
                steps = attemptSteps ?: cur.steps,
                finalState = state,
                failureReason = failureReason,
                nowSec = now.epochSeconds,
            )
            cur.copy(
                state = state.name.lowercase(),
                phase = "finished",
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
        }?.second
        update({ (table.id eq id) and (table.state inList activeStates) }) {
            it[table.state] = state
            it[table.exitCode] = exitCode
            it[table.failureReason] = failureReason
            if (publishedRevisionSeq != null) it[table.publishedRevisionSeq] = publishedRevisionSeq
            if (effectiveDurationMs != null) it[table.durationMs] = effectiveDurationMs
            if (prepareMs != null) it[table.prepareMs] = prepareMs
            if (buildMs != null) it[table.buildMs] = buildMs
            if (auditMs != null) it[table.auditMs] = auditMs
            if (updatedHistory != null) it[table.attemptHistoryJson] = updatedHistory
            it[table.payloadJson] = null
            it[table.finishedAt] = now
        } > 0
    }

    suspend fun listReferencedBlobsForActive(): Set<String> = query {
        val out = hashSetOf<String>()
        select(table.kind, table.payloadJson)
            .where { (table.state inList activeStates) and table.payloadJson.isNotNull() }
            .forEach { row ->
                val raw = row[table.payloadJson] ?: return@forEach
                val entries = when (row[table.kind]) {
                    JobKind.SPLIT_TYPECHECK -> runCatching { dataJson.decodeFromString<PendingSplitPayload>(raw).overlayFiles }.getOrNull()
                    JobKind.TERMINAL_TYPECHECK -> runCatching { dataJson.decodeFromString<PendingTerminalPayload>(raw).overlayFiles }.getOrNull()
                    JobKind.REFUTATION_CHECK -> runCatching { dataJson.decodeFromString<PendingRefutationPayload>(raw).overlayFiles }.getOrNull()
                    JobKind.LEAN, JobKind.CHECK, JobKind.ACCEPTANCE ->
                        runCatching { dataJson.decodeFromString<PendingSessionJobPayload>(raw).stagedStubs }.getOrNull()
                    JobKind.REBUILD -> null
                }
                entries?.values?.forEach { out.add(it.sha256) }
            }
        out
    }

    private fun prepareWindowSqlArgs(
        windowHours: List<Int>,
        now: Instant,
    ): Triple<List<Int>, String, List<Pair<IColumnType<*>, Any?>>>? {
        val validWindows = windowHours.filter { it > 0 }.distinct()
        if (validWindows.isEmpty()) return null
        val winValuesSql = validWindows.joinToString(", ") { "(CAST(? AS INT), CAST(? AS TIMESTAMP))" }
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>(KotlinInstantColumnType() to (now - validWindows.max().hours))
        for (h in validWindows) {
            args += IntegerColumnType() to h
            args += KotlinInstantColumnType() to (now - h.hours)
        }
        return Triple(validWindows, winValuesSql, args)
    }

    private fun java.sql.ResultSet.doubleOrNull(col: String): Double? =
        getObject(col)?.let { (it as Number).toDouble() }

    /**
     * Single-scan PostgreSQL SQL aggregation for requested window wait/run/phase latency percentiles using app clock.
     * Raw SQL required: Exposed DSL cannot express PostgreSQL `WITH ... VALUES`, `COUNT(*) FILTER (WHERE ...)`,
     * or ordered-set `PERCENTILE_CONT(0.9) WITHIN GROUP`.
     */
    suspend fun queryWindowMetricsAll(windowHours: List<Int>, now: Instant = Clock.System.now()): Map<Int, Pair<JobWindowStatsRow, JobWindowStatsRow>> = transactionQuery {
        val (validWindows, winValuesSql, args) = prepareWindowSqlArgs(windowHours, now) ?: return@transactionQuery emptyMap()
        val empty = JobWindowStatsRow(0, 0, 0, null, null, 0, null, null, null, null, null)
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
        val out = validWindows.associateWith { empty to empty }.toMutableMap()
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val h = rs.getInt("h")
                val row = JobWindowStatsRow(
                    total = rs.getInt("total"),
                    passed = rs.getInt("passed"),
                    waitCount = rs.getInt("wait_n"),
                    waitMeanSec = rs.doubleOrNull("wait_mean"),
                    waitP90Sec = rs.doubleOrNull("wait_p90"),
                    runCount = rs.getInt("run_n"),
                    runMeanSec = rs.doubleOrNull("run_mean"),
                    runP90Sec = rs.doubleOrNull("run_p90"),
                    prepareMeanSec = rs.doubleOrNull("prep_mean"),
                    buildMeanSec = rs.doubleOrNull("build_mean"),
                    auditMeanSec = rs.doubleOrNull("audit_mean"),
                )
                val prev = out[h]!!
                out[h] = if (rs.getBoolean("is_formal")) row to prev.second else prev.first to row
            }
        }
        out
    }

    /**
     * Single-scan PostgreSQL SQL aggregation for node throughput across requested windows using app clock.
     * Raw SQL required: Exposed DSL cannot express PostgreSQL `WITH ... VALUES`, `COUNT(*) FILTER (WHERE ...)`,
     * or ordered-set `PERCENTILE_CONT(0.9) WITHIN GROUP`.
     */
    suspend fun queryNodeThroughputAll(windowHours: List<Int>, now: Instant = Clock.System.now()): Map<Int, List<NodeJobThroughputRow>> = transactionQuery {
        val (validWindows, winValuesSql, args) = prepareWindowSqlArgs(windowHours, now) ?: return@transactionQuery emptyMap()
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
        val out = validWindows.associateWith { mutableListOf<NodeJobThroughputRow>() }
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val bucket = out[rs.getInt("h")]!!
                bucket += NodeJobThroughputRow(
                    workerNodeId = rs.getObject("worker_node_id")?.toString()?.let(::WorkerNodeId),
                    total = rs.getInt("total"),
                    passed = rs.getInt("passed"),
                    avgDurationSec = rs.doubleOrNull("avg_s"),
                    p90DurationSec = rs.doubleOrNull("p90_s"),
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

    data class OwnerLeanComputeStat(val ownerUserId: UserId, val jobCount: Int, val totalDurationMs: Long)

    /** Pure Exposed DSL aggregation of finished Lean compute jobs by worker node owner (excluding built-in central). */
    suspend fun queryComputeStatsByOwner(): List<OwnerLeanComputeStat> = query {
        val ownerCol = WorkerNodes.WorkerNodeTable.ownerUserId
        val cntExpr = JobTable.id.count()
        val sumDurExpr = JobTable.durationMs.sum()
        JobTable.innerJoin(WorkerNodes.WorkerNodeTable, { JobTable.workerNodeId }, { WorkerNodes.WorkerNodeTable.id })
            .select(ownerCol, cntExpr, sumDurExpr)
            .where {
                ownerCol.isNotNull() and JobTable.finishedAt.isNotNull() and
                    JobTable.durationMs.isNotNull() and (JobTable.durationMs greater 0L)
            }
            .groupBy(ownerCol)
            .mapNotNull { r ->
                val uid = r[ownerCol] ?: return@mapNotNull null
                OwnerLeanComputeStat(uid, r[cntExpr].toInt(), r[sumDurExpr] ?: 0L)
            }
    }

    data class PlatformJobTotals(val finishedCount: Long, val totalDurationMs: Long)
    data class JobBucketStatRow(val bucketStartSec: Long, val state: JobState, val kind: JobKind, val userId: UserId?, val count: Int, val durationMs: Long)

    suspend fun aggregatePlatformFinishedTotals(): PlatformJobTotals = query {
        val cntExpr = JobTable.finishedAt.count(); val sumDurExpr = JobTable.durationMs.sum()
        val row = select(cntExpr, sumDurExpr).where { (JobTable.state notInList activeStates) and JobTable.finishedAt.isNotNull() }.singleOrNull()
        PlatformJobTotals(row?.get(cntExpr) ?: 0L, row?.get(sumDurExpr) ?: 0L)
    }

    private fun SqlExpressionBuilder.statScopeCond(base: Op<Boolean>, from: Instant?, to: Instant?, userId: UserId?, model: String?, projectId: ProjectId?): Op<Boolean> {
        var c = base and JobTable.finishedAt.isNotNull()
        if (from != null) c = c and (JobTable.finishedAt greaterEq from)
        if (to != null) c = c and (JobTable.finishedAt less to)
        if (projectId != null) c = c and (JobTable.projectId eq projectId)
        if (userId != null) c = c and (Sessions.SessionTable.userId eq userId)
        if (model != null) c = c and (Sessions.SessionTable.agentModel eq model)
        return c
    }

    suspend fun countPassedByUser(userId: UserId? = null, model: String? = null, projectId: ProjectId? = null): Map<Int, Int> = query {
        val cnt = JobTable.finishedAt.count()
        JobTable.innerJoin(Sessions.SessionTable, { JobTable.sessionId }, { Sessions.SessionTable.id })
            .select(Sessions.SessionTable.userId, cnt).where { statScopeCond(JobTable.state eq JobState.PASSED, null, null, userId, model, projectId) }
            .groupBy(Sessions.SessionTable.userId).associate { it[Sessions.SessionTable.userId].value to it[cnt].toInt() }
    }

    suspend fun listJobBucketStatsInRange(
        from: Instant, to: Instant, stepSec: Long, shiftSec: Long,
        userId: UserId? = null, model: String? = null, projectId: ProjectId? = null,
    ): List<JobBucketStatRow> = query {
        // PG EXTRACT(EPOCH FROM timestamp) + FLOOR pushes time-bucket GROUP BY into SQL instead of streaming raw job rows.
        val bucketExpr = object : ExpressionWithColumnType<Long>() {
            override val columnType: IColumnType<Long> = LongColumnType()
            override fun toQueryBuilder(queryBuilder: QueryBuilder) { queryBuilder.append("(FLOOR((EXTRACT(EPOCH FROM "); queryBuilder.append(JobTable.finishedAt); queryBuilder.append(") + $shiftSec) / $stepSec)::bigint * $stepSec - $shiftSec)") }
        }
        val optUserId = object : ExpressionWithColumnType<Int?>() {
            override val columnType: IColumnType<Int> = IntegerColumnType().apply { nullable = true }
            override fun toQueryBuilder(queryBuilder: QueryBuilder) { queryBuilder.append(Sessions.SessionTable.userId) }
        }
        val cntExpr = JobTable.finishedAt.count(); val sumDurExpr = JobTable.durationMs.sum()
        jobsWithSession.select(bucketExpr, JobTable.state, JobTable.kind, optUserId, cntExpr, sumDurExpr)
            .where { statScopeCond(JobTable.state notInList activeStates, from, to, userId, model, projectId) }
            .groupBy(bucketExpr, JobTable.state, JobTable.kind, optUserId)
            .map { r -> JobBucketStatRow(r[bucketExpr], r[JobTable.state], r[JobTable.kind], r[optUserId]?.let(::UserId), r[cntExpr].toInt(), (r[sumDurExpr] ?: 0L).coerceAtLeast(0L)) }
    }

    suspend fun listDominoPassedCardsInRange(
        from: Instant, to: Instant, userId: UserId? = null, model: String? = null, projectId: ProjectId? = null,
    ): List<Pair<CardId, Instant>> = query {
        JobTable.innerJoin(Sessions.SessionTable, { JobTable.sessionId }, { Sessions.SessionTable.id })
            .select(Sessions.SessionTable.cardId, JobTable.finishedAt)
            .where { statScopeCond((JobTable.state eq JobState.PASSED) and (JobTable.kind eq JobKind.ACCEPTANCE) and (JobTable.autoDomino eq true), from, to, userId, model, projectId) }
            .mapNotNull { r -> r[JobTable.finishedAt]?.let { r[Sessions.SessionTable.cardId] to it } }
    }
}
