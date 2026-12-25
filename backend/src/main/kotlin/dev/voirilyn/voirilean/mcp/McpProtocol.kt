package dev.voirilyn.voirilean.mcp

import dev.voirilyn.voirilean.plugin.contentNegotiation.contentNegotiationJson
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@OptIn(ExperimentalSerializationApi::class)
val mcpJson = Json(contentNegotiationJson) {
    prettyPrint = false
    explicitNulls = false
}

object McpProtocol {
    val SUPPORTED_VERSIONS = listOf("2025-06-18", "2025-03-26", "2024-11-05")
    const val DEFAULT_VERSION = "2025-03-26"

    fun negotiateVersion(requested: String?): String =
        requested?.trim()?.takeIf { it in SUPPORTED_VERSIONS } ?: DEFAULT_VERSION
}

@Serializable data class JsonRpcRequest(val jsonrpc: String = "2.0", val id: JsonElement? = null, val method: String, val params: JsonObject? = null)
@Serializable data class JsonRpcError(val code: Int, val message: String, val data: JsonElement? = null)
@Serializable data class JsonRpcResponse(val jsonrpc: String = "2.0", val id: JsonElement? = null, val result: JsonElement? = null, val error: JsonRpcError? = null)

@Serializable data class McpServerInfo(val name: String, val version: String)
@Serializable data class McpToolsCapability(val listChanged: Boolean = false)
@Serializable data class McpResourcesCapability(val subscribe: Boolean = false, val listChanged: Boolean = false)
@Serializable data class McpCapabilities(val tools: McpToolsCapability = McpToolsCapability(), val resources: McpResourcesCapability = McpResourcesCapability())
@Serializable data class McpInitializeResult(val protocolVersion: String, val capabilities: McpCapabilities = McpCapabilities(), val serverInfo: McpServerInfo, val instructions: String)

@Serializable data class McpToolAnnotations(val readOnlyHint: Boolean, val destructiveHint: Boolean, val idempotentHint: Boolean, val openWorldHint: Boolean)
@Serializable data class McpToolDefinition(val name: String, val description: String, val inputSchema: JsonObject, val annotations: McpToolAnnotations)
@Serializable data class McpToolsListResult(val tools: List<McpToolDefinition>)
@Serializable data class McpContentBlock(val type: String = "text", val text: String)
@Serializable data class McpCallToolResult(val content: List<McpContentBlock>, val structuredContent: JsonElement? = null, val isError: Boolean = false)

@Serializable data class McpResourceDefinition(val uri: String, val name: String, val description: String, val mimeType: String)
@Serializable data class McpResourcesListResult(val resources: List<McpResourceDefinition>)
@Serializable data class McpResourceContents(val uri: String, val mimeType: String, val text: String)
@Serializable data class McpReadResourceResult(val contents: List<McpResourceContents>)
