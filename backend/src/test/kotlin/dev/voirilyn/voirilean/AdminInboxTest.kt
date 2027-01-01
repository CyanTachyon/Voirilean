package dev.voirilyn.voirilean

import dev.voirilyn.voirilean.dashboard.AdminInboxCardRow
import dev.voirilyn.voirilean.dashboard.AdminInboxDepRequestRow
import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.route.registerAdminInboxRoute
import dev.voirilyn.voirilean.route.utils.CallFinish
import dev.voirilyn.voirilean.plugin.contentNegotiation.contentNegotiationJson
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.datetime.Instant
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class AdminInboxTest {
    private val t0 = Instant.fromEpochSeconds(1_735_000_000L)

    @Test
    fun adminInboxAggregationScopesProjectsSortsAndHonorsAuthContract() = testApplication {
        val pAlpha = ProjectId("alpha")
        val pBeta = ProjectId("beta")

        val cardRows = listOf(
            AdminInboxCardRow(pAlpha, "Alpha", "C02", "Review me", CardKind.PROOF, CardStatus.NEEDS_HUMAN_REVIEW, t0 + 5.minutes),
            AdminInboxCardRow(pAlpha, "Alpha", "TERMINAL", "Final Thm", CardKind.TERMINAL, CardStatus.PENDING_APPROVAL, t0 + 1.minutes),
            AdminInboxCardRow(pBeta, "Beta", "B01", "Beta Review", CardKind.SPEC, CardStatus.NEEDS_HUMAN_REVIEW, t0 + 9.minutes),
            AdminInboxCardRow(pAlpha, "Alpha", "C03", "Active card", CardKind.PROOF, CardStatus.ACTIVE, t0 + 10.minutes),
        )
        val depRows = listOf(
            AdminInboxDepRequestRow(
                DependencyRequestId("00000000-0000-0000-0000-000000000301"),
                pAlpha,
                "Alpha",
                pBeta,
                "Need base lemma",
                "alice",
                t0 + 2.minutes,
            ),
            AdminInboxDepRequestRow(
                DependencyRequestId("00000000-0000-0000-0000-000000000302"),
                pBeta,
                "Beta",
                pAlpha,
                "Upgrade rev",
                null,
                t0 + 8.minutes,
            ),
        )

        val globalInbox = OperationsQueryService.aggregateAdminInbox(cardRows, depRows, managedProjectIds = null)
        assertEquals(5, globalInbox.totalPendingCount)
        assertEquals(listOf("TERMINAL", "B01", "C02"), globalInbox.pendingCards.map { it.cardCode })
        assertEquals(listOf("beta", "alpha"), globalInbox.dependencyRequests.map { it.projectId })

        val alphaInbox = OperationsQueryService.aggregateAdminInbox(cardRows, depRows, managedProjectIds = setOf(pAlpha))
        assertEquals(3, alphaInbox.totalPendingCount)
        assertEquals(listOf("TERMINAL", "C02"), alphaInbox.pendingCards.map { it.cardCode })
        assertEquals(listOf("alpha"), alphaInbox.dependencyRequests.map { it.projectId })

        val emptyInbox = OperationsQueryService.aggregateAdminInbox(cardRows, depRows, managedProjectIds = emptySet())
        assertEquals(0, emptyInbox.totalPendingCount)
        assertTrue(emptyInbox.pendingCards.isEmpty())
        assertTrue(emptyInbox.dependencyRequests.isEmpty())

        val regularUser = AuthUser(UserId(10), "regular", "Regular", "r@example.com", Permission.USER, workUuid = "u-10")
        val projAdminUser = AuthUser(UserId(11), "padmin", "Proj Admin", "pa@example.com", Permission.USER, workUuid = "u-11")
        val globalAdminUser = AuthUser(UserId(12), "gadmin", "Global Admin", "ga@example.com", Permission.ADMIN, workUuid = "u-12")
        val managedByUser = mapOf(
            regularUser.id to emptyList(),
            projAdminUser.id to listOf(pAlpha),
            globalAdminUser.id to emptyList(),
        )
        var globalAdminLookedUpManaged = false

        application {
            install(ContentNegotiation) { json(contentNegotiationJson) }
            install(StatusPages) {
                exception<CallFinish> { call, cause -> cause.block(call) }
            }
            install(Authentication) {
                bearer("auth-jwt") {
                    authenticate { cred ->
                        when (cred.token) {
                            "tok-regular" -> regularUser
                            "tok-proj-admin" -> projAdminUser
                            "tok-global-admin" -> globalAdminUser
                            else -> null
                        }
                    }
                }
            }
            routing {
                authenticate("auth-jwt") {
                    route("api/admin") {
                        registerAdminInboxRoute(
                            listManagedProjectIds = { uid ->
                                if (uid == globalAdminUser.id) globalAdminLookedUpManaged = true
                                managedByUser[uid].orEmpty()
                            },
                            loadInbox = { scope -> OperationsQueryService.aggregateAdminInbox(cardRows, depRows, scope) },
                        )
                    }
                }
            }
        }

        val unauth = client.get("/api/admin/inbox")
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)

        val forbidden = client.get("/api/admin/inbox") { bearerAuth("tok-regular") }
        assertEquals(HttpStatusCode.Forbidden, forbidden.status)

        val projOk = client.get("/api/admin/inbox") { bearerAuth("tok-proj-admin") }
        assertEquals(HttpStatusCode.OK, projOk.status)
        val data = contentNegotiationJson.parseToJsonElement(projOk.bodyAsText()).jsonObject["data"]!!.jsonObject
        assertEquals("3", data["totalPendingCount"]?.jsonPrimitive?.content)
        val firstCard = data["pendingCards"]!!.jsonArray.first().jsonObject
        assertEquals(setOf("projectId", "projectTitle", "cardCode", "title", "kind", "status", "updatedAt"), firstCard.keys)
        val firstDep = data["dependencyRequests"]!!.jsonArray.first().jsonObject
        assertEquals(
            setOf("id", "projectId", "projectTitle", "dependsOnProjectId", "reason", "requestedByUsername", "createdAt"),
            firstDep.keys,
        )

        val globalOk = client.get("/api/admin/inbox") { bearerAuth("tok-global-admin") }
        assertEquals(HttpStatusCode.OK, globalOk.status)
        assertTrue(!globalAdminLookedUpManaged, "global ADMIN must bypass project_admins lookup")
        val globalData = contentNegotiationJson.parseToJsonElement(globalOk.bodyAsText()).jsonObject["data"]!!.jsonObject
        assertEquals("5", globalData["totalPendingCount"]?.jsonPrimitive?.content)
    }
}
