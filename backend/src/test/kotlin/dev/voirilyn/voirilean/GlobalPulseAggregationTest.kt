package dev.voirilyn.voirilean

import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dataClass.GlobalPulseResponse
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
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GlobalPulseAggregationTest {
    @Test
    fun rollingTokensPerHourHandlesIdleProrationClampingAndNegatives() {
        val topOfHour = Instant.parse("2026-06-15T12:00:00Z")
        val quarterPast = Instant.parse("2026-06-15T12:15:00Z")

        assertEquals(0L, OperationsQueryService.computeRollingTokensPerHour(0L, 0L, 0L, quarterPast))
        assertEquals(
            500_000L,
            OperationsQueryService.computeRollingTokensPerHour(200_000L, 300_000L, 1_000_000L, topOfHour),
        )
        // At :15, previous hour contributes 45/60 = 75% -> 150,000 + 340,000 = 490,000
        assertEquals(
            490_000L,
            OperationsQueryService.computeRollingTokensPerHour(200_000L, 340_000L, 1_000_000L, quarterPast),
        )
        // Clamps rolling estimate to totalTokens
        assertEquals(
            100L,
            OperationsQueryService.computeRollingTokensPerHour(1_000L, 5_000L, 100L, quarterPast),
        )
        // Negative inputs are clamped safely to zero
        assertEquals(
            0L,
            OperationsQueryService.computeRollingTokensPerHour(-50L, -20L, -10L, quarterPast),
        )
    }

    @Test
    fun pulseRouteHonorsPublicDashboardReadAndCamelCaseJsonSchema() = testApplication {
        val samplePulse = GlobalPulseResponse(
            totalTokens = 123_456L,
            tokensPerHour = 12_345L,
            activeAgentsCount = 3,
            onlineWorkersCount = 2,
        )
        application {
            install(ContentNegotiation) { json(contentNegotiationJson) }
            install(StatusPages) { exception<CallFinish> { call, cause -> cause.block(call) } }
            routing { get("/api/pulse") { call.requireDashboardRead(); finishCall(HttpStatus.OK, samplePulse) } }
        }

        val originalConfig = ConfigLoader.central
        val tmpDir = Files.createTempDirectory("vl-pulse-cfg")
        try {
            ConfigLoader.initCentral(tmpDir.resolve("central.yaml").toFile())
            ConfigLoader.updateCentral { it.copy(auth = it.auth.copy(publicDashboardRead = false)) }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/pulse").status)

            ConfigLoader.updateCentral { it.copy(auth = it.auth.copy(publicDashboardRead = true)) }
            val ok = client.get("/api/pulse")
            assertEquals(HttpStatusCode.OK, ok.status)
            val data = contentNegotiationJson.parseToJsonElement(ok.bodyAsText()).jsonObject["data"]!!.jsonObject
            assertEquals(
                setOf("totalTokens", "tokensPerHour", "activeAgentsCount", "onlineWorkersCount"),
                data.keys,
            )

            val encodedEmpty = contentNegotiationJson.encodeToString(
                Response(200, 0, "OK", GlobalPulseResponse(0L, 0L, 0, 0)),
            )
            val emptyData = contentNegotiationJson.parseToJsonElement(encodedEmpty).jsonObject["data"] as JsonObject
            assertTrue("totalTokens" in emptyData && "tokensPerHour" in emptyData, "zero/default fields must be serialized")
        } finally {
            ConfigLoader.updateCentral { originalConfig }
            tmpDir.toFile().deleteRecursively()
        }
    }
}
