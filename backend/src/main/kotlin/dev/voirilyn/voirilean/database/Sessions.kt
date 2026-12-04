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
import org.jetbrains.exposed.sql.statements.StatementType

class Sessions : SqlDao<Sessions.SessionTable>(SessionTable) {
    object SessionTable : IdTable<SessionId>("sessions") {
        override val id = sessionId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val cardId = cardId("card_id").references(Cards.CardTable.id).index()
        val userId = userId("user_id").references(Users.UserTable.id).index()
        val state = enumerationByName<SessionState>("state", 24).default(SessionState.ACTIVE).index()
        val baseRevisionId = revisionId("base_revision_id")
        val publishedRevisionId = revisionId("published_revision_id").nullable()
        val workspacePath = varchar("workspace_path", 256).nullable()
        val lastActivityAt = timestamp("last_activity_at").defaultExpression(CurrentTimestamp)
        val expiresAt = timestamp("expires_at").index()
        val failureReason = text("failure_reason").nullable()
        val giveUpReason = enumerationByName<GiveUpReason>("give_up_reason", 32).nullable()
        val giveUpDetail = text("give_up_detail").nullable()
        val giveUpEvidence = text("give_up_evidence").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val finishedAt = timestamp("finished_at").nullable()
        override val primaryKey = PrimaryKey(id)
    }

    override fun Transaction.init() {
        exec(
            """
            CREATE UNIQUE INDEX IF NOT EXISTS ux_sessions_active_card
            ON sessions (card_id)
            WHERE state IN ('ACTIVE', 'REVIEW', 'VALIDATION_FAILED', 'CONFLICT')
            """.trimIndent()
        )
    }

    private fun deserialize(row: ResultRow) = SessionRecord(
        id = row[SessionTable.id].value,
        projectId = row[SessionTable.projectId],
        cardId = row[SessionTable.cardId],
        userId = row[SessionTable.userId],
        state = row[SessionTable.state],
        baseRevisionId = row[SessionTable.baseRevisionId],
        publishedRevisionId = row[SessionTable.publishedRevisionId],
        workspacePath = row[SessionTable.workspacePath],
        lastActivityAt = row[SessionTable.lastActivityAt],
        expiresAt = row[SessionTable.expiresAt],
        failureReason = row[SessionTable.failureReason],
        giveUpReason = row[SessionTable.giveUpReason],
        giveUpDetail = row[SessionTable.giveUpDetail],
        giveUpEvidence = row[SessionTable.giveUpEvidence],
        createdAt = row[SessionTable.createdAt],
        updatedAt = row[SessionTable.updatedAt],
        finishedAt = row[SessionTable.finishedAt],
    )

    private val activeStates = listOf(
        SessionState.ACTIVE,
        SessionState.REVIEW,
        SessionState.VALIDATION_FAILED,
        SessionState.CONFLICT,
    )

    suspend fun createSession(
        id: SessionId,
        projectId: ProjectId,
        cardId: CardId,
        userId: UserId,
        baseRevisionId: RevisionId,
        workspacePath: String,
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
            it[table.workspacePath] = workspacePath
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
        selectAll().where { table.state inList activeStates }.map(::deserialize)
    }

    suspend fun listActiveByProject(projectId: ProjectId): List<SessionRecord> = query {
        selectAll().where { (table.projectId eq projectId) and (table.state inList activeStates) }.map(::deserialize)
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
        giveUpReason: GiveUpReason? = null,
        giveUpDetail: String? = null,
        giveUpEvidence: String? = null,
        clearWorkspace: Boolean = false,
        finished: Boolean = false,
    ): SessionRecord? = query {
        val now = Clock.System.now()
        update({ table.id eq id }) {
            it[table.state] = state
            it[table.failureReason] = failureReason
            if (publishedRevisionId != null) it[table.publishedRevisionId] = publishedRevisionId
            if (giveUpReason != null) it[table.giveUpReason] = giveUpReason
            if (giveUpDetail != null) it[table.giveUpDetail] = giveUpDetail
            if (giveUpEvidence != null) it[table.giveUpEvidence] = giveUpEvidence
            if (clearWorkspace) it[table.workspacePath] = null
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
        val expirableStates = listOf(SessionState.ACTIVE, SessionState.VALIDATION_FAILED, SessionState.CONFLICT)
        selectAll().where { (table.state inList expirableStates) and (table.expiresAt less now) }.map(::deserialize)
    }

    suspend fun countActiveByProject(): Map<ProjectId, Int> = transactionQuery {
        val sql = """
            SELECT project_id, COUNT(*)::INT AS cnt
            FROM sessions
            WHERE state IN ('ACTIVE', 'REVIEW', 'VALIDATION_FAILED', 'CONFLICT')
            GROUP BY project_id
        """.trimIndent()
        val res = linkedMapOf<ProjectId, Int>()
        exec(sql, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                res[ProjectId(rs.getString("project_id"))] = rs.getInt("cnt")
            }
        }
        res
    }

    suspend fun listActiveWithDetails(): List<ActiveClaimRow> = transactionQuery {
        val sql = """
            SELECT
              s.id AS session_id,
              s.project_id,
              p.title AS project_title,
              c.code AS card_code,
              c.title AS card_title,
              c.kind AS card_kind,
              s.state AS session_state,
              u.username,
              u.display_name,
              u.email,
              s.created_at,
              s.updated_at,
              s.expires_at
            FROM sessions s
            JOIN cards c ON c.id = s.card_id
            JOIN projects p ON p.id = s.project_id
            JOIN users u ON u.id = s.user_id
            WHERE s.state IN ('ACTIVE', 'REVIEW', 'VALIDATION_FAILED', 'CONFLICT')
            ORDER BY s.updated_at DESC
        """.trimIndent()
        val list = mutableListOf<ActiveClaimRow>()
        exec(sql, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                list += ActiveClaimRow(
                    sessionId = rs.getString("session_id"),
                    projectId = rs.getString("project_id"),
                    projectTitle = rs.getString("project_title"),
                    cardCode = rs.getString("card_code"),
                    cardTitle = rs.getString("card_title"),
                    cardKind = rs.getString("card_kind"),
                    state = rs.getString("session_state").lowercase(),
                    ownerUsername = rs.getString("username"),
                    ownerDisplayName = rs.getString("display_name"),
                    ownerEmail = rs.getString("email"),
                    createdAt = rs.getTimestamp("created_at").toInstant().toString(),
                    updatedAt = rs.getTimestamp("updated_at").toInstant().toString(),
                    expiresAt = rs.getTimestamp("expires_at").toInstant().toString(),
                )
            }
        }
        list
    }
}
