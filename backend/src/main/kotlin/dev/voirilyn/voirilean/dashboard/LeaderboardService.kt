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
        val trimmed = projectIdParam.trim()
        val project = trimmed.toProjectIdOrNull()?.let { projects.findById(it) }
        return false to project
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
        val (rawEntries, unattributed) = cards.queryLeaderboard(if (isAll) null else project?.id)
        val entries = if (includePrivateUserInfo) rawEntries else rawEntries.map { it.copy(email = null) }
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
        includePrivateUserInfo: Boolean = false,
    ): LeaderboardUserTasksResponse? {
        val user = users.findById(userId) ?: return null
        val visibleEmail = if (includePrivateUserInfo) user.email else null
        val safePage = page.coerceAtLeast(1)
        val safePageSize = pageSize.coerceIn(1, 100)
        val (isAll, project) = resolveProjectScope(projectIdParam, scopeParam)
        if (!isAll && project == null) {
            return LeaderboardUserTasksResponse(
                userId = user.id.value.toLong(),
                username = user.username,
                displayName = user.displayName,
                email = visibleEmail,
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
            username = user.username,
            displayName = user.displayName,
            email = visibleEmail,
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
