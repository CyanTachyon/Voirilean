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
        val groupCode = varchar("group_code", 32).default("G")
        val status = enumerationByName<CardStatus>("status", 24).default(CardStatus.READY).index()
        val priority = integer("priority").default(0)
        val scope = text("scope").default("")
        val description = text("description").default("")
        val dependsOn = jsonb("depends_on", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val ownedPaths = jsonb("owned_paths", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val targetCode = text("target_code").nullable()
        val splitDepth = integer("split_depth").default(0)
        val createdBySplitId = splitId("created_by_split_id").nullable()
        val invalidStatementStreak = integer("invalid_statement_streak").default(0)
        val reviewSummary = text("review_summary").nullable()
        val completedByUserId = userId("completed_by_user_id").references(Users.UserTable.id).nullable().index()
        val completedAt = timestamp("completed_at").nullable().index()
        val completionDurationMs = long("completion_duration_ms").nullable()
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
        targetCode = row[CardTable.targetCode],
        splitDepth = row[CardTable.splitDepth],
        createdBySplitId = row[CardTable.createdBySplitId],
        invalidStatementStreak = row[CardTable.invalidStatementStreak],
        reviewSummary = row[CardTable.reviewSummary],
        completedByUserId = row[CardTable.completedByUserId],
        completedAt = row[CardTable.completedAt],
        completionDurationMs = row[CardTable.completionDurationMs],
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
            it[table.groupCode] = groupCode
            it[table.status] = status
            it[table.priority] = priority
            it[table.scope] = scope
            it[table.description] = description
            it[table.dependsOn] = dependsOn
            it[table.ownedPaths] = ownedPaths
            it[table.targetCode] = targetCode
            it[table.splitDepth] = splitDepth
            it[table.createdBySplitId] = createdBySplitId
            it[table.invalidStatementStreak] = 0
            it[table.createdAt] = now
            it[table.updatedAt] = now
        }
        selectAll().where { table.id eq id }.single().let(::deserialize)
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
                    cid to CardBrief(id = cid, code = row[table.code], title = row[table.title])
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

    suspend fun listByProject(projectId: ProjectId): List<CardRecord> = query {
        selectAll().where { table.projectId eq projectId }
            .orderBy(table.priority to SortOrder.DESC, table.code to SortOrder.ASC)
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
        patch: CardPatch,
    ): CardRecord? = query {
        update({ table.id eq id }) {
            if (patch.title != null) it[table.title] = patch.title
            if (patch.kind != null) it[table.kind] = patch.kind
            if (patch.groupCode != null) it[table.groupCode] = patch.groupCode
            if (patch.status != null) it[table.status] = patch.status
            if (patch.priority != null) it[table.priority] = patch.priority
            if (patch.scope != null) it[table.scope] = patch.scope
            if (patch.description != null) it[table.description] = patch.description
            if (patch.dependsOn != null) it[table.dependsOn] = patch.dependsOn
            if (patch.ownedPaths != null) it[table.ownedPaths] = patch.ownedPaths
            if (patch.targetCode != null) it[table.targetCode] = patch.targetCode
            if (patch.clearCompletion) {
                it[table.completedByUserId] = null
                it[table.completedAt] = null
                it[table.completionDurationMs] = null
            }
            it[table.updatedAt] = Clock.System.now()
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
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

    suspend fun approveTerminal(id: CardId, nextStatus: CardStatus): CardRecord? = query {
        val now = Clock.System.now()
        update({ table.id eq id }) {
            it[table.status] = nextStatus
            it[table.updatedAt] = now
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun markRolledBack(id: CardId): Boolean = query {
        val now = Clock.System.now()
        update({ table.id eq id }) {
            it[table.status] = CardStatus.ROLLED_BACK
            it[table.completedByUserId] = null
            it[table.completedAt] = null
            it[table.completionDurationMs] = null
            it[table.updatedAt] = now
        } > 0
    }

    suspend fun refreshBlockedToReady(projectId: ProjectId): Int = query {
        val all = selectAll().where { table.projectId eq projectId }.map(::deserialize)
        val completedCodes = all.filter { it.status.isTerminalComplete() }.map { it.code }.toSet()
        val completedIds = all.filter { it.status.isTerminalComplete() }.map { it.id.value }.toSet()
        val toReady = all.filter { card ->
            card.status == CardStatus.BLOCKED && card.dependsOn.all { it in completedCodes || it in completedIds }
        }.map { it.id }
        val toBlocked = all.filter { card ->
            card.status == CardStatus.READY && card.dependsOn.any { it !in completedCodes && it !in completedIds }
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

    private val completedStatuses = listOf(CardStatus.COMPLETED)

    /** Pure Exposed DSL single-table aggregation for contributor leaderboard (no LATERAL/revision join). */
    suspend fun queryLeaderboardStats(projectId: ProjectId?): Pair<List<UserLeaderboardAggregate>, Int> = query {
        val cntExpr = table.id.count()
        val timedExpr = table.completionDurationMs.count()
        val sumDurExpr = table.completionDurationMs.sum()
        val maxAtExpr = table.completedAt.max()

        var unattributed = 0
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
                val base = table.status inList completedStatuses
                if (projectId != null) base and (table.projectId eq projectId) else base
            }
            .groupBy(table.completedByUserId, table.kind)
            .forEach { row ->
                val uid = row[table.completedByUserId]
                val count = row[cntExpr].toInt()
                if (uid == null) {
                    unattributed += count
                    return@forEach
                }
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

        val aggregates = byUser.map { (uid, acc) ->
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
        aggregates to unattributed
    }

    /** Pure Exposed DSL paginated query for a contributor's completed cards. */
    suspend fun queryUserCompletedCards(
        userId: UserId,
        projectId: ProjectId?,
        page: Int,
        pageSize: Int,
    ): Pair<Int, List<LeaderboardTaskItem>> = query {
        fun SqlExpressionBuilder.buildWhere(): Op<Boolean> {
            val base = (table.status inList completedStatuses) and (table.completedByUserId eq userId)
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

    suspend fun countSummaryByProject(): Map<ProjectId, Pair<Int, Int>> = query {
        val cnt = table.id.count()
        val totals = linkedMapOf<ProjectId, Int>()
        val completed = linkedMapOf<ProjectId, Int>()
        select(table.projectId, table.status, cnt)
            .where { table.status notInList listOf(CardStatus.ARCHIVED, CardStatus.ROLLED_BACK) }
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
