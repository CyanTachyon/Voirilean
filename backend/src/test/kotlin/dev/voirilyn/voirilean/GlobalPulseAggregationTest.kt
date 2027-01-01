package dev.voirilyn.voirilean

import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dashboard.PulseActiveSessionRow
import dev.voirilyn.voirilean.dashboard.PulseAgentRunRow
import dev.voirilyn.voirilean.dashboard.PulseFrontierCardRow
import dev.voirilyn.voirilean.dashboard.PulseProjectRow
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.plugin.contentNegotiation.contentNegotiationJson
import dev.voirilyn.voirilean.route.utils.CallFinish
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.requireDashboardRead
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.Response
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.datetime.Instant
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class GlobalPulseAggregationTest {
    private val now = Instant.parse("2026-06-15T12:00:00Z")

    @Test
    fun emptyAndIdlePlatformProducesZeroPulseAndKeepsReadyFrontier() {
        val empty = OperationsQueryService.aggregateGlobalPulse(
            projects = emptyList(),
            cardCountsByProject = emptyMap(),
            activeSessions = emptyList(),
            activeJobsByProject = emptyMap(),
            onlineWorkersCount = 0,
            totalTokens = 0L,
            recentOrActiveRuns = emptyList(),
            frontierCards = emptyList(),
            now = now,
        )
        assertEquals(0L, empty.totalTokens)
        assertEquals(0L, empty.tokensPerHour)
        assertEquals(0, empty.activeAgentsCount)
        assertEquals(0, empty.onlineWorkersCount)
        assertEquals(0, empty.activeJobsCount)
        assertEquals(0, empty.totalCompletedCards)
        assertEquals(0, empty.totalCards)
        assertTrue(empty.projects.isEmpty())

        val pid = ProjectId("idle-proj")
        val idle = OperationsQueryService.aggregateGlobalPulse(
            projects = listOf(PulseProjectRow(pid, ProjectStatus.ACTIVE, now - 24.hours)),
            cardCountsByProject = mapOf(pid to (10 to 4)),
            activeSessions = emptyList(),
            activeJobsByProject = emptyMap(),
            onlineWorkersCount = 2,
            totalTokens = 250_000L, // historical runs older than 1h
            recentOrActiveRuns = listOf(
                PulseAgentRunRow(
                    id = "run-waiting-stale",
                    projectId = pid,
                    currentSessionId = null,
                    status = AgentRunStatus.WAITING,
                    totalTokens = 50_000L,
                    elapsedMs = 600_000L,
                    rounds = listOf(
                        AgentRunRoundMeta(
                            round = 1,
                            projectId = pid.value,
                            cardCode = "C01",
                            status = "COMPLETED",
                            totalTokens = 50_000L,
                            startedAt = (now - 3.hours).toString(),
                            finishedAt = (now - 2.hours).toString(),
                        ),
                    ),
                    startedAt = now - 3.hours,
                    finishedAt = null,
                    createdAt = now - 3.hours,
                ),
            ),
            frontierCards = listOf(
                PulseFrontierCardRow(pid, "C05", "Ready lemma", CardKind.PROOF, CardStatus.READY, priority = 20),
            ),
            now = now,
        )
        assertEquals(250_000L, idle.totalTokens)
        assertEquals(0L, idle.tokensPerHour)
        assertEquals(0, idle.activeAgentsCount)
        assertEquals(2, idle.onlineWorkersCount)
        assertEquals(4, idle.totalCompletedCards)
        assertEquals(10, idle.totalCards)
        assertEquals(1, idle.projects.size)
        assertEquals(0.0, idle.projects[0].activeWeight)
        assertEquals(listOf(FrontierCardPulse("C05", "Ready lemma", "PROOF", "ready")), idle.projects[0].frontierCards)
    }

    @Test
    fun activeAgentsDeduplicatesHostedSessionsAndExcludesWaiting() {
        val pHosted = ProjectId("hosted")
        val pExt = ProjectId("external")
        val sHosted = SessionId("00000000-0000-0000-0000-000000000001")
        val sExt1 = SessionId("00000000-0000-0000-0000-000000000002")
        val sExt2 = SessionId("00000000-0000-0000-0000-000000000003")

        val resp = OperationsQueryService.aggregateGlobalPulse(
            projects = listOf(
                PulseProjectRow(pHosted, ProjectStatus.ACTIVE, now - 5.hours),
                PulseProjectRow(pExt, ProjectStatus.ACTIVE, now - 4.hours),
            ),
            cardCountsByProject = mapOf(pHosted to (20 to 8), pExt to (15 to 10)),
            activeSessions = listOf(
                PulseActiveSessionRow(sHosted, pHosted),
                PulseActiveSessionRow(sExt1, pExt),
                PulseActiveSessionRow(sExt2, pExt),
            ),
            activeJobsByProject = mapOf(pExt to 1),
            onlineWorkersCount = 3,
            totalTokens = 100_000L,
            recentOrActiveRuns = listOf(
                // Active RUNNING hosted run holding sHosted -> must NOT be double counted with sHosted
                PulseAgentRunRow(
                    id = "run-running",
                    projectId = pHosted,
                    currentSessionId = sHosted,
                    status = AgentRunStatus.RUNNING,
                    totalTokens = 40_000L,
                    elapsedMs = 0L,
                    rounds = emptyList(),
                    startedAt = now - 20.minutes,
                    finishedAt = null,
                    createdAt = now - 20.minutes,
                ),
                // Active QUEUED hosted run without session -> counts +1 and pulses pHosted
                PulseAgentRunRow(
                    id = "run-queued",
                    projectId = pHosted,
                    currentSessionId = null,
                    status = AgentRunStatus.QUEUED,
                    totalTokens = 0L,
                    elapsedMs = 0L,
                    rounds = emptyList(),
                    startedAt = null,
                    finishedAt = null,
                    createdAt = now - 1.minutes,
                ),
                // Active STARTING hosted run without session -> counts +1
                PulseAgentRunRow(
                    id = "run-starting",
                    projectId = null,
                    currentSessionId = null,
                    status = AgentRunStatus.STARTING,
                    totalTokens = 0L,
                    elapsedMs = 0L,
                    rounds = emptyList(),
                    startedAt = now - 1.minutes,
                    finishedAt = null,
                    createdAt = now - 1.minutes,
                ),
                // WAITING hosted run -> NOT counted in activeAgentsCount
                PulseAgentRunRow(
                    id = "run-waiting",
                    projectId = pHosted,
                    currentSessionId = null,
                    status = AgentRunStatus.WAITING,
                    totalTokens = 0L,
                    elapsedMs = 0L,
                    rounds = emptyList(),
                    startedAt = now - 30.minutes,
                    finishedAt = null,
                    createdAt = now - 30.minutes,
                ),
                // STOPPED run with stale reference to sExt1 -> must NOT suppress counting sExt1 as external
                PulseAgentRunRow(
                    id = "run-stopped",
                    projectId = pExt,
                    currentSessionId = sExt1,
                    status = AgentRunStatus.STOPPED,
                    totalTokens = 60_000L,
                    elapsedMs = 600_000L,
                    rounds = emptyList(),
                    startedAt = now - 25.minutes,
                    finishedAt = now - 15.minutes,
                    createdAt = now - 25.minutes,
                ),
            ),
            frontierCards = emptyList(),
            now = now,
        )

        // 3 hosted active (RUNNING + QUEUED + STARTING) + 2 external sessions (sExt1, sExt2) = 5
        assertEquals(5, resp.activeAgentsCount)
        assertEquals(1, resp.activeJobsCount)
        assertEquals(18, resp.totalCompletedCards)
        assertEquals(35, resp.totalCards)
        // Both run-running (40k within 20m) and run-stopped (60k finished 15m ago) fall completely in 1h window
        assertEquals(100_000L, resp.tokensPerHour)

        val hostedSummary = resp.projects.first { it.projectId == pHosted.value }
        val extSummary = resp.projects.first { it.projectId == pExt.value }
        assertEquals(1, hostedSummary.activeSessions)
        assertEquals(0, hostedSummary.activeJobs)
        assertEquals(2, extSummary.activeSessions)
        assertEquals(1, extSummary.activeJobs)
        assertTrue(hostedSummary.activeWeight in 0.01..1.0, "hosted project should pulse: ${hostedSummary.activeWeight}")
        assertTrue(extSummary.activeWeight in 0.01..1.0, "external project should pulse: ${extSummary.activeWeight}")
    }

    @Test
    fun recentTokensProrationAndExternalOnlyPulseWeight() {
        val pAlpha = ProjectId("alpha")
        val pBeta = ProjectId("beta")
        val pExternal = ProjectId("external-only")
        val sExt = SessionId("00000000-0000-0000-0000-000000000010")

        val multiProjectRun = PulseAgentRunRow(
            id = "run-multi",
            projectId = null,
            currentSessionId = null,
            status = AgentRunStatus.RUNNING,
            totalTokens = 290_000L,
            elapsedMs = 0L,
            rounds = listOf(
                // Round 1 finished before 1h window -> 0 tokens in 1h
                AgentRunRoundMeta(
                    round = 1, projectId = pAlpha.value, cardCode = "A01", status = "COMPLETED",
                    totalTokens = 100_000L,
                    startedAt = (now - 3.hours).toString(),
                    finishedAt = (now - 2.hours).toString(),
                ),
                // Round 2 spans window boundary: [now - 90m, now - 30m] (60m total, 30m inside 1h window -> 50% = 60,000)
                AgentRunRoundMeta(
                    round = 2, projectId = pAlpha.value, cardCode = "A02", status = "COMPLETED",
                    totalTokens = 120_000L,
                    startedAt = (now - 90.minutes).toString(),
                    finishedAt = (now - 30.minutes).toString(),
                ),
                // Round 3 still open inside window: [now - 20m, now] -> 100% = 70,000 attributed to beta
                AgentRunRoundMeta(
                    round = 3, projectId = pBeta.value, cardCode = "B01", status = "RUNNING",
                    totalTokens = 70_000L,
                    startedAt = (now - 20.minutes).toString(),
                    finishedAt = null,
                ),
            ),
            startedAt = now - 3.hours,
            finishedAt = null,
            createdAt = now - 3.hours,
        )

        // Long running single-project run without rounds: 2h active -> 50% overlap = 500,000 attributed to alpha
        val longRunNoRounds = PulseAgentRunRow(
            id = "run-long",
            projectId = pAlpha,
            currentSessionId = null,
            status = AgentRunStatus.RUNNING,
            totalTokens = 1_000_000L,
            elapsedMs = 0L,
            rounds = emptyList(),
            startedAt = now - 2.hours,
            finishedAt = null,
            createdAt = now - 2.hours,
        )

        // Instantaneous brand-new run at exact `now`: must not divide by zero or explode
        val instantRun = PulseAgentRunRow(
            id = "run-instant",
            projectId = pBeta,
            currentSessionId = null,
            status = AgentRunStatus.RUNNING,
            totalTokens = 5_000L,
            elapsedMs = 0L,
            rounds = emptyList(),
            startedAt = now,
            finishedAt = null,
            createdAt = now,
        )

        val resp = OperationsQueryService.aggregateGlobalPulse(
            projects = listOf(
                PulseProjectRow(pAlpha, ProjectStatus.ACTIVE, now - 10.hours),
                PulseProjectRow(pBeta, ProjectStatus.ACTIVE, now - 9.hours),
                PulseProjectRow(pExternal, ProjectStatus.ACTIVE, now - 8.hours),
            ),
            cardCountsByProject = emptyMap(),
            activeSessions = listOf(PulseActiveSessionRow(sExt, pExternal)),
            activeJobsByProject = mapOf(pExternal to 1),
            onlineWorkersCount = 4,
            totalTokens = 1_295_000L,
            recentOrActiveRuns = listOf(multiProjectRun, longRunNoRounds, instantRun),
            frontierCards = emptyList(),
            now = now,
        )

        // 60,000 (alpha R2) + 70,000 (beta R3) + 500,000 (alpha long) + 5,000 (beta instant) = 635,000
        assertEquals(635_000L, resp.tokensPerHour)
        val alphaW = resp.projects.first { it.projectId == pAlpha.value }.activeWeight
        val betaW = resp.projects.first { it.projectId == pBeta.value }.activeWeight
        val extW = resp.projects.first { it.projectId == pExternal.value }.activeWeight

        // External-only project with 0 tokens, 1 session + 1 active job MUST still pulse robustly (> 0.4)
        assertTrue(extW > 0.4 && extW <= 1.0, "external-only project must pulse clearly despite 0 tokens, got $extW")
        assertTrue(alphaW > betaW && betaW > 0.0 && alphaW <= 1.0, "higher recent token flux must yield higher weight: alpha=$alphaW beta=$betaW")
    }

    @Test
    fun frontierCardsCapAt12PrioritizeActiveOverReadyAndExcludeArchived() {
        val pActive = ProjectId("p-active")
        val pDone = ProjectId("p-completed")
        val pArchived = ProjectId("p-archived")

        val cards = buildList {
            // 3 ACTIVE cards with varying priorities
            add(PulseFrontierCardRow(pActive, "A_LOW", "Active Low", CardKind.PROOF, CardStatus.ACTIVE, priority = 1))
            add(PulseFrontierCardRow(pActive, "A_HIGH", "Active High", CardKind.MILESTONE, CardStatus.ACTIVE, priority = 50))
            add(PulseFrontierCardRow(pActive, "A_MID", "Active Mid", CardKind.SPEC, CardStatus.ACTIVE, priority = 10))
            // 15 READY cards (even with huge priorities, they must come AFTER ACTIVE cards!)
            for (i in 1..15) {
                add(
                    PulseFrontierCardRow(
                        projectId = pActive,
                        code = "R%02d".format(i),
                        title = "Ready $i",
                        kind = CardKind.PROOF,
                        status = CardStatus.READY,
                        priority = i * 100,
                    ),
                )
            }
            // Non-frontier statuses should be filtered out defensively
            add(PulseFrontierCardRow(pActive, "BLK", "Blocked", CardKind.PROOF, CardStatus.BLOCKED, priority = 9999))
            add(PulseFrontierCardRow(pActive, "ERR", "Errored", CardKind.PROOF, CardStatus.ERROR, priority = 9999))
            // Archived project card must not appear in frontierCards
            add(PulseFrontierCardRow(pArchived, "ARC1", "Archived Ready", CardKind.PROOF, CardStatus.READY, priority = 500))
        }

        val resp = OperationsQueryService.aggregateGlobalPulse(
            projects = listOf(
                PulseProjectRow(pArchived, ProjectStatus.ARCHIVED, now - 30.hours),
                PulseProjectRow(pDone, ProjectStatus.COMPLETED, now - 20.hours),
                PulseProjectRow(pActive, ProjectStatus.ACTIVE, now - 10.hours),
            ),
            cardCountsByProject = mapOf(pActive to (20 to 2), pDone to (12 to 12), pArchived to (5 to 1)),
            activeSessions = emptyList(),
            activeJobsByProject = emptyMap(),
            onlineWorkersCount = 1,
            totalTokens = 0L,
            recentOrActiveRuns = emptyList(),
            frontierCards = cards,
            now = now,
        )

        // Ordering matches Projects.DISPLAY_COMPARATOR: ACTIVE -> COMPLETED -> ARCHIVED
        assertEquals(listOf("p-active", "p-completed", "p-archived"), resp.projects.map { it.projectId })
        assertEquals(15, resp.totalCompletedCards)
        assertEquals(37, resp.totalCards)

        val activeFrontier = resp.projects[0].frontierCards
        assertEquals(12, activeFrontier.size)
        // First 3 must be ACTIVE sorted by priority DESC
        assertEquals(listOf("A_HIGH", "A_MID", "A_LOW"), activeFrontier.take(3).map { it.code })
        assertEquals(listOf("active", "active", "active"), activeFrontier.take(3).map { it.status })
        assertEquals(listOf("MILESTONE", "SPEC", "PROOF"), activeFrontier.take(3).map { it.kind })
        // Remaining 9 must be highest-priority READY cards (R15 down to R07)
        assertEquals((15 downTo 7).map { "R%02d".format(it) }, activeFrontier.drop(3).map { it.code })
        assertTrue(activeFrontier.drop(3).all { it.status == "ready" })

        // Archived project has empty frontierCards
        assertTrue(resp.projects[2].frontierCards.isEmpty())
    }

    @Test
    fun pulseRouteHonorsPublicDashboardReadAndCamelCaseJsonSchema() = testApplication {
        val samplePulse = GlobalPulseResponse(
            totalTokens = 123_456L,
            tokensPerHour = 12_345L,
            activeAgentsCount = 3,
            onlineWorkersCount = 2,
            activeJobsCount = 1,
            totalCompletedCards = 42,
            totalCards = 100,
            projects = listOf(
                ProjectPulseSummary(
                    projectId = "demo",
                    activeWeight = 0.5432,
                    activeSessions = 2,
                    activeJobs = 1,
                    frontierCards = listOf(
                        FrontierCardPulse("C01", "Main Lemma", "PROOF", "active"),
                    ),
                ),
            ),
        )

        application {
            install(ContentNegotiation) { json(contentNegotiationJson) }
            install(StatusPages) {
                exception<CallFinish> { call, cause -> cause.block(call) }
            }
            routing {
                route("api") {
                    get("/pulse") {
                        call.requireDashboardRead()
                        finishCall(HttpStatus.OK, samplePulse)
                    }
                }
            }
        }

        val originalConfig = ConfigLoader.central
        val tmpDir = Files.createTempDirectory("vl-pulse-cfg")
        try {
            val tmpCfg = tmpDir.resolve("central.yaml").toFile()
            ConfigLoader.initCentral(tmpCfg)
            ConfigLoader.updateCentral { it.copy(auth = it.auth.copy(publicDashboardRead = false)) }
            val denied = client.get("/api/pulse")
            assertEquals(HttpStatusCode.Unauthorized, denied.status)

            ConfigLoader.updateCentral { it.copy(auth = it.auth.copy(publicDashboardRead = true)) }
            val ok = client.get("/api/pulse")
            assertEquals(HttpStatusCode.OK, ok.status)
            val root = contentNegotiationJson.parseToJsonElement(ok.bodyAsText()).jsonObject
            assertEquals("200", root["code"]?.jsonPrimitive?.content)
            val data = root["data"]!!.jsonObject
            assertEquals(
                setOf(
                    "totalTokens", "tokensPerHour", "activeAgentsCount", "onlineWorkersCount",
                    "activeJobsCount", "totalCompletedCards", "totalCards", "projects",
                ),
                data.keys,
            )
            assertEquals("123456", data["totalTokens"]?.jsonPrimitive?.content)
            assertEquals("12345", data["tokensPerHour"]?.jsonPrimitive?.content)
            assertEquals("3", data["activeAgentsCount"]?.jsonPrimitive?.content)
            val proj = data["projects"]!!.jsonArray.single().jsonObject
            assertEquals(setOf("projectId", "activeWeight", "activeSessions", "activeJobs", "frontierCards"), proj.keys)
            val card = proj["frontierCards"]!!.jsonArray.single().jsonObject
            assertEquals(setOf("code", "title", "kind", "status"), card.keys)
            assertEquals("active", card["status"]?.jsonPrimitive?.content)

            // Also confirm encodeDefaults preserves 0 / emptyList fields in JSON
            val encodedEmpty = contentNegotiationJson.encodeToString(
                Response(200, 0, "OK", GlobalPulseResponse(0L, 0L, 0, 0, 0, 0, 0, emptyList())),
            )
            val emptyData = contentNegotiationJson.parseToJsonElement(encodedEmpty).jsonObject["data"] as JsonObject
            assertTrue("projects" in emptyData && "tokensPerHour" in emptyData, "zero/default fields must be serialized")
        } finally {
            ConfigLoader.updateCentral { originalConfig }
            tmpDir.toFile().deleteRecursively()
        }
    }
}
