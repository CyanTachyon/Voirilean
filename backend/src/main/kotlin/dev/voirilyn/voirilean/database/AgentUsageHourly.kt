package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.dataClass.TokenUsage
import dev.voirilyn.voirilean.dataClass.UserId
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.plus
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class AgentUsageHourly : SqlDao<AgentUsageHourly.AgentUsageHourlyTable>(AgentUsageHourlyTable) {
    object AgentUsageHourlyTable : Table("agent_usage_hourly") {
        val bucketHour = timestamp("bucket_hour")
        val userId = userId("user_id").references(Users.UserTable.id)
        val projectId = varchar("project_id", 64)
        val model = varchar("model", 128)
        val stepCount = integer("step_count").default(0)
        val promptTokens = long("prompt_tokens").default(0L)
        val cachedTokens = long("cached_tokens").default(0L)
        val cacheWriteTokens = long("cache_write_tokens").default(0L)
        val completionTokens = long("completion_tokens").default(0L)
        override val primaryKey = PrimaryKey(bucketHour, userId, projectId, model)

        init {
            index("ix_usage_hourly_user_hour", false, userId, bucketHour)
            index("ix_usage_hourly_model_hour", false, model, bucketHour)
        }
    }

    data class UsageHourlyRow(val bucketHour: Instant, val userId: UserId, val projectId: String, val model: String, val stepCount: Int, val tokens: TokenUsage)

    companion object {
        fun floorToHourUtc(instant: Instant): Instant = Instant.fromEpochSeconds(Math.floorDiv(instant.epochSeconds, 3600L) * 3600L)
    }

    suspend fun recordDelta(bucketHour: Instant, userId: UserId, projectId: String, model: String, stepDelta: Int, tokens: TokenUsage) = query {
        upsert(table.bucketHour, table.userId, table.projectId, table.model, onUpdate = {
            it[table.stepCount] = table.stepCount + stepDelta
            it[table.promptTokens] = table.promptTokens + tokens.prompt
            it[table.cachedTokens] = table.cachedTokens + tokens.cached
            it[table.cacheWriteTokens] = table.cacheWriteTokens + tokens.cacheWrite
            it[table.completionTokens] = table.completionTokens + tokens.completion
        }) {
            it[table.bucketHour] = bucketHour; it[table.userId] = userId; it[table.projectId] = projectId.take(64); it[table.model] = model.take(128)
            it[table.stepCount] = stepDelta; it[table.promptTokens] = tokens.prompt; it[table.cachedTokens] = tokens.cached
            it[table.cacheWriteTokens] = tokens.cacheWrite; it[table.completionTokens] = tokens.completion
        }
    }

    suspend fun sumAllTokens(): Long = query {
        val pSum = table.promptTokens.sum()
        val cSum = table.cachedTokens.sum()
        val wSum = table.cacheWriteTokens.sum()
        val oSum = table.completionTokens.sum()
        val row = table.select(pSum, cSum, wSum, oSum).singleOrNull() ?: return@query 0L
        ((row[pSum] ?: 0L) + (row[cSum] ?: 0L) + (row[wSum] ?: 0L) + (row[oSum] ?: 0L)).coerceAtLeast(0L)
    }

    suspend fun sumTokensByHour(hours: List<Instant>): Map<Instant, Long> {
        if (hours.isEmpty()) return emptyMap()
        return query {
            val pSum = table.promptTokens.sum()
            val cSum = table.cachedTokens.sum()
            val wSum = table.cacheWriteTokens.sum()
            val oSum = table.completionTokens.sum()
            table.select(table.bucketHour, pSum, cSum, wSum, oSum)
                .where { table.bucketHour inList hours }
                .groupBy(table.bucketHour)
                .associate { row ->
                    val total = (row[pSum] ?: 0L) + (row[cSum] ?: 0L) + (row[wSum] ?: 0L) + (row[oSum] ?: 0L)
                    row[table.bucketHour] to total.coerceAtLeast(0L)
                }
        }
    }

    suspend fun listInRange(from: Instant, to: Instant, userId: UserId? = null, model: String? = null, projectId: ProjectId? = null): List<UsageHourlyRow> = query {
        selectAll().where {
            var cond: Op<Boolean> = (table.bucketHour greaterEq from) and (table.bucketHour less to)
            if (userId != null) cond = cond and (table.userId eq userId)
            if (model != null) cond = cond and (table.model eq model)
            if (projectId != null) cond = cond and (table.projectId eq projectId.value)
            cond
        }.map { r ->
            UsageHourlyRow(
                r[table.bucketHour], r[table.userId], r[table.projectId], r[table.model], r[table.stepCount],
                TokenUsage(r[table.promptTokens], r[table.cachedTokens], r[table.cacheWriteTokens], r[table.completionTokens]),
            )
        }
    }
}
