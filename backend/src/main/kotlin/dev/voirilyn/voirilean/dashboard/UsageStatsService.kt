package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.utils.LruCache
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant

class UsageStatsService(
    private val projects: Projects,
    private val cards: Cards,
    private val jobs: Jobs,
    private val users: Users,
    private val agentRuns: AgentRuns,
    private val usageHourly: AgentUsageHourly,
    private val codeStatsService: ProjectCodeStatsService,
    private val panelSnapshots: PanelSnapshotService,
) {
    private val respCache = LruCache<String, UsageStatsResponse>(maxEntries = 32, initialCapacity = 40)

    suspend fun getUsageStats(
        rawGranularity: String?, rawRange: String?, endAtSec: Long?, rawTzOffset: Int?,
        userId: UserId?, model: String?, projectId: ProjectId?, rawTableScope: String? = null, now: Instant = Clock.System.now(),
    ): UsageStatsResponse {
        val spec = resolveWindowSpec(rawGranularity, rawRange, endAtSec, rawTzOffset, now.epochSeconds)
        val cleanModel = model?.trim()?.takeIf { it.isNotEmpty() }
        val tableScope = if (rawTableScope?.trim()?.lowercase() == "all") "all" else "window"
        val cacheKey = "${panelSnapshots.currentRevisionSeq()}:${now.epochSeconds / 15L}|${spec.granularity}|${spec.range}|${spec.fromSec}|${spec.toSec}|${spec.tzOffsetMin}|${userId?.value}|$cleanModel|${projectId?.value}|$tableScope"
        respCache[cacheKey]?.let { return it }

        val prevFrom = Instant.fromEpochSeconds(spec.prevFromSec)
        val toInst = Instant.fromEpochSeconds(spec.toSec)
        val shiftSec = spec.tzOffsetMin * 60L + (if (spec.granularity == "week") MONDAY_ANCHOR_SEC else 0L)

        return SqlDatabase.tx {
            val allProjects = projects.listAll()
            val codeByProj = allProjects.associate { it.id to codeStatsService.getProjectStats(it) }
            val overview = buildPlatformOverview(
                allProjects, codeByProj, cards.countByStatus(), cards.countDistinctContributors(),
                agentRuns.aggregatePlatformTotals(), jobs.aggregatePlatformFinishedTotals(),
            )
            val allUsers = users.listUsers(0L, 1000).list
            val userMap = allUsers.associateBy { it.id }
            val projectMap = allProjects.associateBy { it.id }
            val agg = aggregateWindow(
                spec,
                cards.listCompletedInRange(prevFrom, toInst, userId, cleanModel, projectId),
                usageHourly.listInRange(prevFrom, toInst, userId, cleanModel, projectId),
                jobs.listJobBucketStatsInRange(prevFrom, toInst, spec.stepSec, shiftSec, userId, cleanModel, projectId),
                jobs.listDominoPassedCardsInRange(prevFrom, toInst, userId, cleanModel, projectId),
                userMap, projectMap, codeByProj,
            )
            val (byModel, byUser, byProject) = if (tableScope == "all") {
                aggregateAllTimeBreakdowns(
                    cards.aggregateCompletedBreakdown(userId, cleanModel, projectId),
                    agentRuns.listAllUsageRows(userId, cleanModel, projectId),
                    jobs.countPassedByUser(userId, cleanModel, projectId),
                    projectId, userMap, projectMap, codeByProj,
                )
            } else Triple(agg.byModel, agg.byUser, agg.byProject)

            val userScore = byUser.associate { it.userId to (it.cardsCompleted * 1_000_000L + it.totalTokens) }
            val availableUsers = allUsers.sortedWith(
                compareByDescending<UserRecord> { userScore[it.id.value] ?: -1L }
                    .thenBy { it.displayName.ifBlank { it.username }.lowercase() }.thenBy { it.id.value },
            ).map { UsageFilterUserOption(it.id.value, it.username, it.displayName.ifBlank { it.username }) }

            UsageStatsResponse(
                generatedAt = now.epochSeconds, overview = overview,
                window = UsageWindowMeta(spec.granularity, spec.range, spec.fromSec, spec.toSec, spec.tzOffsetMin, spec.isLatest),
                summary = agg.summary, prevSummary = agg.prevSummary, topModels = agg.topModels,
                buckets = agg.buckets, byModel = byModel, byUser = byUser, byProject = byProject,
                availableUsers = availableUsers, availableModels = (agentRuns.listDistinctModelsByTokens() + byModel.map { it.model }).distinct(),
            )
        }.also { respCache[cacheKey] = it }
    }

    internal data class WindowSpec(val granularity: String, val range: String, val stepSec: Long, val bucketCount: Int, val prevFromSec: Long, val fromSec: Long, val toSec: Long, val tzOffsetMin: Int, val isLatest: Boolean)
    internal data class WindowAggregation(val summary: UsageWindowSummary, val prevSummary: UsageWindowSummary, val topModels: List<String>, val buckets: List<UsageBucketPoint>, val byModel: List<UsageModelBreakdown>, val byUser: List<UsageUserBreakdown>, val byProject: List<UsageProjectBreakdown>)

    companion object {
        private const val HOUR_SEC = 3600L
        private const val DAY_SEC = 86_400L
        private const val WEEK_SEC = 7L * DAY_SEC
        private const val MONDAY_ANCHOR_SEC = 3L * DAY_SEC
        private val RANGES = mapOf(
            "hour" to (HOUR_SEC to mapOf("24h" to 24, "72h" to 72, "7d" to 168)),
            "day" to (DAY_SEC to mapOf("14d" to 14, "30d" to 30, "90d" to 90)),
            "week" to (WEEK_SEC to mapOf("12w" to 12, "26w" to 26, "52w" to 52)),
        )

        internal fun floorBucketStartSec(epochSec: Long, granularity: String, tzOffsetMin: Int): Long {
            val tz = tzOffsetMin * 60L
            return when (granularity) {
                "hour" -> Math.floorDiv(epochSec + tz, HOUR_SEC) * HOUR_SEC - tz
                "week" -> Math.floorDiv(epochSec + tz + MONDAY_ANCHOR_SEC, WEEK_SEC) * WEEK_SEC - MONDAY_ANCHOR_SEC - tz
                else -> Math.floorDiv(epochSec + tz, DAY_SEC) * DAY_SEC - tz
            }
        }

        internal fun resolveWindowSpec(rawGranularity: String?, rawRange: String?, endAtSec: Long?, rawTzOffset: Int?, nowSec: Long): WindowSpec {
            val gran = rawGranularity?.trim()?.lowercase()?.takeIf { it in RANGES } ?: "day"
            val (stepSec, allowed) = RANGES.getValue(gran)
            val range = rawRange?.trim()?.lowercase()?.takeIf { it in allowed } ?: allowed.keys.first()
            val bucketCount = allowed.getValue(range)
            val tz = (rawTzOffset ?: 0).coerceIn(-720, 840)
            val latestTo = floorBucketStartSec(nowSec, gran, tz) + stepSec
            val alignedEnd = if (endAtSec != null && endAtSec > 0L) (floorBucketStartSec(endAtSec - 1L, gran, tz) + stepSec).coerceAtMost(latestTo) else latestTo
            val span = bucketCount * stepSec
            val fromSec = alignedEnd - span
            return WindowSpec(gran, range, stepSec, bucketCount, fromSec - span, fromSec, alignedEnd, tz, alignedEnd >= latestTo)
        }

        internal fun buildPlatformOverview(
            allProjects: List<ProjectRecord>, codeByProj: Map<ProjectId, ProjectCodeStats>, statusCounts: Map<CardStatus, Int>,
            activeContributors: Int, agentTotals: AgentRuns.PlatformAgentTotals, jobTotals: Jobs.PlatformJobTotals,
        ): PlatformOverviewStats {
            val vals = codeByProj.values
            val code = ProjectCodeStats(
                leanFiles = vals.sumOf { it.leanFiles }, leanTotalLines = vals.sumOf { it.leanTotalLines },
                leanCodeLines = vals.sumOf { it.leanCodeLines }, declarations = vals.sumOf { it.declarations },
                theorems = vals.sumOf { it.theorems }, definitions = vals.sumOf { it.definitions },
                noteFiles = vals.sumOf { it.noteFiles }, noteLines = vals.sumOf { it.noteLines },
                docFiles = vals.sumOf { it.docFiles }, docBytes = vals.sumOf { it.docBytes },
            )
            val cComp = statusCounts[CardStatus.COMPLETED] ?: 0; val cAct = statusCounts[CardStatus.ACTIVE] ?: 0
            val cReady = statusCounts[CardStatus.READY] ?: 0; val cBlk = statusCounts[CardStatus.BLOCKED] ?: 0
            val cPend = (statusCounts[CardStatus.PENDING_APPROVAL] ?: 0) + (statusCounts[CardStatus.NEEDS_HUMAN_REVIEW] ?: 0)
            return PlatformOverviewStats(
                code = code, projectsTotal = allProjects.size,
                projectsActive = allProjects.count { it.status == ProjectStatus.ACTIVE },
                projectsCompleted = allProjects.count { it.status == ProjectStatus.COMPLETED },
                projectsArchived = allProjects.count { it.status == ProjectStatus.ARCHIVED },
                cardsTotal = cComp + cAct + cReady + cBlk + cPend, cardsCompleted = cComp, cardsActive = cAct, cardsReady = cReady,
                tokens = agentTotals.tokens, totalSteps = agentTotals.totalSteps, totalAgentRuns = agentTotals.totalRuns,
                totalJobsFinished = jobTotals.finishedCount, totalJobDurationMs = jobTotals.totalDurationMs, activeContributors = activeContributors,
            )
        }

        private class SummaryAcc {
            var cardsCompleted = 0; val cardsByKind = linkedMapOf<String, Int>(); var cardsDomino = 0; var cardsExternal = 0
            var splitsApplied = 0; var refutationsPassed = 0; var tokens = TokenUsage(); var stepCount = 0L
            var jobsPassed = 0; var jobsFailed = 0; var jobsCancelled = 0; var jobDurationMs = 0L
            fun toDto() = UsageWindowSummary(cardsCompleted, cardsByKind.toMap(), cardsDomino, cardsExternal, splitsApplied, refutationsPassed, tokens, stepCount, jobsPassed, jobsFailed, jobsCancelled, jobDurationMs)
        }

        private class BucketAcc(val start: Long) {
            var cardsCompleted = 0; var cardsDomino = 0; val cardsByKind = linkedMapOf<String, Int>()
            var jobsPassed = 0; var jobsFailed = 0; var stepCount = 0L; var tokens = TokenUsage(); val byModel = linkedMapOf<String, Long>()
        }

        private class ModelAcc(val model: String, var cards: Int = 0, var steps: Long = 0L, var tokens: TokenUsage = TokenUsage())
        private class UserAcc(val userId: Int, var cards: Int = 0, var steps: Long = 0L, var tokens: Long = 0L, var jobsPassed: Int = 0)
        private class ProjAcc(val id: String, var cards: Int = 0, var tokens: Long = 0L)

        internal fun aggregateWindow(
            spec: WindowSpec, completedCards: List<Cards.CompletedCardStatRow>, hourlyRows: List<AgentUsageHourly.UsageHourlyRow>,
            jobBuckets: List<Jobs.JobBucketStatRow>, dominoCards: List<Pair<CardId, Instant>>,
            userMap: Map<UserId, UserRecord>, projectMap: Map<ProjectId, ProjectRecord>, codeByProj: Map<ProjectId, ProjectCodeStats>,
        ): WindowAggregation {
            val cur = SummaryAcc(); val prev = SummaryAcc()
            val buckets = LinkedHashMap<Long, BucketAcc>(spec.bucketCount).apply {
                for (i in 0 until spec.bucketCount) (spec.fromSec + i * spec.stepSec).let { put(it, BucketAcc(it)) }
            }
            val models = linkedMapOf<String, ModelAcc>(); val users = linkedMapOf<Int, UserAcc>(); val projs = linkedMapOf<String, ProjAcc>()
            val curDomino = hashSetOf<CardId>(); val prevDomino = hashSetOf<CardId>()
            fun bucket(sec: Long) = buckets[floorBucketStartSec(sec, spec.granularity, spec.tzOffsetMin)]

            for ((cid, fin) in dominoCards) {
                val sec = fin.epochSeconds; if (sec < spec.prevFromSec || sec >= spec.toSec) continue
                (if (sec >= spec.fromSec) curDomino else prevDomino).add(cid)
            }

            for (j in jobBuckets) {
                if (j.bucketStartSec < spec.prevFromSec || j.bucketStartSec >= spec.toSec) continue
                val inCur = j.bucketStartSec >= spec.fromSec; val s = if (inCur) cur else prev
                when (j.state) {
                    JobState.PASSED -> {
                        s.jobsPassed += j.count
                        if (j.kind == JobKind.SPLIT_TYPECHECK) s.splitsApplied += j.count
                        if (j.kind == JobKind.REFUTATION_CHECK) s.refutationsPassed += j.count
                    }
                    JobState.FAILED, JobState.RESOURCE_FAILED -> s.jobsFailed += j.count
                    JobState.CANCELLED -> s.jobsCancelled += j.count
                    else -> Unit
                }
                s.jobDurationMs += j.durationMs
                if (inCur) {
                    buckets[j.bucketStartSec]?.let { b ->
                        if (j.state == JobState.PASSED) b.jobsPassed += j.count
                        else if (j.state == JobState.FAILED || j.state == JobState.RESOURCE_FAILED) b.jobsFailed += j.count
                    }
                    if (j.state == JobState.PASSED && j.userId != null) users.computeIfAbsent(j.userId.value) { UserAcc(it) }.jobsPassed += j.count
                }
            }

            for (c in completedCards) {
                val sec = c.completedAt.epochSeconds; if (sec < spec.prevFromSec || sec >= spec.toSec) continue
                val inCur = sec >= spec.fromSec; val s = if (inCur) cur else prev
                val isDom = c.id in (if (inCur) curDomino else prevDomino); val kind = c.kind.name
                s.cardsCompleted++; s.cardsByKind[kind] = (s.cardsByKind[kind] ?: 0) + 1
                if (isDom) s.cardsDomino++; if (c.completedByModel.isNullOrBlank()) s.cardsExternal++
                if (inCur) {
                    bucket(sec)?.let { b -> b.cardsCompleted++; if (isDom) b.cardsDomino++; b.cardsByKind[kind] = (b.cardsByKind[kind] ?: 0) + 1 }
                    c.completedByModel?.takeIf { it.isNotBlank() }?.let { models.computeIfAbsent(it) { m -> ModelAcc(m) }.cards++ }
                    c.completedByUserId?.let { users.computeIfAbsent(it.value) { u -> UserAcc(u) }.cards++ }
                    projs.computeIfAbsent(c.projectId.value) { ProjAcc(it) }.cards++
                }
            }

            for (h in hourlyRows) {
                val sec = h.bucketHour.epochSeconds; if (sec < spec.prevFromSec || sec >= spec.toSec) continue
                val inCur = sec >= spec.fromSec; val s = if (inCur) cur else prev; val tok = h.tokens.total
                s.stepCount += h.stepCount; s.tokens += h.tokens
                if (inCur) {
                    bucket(sec)?.let { b -> b.stepCount += h.stepCount; b.tokens += h.tokens; if (tok > 0L) b.byModel[h.model] = (b.byModel[h.model] ?: 0L) + tok }
                    models.computeIfAbsent(h.model) { ModelAcc(it) }.apply { steps += h.stepCount; tokens += h.tokens }
                    users.computeIfAbsent(h.userId.value) { UserAcc(it) }.apply { steps += h.stepCount; tokens += tok }
                    if (h.projectId.isNotBlank()) projs.computeIfAbsent(h.projectId) { ProjAcc(it) }.tokens += tok
                }
            }

            val sortedModels = models.values.sortedWith(compareByDescending<ModelAcc> { it.tokens.total }.thenByDescending { it.cards }.thenBy { it.model })
            val topModels = sortedModels.filter { it.tokens.total > 0L }.take(5).map { it.model }
            val topSet = topModels.toHashSet()
            val bucketDtos = buckets.values.map { b ->
                val collapsed = linkedMapOf<String, Long>(); var other = 0L
                for ((m, v) in b.byModel) if (m in topSet) collapsed[m] = (collapsed[m] ?: 0L) + v else other += v
                if (other > 0L) collapsed["其他"] = other
                UsageBucketPoint(b.start, b.cardsCompleted, b.cardsDomino, b.cardsByKind.toMap(), b.jobsPassed, b.jobsFailed, b.stepCount, b.tokens, collapsed)
            }
            val (byModel, byUser, byProject) = buildBreakdowns(models, users, projs, userMap, projectMap, codeByProj)
            return WindowAggregation(cur.toDto(), prev.toDto(), topModels, bucketDtos, byModel, byUser, byProject)
        }

        private fun buildBreakdowns(
            models: Map<String, ModelAcc>, users: Map<Int, UserAcc>, projs: Map<String, ProjAcc>,
            userMap: Map<UserId, UserRecord>, projectMap: Map<ProjectId, ProjectRecord>, codeByProj: Map<ProjectId, ProjectCodeStats>,
        ): Triple<List<UsageModelBreakdown>, List<UsageUserBreakdown>, List<UsageProjectBreakdown>> = Triple(
            models.values.sortedWith(compareByDescending<ModelAcc> { it.tokens.total }.thenByDescending { it.cards }.thenBy { it.model })
                .map { UsageModelBreakdown(it.model, it.cards, it.steps, it.tokens) },
            users.values.sortedWith(compareByDescending<UserAcc> { it.cards }.thenByDescending { it.tokens }.thenBy { it.userId })
                .map { u -> val rec = userMap[UserId(u.userId)]; UsageUserBreakdown(u.userId, rec?.username ?: "user-${u.userId}", rec?.displayName?.ifBlank { rec.username } ?: "user-${u.userId}", u.cards, u.steps, u.tokens, u.jobsPassed) },
            projs.values.sortedWith(compareByDescending<ProjAcc> { it.cards }.thenByDescending { it.tokens }.thenBy { it.id })
                .map { p -> val pid = ProjectId(p.id); val rec = projectMap[pid]; UsageProjectBreakdown(p.id, rec?.title ?: p.id, rec?.status?.name ?: "ACTIVE", p.cards, p.tokens, codeByProj[pid]?.leanCodeLines ?: 0) },
        )

        internal fun aggregateAllTimeBreakdowns(
            cardRows: List<Cards.CompletedBreakdownRow>, runRows: List<AgentRuns.AllTimeRunUsageRow>,
            passedJobsByUser: Map<Int, Int>, filterProject: ProjectId?,
            userMap: Map<UserId, UserRecord>, projectMap: Map<ProjectId, ProjectRecord>, codeByProj: Map<ProjectId, ProjectCodeStats>,
        ): Triple<List<UsageModelBreakdown>, List<UsageUserBreakdown>, List<UsageProjectBreakdown>> {
            val models = linkedMapOf<String, ModelAcc>(); val users = linkedMapOf<Int, UserAcc>(); val projs = linkedMapOf<String, ProjAcc>()
            for ((uid, cnt) in passedJobsByUser) users.computeIfAbsent(uid) { UserAcc(it) }.jobsPassed += cnt
            for (c in cardRows) {
                c.model?.takeIf { it.isNotBlank() }?.let { models.computeIfAbsent(it) { m -> ModelAcc(m) }.cards += c.count }
                c.userId?.let { users.computeIfAbsent(it.value) { u -> UserAcc(u) }.cards += c.count }
                projs.computeIfAbsent(c.projectId.value) { ProjAcc(it) }.cards += c.count
            }
            for (r in runRows) {
                val (steps, tok) = if (filterProject == null || r.projectId == filterProject) r.stepCount.toLong() to r.tokens else {
                    val matched = r.rounds.filter { it.projectId == filterProject.value }.ifEmpty { continue }
                    val ratio = if (r.tokens.total > 0L) (matched.sumOf { it.totalTokens }.toDouble() / r.tokens.total).coerceIn(0.0, 1.0) else 0.0
                    matched.sumOf { it.stepCount.toLong() } to TokenUsage((r.tokens.prompt * ratio).toLong(), (r.tokens.cached * ratio).toLong(), (r.tokens.cacheWrite * ratio).toLong(), (r.tokens.completion * ratio).toLong())
                }
                models.computeIfAbsent(r.model) { ModelAcc(it) }.apply { this.steps += steps; tokens += tok }
                users.computeIfAbsent(r.userId.value) { UserAcc(it) }.apply { this.steps += steps; tokens += tok.total }
                if (r.projectId != null) projs.computeIfAbsent(r.projectId.value) { ProjAcc(it) }.tokens += tok.total
                else r.rounds.forEach { rd ->
                    val pid = rd.projectId?.takeIf { it.isNotBlank() && (filterProject == null || it == filterProject.value) } ?: return@forEach
                    projs.computeIfAbsent(pid) { ProjAcc(it) }.tokens += rd.totalTokens
                }
            }
            return buildBreakdowns(models, users, projs, userMap, projectMap, codeByProj)
        }
    }
}
