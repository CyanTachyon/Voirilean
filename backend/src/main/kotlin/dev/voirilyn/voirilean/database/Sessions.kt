package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class Sessions : SqlDao<Sessions.SessionTable>(SessionTable) {
    object SessionTable : IdTable<SessionId>("sessions") {
        override val id = sessionId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val cardId = cardId("card_id").references(Cards.CardTable.id).index()
        val userId = userId("user_id").references(Users.UserTable.id).index()
        val state = enumerationByName<SessionState>("state", 24).default(SessionState.ACTIVE).index()
        val baseRevisionId = revisionId("base_revision_id")
        val publishedRevisionId = revisionId("published_revision_id").nullable()
        val lastActivityAt = timestamp("last_activity_at").defaultExpression(CurrentTimestamp)
        val expiresAt = timestamp("expires_at")
        val failureReason = text("failure_reason").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val finishedAt = timestamp("finished_at").nullable()
        override val primaryKey = PrimaryKey(id)

        init {
            uniqueIndex("ux_sessions_active_card", cardId) {
                state inList listOf(SessionState.ACTIVE, SessionState.REVIEW, SessionState.VALIDATION_FAILED)
            }
            index("ix_sessions_expiring", false, expiresAt) {
                state inList listOf(SessionState.ACTIVE, SessionState.VALIDATION_FAILED)
            }
        }
    }

    private fun deserialize(row: ResultRow) = SessionRecord(
        id = row[SessionTable.id].value,
        projectId = row[SessionTable.projectId],
        cardId = row[SessionTable.cardId],
        userId = row[SessionTable.userId],
        state = row[SessionTable.state],
        baseRevisionId = row[SessionTable.baseRevisionId],
        publishedRevisionId = row[SessionTable.publishedRevisionId],
        lastActivityAt = row[SessionTable.lastActivityAt],
        expiresAt = row[SessionTable.expiresAt],
        failureReason = row[SessionTable.failureReason],
        createdAt = row[SessionTable.createdAt],
        updatedAt = row[SessionTable.updatedAt],
        finishedAt = row[SessionTable.finishedAt],
    )

    private val activeStates = listOf(
        SessionState.ACTIVE,
        SessionState.REVIEW,
        SessionState.VALIDATION_FAILED,
    )

    suspend fun createSession(
        id: SessionId,
        projectId: ProjectId,
        cardId: CardId,
        userId: UserId,
        baseRevisionId: RevisionId,
        expiresAt: Instant,
    ): SessionRecord = query {
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.cardId] = cardId
            it[table.userId] = userId
            it[table.state] = SessionState.ACTIVE
            it[table.baseRevisionId] = baseRevisionId
            it[table.lastActivityAt] = now
            it[table.expiresAt] = expiresAt
            it[table.createdAt] = now
            it[table.updatedAt] = now
        }
        selectAll().where { table.id eq id }.single().let(::deserialize)
    }

    suspend fun findById(id: SessionId): SessionRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listActive(): List<SessionRecord> = query {
        selectAll().where { table.state inList activeStates }
            .orderBy(table.updatedAt to SortOrder.DESC, table.id to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listActiveByProject(projectId: ProjectId): List<SessionRecord> = query {
        selectAll().where { (table.projectId eq projectId) and (table.state inList activeStates) }
            .orderBy(table.updatedAt to SortOrder.DESC, table.id to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listAll(limit: Int = 500): List<SessionRecord> = query {
        selectAll().orderBy(table.createdAt to SortOrder.DESC).limit(limit).map(::deserialize)
    }

    suspend fun listByProject(projectId: ProjectId, limit: Int = 500): List<SessionRecord> = query {
        selectAll().where { table.projectId eq projectId }
            .orderBy(table.createdAt to SortOrder.DESC)
            .limit(limit)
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

    suspend fun touchActivity(id: SessionId, expiresAt: Instant): Instant = query {
        val now = Clock.System.now()
        update({ table.id eq id }) {
            it[table.lastActivityAt] = now
            it[table.expiresAt] = expiresAt
            it[table.updatedAt] = now
        }
        now
    }

    suspend fun updateState(
        id: SessionId,
        state: SessionState,
        failureReason: String? = null,
        publishedRevisionId: RevisionId? = null,
        finished: Boolean = false,
    ): SessionRecord? = query {
        val now = Clock.System.now()
        update({ table.id eq id }) {
            it[table.state] = state
            it[table.failureReason] = failureReason
            if (publishedRevisionId != null) it[table.publishedRevisionId] = publishedRevisionId
            if (finished) it[table.finishedAt] = now
            it[table.updatedAt] = now
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun updateBaseRevision(id: SessionId, newBase: RevisionId): Boolean = query {
        update({ table.id eq id }) {
            it[table.baseRevisionId] = newBase
            it[table.state] = SessionState.ACTIVE
            it[table.failureReason] = null
            it[table.updatedAt] = Clock.System.now()
        } > 0
    }

    suspend fun findExpiredSessions(now: Instant): List<SessionRecord> = query {
        val expirableStates = listOf(SessionState.ACTIVE, SessionState.VALIDATION_FAILED)
        selectAll().where { (table.state inList expirableStates) and (table.expiresAt less now) }.map(::deserialize)
    }

    suspend fun countActiveByProject(): Map<ProjectId, Int> = query {
        val cnt = table.id.count()
        select(table.projectId, cnt)
            .where { table.state inList activeStates }
            .groupBy(table.projectId)
            .associate { row -> row[table.projectId] to row[cnt].toInt() }
    }

    suspend fun listActiveWithDetails(): List<ActiveClaimRow> = query {
        SessionTable
            .join(Cards.CardTable, JoinType.INNER, SessionTable.cardId, Cards.CardTable.id)
            .join(Projects.ProjectTable, JoinType.INNER, SessionTable.projectId, Projects.ProjectTable.id)
            .join(Users.UserTable, JoinType.INNER, SessionTable.userId, Users.UserTable.id)
            .select(
                SessionTable.id,
                SessionTable.projectId,
                Projects.ProjectTable.title,
                Cards.CardTable.code,
                Cards.CardTable.title,
                Cards.CardTable.kind,
                SessionTable.state,
                Users.UserTable.username,
                Users.UserTable.displayName,
                Users.UserTable.email,
                SessionTable.createdAt,
                SessionTable.updatedAt,
                SessionTable.expiresAt,
            )
            .where { SessionTable.state inList activeStates }
            .orderBy(SessionTable.updatedAt to SortOrder.DESC)
            .map { row ->
                ActiveClaimRow(
                    sessionId = row[SessionTable.id].value.value,
                    projectId = row[SessionTable.projectId].value,
                    projectTitle = row[Projects.ProjectTable.title],
                    cardCode = row[Cards.CardTable.code],
                    cardTitle = row[Cards.CardTable.title],
                    cardKind = row[Cards.CardTable.kind].name,
                    state = row[SessionTable.state].name.lowercase(),
                    ownerUsername = row[Users.UserTable.username],
                    ownerDisplayName = row[Users.UserTable.displayName],
                    ownerEmail = row[Users.UserTable.email],
                    createdAt = row[SessionTable.createdAt].toString(),
                    updatedAt = row[SessionTable.updatedAt].toString(),
                    expiresAt = row[SessionTable.expiresAt].toString(),
                )
            }
    }
}
