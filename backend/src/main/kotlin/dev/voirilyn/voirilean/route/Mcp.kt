package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.mcpConfig
import dev.voirilyn.voirilean.dataClass.AuthUser
import dev.voirilyn.voirilean.mcp.*
import dev.voirilyn.voirilean.utils.getKoin
import dev.voirilyn.voirilean.version
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive

private fun ApplicationCall.setNoStoreHeaders() {
    response.header(HttpHeaders.CacheControl, "no-store")
}

private fun ApplicationCall.setAuthorizePageSecurityHeaders() {
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("Referrer-Policy", "no-referrer")
    response.header("X-Content-Type-Options", "nosniff")
    response.header(
        "Content-Security-Policy",
        "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'",
    )
}

private suspend fun ApplicationCall.respondMcpJson(status: HttpStatusCode, jsonText: String) {
    setNoStoreHeaders()
    respondText(jsonText, ContentType.Application.Json, status)
}

private suspend fun ApplicationCall.respondOAuthError(exc: McpOAuthException) {
    respondMcpJson(exc.status, mcpJson.encodeToString(OAuthErrorResponse(exc.error, exc.errorDescription)))
}

private suspend fun ApplicationCall.handleMcpRpcPost(user: AuthUser, registry: McpToolRegistry) {
    val rawBody = runCatching { receiveText() }.getOrElse {
        respondMcpJson(HttpStatusCode.BadRequest, mcpJson.encodeToString(JsonRpcResponse(id = null, error = JsonRpcError(-32700, "Failed to read body"))))
        return
    }
    val req = runCatching { mcpJson.decodeFromString<JsonRpcRequest>(rawBody) }.getOrElse {
        respondMcpJson(HttpStatusCode.BadRequest, mcpJson.encodeToString(JsonRpcResponse(id = null, error = JsonRpcError(-32700, "Parse error"))))
        return
    }
    if (req.jsonrpc != "2.0") {
        respondMcpJson(HttpStatusCode.BadRequest, mcpJson.encodeToString(JsonRpcResponse(id = req.id, error = JsonRpcError(-32600, "Invalid Request"))))
        return
    }
    if (req.id == null || req.method.startsWith("notifications/")) {
        setNoStoreHeaders()
        respond(HttpStatusCode.Accepted)
        return
    }
    val response = when (req.method) {
        "initialize" -> {
            val negotiated = McpProtocol.negotiateVersion(req.params?.get("protocolVersion")?.jsonPrimitive?.content)
            val initResult = McpInitializeResult(
                protocolVersion = negotiated,
                serverInfo = McpServerInfo(name = "Voirilean MCP", version = version),
                instructions = registry.serverInstructions(),
            )
            JsonRpcResponse(id = req.id, result = mcpJson.encodeToJsonElement(initResult))
        }
        "ping" -> JsonRpcResponse(id = req.id, result = JsonObject(emptyMap()))
        "tools/list" -> JsonRpcResponse(id = req.id, result = mcpJson.encodeToJsonElement(McpToolsListResult(registry.listTools())))
        "tools/call" -> {
            val toolName = req.params?.get("name")?.jsonPrimitive?.content?.trim()
            val args = (req.params?.get("arguments") as? JsonObject) ?: JsonObject(emptyMap())
            if (toolName.isNullOrEmpty()) {
                JsonRpcResponse(id = req.id, error = JsonRpcError(-32602, "Missing tool name"))
            } else {
                JsonRpcResponse(id = req.id, result = mcpJson.encodeToJsonElement(registry.callTool(user, toolName, args)))
            }
        }
        else -> JsonRpcResponse(id = req.id, error = JsonRpcError(-32601, "Method not found: ${req.method}"))
    }
    respondMcpJson(HttpStatusCode.OK, mcpJson.encodeToString(response))
}

private suspend fun ApplicationCall.handleAuthenticatedMcpProbe() {
    val accept = request.headers.getAll(HttpHeaders.Accept).orEmpty().joinToString(",").lowercase()
    if (request.httpMethod == HttpMethod.Get && "text/event-stream" in accept) {
        setNoStoreHeaders()
        respondText("SSE stream not supported in stateless mode.", ContentType.Text.Plain, HttpStatusCode.MethodNotAllowed)
        return
    }
    setNoStoreHeaders()
    response.header(HttpHeaders.Vary, HttpHeaders.Accept)
    if (request.httpMethod == HttpMethod.Head) respond(HttpStatusCode.OK) else respondText("ready", ContentType.Text.Plain, HttpStatusCode.OK)
}

private suspend fun ApplicationCall.enforceTransportSecurity(oauth: McpOAuthService): Boolean {
    val errStatus = oauth.validateTransportSecurity(this) ?: return true
    setNoStoreHeaders()
    respondText(if (errStatus.value == 421) "Invalid Host header." else "Origin not allowed.", ContentType.Text.Plain, errStatus)
    return false
}

fun Route.mcpRoutes() {
    val oauth = getKoin().get<McpOAuthService>()
    val registry = getKoin().get<McpToolRegistry>()
    suspend fun ApplicationCall.requireOAuth(): Boolean {
        if (!mcpConfig.enabled || !mcpConfig.allowOAuth) {
            setNoStoreHeaders(); respondText("Not found.", ContentType.Text.Plain, HttpStatusCode.NotFound); return false
        }
        return true
    }

    suspend fun ApplicationCall.requireSecretUrl(): Boolean {
        if (!mcpConfig.enabled || !mcpConfig.allowSecretUrl) {
            setNoStoreHeaders(); respondText("Not found.", ContentType.Text.Plain, HttpStatusCode.NotFound); return false
        }
        return true
    }

    get("/.well-known/oauth-protected-resource") {
        if (call.requireOAuth()) call.respondMcpJson(HttpStatusCode.OK, mcpJson.encodeToString(oauth.protectedResourceMetadata()))
    }
    get("/.well-known/oauth-protected-resource/mcp") {
        if (call.requireOAuth()) call.respondMcpJson(HttpStatusCode.OK, mcpJson.encodeToString(oauth.protectedResourceMetadata()))
    }
    get("/.well-known/oauth-authorization-server") {
        if (call.requireOAuth()) call.respondMcpJson(HttpStatusCode.OK, mcpJson.encodeToString(oauth.authorizationServerMetadata()))
    }

    route("/oauth") {
        post("/register") {
            if (!call.requireOAuth()) return@post
            try {
                val req = runCatching { mcpJson.decodeFromString<OAuthClientRegistrationRequest>(call.receiveText()) }.getOrElse {
                    throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_client_metadata", "Malformed JSON body.")
                }
                call.respondMcpJson(HttpStatusCode.Created, mcpJson.encodeToString(oauth.registerClient(req)))
            } catch (e: McpOAuthException) { call.respondOAuthError(e) }
        }
        get("/authorize") {
            if (!call.requireOAuth()) return@get
            try {
                val q = call.request.queryParameters
                val html = oauth.startAuthorize(q["response_type"], q["client_id"], q["redirect_uri"], q["state"], q["scope"], q["code_challenge"], q["code_challenge_method"], q["resource"])
                call.setAuthorizePageSecurityHeaders()
                call.respondText(html, ContentType.Text.Html.withCharset(Charsets.UTF_8), HttpStatusCode.OK)
            } catch (e: McpOAuthException) { call.respondOAuthError(e) }
        }
        post("/authorize") {
            if (!call.requireOAuth()) return@post
            val form = runCatching { call.receiveParameters() }.getOrElse { Parameters.Empty }
            when (val outcome = oauth.completeAuthorize(form["ticket"], form["action"], form["username"], form["password"])) {
                is AuthorizePostOutcome.Redirect -> { call.setAuthorizePageSecurityHeaders(); call.respondRedirect(outcome.location, permanent = false) }
                is AuthorizePostOutcome.RenderPage -> { call.setAuthorizePageSecurityHeaders(); call.respondText(outcome.html, ContentType.Text.Html.withCharset(Charsets.UTF_8), outcome.status) }
            }
        }
        post("/token") {
            if (!call.requireOAuth()) return@post
            try {
                val params = runCatching { call.receiveParameters() }.getOrElse {
                    throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_request", "Expected form-urlencoded body.")
                }
                call.respondMcpJson(HttpStatusCode.OK, mcpJson.encodeToString(oauth.exchangeToken(params, call.request.header(HttpHeaders.Authorization))))
            } catch (e: McpOAuthException) { call.respondOAuthError(e) }
        }
        post("/revoke") {
            if (!call.requireOAuth()) return@post
            try {
                oauth.revokeToken(runCatching { call.receiveParameters() }.getOrElse { Parameters.Empty }, call.request.header(HttpHeaders.Authorization))
                call.respondMcpJson(HttpStatusCode.OK, "{}")
            } catch (e: McpOAuthException) { call.respondOAuthError(e) }
        }
    }
    suspend fun ApplicationCall.handleOAuthMcp(block: suspend ApplicationCall.(AuthUser) -> Unit) {
        if (!requireOAuth() || !enforceTransportSecurity(oauth)) return
        val user = oauth.authenticateBearer(request.header(HttpHeaders.Authorization))
        if (user == null) {
            setNoStoreHeaders()
            response.header(HttpHeaders.WWWAuthenticate, oauth.wwwAuthenticateHeader())
            respondText("Unauthorized", ContentType.Text.Plain, HttpStatusCode.Unauthorized)
            return
        }
        block(user)
    }

    get("/mcp") { call.handleOAuthMcp { handleAuthenticatedMcpProbe() } }
    head("/mcp") { call.handleOAuthMcp { handleAuthenticatedMcpProbe() } }
    post("/mcp") { call.handleOAuthMcp { handleMcpRpcPost(it, registry) } }
    delete("/mcp") { call.handleOAuthMcp { setNoStoreHeaders(); respond(HttpStatusCode.NoContent) } }

    get("/mcp/") { call.setNoStoreHeaders(); call.respondText("Not found.", ContentType.Text.Plain, HttpStatusCode.NotFound) }
    head("/mcp/") { call.setNoStoreHeaders(); call.respond(HttpStatusCode.NotFound) }
    post("/mcp/") { call.setNoStoreHeaders(); call.respondText("Not found.", ContentType.Text.Plain, HttpStatusCode.NotFound) }

    suspend fun ApplicationCall.handleSecretUrlMcp(block: suspend ApplicationCall.(AuthUser) -> Unit) {
        if (!requireSecretUrl()) return
        val user = oauth.authenticateSecretToken(parameters["secret"] ?: "")
        if (user == null) { setNoStoreHeaders(); respondText("Not found.", ContentType.Text.Plain, HttpStatusCode.NotFound); return }
        if (!enforceTransportSecurity(oauth)) return
        block(user)
    }

    get("/mcp/{secret}") { call.handleSecretUrlMcp { handleAuthenticatedMcpProbe() } }
    head("/mcp/{secret}") { call.handleSecretUrlMcp { handleAuthenticatedMcpProbe() } }
    post("/mcp/{secret}") { call.handleSecretUrlMcp { handleMcpRpcPost(it, registry) } }
    delete("/mcp/{secret}") { call.handleSecretUrlMcp { setNoStoreHeaders(); respond(HttpStatusCode.NoContent) } }

    get("/mcp/{secret}/{...}") { call.setNoStoreHeaders(); call.respondText("Not found.", ContentType.Text.Plain, HttpStatusCode.NotFound) }
    head("/mcp/{secret}/{...}") { call.setNoStoreHeaders(); call.respond(HttpStatusCode.NotFound) }
    post("/mcp/{secret}/{...}") { call.setNoStoreHeaders(); call.respondText("Not found.", ContentType.Text.Plain, HttpStatusCode.NotFound) }
}
