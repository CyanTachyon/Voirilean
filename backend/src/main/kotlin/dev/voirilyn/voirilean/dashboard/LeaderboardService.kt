package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Cards
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.Users
import kotlinx.datetime.Clock

class LeaderboardService(
    private val projects: Projects,
    private val cards: Cards,
    private val users: Users,
) {
    private suspend fun resolveProjectScope(
        projectIdParam: String?,
        scopeParam: String?,
    ): Pair<Boolean, ProjectRecord?> {
        val isAll = scopeParam.equals("all", ignoreCase = true) || projectIdParam.isNullOrBlank()
        if (isAll) return true to null
        return false to projects.resolve(projectIdParam, allowDefaultFallback = false)
    }

    suspend fun getLeaderboard(
        projectIdParam: String? = null,
        scopeParam: String? = null,
        includePrivateUserInfo: Boolean = false,
    ): LeaderboardResponse {
        val now = Clock.System.now().toString()
        val (isAll, project) = resolveProjectScope(projectIdParam, scopeParam)
        if (!isAll && project == null) {
            return LeaderboardResponse(
                scope = "project",
                projectId = projectIdParam?.trim(),
                projectTitle = null,
                generatedAt = now,
                totalCompleted = 0,
                unattributedCount = 0,
                entries = emptyList(),
            )
        }
        val (aggregates, rawUnattributed) = cards.queryLeaderboardStats(if (isAll) null else project?.id)
        val userMap = users.findByIds(aggregates.map { it.userId })
        var unattributed = rawUnattributed
        val sorted = aggregates.mapNotNull { agg ->
            val u = userMap[agg.userId]
            if (u == null) {
                unattributed += agg.completedCount
                return@mapNotNull null
            }
            LeaderboardEntry(
                rank = 0,
                userId = u.id.value.toLong(),
                username = u.username,
                displayName = u.displayName,
                email = if (includePrivateUserInfo) u.email else null,
                completedCount = agg.completedCount,
                timedCount = agg.timedCount,
                totalDurationMs = agg.totalDurationMs,
                avgDurationMs = agg.avgDurationMs,
                lastCompletedAt = agg.lastCompletedAt?.toString(),
                kindCounts = agg.kindCounts,
            )
        }.sortedWith(
            compareByDescending<LeaderboardEntry> { it.completedCount }
                .thenByDescending { it.lastCompletedAt ?: "" }
                .thenBy { it.username }
        )

        var prevCount: Int? = null
        var prevRank = 0
        val entries = sorted.mapIndexed { idx, entry ->
            val rank = if (prevCount == entry.completedCount) prevRank else (idx + 1)
            prevCount = entry.completedCount
            prevRank = rank
            entry.copy(rank = rank)
        }
        return LeaderboardResponse(
            scope = if (isAll) "all" else "project",
            projectId = if (isAll) null else project?.id?.value,
            projectTitle = if (isAll) null else project?.title,
            generatedAt = now,
            totalCompleted = entries.sumOf { it.completedCount } + unattributed,
            unattributedCount = unattributed,
            entries = entries,
        )
    }

    suspend fun getLeaderboardUserTasks(
        userId: UserId,
        projectIdParam: String? = null,
        scopeParam: String? = null,
        page: Int = 1,
        pageSize: Int = 20,
    ): LeaderboardUserTasksResponse? {
        val user = users.findById(userId) ?: return null
        val safePage = page.coerceAtLeast(1)
        val safePageSize = pageSize.coerceIn(1, 100)
        val (isAll, project) = resolveProjectScope(projectIdParam, scopeParam)
        if (!isAll && project == null) {
            return LeaderboardUserTasksResponse(
                userId = user.id.value.toLong(),
                scope = "project",
                projectId = projectIdParam?.trim(),
                page = safePage,
                pageSize = safePageSize,
                total = 0,
                totalPages = 1,
                items = emptyList(),
            )
        }
        val (total, items) = cards.queryUserCompletedCards(
            userId = user.id,
            projectId = if (isAll) null else project?.id,
            page = safePage,
            pageSize = safePageSize,
        )
        val totalPages = if (total == 0) 1 else (total + safePageSize - 1) / safePageSize
        return LeaderboardUserTasksResponse(
            userId = user.id.value.toLong(),
            scope = if (isAll) "all" else "project",
            projectId = if (isAll) null else project?.id?.value,
            page = safePage,
            pageSize = safePageSize,
            total = total,
            totalPages = totalPages,
            items = items,
        )
    }
}
