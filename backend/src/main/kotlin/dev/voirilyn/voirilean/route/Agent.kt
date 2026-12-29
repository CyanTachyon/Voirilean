package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.agent.*
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getLoginUser
import dev.voirilyn.voirilean.route.utils.getPage
import dev.voirilyn.voirilean.route.utils.loginUser
import dev.voirilyn.voirilean.route.utils.requireDashboardRead
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.origin
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

fun Route.agentRoutes() {
    val svc = getKoin().get<AgentRunService>()
    val sidecar = getKoin().get<AgentSidecarClient>()

    fun isValidSidecarCallback(call: ApplicationCall): Boolean {
        val remote = call.request.origin.remoteHost
        val isLoopback = remote == "127.0.0.1" || remote == "::1" || remote == "0:0:0:0:0:0:0:1" || remote == "localhost"
        val secret = call.request.header("X-Sidecar-Secret") ?: return false
        return isLoopback && AgentCrypto.constantTimeEquals(secret, sidecar.sharedSecret)
    }

    fun RoutingContext.reqParam(name: String): String =
        call.parameters[name]?.trim()?.takeIf { it.isNotEmpty() } ?: finishCall(HttpStatus.BadRequest)

    fun Route.callbackPost(path: String, param: String = "runId", block: suspend RoutingContext.(String) -> Unit) = post(path) {
        if (!isValidSidecarCallback(call)) { call.respond(HttpStatusCode.Forbidden); return@post }
        val p = call.parameters[param] ?: run { call.respond(HttpStatusCode.BadRequest); return@post }
        block(p)
    }

    // Internal loopback-only callbacks from local Bun agent-sidecar
    route("/internal/agent-callback") {
        callbackPost("/oauth-refresh/{profileId}", "profileId") { profileId ->
            val cred = call.receive<JsonObject>()["credentialJson"]?.jsonPrimitive?.contentOrNull
            if (!cred.isNullOrBlank()) svc.handleSidecarOAuthRefresh(profileId, cred)
            call.respond(HttpStatusCode.OK)
        }
        route("/{runId}") {
            callbackPost("/sandbox-tool") { call.respond(HttpStatusCode.OK, svc.handleSidecarSandboxTool(it, call.receive())) }
            callbackPost("/event") { svc.handleSidecarEvent(it, call.receive()); call.respond(HttpStatusCode.OK) }
            callbackPost("/before-complete") { call.respond(HttpStatusCode.OK, svc.handleSidecarBeforeComplete(it, call.receive())) }
            callbackPost("/complete") { svc.handleSidecarComplete(it, call.receive()); call.respond(HttpStatusCode.OK) }
        }
    }

    // Read-only global Agent run observation endpoints (respects publicDashboardRead)
    authenticate("auth-jwt", optional = true) {
        route("/api/agent/runs") {
            get {
                call.requireDashboardRead()
                val q = call.request.queryParameters
                val (begin, count) = call.getPage(defaultCount = 30, maxCount = 100)
                val pid = q["projectId"]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    raw.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 projectId"))
                }
                val onlyMine = q["onlyMine"]?.toBooleanStrictOrNull() == true
                val statusFilter = (q["status"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "all").also {
                    if (it !in setOf("all", "active", "finished")) finishCall(HttpStatus.BadRequest.subStatus("无效的 status 参数: $it"))
                }
                val sortBy = (q["sort"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "finished").also {
                    if (it !in setOf("finished", "started")) finishCall(HttpStatus.BadRequest.subStatus("无效的 sort 参数: $it"))
                }
                val search = q["q"]?.trim()?.takeIf { it.isNotEmpty() }?.also {
                    if (it.length > 200) finishCall(HttpStatus.BadRequest.subStatus("搜索词过长"))
                }
                finishCall(HttpStatus.OK, svc.listRunsPage(call.getLoginUser(), begin, count, onlyMine, statusFilter, sortBy, pid, search))
            }
            get("/{id}") {
                call.requireDashboardRead()
                finishCall(HttpStatus.OK, svc.getRun(reqParam("id")))
            }
            get("/{id}/events") {
                call.requireDashboardRead()
                val q = call.request.queryParameters
                finishCall(
                    HttpStatus.OK,
                    svc.readEventsSlice(
                        reqParam("id"),
                        q["offset"]?.toLongOrNull(), q["before"]?.toLongOrNull(),
                        q["limit"]?.toIntOrNull() ?: 80, q["round"]?.toIntOrNull(),
                    ),
                )
            }
        }
    }

    // Authenticated user endpoints for Built-in Agent configuration & owner-only run control
    authenticate("auth-jwt") {
        route("/api/agent") {
            get("/providers") { finishCall(HttpStatus.OK, svc.listProviders()) }
            get("/profiles") { finishCall(HttpStatus.OK, svc.listProfiles(call.loginUser)) }
            post("/profiles") { finishCall(HttpStatus.Created, svc.createProfile(call.loginUser, call.receive())) }
            put("/profiles/{id}") { finishCall(HttpStatus.OK, svc.updateProfile(call.loginUser, reqParam("id"), call.receive())) }
            delete("/profiles/{id}") { svc.deleteProfile(call.loginUser, reqParam("id")); finishCall(HttpStatus.OK) }
            post("/profiles/test") { finishCall(HttpStatus.OK, svc.testProfile(call.loginUser, call.receive())) }
            post("/oauth/start") { finishCall(HttpStatus.Created, svc.startOAuthFlow(call.loginUser, call.receive())) }
            get("/oauth/{flowId}") { finishCall(HttpStatus.OK, svc.pollOAuthFlow(call.loginUser, reqParam("flowId"))) }
            post("/oauth/{flowId}/input") {
                svc.submitOAuthInput(call.loginUser, reqParam("flowId"), call.receive<SubmitOAuthInputRequest>().value)
                finishCall(HttpStatus.OK)
            }
            post("/oauth/{flowId}/cancel") { svc.cancelOAuthFlow(call.loginUser, reqParam("flowId")); finishCall(HttpStatus.OK) }
            get("/sandboxes") { call.loginUser; finishCall(HttpStatus.OK, svc.listAvailableSandboxes()) }
            post("/runs") { finishCall(HttpStatus.OK, svc.startRun(call.loginUser, call.receive())) }
            post("/runs/{id}/resume") {
                val req = runCatching { call.receive<ResumeAgentRunRequest>() }.getOrElse { ResumeAgentRunRequest() }
                finishCall(HttpStatus.OK, svc.resumeRun(call.loginUser, reqParam("id"), req))
            }
            post("/runs/{id}/stop") {
                val req = runCatching { call.receive<StopAgentRunRequest>() }.getOrElse { StopAgentRunRequest() }
                finishCall(HttpStatus.OK, svc.stopRun(call.loginUser, reqParam("id"), req))
            }
            post("/runs/{id}/steer") { svc.steerRun(call.loginUser, reqParam("id"), call.receive()); finishCall(HttpStatus.OK) }
        }
    }
}
