package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.Slice
import dev.voirilyn.voirilean.database.utils.asSlice
import dev.voirilyn.voirilean.database.utils.likePattern
import dev.voirilyn.voirilean.database.utils.lowerTextLike
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.builtins.ListSerializer
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.isNull
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class AgentRuns : SqlDao<AgentRuns.AgentRunTable>(AgentRunTable) {
    object AgentRunTable : Table("agent_runs") {
        val id = varchar("id", 36)
        val userId = userId("user_id").references(Users.UserTable.id)
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).nullable()
        val profileId = varchar("profile_id", 36).nullable()
        val model = varchar("model", 128).nullable()
        val reasoningEffort = varchar("reasoning_effort", 16).nullable()
        val targetCardCode = varchar("target_card_code", 64).nullable()
        val waitWhenIdle = bool("wait_when_idle").default(false)
        val autoGiveUpOnFailure = bool("auto_give_up_on_failure").default(true)
        val workerNodeId = workerNodeId("worker_node_id").nullable()
        val sandboxId = varchar("sandbox_id", 64).nullable()
        val currentSessionId = sessionId("current_session_id").nullable()
        val status = enumerationByName<AgentRunStatus>("status", 24).default(AgentRunStatus.QUEUED)
        val cardsCompleted = integer("cards_completed").default(0)
        val maxCards = integer("max_cards").default(1)
        val stepCount = integer("step_count").default(0)
        val maxSteps = integer("max_steps").default(0)
        val promptTokens = long("prompt_tokens").default(0L)
        val completionTokens = long("completion_tokens").default(0L)
        val cachedTokens = long("cached_tokens").default(0L)
        val cacheWriteTokens = long("cache_write_tokens").default(0L)
        val contextTokens = integer("context_tokens").default(0)
        val contextWindow = integer("context_window").nullable()
        val maxTotalTokens = long("max_total_tokens").default(0L)
        val maxDurationMinutes = integer("max_duration_minutes").default(360)
        val elapsedMs = long("elapsed_ms").default(0L)
        val extraInstruction = text("extra_instruction").nullable()
        val roundsJson = jsonb("rounds_json", dataJson, ListSerializer(AgentRunRoundMeta.serializer())).default(emptyList())
        val stopReason = text("stop_reason").nullable()
        val startedAt = timestamp("started_at").nullable()
        val finishedAt = timestamp("finished_at").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)

        init {
            index("ix_agent_runs_user_created", false, userId, createdAt)
            index("ix_agent_runs_project_status", false, projectId, status)
            index("ix_agent_runs_created", false, createdAt, id)
        }
    }

    private val activeStatuses = AgentRunStatus.entries.filter { it.isActive() }

    private fun deserialize(r: ResultRow) = AgentRunSummary(
        id = r[table.id], userId = r[table.userId], projectId = r[table.projectId], profileId = r[table.profileId],
        model = r[table.model], reasoningEffort = r[table.reasoningEffort],
        targetCardCode = r[table.targetCardCode], waitWhenIdle = r[table.waitWhenIdle],
        autoGiveUpOnFailure = r[table.autoGiveUpOnFailure], workerNodeId = r[table.workerNodeId],
        sandboxId = r[table.sandboxId], currentSessionId = r[table.currentSessionId], status = r[table.status],
        cardsCompleted = r[table.cardsCompleted], maxCards = r[table.maxCards],
        stepCount = r[table.stepCount], maxSteps = r[table.maxSteps],
        promptTokens = r[table.promptTokens], completionTokens = r[table.completionTokens],
        cachedTokens = r[table.cachedTokens], cacheWriteTokens = r[table.cacheWriteTokens],
        contextTokens = r[table.contextTokens], contextWindow = r[table.contextWindow],
        maxTotalTokens = r[table.maxTotalTokens], maxDurationMinutes = r[table.maxDurationMinutes],
        elapsedMs = r[table.elapsedMs], extraInstruction = r[table.extraInstruction],
        rounds = r[table.roundsJson], stopReason = r[table.stopReason],
        startedAt = r[table.startedAt], finishedAt = r[table.finishedAt], createdAt = r[table.createdAt],
    )

    suspend fun create(run: AgentRunSummary): AgentRunSummary = query {
        insert {
            it[table.id] = run.id; it[table.userId] = run.userId; it[table.projectId] = run.projectId
            it[table.profileId] = run.profileId; it[table.model] = run.model; it[table.reasoningEffort] = run.reasoningEffort
            it[table.targetCardCode] = run.targetCardCode
            it[table.waitWhenIdle] = run.waitWhenIdle; it[table.autoGiveUpOnFailure] = run.autoGiveUpOnFailure
            it[table.workerNodeId] = run.workerNodeId; it[table.sandboxId] = run.sandboxId
            it[table.currentSessionId] = run.currentSessionId; it[table.status] = run.status
            it[table.maxCards] = run.maxCards; it[table.maxSteps] = run.maxSteps
            it[table.maxTotalTokens] = run.maxTotalTokens; it[table.maxDurationMinutes] = run.maxDurationMinutes
            it[table.elapsedMs] = run.elapsedMs; it[table.extraInstruction] = run.extraInstruction
            it[table.contextWindow] = run.contextWindow
            it[table.roundsJson] = run.rounds; it[table.startedAt] = run.startedAt; it[table.createdAt] = run.createdAt
        }
        run
    }

    suspend fun findById(id: String): AgentRunSummary? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listSlice(
        begin: Long = 0L,
        count: Int = 30,
        userId: UserId? = null,
        projectId: ProjectId? = null,
        statusFilter: String = "all",
        sortBy: String = "finished",
        searchQuery: String? = null,
    ): Slice<AgentRunSummary> = query {
        val pattern = likePattern(searchQuery)
        val source: ColumnSet = if (pattern != null) {
            AgentRunTable
                .leftJoin(Users.UserTable, { AgentRunTable.userId }, { Users.UserTable.id })
                .leftJoin(WorkerNodes.WorkerNodeTable, { AgentRunTable.workerNodeId }, { WorkerNodes.WorkerNodeTable.id })
        } else {
            AgentRunTable
        }
        val query = source.select(table.columns).where {
            var cond: Op<Boolean> = Op.TRUE
            if (userId != null) cond = cond and (table.userId eq userId)
            if (projectId != null) cond = cond and ((table.projectId eq projectId) or table.projectId.isNull())
            when (statusFilter) {
                "active" -> cond = cond and (table.status inList activeStatuses)
                "finished" -> cond = cond and (table.status notInList activeStatuses)
            }
            if (pattern != null) {
                var searchCond: Op<Boolean> =
                    table.projectId.lowerTextLike(pattern) or
                        (table.targetCardCode.lowerCase() like pattern) or
                        (table.model.lowerCase() like pattern) or
                        table.status.lowerTextLike(pattern) or
                        (table.stopReason.lowerCase() like pattern) or
                        table.roundsJson.lowerTextLike(pattern) or
                        (Users.UserTable.username.lowerCase() like pattern) or
                        (WorkerNodes.WorkerNodeTable.nodeName.lowerCase() like pattern)
                if (searchQuery!!.trim().lowercase() in "全部项目") {
                    searchCond = searchCond or table.projectId.isNull()
                }
                cond = cond and searchCond
            }
            cond
        }
        val timeOrder: Array<Pair<Expression<*>, SortOrder>> = if (sortBy == "started") {
            arrayOf(table.createdAt to SortOrder.DESC, table.id to SortOrder.DESC)
        } else {
            arrayOf(table.finishedAt to SortOrder.DESC_NULLS_LAST, table.createdAt to SortOrder.DESC, table.id to SortOrder.DESC)
        }
        val ordered = if (statusFilter == "all") {
            val activeOrder = Case()
                .When(Op.build { table.status inList activeStatuses }, intLiteral(0))
                .Else(intLiteral(1))
            query.orderBy(activeOrder to SortOrder.ASC, *timeOrder)
        } else {
            query.orderBy(*timeOrder)
        }
        ordered.asSlice(begin, count).map(::deserialize)
    }

    suspend fun countScope(userId: UserId? = null, projectId: ProjectId? = null): Pair<Int, Int> = query {
        val cntExpr = table.id.count()
        var active = 0
        var total = 0
        select(table.status, cntExpr)
            .where {
                var cond: Op<Boolean> = Op.TRUE
                if (userId != null) cond = cond and (table.userId eq userId)
                if (projectId != null) cond = cond and ((table.projectId eq projectId) or table.projectId.isNull())
                cond
            }
            .groupBy(table.status)
            .forEach { row ->
                val c = row[cntExpr].toInt()
                total += c
                if (row[table.status].isActive()) active += c
            }
        active to total
    }

    suspend fun listActive(): List<AgentRunSummary> = query {
        selectAll().where { table.status inList activeStatuses }.map(::deserialize)
    }

    suspend fun hasActiveForSession(sessionId: SessionId): Boolean = query {
        selectAll().where { (table.currentSessionId eq sessionId) and (table.status inList activeStatuses) }.limit(1).any()
    }

    suspend fun countActive(userId: UserId? = null): Int = query {
        selectAll().where {
            val base = table.status inList activeStatuses
            if (userId != null) (table.userId eq userId) and base else base
        }.count().toInt()
    }

    suspend fun updateRuntime(
        id: String, status: AgentRunStatus? = null, workerNodeId: WorkerNodeId? = null, sandboxId: String? = null,
        currentSessionId: SessionId? = null, clearSessionId: Boolean = false,
        targetCardCode: String? = null, clearTargetCardCode: Boolean = false,
        cardsCompleted: Int? = null, stepCount: Int? = null,
        promptTokens: Long? = null, completionTokens: Long? = null, cachedTokens: Long? = null,
        cacheWriteTokens: Long? = null, contextTokens: Int? = null, elapsedMs: Long? = null,
        startedAt: Instant? = null, clearStartedAt: Boolean = false, rounds: List<AgentRunRoundMeta>? = null,
    ) = query {
        update({ table.id eq id }) {
            status?.let { v -> it[table.status] = v }
            workerNodeId?.let { v -> it[table.workerNodeId] = v }
            sandboxId?.let { v -> it[table.sandboxId] = v }
            if (clearSessionId) it[table.currentSessionId] = null else currentSessionId?.let { v -> it[table.currentSessionId] = v }
            if (clearTargetCardCode) it[table.targetCardCode] = null else targetCardCode?.let { v -> it[table.targetCardCode] = v }
            cardsCompleted?.let { v -> it[table.cardsCompleted] = v }
            stepCount?.let { v -> it[table.stepCount] = v }
            promptTokens?.let { v -> it[table.promptTokens] = v }
            completionTokens?.let { v -> it[table.completionTokens] = v }
            cachedTokens?.let { v -> it[table.cachedTokens] = v }
            cacheWriteTokens?.let { v -> it[table.cacheWriteTokens] = v }
            contextTokens?.let { v -> it[table.contextTokens] = v }
            elapsedMs?.let { v -> it[table.elapsedMs] = v }
            if (clearStartedAt) it[table.startedAt] = null else startedAt?.let { v -> it[table.startedAt] = v }
            rounds?.let { v -> it[table.roundsJson] = v }
        }
    }

    suspend fun markFinished(
        id: String,
        status: AgentRunStatus,
        stopReason: String?,
        elapsedMs: Long? = null,
        rounds: List<AgentRunRoundMeta>? = null,
    ): Boolean = query {
        update({ (table.id eq id) and (table.status inList activeStatuses) }) {
            it[table.status] = status
            it[table.stopReason] = stopReason?.take(1000)
            it[table.finishedAt] = Clock.System.now()
            elapsedMs?.let { v -> it[table.elapsedMs] = v }
            rounds?.let { v -> it[table.roundsJson] = v }
        } > 0
    }

    suspend fun casReopenForResume(
        id: String,
        workerNodeId: WorkerNodeId? = null,
        now: Instant = Clock.System.now(),
    ): Boolean = query {
        update({ (table.id eq id) and (table.status inList listOf(AgentRunStatus.STOPPED, AgentRunStatus.FAILED)) }) {
            it[table.status] = AgentRunStatus.STARTING
            it[table.stopReason] = null
            it[table.finishedAt] = null
            it[table.startedAt] = now
            workerNodeId?.let { v -> it[table.workerNodeId] = v }
        } > 0
    }

    suspend fun prepareStartupRecovery(
        autoResume: Boolean,
        now: Instant = Clock.System.now(),
    ): List<AgentRunSummary> = query {
        val orphaned = selectAll().where { table.status inList activeStatuses }.map(::deserialize)
        if (orphaned.isEmpty()) return@query emptyList()
        val updated = mutableListOf<AgentRunSummary>()
        for (r in orphaned) {
            val segMs = r.startedAt?.let { (now - it).inWholeMilliseconds.coerceAtLeast(0L) } ?: 0L
            val nextElapsed = r.elapsedMs + segMs
            if (autoResume) {
                update({ table.id eq r.id }) {
                    it[table.status] = AgentRunStatus.STARTING
                    it[table.elapsedMs] = nextElapsed
                    it[table.startedAt] = now
                }
                updated += r.copy(status = AgentRunStatus.STARTING, elapsedMs = nextElapsed, startedAt = now)
            } else {
                val nextRounds = r.rounds.map { if (it.endOffset == null) it.copy(status = "INTERRUPTED") else it }
                update({ table.id eq r.id }) {
                    it[table.status] = AgentRunStatus.STOPPED
                    it[table.stopReason] = "server_restarted"
                    it[table.finishedAt] = now
                    it[table.elapsedMs] = nextElapsed
                    if (nextRounds != r.rounds) it[table.roundsJson] = nextRounds
                }
            }
        }
        updated
    }

    data class AgentRunComputeRow(
        val workerNodeId: WorkerNodeId?,
        val status: AgentRunStatus,
        val elapsedMs: Long,
        val rounds: List<AgentRunRoundMeta>,
    )

    suspend fun listComputeRows(): List<AgentRunComputeRow> = query {
        select(table.workerNodeId, table.status, table.elapsedMs, table.roundsJson)
            .where { table.startedAt.isNotNull() }
            .map { AgentRunComputeRow(it[table.workerNodeId], it[table.status], it[table.elapsedMs], it[table.roundsJson]) }
    }

    data class PlatformAgentTotals(val totalRuns: Long, val totalSteps: Long, val tokens: TokenUsage)

    suspend fun aggregatePlatformTotals(): PlatformAgentTotals = query {
        val cnt = table.id.count()
        val steps = table.stepCount.castTo(LongColumnType()).sum()
        val p = table.promptTokens.sum(); val c = table.cachedTokens.sum(); val cw = table.cacheWriteTokens.sum(); val comp = table.completionTokens.sum()
        val row = select(cnt, steps, p, c, cw, comp).singleOrNull()
        PlatformAgentTotals(
            row?.get(cnt) ?: 0L, row?.get(steps) ?: 0L,
            TokenUsage(row?.get(p) ?: 0L, row?.get(c) ?: 0L, row?.get(cw) ?: 0L, row?.get(comp) ?: 0L),
        )
    }

    data class AllTimeRunUsageRow(val userId: UserId, val projectId: ProjectId?, val model: String, val stepCount: Int, val tokens: TokenUsage, val rounds: List<AgentRunRoundMeta>)

    suspend fun listAllUsageRows(userId: UserId? = null, model: String? = null, projectId: ProjectId? = null): List<AllTimeRunUsageRow> = query {
        select(table.userId, table.projectId, table.model, table.stepCount, table.promptTokens, table.cachedTokens, table.cacheWriteTokens, table.completionTokens, table.roundsJson).where {
            var c: Op<Boolean> = table.model.isNotNull()
            if (userId != null) c = c and (table.userId eq userId)
            if (model != null) c = c and (table.model eq model)
            if (projectId != null) c = c and ((table.projectId eq projectId) or table.projectId.isNull())
            c
        }.mapNotNull { r ->
            val m = r[table.model]?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            AllTimeRunUsageRow(r[table.userId], r[table.projectId], m, r[table.stepCount], TokenUsage(r[table.promptTokens], r[table.cachedTokens], r[table.cacheWriteTokens], r[table.completionTokens]), r[table.roundsJson])
        }
    }

    suspend fun listDistinctModelsByTokens(): List<String> = query {
        val p = table.promptTokens.sum(); val c = table.cachedTokens.sum(); val cw = table.cacheWriteTokens.sum(); val comp = table.completionTokens.sum()
        select(table.model, p, c, cw, comp).where { table.model.isNotNull() }.groupBy(table.model).mapNotNull { row ->
            val m = row[table.model]?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            m to ((row[p] ?: 0L) + (row[c] ?: 0L) + (row[cw] ?: 0L) + (row[comp] ?: 0L))
        }.sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first }).map { it.first }
    }
}
