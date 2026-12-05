package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.Slice
import dev.voirilyn.voirilean.database.utils.asSlice
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import org.jetbrains.exposed.sql.statements.StatementType

class Cards : SqlDao<Cards.CardTable>(CardTable) {
    object CardTable : IdTable<CardId>("cards") {
        override val id = cardId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id).index()
        val code = varchar("code", 64)
        val title = varchar("title", 256)
        val kind = enumerationByName<CardKind>("kind", 24).default(CardKind.PROOF)
        val groupCode = varchar("group_code", 32).default("G")
        val status = enumerationByName<CardStatus>("status", 24).default(CardStatus.READY).index()
        val priority = integer("priority").default(0)
        val scope = text("scope").default("")
        val description = text("description").default("")
        val dependsOn = jsonb("depends_on", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val ownedPaths = jsonb("owned_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val deliverables = jsonb("deliverables", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val notesPaths = jsonb("notes_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val targetPath = varchar("target_path", 256).nullable()
        val targetCode = text("target_code").nullable()
        val targetSha256 = char("target_sha256", 64).nullable()
        val splitDepth = integer("split_depth").default(0)
        val createdBySplitId = splitId("created_by_split_id").nullable()
        val createdBySessionId = sessionId("created_by_session_id").nullable()
        val invalidStatementStreak = integer("invalid_statement_streak").default(0)
        val approvedByUserId = userId("approved_by_user_id").references(Users.UserTable.id).nullable()
        val approvedAt = timestamp("approved_at").nullable()
        val rolledBackAt = timestamp("rolled_back_at").nullable()
        val reviewSummary = text("review_summary").nullable()
        val resultRevisionId = revisionId("result_revision_id").nullable()
        val createdBy = userId("created_by").references(Users.UserTable.id).nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)

        init {
            uniqueIndex("ux_cards_project_code", projectId, code)
        }
    }

    private fun deserialize(row: ResultRow) = CardRecord(
        id = row[CardTable.id].value,
        projectId = row[CardTable.projectId],
        code = row[CardTable.code],
        title = row[CardTable.title],
        kind = row[CardTable.kind],
        groupCode = row[CardTable.groupCode],
        status = row[CardTable.status],
        priority = row[CardTable.priority],
        scope = row[CardTable.scope],
        description = row[CardTable.description],
        dependsOn = row[CardTable.dependsOn],
        ownedPaths = row[CardTable.ownedPaths],
        deliverables = row[CardTable.deliverables],
        notesPaths = row[CardTable.notesPaths],
        targetPath = row[CardTable.targetPath],
        targetCode = row[CardTable.targetCode],
        targetSha256 = row[CardTable.targetSha256],
        splitDepth = row[CardTable.splitDepth],
        createdBySplitId = row[CardTable.createdBySplitId],
        createdBySessionId = row[CardTable.createdBySessionId],
        invalidStatementStreak = row[CardTable.invalidStatementStreak],
        approvedByUserId = row[CardTable.approvedByUserId],
        approvedAt = row[CardTable.approvedAt],
        rolledBackAt = row[CardTable.rolledBackAt],
        reviewSummary = row[CardTable.reviewSummary],
        resultRevisionId = row[CardTable.resultRevisionId],
        createdBy = row[CardTable.createdBy],
        createdAt = row[CardTable.createdAt],
        updatedAt = row[CardTable.updatedAt],
    )

    suspend fun insertCard(
        projectId: ProjectId,
        code: String,
        title: String,
        kind: CardKind,
        groupCode: String,
        status: CardStatus,
        priority: Int,
        scope: String,
        description: String,
        dependsOn: List<String>,
        ownedPaths: List<String>,
        deliverables: List<String>,
        notesPaths: List<String>,
        targetPath: String?,
        targetCode: String?,
        targetSha256: String?,
        splitDepth: Int = 0,
        createdBySplitId: SplitId? = null,
        createdBySessionId: SessionId? = null,
        createdBy: UserId? = null,
        approvedByUserId: UserId? = null,
        approvedAt: Instant? = null,
    ): CardRecord = query {
        val now = Clock.System.now()
        val id = CardId.of(projectId, code)
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.code] = code
            it[table.title] = title
            it[table.kind] = kind
            it[table.groupCode] = groupCode
            it[table.status] = status
            it[table.priority] = priority
            it[table.scope] = scope
            it[table.description] = description
            it[table.dependsOn] = dependsOn
            it[table.ownedPaths] = ownedPaths
            it[table.deliverables] = deliverables
            it[table.notesPaths] = notesPaths
            it[table.targetPath] = targetPath
            it[table.targetCode] = targetCode
            it[table.targetSha256] = targetSha256
            it[table.splitDepth] = splitDepth
            it[table.createdBySplitId] = createdBySplitId
            it[table.createdBySessionId] = createdBySessionId
            it[table.invalidStatementStreak] = 0
            it[table.approvedByUserId] = approvedByUserId
            it[table.approvedAt] = approvedAt
            it[table.createdBy] = createdBy
            it[table.createdAt] = now
            it[table.updatedAt] = now
        }
        selectAll().where { table.id eq id }.single().let(::deserialize)
    }

    suspend fun findById(id: CardId): CardRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findByProjectAndCode(projectId: ProjectId, code: String): CardRecord? = query {
        selectAll().where { (table.projectId eq projectId) and (table.code eq code) }
            .singleOrNull()
            ?.let(::deserialize)
    }

    suspend fun resolveCard(projectId: ProjectId, idOrCode: String): CardRecord? {
        val parsed = if (idOrCode.contains(':')) {
            val cid = CardId(idOrCode)
            findById(cid)?.takeIf { it.projectId == projectId }
        } else {
            findByProjectAndCode(projectId, idOrCode)
        }
        return parsed
    }

    suspend fun listByProject(projectId: ProjectId): List<CardRecord> = query {
        selectAll().where { table.projectId eq projectId }
            .orderBy(table.priority to SortOrder.DESC, table.code to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listAll(): List<CardRecord> = query {
        selectAll()
            .orderBy(table.priority to SortOrder.DESC, table.id to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun listCards(
        projectId: ProjectId? = null,
        statuses: Set<CardStatus>? = null,
        kind: CardKind? = null,
        groupCode: String? = null,
        search: String? = null,
        includeVoided: Boolean = false,
        begin: Long,
        count: Int,
    ): Slice<CardRecord> = query {
        val query = selectAll()
        if (projectId != null) query.andWhere { table.projectId eq projectId }
        if (!statuses.isNullOrEmpty()) {
            query.andWhere { table.status inList statuses.toList() }
        } else if (!includeVoided) {
            query.andWhere { table.status notInList listOf(CardStatus.ARCHIVED, CardStatus.ROLLED_BACK) }
        }
        if (kind != null) query.andWhere { table.kind eq kind }
        if (!groupCode.isNullOrBlank()) query.andWhere { table.groupCode eq groupCode }
        if (!search.isNullOrBlank()) {
            val pattern = "%${search.trim().lowercase()}%"
            query.andWhere {
                (table.code.lowerCase() like pattern) or
                    (table.title.lowerCase() like pattern)
            }
        }
        query.orderBy(table.priority to SortOrder.DESC, table.code to SortOrder.ASC)
            .asSlice(begin, count)
            .map(::deserialize)
    }

    suspend fun updateCard(
        id: CardId,
        req: AdminUpdateCardRequest,
        targetCodeSha256: String? = null,
        targetPath: String? = null,
    ): CardRecord? = query {
        update({ table.id eq id }) {
            if (req.title != null) it[table.title] = req.title
            if (req.kind != null) it[table.kind] = req.kind
            if (req.groupCode != null) it[table.groupCode] = req.groupCode
            if (req.status != null) it[table.status] = req.status
            if (req.priority != null) it[table.priority] = req.priority
            if (req.scope != null) it[table.scope] = req.scope
            if (req.description != null) it[table.description] = req.description
            if (req.dependsOn != null) it[table.dependsOn] = req.dependsOn
            if (req.ownedPaths != null) it[table.ownedPaths] = req.ownedPaths
            if (req.deliverables != null) it[table.deliverables] = req.deliverables
            if (req.notesPaths != null) it[table.notesPaths] = req.notesPaths
            if (targetPath != null) it[table.targetPath] = targetPath
            if (req.targetCode != null) {
                it[table.targetCode] = req.targetCode
                if (targetCodeSha256 != null) it[table.targetSha256] = targetCodeSha256
            }
            it[table.updatedAt] = Clock.System.now()
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun updateStatus(
        id: CardId,
        status: CardStatus,
        reviewSummary: String? = null,
        resultRevisionId: RevisionId? = null,
    ): Boolean = query {
        update({ table.id eq id }) {
            it[table.status] = status
            if (reviewSummary != null) it[table.reviewSummary] = reviewSummary
            if (resultRevisionId != null) it[table.resultRevisionId] = resultRevisionId
            it[table.updatedAt] = Clock.System.now()
        } > 0
    }

    suspend fun updateAfterSplit(
        id: CardId,
        newDependsOn: List<String>,
        newStatus: CardStatus,
    ): Boolean = query {
        update({ table.id eq id }) {
            it[table.dependsOn] = newDependsOn
            it[table.status] = newStatus
            it[table.invalidStatementStreak] = 0
            it[table.updatedAt] = Clock.System.now()
        } > 0
    }

    suspend fun updateInvalidStreak(id: CardId, streak: Int): Boolean = query {
        update({ table.id eq id }) {
            it[table.invalidStatementStreak] = streak
            it[table.updatedAt] = Clock.System.now()
        } > 0
    }

    suspend fun approveTerminal(id: CardId, approverId: UserId, nextStatus: CardStatus): CardRecord? = query {
        val now = Clock.System.now()
        update({ table.id eq id }) {
            it[table.status] = nextStatus
            it[table.approvedByUserId] = approverId
            it[table.approvedAt] = now
            it[table.updatedAt] = now
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun markRolledBack(id: CardId): Boolean = query {
        val now = Clock.System.now()
        update({ table.id eq id }) {
            it[table.status] = CardStatus.ROLLED_BACK
            it[table.rolledBackAt] = now
            it[table.updatedAt] = now
        } > 0
    }

    suspend fun refreshBlockedToReady(projectId: ProjectId): Int = query {
        val all = selectAll().where { table.projectId eq projectId }.map(::deserialize)
        val completedCodes = all.filter { it.status.isTerminalComplete() }.map { it.code }.toSet()
        val completedIds = all.filter { it.status.isTerminalComplete() }.map { it.id.value }.toSet()
        var changed = 0
        for (card in all) {
            if (card.status == CardStatus.BLOCKED && card.dependsOn.all { it in completedCodes || it in completedIds }) {
                update({ table.id eq card.id }) {
                    it[table.status] = CardStatus.READY
                    it[table.updatedAt] = Clock.System.now()
                }
                changed++
            }
        }
        changed
    }

    private fun attributedCompletedCardsCte(projectId: ProjectId?): Pair<String, List<Pair<IColumnType<*>, Any?>>> {
        val projectFilter = if (projectId != null) " AND c.project_id = ?" else ""
        val args = if (projectId != null) listOf<Pair<IColumnType<*>, Any?>>(VarCharColumnType() to projectId.value) else emptyList()
        val cte = """
            WITH attributed AS (
              SELECT
                c.project_id,
                c.code AS card_code,
                c.title AS card_title,
                c.kind AS card_kind,
                c.status AS card_status,
                COALESCE(s.user_id, r.author_user_id) AS completer_user_id,
                CASE
                  WHEN s.created_at IS NOT NULL AND COALESCE(s.finished_at, s.updated_at) >= s.created_at
                  THEN EXTRACT(EPOCH FROM (COALESCE(s.finished_at, s.updated_at) - s.created_at)) * 1000.0
                  ELSE NULL
                END AS duration_ms,
                COALESCE(s.finished_at, s.updated_at, r.created_at, c.updated_at) AS completed_at
              FROM cards c
              LEFT JOIN revisions r ON r.id = c.result_revision_id AND r.card_id = c.id
              LEFT JOIN LATERAL (
                SELECT s0.id, s0.user_id, s0.created_at, s0.updated_at, s0.finished_at
                FROM sessions s0
                WHERE s0.card_id = c.id AND s0.state = 'COMPLETED'
                ORDER BY (r.session_id IS NOT NULL AND s0.id = r.session_id) DESC,
                         s0.finished_at DESC NULLS LAST,
                         s0.updated_at DESC
                LIMIT 1
              ) s ON TRUE
              WHERE c.status IN ('COMPLETED', 'DESIGN')$projectFilter
            )
        """.trimIndent()
        return cte to args
    }

    suspend fun queryLeaderboard(projectId: ProjectId?): Pair<List<LeaderboardEntry>, Int> = transactionQuery {
        val (cte, cteArgs) = attributedCompletedCardsCte(projectId)
        val kindCols = CardKind.entries.joinToString(",\n                ") { kind ->
            "COUNT(*) FILTER (WHERE a.card_kind = '${kind.name}')::INT AS cnt_${kind.name.lowercase()}"
        }
        val sql = """
            $cte
            SELECT
              u.id AS user_id,
              u.username,
              u.display_name,
              u.email,
              COUNT(*)::INT AS completed_count,
              COUNT(a.duration_ms)::INT AS timed_count,
              COALESCE(ROUND(SUM(a.duration_ms)), 0)::BIGINT AS total_duration_ms,
              ROUND(AVG(a.duration_ms))::BIGINT AS avg_duration_ms,
              MAX(a.completed_at) AS last_completed_at,
              $kindCols
            FROM attributed a
            LEFT JOIN users u ON u.id = a.completer_user_id
            GROUP BY u.id, u.username, u.display_name, u.email
            ORDER BY completed_count DESC, last_completed_at DESC NULLS LAST, u.username ASC
        """.trimIndent()

        var unattributedCount = 0
        val rawEntries = mutableListOf<LeaderboardEntry>()
        exec(sql, args = cteArgs, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val count = rs.getInt("completed_count")
                if (rs.getObject("user_id") == null) {
                    unattributedCount += count
                    continue
                }
                val kindCounts = buildMap {
                    for (kind in CardKind.entries) {
                        val c = rs.getInt("cnt_${kind.name.lowercase()}")
                        if (c > 0) put(kind.name, c)
                    }
                }
                val avgDuration = if (rs.getObject("avg_duration_ms") != null) rs.getLong("avg_duration_ms") else null
                val lastCompletedAt = rs.getTimestamp("last_completed_at")?.toInstant()?.toString()
                rawEntries += LeaderboardEntry(
                    rank = 0,
                    userId = rs.getLong("user_id"),
                    username = rs.getString("username"),
                    displayName = rs.getString("display_name"),
                    email = rs.getString("email"),
                    completedCount = count,
                    timedCount = rs.getInt("timed_count"),
                    totalDurationMs = rs.getLong("total_duration_ms"),
                    avgDurationMs = avgDuration,
                    lastCompletedAt = lastCompletedAt,
                    kindCounts = kindCounts,
                )
            }
        }

        var prevCount: Int? = null
        var prevRank = 0
        val ranked = rawEntries.mapIndexed { idx, entry ->
            val rank = if (prevCount == entry.completedCount) prevRank else (idx + 1)
            prevCount = entry.completedCount
            prevRank = rank
            entry.copy(rank = rank)
        }
        ranked to unattributedCount
    }

    suspend fun queryUserCompletedCards(
        userId: UserId,
        projectId: ProjectId?,
        page: Int,
        pageSize: Int,
    ): Pair<Int, List<LeaderboardTaskItem>> = transactionQuery {
        val (cte, cteArgs) = attributedCompletedCardsCte(projectId)
        val countSql = """
            $cte
            SELECT COUNT(*)::INT AS total
            FROM attributed a
            WHERE a.completer_user_id = ?
        """.trimIndent()
        val countArgs = cteArgs + (IntegerColumnType() to userId.value)
        val total = exec(countSql, args = countArgs, explicitStatementType = StatementType.SELECT) { rs ->
            if (rs.next()) rs.getInt("total") else 0
        } ?: 0

        if (total == 0) return@transactionQuery 0 to emptyList()

        val offset = ((page - 1).coerceAtLeast(0)) * pageSize
        val listSql = """
            $cte
            SELECT
              a.project_id,
              p.title AS project_title,
              a.card_code,
              a.card_title,
              a.card_kind,
              a.card_status,
              ROUND(a.duration_ms)::BIGINT AS duration_ms,
              a.completed_at
            FROM attributed a
            JOIN projects p ON p.id = a.project_id
            WHERE a.completer_user_id = ?
            ORDER BY a.completed_at DESC NULLS LAST, a.card_code ASC
            LIMIT ? OFFSET ?
        """.trimIndent()
        val listArgs = cteArgs + listOf(
            IntegerColumnType() to userId.value,
            IntegerColumnType() to pageSize,
            IntegerColumnType() to offset,
        )
        val items = mutableListOf<LeaderboardTaskItem>()
        exec(listSql, args = listArgs, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val durationMs = if (rs.getObject("duration_ms") != null) rs.getLong("duration_ms") else null
                val completedAt = rs.getTimestamp("completed_at")?.toInstant()?.toString()
                items += LeaderboardTaskItem(
                    projectId = rs.getString("project_id"),
                    projectTitle = rs.getString("project_title"),
                    cardCode = rs.getString("card_code"),
                    title = rs.getString("card_title"),
                    kind = rs.getString("card_kind"),
                    status = rs.getString("card_status"),
                    durationMs = durationMs,
                    completedAt = completedAt,
                )
            }
        }
        total to items
    }

    suspend fun countSummaryByProject(): Map<ProjectId, Pair<Int, Int>> = transactionQuery {
        val sql = """
            SELECT
              project_id,
              COUNT(*) FILTER (WHERE status NOT IN ('ARCHIVED', 'ROLLED_BACK'))::INT AS total_cnt,
              COUNT(*) FILTER (WHERE status IN ('COMPLETED', 'DESIGN'))::INT AS completed_cnt
            FROM cards
            GROUP BY project_id
        """.trimIndent()
        val res = linkedMapOf<ProjectId, Pair<Int, Int>>()
        exec(sql, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                res[ProjectId(rs.getString("project_id"))] =
                    rs.getInt("total_cnt") to rs.getInt("completed_cnt")
            }
        }
        res
    }
}
