package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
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
        val mode = enumerationByName<AgentRunMode>("mode", 24)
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
        val roundsJson = jsonb("rounds_json", dataJson, ListSerializer(AgentRunRoundMeta.serializer())).default(emptyList())
        val stopReason = text("stop_reason").nullable()
        val startedAt = timestamp("started_at").nullable()
        val finishedAt = timestamp("finished_at").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)

        init {
            index("ix_agent_runs_user_created", false, userId, createdAt)
            index("ix_agent_runs_project_status", false, projectId, status)
        }
    }

    private val activeStatuses = AgentRunStatus.entries.filter { it.isActive() }

    private fun deserialize(r: ResultRow) = AgentRunSummary(
        id = r[table.id], userId = r[table.userId], projectId = r[table.projectId], profileId = r[table.profileId],
        model = r[table.model], reasoningEffort = r[table.reasoningEffort], mode = r[table.mode],
        targetCardCode = r[table.targetCardCode], waitWhenIdle = r[table.waitWhenIdle],
        autoGiveUpOnFailure = r[table.autoGiveUpOnFailure], workerNodeId = r[table.workerNodeId],
        sandboxId = r[table.sandboxId], currentSessionId = r[table.currentSessionId], status = r[table.status],
        cardsCompleted = r[table.cardsCompleted], maxCards = r[table.maxCards],
        stepCount = r[table.stepCount], maxSteps = r[table.maxSteps],
        promptTokens = r[table.promptTokens], completionTokens = r[table.completionTokens],
        cachedTokens = r[table.cachedTokens], cacheWriteTokens = r[table.cacheWriteTokens],
        contextTokens = r[table.contextTokens], contextWindow = r[table.contextWindow],
        maxTotalTokens = r[table.maxTotalTokens], rounds = r[table.roundsJson], stopReason = r[table.stopReason],
        startedAt = r[table.startedAt], finishedAt = r[table.finishedAt], createdAt = r[table.createdAt],
    )

    suspend fun create(run: AgentRunSummary): AgentRunSummary = query {
        insert {
            it[table.id] = run.id; it[table.userId] = run.userId; it[table.projectId] = run.projectId
            it[table.profileId] = run.profileId; it[table.model] = run.model; it[table.reasoningEffort] = run.reasoningEffort
            it[table.mode] = run.mode; it[table.targetCardCode] = run.targetCardCode
            it[table.waitWhenIdle] = run.waitWhenIdle; it[table.autoGiveUpOnFailure] = run.autoGiveUpOnFailure
            it[table.workerNodeId] = run.workerNodeId; it[table.sandboxId] = run.sandboxId
            it[table.currentSessionId] = run.currentSessionId; it[table.status] = run.status
            it[table.maxCards] = run.maxCards; it[table.maxSteps] = run.maxSteps
            it[table.maxTotalTokens] = run.maxTotalTokens; it[table.contextWindow] = run.contextWindow
            it[table.roundsJson] = run.rounds; it[table.startedAt] = run.startedAt; it[table.createdAt] = run.createdAt
        }
        run
    }

    suspend fun findById(id: String): AgentRunSummary? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun list(userId: UserId? = null, projectId: ProjectId? = null, limit: Int = 50): List<AgentRunSummary> = query {
        var cond: Op<Boolean> = Op.TRUE
        if (userId != null) cond = cond and (table.userId eq userId)
        if (projectId != null) cond = cond and ((table.projectId eq projectId) or table.projectId.isNull())
        selectAll().where { cond }.orderBy(table.createdAt to SortOrder.DESC, table.id to SortOrder.DESC)
            .limit(limit.coerceIn(1, 200)).map(::deserialize)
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
        id: String, status: AgentRunStatus? = null, currentSessionId: SessionId? = null,
        clearSessionId: Boolean = false, targetCardCode: String? = null, clearTargetCardCode: Boolean = false,
        cardsCompleted: Int? = null, stepCount: Int? = null,
        promptTokens: Long? = null, completionTokens: Long? = null, cachedTokens: Long? = null,
        cacheWriteTokens: Long? = null, contextTokens: Int? = null, rounds: List<AgentRunRoundMeta>? = null,
    ) = query {
        update({ table.id eq id }) {
            status?.let { v -> it[table.status] = v }
            if (clearSessionId) it[table.currentSessionId] = null else currentSessionId?.let { v -> it[table.currentSessionId] = v }
            if (clearTargetCardCode) it[table.targetCardCode] = null else targetCardCode?.let { v -> it[table.targetCardCode] = v }
            cardsCompleted?.let { v -> it[table.cardsCompleted] = v }
            stepCount?.let { v -> it[table.stepCount] = v }
            promptTokens?.let { v -> it[table.promptTokens] = v }
            completionTokens?.let { v -> it[table.completionTokens] = v }
            cachedTokens?.let { v -> it[table.cachedTokens] = v }
            cacheWriteTokens?.let { v -> it[table.cacheWriteTokens] = v }
            contextTokens?.let { v -> it[table.contextTokens] = v }
            rounds?.let { v -> it[table.roundsJson] = v }
        }
    }

    suspend fun markFinished(id: String, status: AgentRunStatus, stopReason: String?): Boolean = query {
        update({ (table.id eq id) and (table.status inList activeStatuses) }) {
            it[table.status] = status; it[table.stopReason] = stopReason?.take(1000); it[table.finishedAt] = Clock.System.now()
        } > 0
    }

    suspend fun recoverOrphanedRunsOnStartup(): Int = query {
        update({ table.status inList activeStatuses }) {
            it[table.status] = AgentRunStatus.STOPPED; it[table.stopReason] = "server_restarted"; it[table.finishedAt] = Clock.System.now()
        }
    }
}
