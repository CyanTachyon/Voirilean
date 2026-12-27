package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant

class LeaderboardService(
    private val projects: Projects,
    private val cards: Cards,
    private val jobs: Jobs,
    private val agentRuns: AgentRuns,
    private val workerNodes: WorkerNodes,
    private val users: Users,
) {
    companion object {
        private inline fun <T, K> List<T>.withCompetitionRank(key: (T) -> K, assign: (T, Int) -> T): List<T> {
            var prev: K? = null
            var prevRank = 0
            return mapIndexed { i, item ->
                val k = key(item)
                val rank = if (i > 0 && prev == k) prevRank else i + 1
                prev = k; prevRank = rank
                assign(item, rank)
            }
        }

        fun aggregateComputeLeaderboard(
            leanStats: List<Jobs.OwnerLeanComputeStat>,
            agentRuns: List<AgentRuns.AgentRunComputeRow>,
            nodeOwners: Map<WorkerNodeId, UserId>,
            usersById: Map<UserId, UserRecord>,
            generatedAt: String = Clock.System.now().toString(),
        ): ComputeLeaderboardResponse {
            class Acc(var leanJobs: Int = 0, var leanMs: Long = 0L, var sbRounds: Int = 0, var sbMs: Long = 0L)
            val byOwner = linkedMapOf<UserId, Acc>()
            fun acc(uid: UserId) = byOwner.getOrPut(uid) { Acc() }

            for (s in leanStats) {
                acc(s.ownerUserId).apply { leanJobs += s.jobCount; leanMs += s.totalDurationMs }
            }
            for (run in agentRuns) {
                if (run.rounds.any { it.startedAt != null }) {
                    for (rd in run.rounds) {
                        val s = rd.startedAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: continue
                        val e = rd.finishedAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: continue
                        val dur = (e - s).inWholeMilliseconds
                        val owner = (rd.workerNodeId?.toWorkerNodeIdOrNull() ?: run.workerNodeId)?.let(nodeOwners::get)
                        if (dur > 0L && owner != null) acc(owner).apply { sbRounds += 1; sbMs += dur }
                    }
                } else if (!run.status.isActive() && run.elapsedMs > 0L) {
                    val owner = run.workerNodeId?.let(nodeOwners::get) ?: continue
                    acc(owner).apply { sbRounds += run.rounds.size.coerceAtLeast(1); sbMs += run.elapsedMs }
                }
            }

            val entries = byOwner.entries.mapNotNull { (uid, a) ->
                val total = a.leanMs + a.sbMs
                val u = if (total > 0L) usersById[uid] else null
                u?.let { ComputeLeaderboardEntry(0, it.id.value, it.username, it.displayName, a.leanJobs, a.leanMs, a.sbRounds, a.sbMs, total) }
            }.sortedWith(
                compareByDescending<ComputeLeaderboardEntry> { it.totalDurationMs }
                    .thenByDescending { it.leanJobCount + it.sandboxRoundCount }
                    .thenBy { it.username },
            ).withCompetitionRank({ it.totalDurationMs }) { e, r -> e.copy(rank = r) }

            return ComputeLeaderboardResponse(generatedAt, entries)
        }
    }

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
        val entries = aggregates.mapNotNull { agg ->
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
        ).withCompetitionRank({ it.completedCount }) { e, r -> e.copy(rank = r) }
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

    suspend fun getComputeLeaderboard(): ComputeLeaderboardResponse {
        val nodeOwners = workerNodes.listAll(includeDeleted = true)
            .mapNotNull { n -> n.ownerUserId?.let { n.id to it } }
            .toMap()
        return aggregateComputeLeaderboard(
            leanStats = jobs.queryComputeStatsByOwner(),
            agentRuns = agentRuns.listComputeRows(),
            nodeOwners = nodeOwners,
            usersById = users.findByIds(nodeOwners.values.distinct()),
        )
    }
}
