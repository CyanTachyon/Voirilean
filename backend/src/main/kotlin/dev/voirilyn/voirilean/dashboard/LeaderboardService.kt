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
                entries = emptyList(),
            )
        }
        val aggregates = cards.queryLeaderboardStats(if (isAll) null else project?.id)
        val userMap = users.findByIds(aggregates.map { it.userId })
        val sorted = aggregates.mapNotNull { agg ->
            val u = userMap[agg.userId] ?: return@mapNotNull null
            LeaderboardEntry(
                rank = 0,
                userId = u.id.value,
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
            totalCompleted = entries.sumOf { it.completedCount },
            entries = entries,
        )
    }

    suspend fun getLeaderboardUserTasks(
        userId: UserId,
        projectIdParam: String? = null,
        scopeParam: String? = null,
        begin: Long = 0L,
        count: Int = 20,
    ): Slice<LeaderboardTaskItem>? {
        val user = users.findById(userId) ?: return null
        val safeBegin = begin.coerceAtLeast(0L)
        val safeCount = count.coerceIn(1, 100)
        val (isAll, project) = resolveProjectScope(projectIdParam, scopeParam)
        if (!isAll && project == null) {
            return Slice(totalSize = 0L, begin = safeBegin, list = emptyList())
        }
        return cards.queryUserCompletedCards(
            userId = user.id,
            projectId = if (isAll) null else project?.id,
            begin = safeBegin,
            count = safeCount,
        )
    }
}
