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

class Cards : SqlDao<Cards.CardTable>(CardTable) {
    data class UserLeaderboardAggregate(
        val userId: UserId,
        val completedCount: Int,
        val timedCount: Int,
        val totalDurationMs: Long,
        val avgDurationMs: Long?,
        val lastCompletedAt: Instant?,
        val kindCounts: Map<String, Int>,
    )

    object CardTable : IdTable<CardId>("cards") {
        override val id = cardId("id").entityId()
        val projectId = projectId("project_id").references(Projects.ProjectTable.id)
        val code = varchar("code", 64)
        val title = varchar("title", 256)
        val kind = enumerationByName<CardKind>("kind", 24).default(CardKind.PROOF)
        val status = enumerationByName<CardStatus>("status", 24).default(CardStatus.READY)
        val priority = integer("priority").default(0)
        val description = text("description").default("")
        val dependsOn = jsonb("depends_on", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val ownedPaths = jsonb("owned_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val targetCode = text("target_code").nullable()
        val splitDepth = integer("split_depth").default(0)
        val createdBySplitId = splitId("created_by_split_id").nullable()
        val reviewSummary = text("review_summary").nullable()
        val completedByUserId = userId("completed_by_user_id").references(Users.UserTable.id).nullable()
        val completedAt = timestamp("completed_at").nullable()
        val completionDurationMs = long("completion_duration_ms").nullable()
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)

        init {
            uniqueIndex("ux_cards_project_code", projectId, code)
            index("ix_cards_completed_by_user", false, completedByUserId, completedAt) {
                status eq CardStatus.COMPLETED
            }
        }
    }

    private fun deserialize(row: ResultRow) = CardRecord(
        id = row[CardTable.id].value,
        projectId = row[CardTable.projectId],
        code = row[CardTable.code],
        title = row[CardTable.title],
        kind = row[CardTable.kind],
        status = row[CardTable.status],
        priority = row[CardTable.priority],
        description = row[CardTable.description],
        dependsOn = row[CardTable.dependsOn],
        ownedPaths = row[CardTable.ownedPaths],
        targetCode = row[CardTable.targetCode],
        splitDepth = row[CardTable.splitDepth],
        createdBySplitId = row[CardTable.createdBySplitId],
        reviewSummary = row[CardTable.reviewSummary],
        completedAt = row[CardTable.completedAt],
        updatedAt = row[CardTable.updatedAt],
        completedByUserId = row[CardTable.completedByUserId],
        completionDurationMs = row[CardTable.completionDurationMs],
    )

    suspend fun insertCard(
        projectId: ProjectId,
        code: String,
        title: String,
        kind: CardKind,
        status: CardStatus,
        priority: Int,
        description: String,
        dependsOn: List<String>,
        ownedPaths: List<String>,
        targetCode: String?,
        splitDepth: Int = 0,
        createdBySplitId: SplitId? = null,
    ): CardRecord = query {
        val now = Clock.System.now()
        val id = CardId.of(projectId, code)
        insert {
            it[table.id] = id
            it[table.projectId] = projectId
            it[table.code] = code
            it[table.title] = title
            it[table.kind] = kind
            it[table.status] = status
            it[table.priority] = priority
            it[table.description] = description
            it[table.dependsOn] = dependsOn
            it[table.ownedPaths] = ownedPaths
            it[table.targetCode] = targetCode
            it[table.splitDepth] = splitDepth
            it[table.createdBySplitId] = createdBySplitId
            it[table.updatedAt] = now
        }
        CardRecord(
            id = id,
            projectId = projectId,
            code = code,
            title = title,
            kind = kind,
            status = status,
            priority = priority,
            description = description,
            dependsOn = dependsOn,
            ownedPaths = ownedPaths,
            targetCode = targetCode,
            hasTargetCode = targetCode != null,
            splitDepth = splitDepth,
            createdBySplitId = createdBySplitId,
            reviewSummary = null,
            completedAt = null,
            updatedAt = now,
        )
    }

    suspend fun findActiveTerminal(projectId: ProjectId): CardRecord? = query {
        selectAll().where {
            (table.projectId eq projectId) and
                (table.kind eq CardKind.TERMINAL) and
                (table.status notInList CardStatus.voidedStatuses)
        }.limit(1).singleOrNull()?.let(::deserialize)
    }

    suspend fun findById(id: CardId): CardRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findBriefMapByIds(ids: Collection<CardId>): Map<CardId, CardBrief> {
        if (ids.isEmpty()) return emptyMap()
        return query {
            select(table.id, table.code, table.title)
                .where { table.id inList ids.toList() }
                .associate { row ->
                    val cid = row[table.id].value
                    cid to CardBrief(code = row[table.code], title = row[table.title])
                }
        }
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

    private val hasTargetCodeExpr = Case()
        .When(with(SqlExpressionBuilder) { CardTable.targetCode.isNotNull() }, booleanLiteral(true))
        .Else(booleanLiteral(false))

    private val lightColumns: List<Expression<*>> = listOf(
        CardTable.id,
        CardTable.projectId,
        CardTable.code,
        CardTable.title,
        CardTable.kind,
        CardTable.status,
        CardTable.priority,
        CardTable.description,
        CardTable.dependsOn,
        CardTable.ownedPaths,
        CardTable.splitDepth,
        CardTable.createdBySplitId,
        CardTable.reviewSummary,
        CardTable.completedByUserId,
        CardTable.completedAt,
        CardTable.completionDurationMs,
        CardTable.updatedAt,
        hasTargetCodeExpr,
    )

    private fun deserializeLight(row: ResultRow) = CardRecord(
        id = row[CardTable.id].value,
        projectId = row[CardTable.projectId],
        code = row[CardTable.code],
        title = row[CardTable.title],
        kind = row[CardTable.kind],
        status = row[CardTable.status],
        priority = row[CardTable.priority],
        description = row[CardTable.description],
        dependsOn = row[CardTable.dependsOn],
        ownedPaths = row[CardTable.ownedPaths],
        targetCode = null,
        splitDepth = row[CardTable.splitDepth],
        createdBySplitId = row[CardTable.createdBySplitId],
        reviewSummary = row[CardTable.reviewSummary],
        completedAt = row[CardTable.completedAt],
        updatedAt = row[CardTable.updatedAt],
        hasTargetCode = row[hasTargetCodeExpr],
        completedByUserId = row[CardTable.completedByUserId],
        completionDurationMs = row[CardTable.completionDurationMs],
    )

    suspend fun listByProject(projectId: ProjectId): List<CardRecord> = query {
        select(lightColumns).where { table.projectId eq projectId }
            .orderBy(table.priority to SortOrder.DESC, table.code to SortOrder.ASC)
            .map(::deserializeLight)
    }

    suspend fun listGraphNodesByProject(projectId: ProjectId): List<CardGraphRow> = query {
        select(
            table.id,
            table.code,
            table.title,
            table.kind,
            table.status,
            table.priority,
            table.splitDepth,
            table.dependsOn,
            table.createdBySplitId,
        )
            .where { table.projectId eq projectId }
            .orderBy(table.priority to SortOrder.DESC, table.code to SortOrder.ASC)
            .map { row ->
                CardGraphRow(
                    id = row[table.id].value,
                    code = row[table.code],
                    title = row[table.title],
                    kind = row[table.kind],
                    status = row[table.status],
                    priority = row[table.priority],
                    splitDepth = row[table.splitDepth],
                    dependsOn = row[table.dependsOn],
                    createdBySplitId = row[table.createdBySplitId],
                )
            }
    }

    suspend fun listOwnedPathsByProject(projectId: ProjectId): List<CardOwnedPathsRow> = query {
        select(table.code, table.kind, table.ownedPaths)
            .where { table.projectId eq projectId }
            .map { row ->
                CardOwnedPathsRow(
                    code = row[table.code],
                    kind = row[table.kind],
                    ownedPaths = row[table.ownedPaths],
                )
            }
    }

    suspend fun listProjectCardItems(
        projectId: ProjectId,
        statusFilter: CardStatus? = null,
    ): List<ProjectCardItem> = query {
        select(
            table.code,
            table.title,
            table.kind,
            table.status,
            table.dependsOn,
            table.ownedPaths,
            table.updatedAt,
            hasTargetCodeExpr,
        )
            .where {
                val base = table.projectId eq projectId
                if (statusFilter != null) base and (table.status eq statusFilter) else base
            }
            .orderBy(table.priority to SortOrder.DESC, table.code to SortOrder.ASC)
            .map { row ->
                val code = row[table.code]
                ProjectCardItem(
                    code = code,
                    title = row[table.title],
                    cardKind = row[table.kind],
                    status = row[table.status].name.lowercase(),
                    dependsOn = row[table.dependsOn],
                    ownedPaths = row[table.ownedPaths],
                    targetPath = if (row[hasTargetCodeExpr]) "src/Targets/$code.lean" else null,
                    updatedAt = row[table.updatedAt].epochSeconds,
                )
            }
    }

    suspend fun listTargetSizesByProject(projectId: ProjectId): Map<String, Long> = transactionQuery {
        val out = linkedMapOf<String, Long>()
        val sql = """
            SELECT code, octet_length(target_code) AS sz
            FROM cards
            WHERE project_id = ?
              AND status NOT IN ('ERROR', 'CANCELED')
              AND target_code IS NOT NULL
        """.trimIndent()
        exec(
            sql,
            args = listOf(ProjectIdColumnType() to projectId),
            explicitStatementType = org.jetbrains.exposed.sql.statements.StatementType.SELECT,
        ) { rs ->
            while (rs.next()) {
                out["src/Targets/${rs.getString("code")}.lean"] = rs.getLong("sz")
            }
        }
        out
    }

    suspend fun listRecentForConsole(limit: Int = 50): Slice<CardRecord> = query {
        select(lightColumns)
            .where { table.status notInList CardStatus.voidedStatuses }
            .orderBy(table.priority to SortOrder.DESC, table.code to SortOrder.ASC)
            .asSlice(0, limit)
            .map(::deserializeLight)
    }

    suspend fun updateStatus(
        id: CardId,
        status: CardStatus,
        reviewSummary: String? = null,
        completedByUserId: UserId? = null,
        completedAt: Instant? = null,
        completionDurationMs: Long? = null,
        clearCompletion: Boolean = false,
    ): Boolean = query {
        update({ table.id eq id }) {
            it[table.status] = status
            if (reviewSummary != null) it[table.reviewSummary] = reviewSummary
            if (clearCompletion) {
                if (reviewSummary == null) it[table.reviewSummary] = null
                it[table.completedByUserId] = null
                it[table.completedAt] = null
                it[table.completionDurationMs] = null
            } else if (completedByUserId != null || completedAt != null) {
                it[table.completedByUserId] = completedByUserId
                it[table.completedAt] = completedAt ?: Clock.System.now()
                it[table.completionDurationMs] = completionDurationMs
            }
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
            it[table.updatedAt] = Clock.System.now()
        } > 0
    }

    suspend fun updateTargetCode(
        id: CardId,
        targetCode: String,
    ): Boolean = query {
        update({ table.id eq id }) {
            it[table.targetCode] = targetCode
            it[table.updatedAt] = Clock.System.now()
        } > 0
    }

    suspend fun refreshBlockedToReady(projectId: ProjectId): Int = query {
        data class LightCard(val id: CardId, val code: String, val status: CardStatus, val dependsOn: List<String>)
        val all = select(table.id, table.code, table.status, table.dependsOn)
            .where { table.projectId eq projectId }
            .map { row ->
                LightCard(
                    id = row[table.id].value,
                    code = row[table.code],
                    status = row[table.status],
                    dependsOn = row[table.dependsOn],
                )
            }
        val satisfiedCodes = all.filter { it.status.isDependencySatisfied() }.map { it.code }.toSet()
        val satisfiedIds = all.filter { it.status.isDependencySatisfied() }.map { it.id.value }.toSet()
        val toReady = all.filter { card ->
            card.status == CardStatus.BLOCKED && card.dependsOn.all { it in satisfiedCodes || it in satisfiedIds }
        }.map { it.id }
        val toBlocked = all.filter { card ->
            card.status == CardStatus.READY && card.dependsOn.any { it !in satisfiedCodes && it !in satisfiedIds }
        }.map { it.id }
        val now = Clock.System.now()
        var updated = 0
        if (toReady.isNotEmpty()) {
            updated += update({ table.id inList toReady }) {
                it[table.status] = CardStatus.READY
                it[table.updatedAt] = now
            }
        }
        if (toBlocked.isNotEmpty()) {
            updated += update({ table.id inList toBlocked }) {
                it[table.status] = CardStatus.BLOCKED
                it[table.updatedAt] = now
            }
        }
        updated
    }

    /** Pure Exposed DSL single-table aggregation for contributor leaderboard (no LATERAL/revision join). */
    suspend fun queryLeaderboardStats(projectId: ProjectId?): List<UserLeaderboardAggregate> = query {
        val cntExpr = table.id.count()
        val timedExpr = table.completionDurationMs.count()
        val sumDurExpr = table.completionDurationMs.sum()
        val maxAtExpr = table.completedAt.max()

        data class Acc(
            var completed: Int = 0,
            var timed: Int = 0,
            var totalDurationMs: Long = 0L,
            var lastAt: Instant? = null,
            val kinds: LinkedHashMap<String, Int> = linkedMapOf(),
        )
        val byUser = linkedMapOf<UserId, Acc>()

        select(table.completedByUserId, table.kind, cntExpr, timedExpr, sumDurExpr, maxAtExpr)
            .where {
                val base = (table.status eq CardStatus.COMPLETED) and table.completedByUserId.isNotNull()
                if (projectId != null) base and (table.projectId eq projectId) else base
            }
            .groupBy(table.completedByUserId, table.kind)
            .forEach { row ->
                val uid = row[table.completedByUserId] ?: return@forEach
                val count = row[cntExpr].toInt()
                val acc = byUser.getOrPut(uid) { Acc() }
                acc.completed += count
                acc.timed += row[timedExpr].toInt()
                acc.totalDurationMs += row[sumDurExpr] ?: 0L
                val at = row[maxAtExpr]
                if (at != null && (acc.lastAt == null || at > acc.lastAt!!)) {
                    acc.lastAt = at
                }
                if (count > 0) {
                    val kindName = row[table.kind].name
                    acc.kinds[kindName] = (acc.kinds[kindName] ?: 0) + count
                }
            }

        byUser.map { (uid, acc) ->
            UserLeaderboardAggregate(
                userId = uid,
                completedCount = acc.completed,
                timedCount = acc.timed,
                totalDurationMs = acc.totalDurationMs,
                avgDurationMs = if (acc.timed > 0) (acc.totalDurationMs + acc.timed / 2) / acc.timed else null,
                lastCompletedAt = acc.lastAt,
                kindCounts = acc.kinds,
            )
        }
    }

    /** Pure Exposed DSL paginated query for a contributor's completed cards. */
    suspend fun queryUserCompletedCards(
        userId: UserId,
        projectId: ProjectId?,
        page: Int,
        pageSize: Int,
    ): Pair<Int, List<LeaderboardTaskItem>> = query {
        fun SqlExpressionBuilder.buildWhere(): Op<Boolean> {
            val base = (table.status eq CardStatus.COMPLETED) and (table.completedByUserId eq userId)
            return if (projectId != null) base and (table.projectId eq projectId) else base
        }
        val total = selectAll().where { buildWhere() }.count().toInt()
        if (total == 0) return@query 0 to emptyList()

        val offset = ((page - 1).coerceAtLeast(0)).toLong() * pageSize
        val items = select(
            table.projectId,
            table.code,
            table.title,
            table.kind,
            table.completionDurationMs,
            table.completedAt,
        )
            .where { buildWhere() }
            .orderBy(table.completedAt to SortOrder.DESC_NULLS_LAST, table.code to SortOrder.ASC)
            .limit(pageSize)
            .offset(offset)
            .map { row ->
                LeaderboardTaskItem(
                    projectId = row[table.projectId].value,
                    cardCode = row[table.code],
                    title = row[table.title],
                    kind = row[table.kind].name,
                    durationMs = row[table.completionDurationMs],
                    completedAt = row[table.completedAt]?.toString(),
                )
            }
        total to items
    }

    suspend fun countSummaryByProject(projectId: ProjectId? = null): Map<ProjectId, Pair<Int, Int>> = query {
        val cnt = table.id.count()
        val totals = linkedMapOf<ProjectId, Int>()
        val completed = linkedMapOf<ProjectId, Int>()
        select(table.projectId, table.status, cnt)
            .where {
                val base = table.status notInList CardStatus.voidedStatuses
                if (projectId != null) base and (table.projectId eq projectId) else base
            }
            .groupBy(table.projectId, table.status)
            .forEach { row ->
                val pid = row[table.projectId]
                val c = row[cnt].toInt()
                totals[pid] = (totals[pid] ?: 0) + c
                if (row[table.status].isTerminalComplete()) {
                    completed[pid] = (completed[pid] ?: 0) + c
                }
            }
        totals.mapValues { (pid, total) -> total to (completed[pid] ?: 0) }
    }
}
