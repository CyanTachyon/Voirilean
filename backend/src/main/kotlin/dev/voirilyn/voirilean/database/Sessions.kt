package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.KotlinInstantColumnType
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class Sessions : SqlDao<Sessions.SessionTable>(SessionTable) {
    object SessionTable : IdTable<SessionId>("sessions") {
        override val id = sessionId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id)
        val cardId = cardId("card_id").references(Cards.CardTable.id)
        val userId = userId("user_id").references(Users.UserTable.id)
        val state = enumerationByName<SessionState>("state", 24).default(SessionState.ACTIVE)
        val expiresAt = timestamp("expires_at")
        val failureReason = text("failure_reason").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val endedAt = timestamp("ended_at").nullable()
        override val primaryKey = PrimaryKey(id)

        init {
            uniqueIndex("ux_sessions_active_card", cardId) {
                state inList listOf(SessionState.ACTIVE, SessionState.REVIEW)
            }
            index("ix_sessions_expiring", false, expiresAt) {
                state eq SessionState.ACTIVE
            }
            index("ix_sessions_active_project", false, projectId) {
                state inList listOf(SessionState.ACTIVE, SessionState.REVIEW)
            }
            index("ix_sessions_active_user", false, userId) {
                state inList listOf(SessionState.ACTIVE, SessionState.REVIEW)
            }
            index("ix_sessions_card_created", false, cardId, createdAt)
        }
    }

    private fun deserialize(row: ResultRow) = SessionRecord(
        id = row[SessionTable.id].value,
        projectId = row[SessionTable.projectId],
        cardId = row[SessionTable.cardId],
        userId = row[SessionTable.userId],
        state = row[SessionTable.state],
        expiresAt = row[SessionTable.expiresAt],
        failureReason = row[SessionTable.failureReason],
        createdAt = row[SessionTable.createdAt],
        endedAt = row[SessionTable.endedAt],
    )

    private val activeStates = listOf(
        SessionState.ACTIVE,
        SessionState.REVIEW,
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
            it[table.expiresAt] = expiresAt
            it[table.createdAt] = now
        }
        SessionRecord(
            id = id,
            projectId = projectId,
            cardId = cardId,
            userId = userId,
            state = SessionState.ACTIVE,
            expiresAt = expiresAt,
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
        selectAll().where { (table.userId eq userId) and (table.state inList activeStates) }
            .orderBy(table.expiresAt to SortOrder.DESC, table.id to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listActiveByProject(projectId: ProjectId): List<SessionRecord> = query {
        selectAll().where { (table.projectId eq projectId) and (table.state inList activeStates) }
            .orderBy(table.expiresAt to SortOrder.DESC, table.id to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun countActiveByUser(userId: UserId): Int = query {
        selectAll().where { (table.userId eq userId) and (table.state inList activeStates) }.count().toInt()
    }

    suspend fun countActiveGlobal(): Int = query {
        selectAll().where { table.state inList activeStates }.count().toInt()
    }

    suspend fun findActiveByCard(cardId: CardId): SessionRecord? = query {
        selectAll().where { (table.cardId eq cardId) and (table.state inList activeStates) }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listByCard(cardId: CardId, limit: Int = 100): List<SessionRecord> = query {
        selectAll().where { table.cardId eq cardId }
            .orderBy(table.createdAt to SortOrder.DESC, table.id to SortOrder.ASC)
            .limit(limit)
            .map(::deserialize)
    }

    suspend fun touchActivity(id: SessionId, expiresAt: Instant) {
        query {
            update({ table.id eq id }) {
                it[table.expiresAt] = expiresAt
            }
        }
    }

    suspend fun updateState(
        id: SessionId,
        state: SessionState,
        failureReason: String? = null,
    ): Boolean = query {
        val now = Clock.System.now()
        update({ table.id eq id }) {
            it[table.state] = state
            it[table.failureReason] = failureReason
            if (state.isActive()) {
                it[table.endedAt] = null
            } else {
                it[table.endedAt] = Case()
                    .When(with(SqlExpressionBuilder) { table.endedAt.isNotNull() }, table.endedAt)
                    .Else(LiteralOp(KotlinInstantColumnType(), now))
            }
        } > 0
    }

    suspend fun findExpiredSessions(now: Instant): List<SessionRecord> = query {
        selectAll().where { (table.state eq SessionState.ACTIVE) and (table.expiresAt less now) }.map(::deserialize)
    }

    suspend fun countActiveByProject(): Map<ProjectId, Int> = query {
        val cnt = table.id.count()
        select(table.projectId, cnt)
            .where { table.state inList activeStates }
            .groupBy(table.projectId)
            .associate { row -> row[table.projectId] to row[cnt].toInt() }
    }

    suspend fun countActiveByProject(projectId: ProjectId): Int = query {
        selectAll().where { (table.projectId eq projectId) and (table.state inList activeStates) }.count().toInt()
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
                SessionTable.createdAt,
                Users.UserTable.username,
                Users.UserTable.displayName,
            )
            .where { SessionTable.state inList activeStates }
            .orderBy(SessionTable.createdAt to SortOrder.ASC, SessionTable.id to SortOrder.ASC)
            .map { row ->
                ActiveClaimRow(
                    sessionId = row[SessionTable.id].value.value,
                    projectId = row[SessionTable.projectId].value,
                    cardCode = row[Cards.CardTable.code],
                    cardTitle = row[Cards.CardTable.title],
                    state = row[SessionTable.state].name.lowercase(),
                    ownerUsername = row[Users.UserTable.username],
                    ownerDisplayName = row[Users.UserTable.displayName],
                    createdAt = row[SessionTable.createdAt].epochSeconds,
                )
            }
    }
}
