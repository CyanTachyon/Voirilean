package dev.voirilyn.voirilean.mcp

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@OptIn(ExperimentalSerializationApi::class)
val mcpJson = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
    isLenient = true
    prettyPrint = false
}

object McpProtocol {
    val SUPPORTED_VERSIONS = listOf("2025-06-18", "2025-03-26", "2024-11-05")
    const val DEFAULT_VERSION = "2025-03-26"

    fun negotiateVersion(requested: String?): String {
        val trimmed = requested?.trim()
        if (trimmed != null && trimmed in SUPPORTED_VERSIONS) {
            return trimmed
        }
        return DEFAULT_VERSION
    }
}

@Serializable
data class JsonRpcRequest(
    val jsonrpc: String = "2.0",
    val id: JsonElement? = null,
    val method: String,
    val params: JsonObject? = null,
)

@Serializable
data class JsonRpcError(
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
)

@Serializable
data class JsonRpcResponse(
    val jsonrpc: String = "2.0",
    val id: JsonElement? = null,
    val result: JsonElement? = null,
    val error: JsonRpcError? = null,
)

@Serializable
data class McpServerInfo(
    val name: String,
    val version: String,
)

@Serializable
data class McpToolsCapability(
    val listChanged: Boolean = false,
)

@Serializable
data class McpCapabilities(
    val tools: McpToolsCapability = McpToolsCapability(),
)

@Serializable
data class McpInitializeResult(
    val protocolVersion: String,
    val capabilities: McpCapabilities = McpCapabilities(),
    val serverInfo: McpServerInfo,
    val instructions: String,
)

@Serializable
data class McpToolAnnotations(
    val readOnlyHint: Boolean,
    val destructiveHint: Boolean,
    val idempotentHint: Boolean,
    val openWorldHint: Boolean,
)

@Serializable
data class McpToolDefinition(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val annotations: McpToolAnnotations,
)

@Serializable
data class McpToolsListResult(
    val tools: List<McpToolDefinition>,
)

@Serializable
data class McpContentBlock(
    val type: String = "text",
    val text: String,
)

@Serializable
data class McpCallToolResult(
    val content: List<McpContentBlock>,
    val structuredContent: JsonElement? = null,
    val isError: Boolean = false,
)
