package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

class Sessions : SqlDao<Sessions.SessionTable>(SessionTable) {
    object SessionTable : IdTable<SessionId>("sessions") {
        override val id = sessionId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id)
        val cardId = cardId("card_id").references(Cards.CardTable.id)
        val userId = userId("user_id").references(Users.UserTable.id)
        val state = enumerationByName<SessionState>("state", 24).default(SessionState.ACTIVE)
        val failureReason = text("failure_reason").nullable()
        val agentModel = varchar("agent_model", 128).nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val endedAt = timestamp("ended_at").nullable()
        override val primaryKey = PrimaryKey(id)

        init {
            uniqueIndex("ux_sessions_active_card", cardId) {
                state eq SessionState.ACTIVE
            }
            index("ix_sessions_active_project", false, projectId) {
                state eq SessionState.ACTIVE
            }
            index("ix_sessions_active_user", false, userId) {
                state eq SessionState.ACTIVE
            }
            index("ix_sessions_card_created", false, cardId, createdAt)
        }
    }

    private val expiresAtById = ConcurrentHashMap<SessionId, Instant>()

    fun expiresAtOf(id: SessionId, defaultExpiresAt: Instant): Instant =
        expiresAtById.computeIfAbsent(id) { defaultExpiresAt }

    fun touchActivity(id: SessionId, expiresAt: Instant) {
        expiresAtById[id] = expiresAt
    }

    internal fun clearExpiry(id: SessionId) {
        expiresAtById.remove(id)
    }

    private fun deserialize(row: ResultRow) = SessionRecord(
        id = row[SessionTable.id].value,
        projectId = row[SessionTable.projectId],
        cardId = row[SessionTable.cardId],
        userId = row[SessionTable.userId],
        state = row[SessionTable.state],
        failureReason = row[SessionTable.failureReason],
        agentModel = row[SessionTable.agentModel],
        createdAt = row[SessionTable.createdAt],
        endedAt = row[SessionTable.endedAt],
    )

    suspend fun createSession(
        id: SessionId,
        projectId: ProjectId,
        cardId: CardId,
        userId: UserId,
        expiresAt: Instant,
    ): SessionRecord = query {
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.cardId] = cardId
            it[table.userId] = userId
            it[table.state] = SessionState.ACTIVE
            it[table.createdAt] = now
        }
        expiresAtById[id] = expiresAt
        SessionRecord(
            id = id,
            projectId = projectId,
            cardId = cardId,
            userId = userId,
            state = SessionState.ACTIVE,
            failureReason = null,
            createdAt = now,
        )
    }

    suspend fun findById(id: SessionId): SessionRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun lockForUpdate(id: SessionId): SessionRecord? = query {
        selectAll().where { table.id eq id }.forUpdate().singleOrNull()?.let(::deserialize)
    }

    suspend fun listActiveByUser(userId: UserId): List<SessionRecord> = query {
        selectAll().where { (table.userId eq userId) and (table.state eq SessionState.ACTIVE) }
            .orderBy(table.createdAt to SortOrder.DESC, table.id to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listActiveByProject(projectId: ProjectId): List<SessionRecord> = query {
        selectAll().where { (table.projectId eq projectId) and (table.state eq SessionState.ACTIVE) }
            .orderBy(table.createdAt to SortOrder.DESC, table.id to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun countActiveByUser(userId: UserId): Int = query {
        selectAll().where { (table.userId eq userId) and (table.state eq SessionState.ACTIVE) }.count().toInt()
    }

    suspend fun countActiveGlobal(): Int = query {
        selectAll().where { table.state eq SessionState.ACTIVE }.count().toInt()
    }

    suspend fun findActiveByCard(cardId: CardId): SessionRecord? = query {
        selectAll().where { (table.cardId eq cardId) and (table.state eq SessionState.ACTIVE) }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listByCard(cardId: CardId, limit: Int = 100): List<SessionRecord> = query {
        selectAll().where { table.cardId eq cardId }
            .orderBy(table.createdAt to SortOrder.DESC, table.id to SortOrder.ASC)
            .limit(limit)
            .map(::deserialize)
    }

    suspend fun updateState(
        id: SessionId,
        state: SessionState,
        failureReason: String? = null,
    ): Boolean = query {
        val now = Clock.System.now()
        val updated = update({ table.id eq id }) {
            it[table.state] = state
            it[table.failureReason] = failureReason
            if (!state.isActive()) it[table.endedAt] = now
        } > 0
        if (!state.isActive()) expiresAtById.remove(id)
        updated
    }

    suspend fun updateAgentModel(id: SessionId, model: String?): Boolean = query {
        update({ table.id eq id }) { it[table.agentModel] = model?.trim()?.take(128)?.takeIf { s -> s.isNotEmpty() } } > 0
    }

    suspend fun findExpiredSessions(now: Instant, inactivityTimeout: Duration): List<SessionRecord> {
        val active = query { selectAll().where { table.state eq SessionState.ACTIVE }.map(::deserialize) }
        val activeIds = active.mapTo(HashSet(active.size)) { it.id }
        expiresAtById.keys.retainAll(activeIds)
        return active.filter { expiresAtOf(it.id, now + inactivityTimeout) < now }
    }

    suspend fun countActiveByProject(projectId: ProjectId? = null): Map<ProjectId, Int> = query {
        val cnt = table.id.count()
        select(table.projectId, cnt)
            .where {
                val base = table.state eq SessionState.ACTIVE
                if (projectId != null) base and (table.projectId eq projectId) else base
            }
            .groupBy(table.projectId)
            .associate { row -> row[table.projectId] to row[cnt].toInt() }
    }

    suspend fun listActiveWithDetails(): List<ActiveClaimRow> = query {
        SessionTable
            .join(Cards.CardTable, JoinType.INNER, SessionTable.cardId, Cards.CardTable.id)
            .join(Users.UserTable, JoinType.INNER, SessionTable.userId, Users.UserTable.id)
            .select(
                SessionTable.id,
                SessionTable.projectId,
                Cards.CardTable.code,
                Cards.CardTable.title,
                SessionTable.state,
                SessionTable.userId,
                SessionTable.createdAt,
                Users.UserTable.username,
                Users.UserTable.displayName,
            )
            .where { SessionTable.state eq SessionState.ACTIVE }
            .orderBy(SessionTable.createdAt to SortOrder.ASC, SessionTable.id to SortOrder.ASC)
            .map { row ->
                ActiveClaimRow(
                    sessionId = row[SessionTable.id].value.value,
                    projectId = row[SessionTable.projectId].value,
                    cardCode = row[Cards.CardTable.code],
                    cardTitle = row[Cards.CardTable.title],
                    state = row[SessionTable.state].name.lowercase(),
                    ownerUserId = row[SessionTable.userId].value,
                    ownerUsername = row[Users.UserTable.username],
                    ownerDisplayName = row[Users.UserTable.displayName],
                    createdAt = row[SessionTable.createdAt].epochSeconds,
                )
            }
    }

    suspend fun listRecentTerminalOutcomes(
        since: Instant,
        projectId: ProjectId? = null,
        limit: Int = 64,
    ): Map<String, String> = query {
        select(SessionTable.id, SessionTable.state)
            .where {
                var cond: Op<Boolean> = (SessionTable.state neq SessionState.ACTIVE) and
                    SessionTable.endedAt.isNotNull() and
                    (SessionTable.endedAt greaterEq since)
                if (projectId != null) cond = cond and (SessionTable.projectId eq projectId)
                cond
            }
            .orderBy(SessionTable.endedAt to SortOrder.DESC, SessionTable.id to SortOrder.DESC)
            .limit(limit)
            .associate { row -> row[SessionTable.id].value.value to row[SessionTable.state].name.lowercase() }
    }
}
