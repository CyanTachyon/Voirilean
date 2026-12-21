package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.AuthUser
import dev.voirilyn.voirilean.mcp.*
import dev.voirilyn.voirilean.plugin.rateLimit.RateLimit
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.utils.getKoin
import dev.voirilyn.voirilean.version
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive

private suspend fun ApplicationCall.respondNoStoreText(status: HttpStatusCode, text: String, contentType: ContentType = ContentType.Text.Plain) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(text, contentType, status)
}

private suspend fun ApplicationCall.handleMcpProbe() {
    val accept = request.headers.getAll(HttpHeaders.Accept).orEmpty().joinToString(",").lowercase()
    if (request.httpMethod == HttpMethod.Get && "text/event-stream" in accept) {
        respondNoStoreText(HttpStatusCode.MethodNotAllowed, "SSE stream not supported in stateless mode.")
        return
    }
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header(HttpHeaders.Vary, HttpHeaders.Accept)
    if (request.httpMethod == HttpMethod.Head) respond(HttpStatusCode.OK) else respondText("ready", ContentType.Text.Plain, HttpStatusCode.OK)
}

private suspend fun ApplicationCall.handleMcpRpc(user: AuthUser, service: McpService) {
    val req = runCatching { mcpJson.decodeFromString<JsonRpcRequest>(receiveText()) }.getOrElse {
        respondNoStoreText(HttpStatusCode.BadRequest, mcpJson.encodeToString(JsonRpcResponse(error = JsonRpcError(-32700, "Parse error"))), ContentType.Application.Json)
        return
    }
    if (req.jsonrpc != "2.0") {
        respondNoStoreText(HttpStatusCode.BadRequest, mcpJson.encodeToString(JsonRpcResponse(id = req.id, error = JsonRpcError(-32600, "Invalid Request"))), ContentType.Application.Json)
        return
    }
    if (req.id == null || req.method.startsWith("notifications/")) {
        response.header(HttpHeaders.CacheControl, "no-store")
        respond(HttpStatusCode.Accepted)
        return
    }
    val rpcResp = when (req.method) {
        "initialize" -> JsonRpcResponse(id = req.id, result = mcpJson.encodeToJsonElement(McpInitializeResult(
            protocolVersion = McpProtocol.negotiateVersion(req.params?.get("protocolVersion")?.jsonPrimitive?.content),
            serverInfo = McpServerInfo("Voirilean MCP", version),
            instructions = service.serverInstructions(),
        )))
        "ping" -> JsonRpcResponse(id = req.id, result = JsonObject(emptyMap()))
        "tools/list" -> JsonRpcResponse(id = req.id, result = mcpJson.encodeToJsonElement(McpToolsListResult(service.listTools())))
        "tools/call" -> {
            val toolName = req.params?.get("name")?.jsonPrimitive?.content?.trim()
            if (toolName.isNullOrEmpty()) JsonRpcResponse(id = req.id, error = JsonRpcError(-32602, "Missing tool name"))
            else JsonRpcResponse(id = req.id, result = mcpJson.encodeToJsonElement(service.callTool(user, toolName, (req.params["arguments"] as? JsonObject) ?: JsonObject(emptyMap()))))
        }
        "resources/list" -> JsonRpcResponse(id = req.id, result = mcpJson.encodeToJsonElement(McpResourcesListResult(service.listResources())))
        "resources/read" -> {
            val uri = req.params?.get("uri")?.jsonPrimitive?.content?.trim()
            if (uri.isNullOrEmpty()) JsonRpcResponse(id = req.id, error = JsonRpcError(-32602, "Missing resource uri"))
            else runCatching { service.readResource(uri) }.fold(
                onSuccess = { JsonRpcResponse(id = req.id, result = mcpJson.encodeToJsonElement(it)) },
                onFailure = { JsonRpcResponse(id = req.id, error = JsonRpcError(-32602, it.message ?: "Resource read failed")) },
            )
        }
        else -> JsonRpcResponse(id = req.id, error = JsonRpcError(-32601, "Method not found: ${req.method}"))
    }
    respondNoStoreText(HttpStatusCode.OK, mcpJson.encodeToString(rpcResp), ContentType.Application.Json)
}

fun Route.mcpRoutes() {
    val service = getKoin().get<McpService>()
    val snapshotService = getKoin().get<PanelSnapshotService>()
    val projectDocsService = getKoin().get<ProjectDocsService>()

    suspend fun ApplicationCall.withHeaderAuth(block: suspend ApplicationCall.(AuthUser) -> Unit) {
        val user = service.authenticateWorkHeader(this)
        if (user == null) {
            response.header(HttpHeaders.WWWAuthenticate, """Bearer realm="Voirilean MCP"""")
            respondNoStoreText(HttpStatusCode.Unauthorized, "Unauthorized")
            return
        }
        block(user)
    }

    suspend fun ApplicationCall.withSecretAuth(block: suspend ApplicationCall.(AuthUser) -> Unit) {
        val user = service.authenticateSecretToken(parameters["token"] ?: "")
        if (user == null) { respondNoStoreText(HttpStatusCode.NotFound, "Not found."); return }
        block(user)
    }

    rateLimit(RateLimit.WorkWrite.rateLimitName) {
        get("/api/mcp") { call.withHeaderAuth { handleMcpProbe() } }
        head("/api/mcp") { call.withHeaderAuth { handleMcpProbe() } }
        post("/api/mcp") { call.withHeaderAuth { handleMcpRpc(it, service) } }
        delete("/api/mcp") { call.withHeaderAuth { response.header(HttpHeaders.CacheControl, "no-store"); respond(HttpStatusCode.NoContent) } }

        get("/api/mcp/") { call.respondNoStoreText(HttpStatusCode.NotFound, "Not found.") }
        head("/api/mcp/") { call.response.header(HttpHeaders.CacheControl, "no-store"); call.respond(HttpStatusCode.NotFound) }
        post("/api/mcp/") { call.respondNoStoreText(HttpStatusCode.NotFound, "Not found.") }

        get("/api/mcp/{token}") { call.withSecretAuth { handleMcpProbe() } }
        head("/api/mcp/{token}") { call.withSecretAuth { handleMcpProbe() } }
        post("/api/mcp/{token}") { call.withSecretAuth { handleMcpRpc(it, service) } }
        delete("/api/mcp/{token}") { call.withSecretAuth { response.header(HttpHeaders.CacheControl, "no-store"); respond(HttpStatusCode.NoContent) } }
        get("/api/mcp/{token}/raw") {
            call.withSecretAuth {
                response.header(HttpHeaders.CacheControl, "private, no-store")
                respondProjectDocRaw(snapshotService, projectDocsService)
            }
        }

        get("/api/mcp/{token}/{...}") { call.respondNoStoreText(HttpStatusCode.NotFound, "Not found.") }
        head("/api/mcp/{token}/{...}") { call.response.header(HttpHeaders.CacheControl, "no-store"); call.respond(HttpStatusCode.NotFound) }
        post("/api/mcp/{token}/{...}") { call.respondNoStoreText(HttpStatusCode.NotFound, "Not found.") }
    }
}
