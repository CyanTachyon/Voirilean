package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable
import java.net.URI

@Serializable
data class WorkerConfig(
    @YamlComment("中央服务器接入地址（支持 ws:// 或 wss://；亦可填写 http:// 或 https://，将自动转换为对应 WebSocket 地址并补全 /ws/worker）")
    val serverUrl: String = "ws://127.0.0.1:8080/ws/worker",
    @YamlComment("所属用户的 workUuid（在面板「参与协作」弹窗中查看）")
    val userUuid: String = "00000000-0000-0000-0000-000000000000",
    @YamlComment("本从属服务器节点名称（同一用户下唯一）")
    val nodeName: String = "worker-1",
    @YamlComment("断线重连初始退避（毫秒）")
    val reconnectInitialMs: Long = 1000,
    @YamlComment("断线重连最大退避（毫秒）")
    val reconnectMaxMs: Long = 30000,
)

object WorkerServerUrls {
    private const val DEFAULT_WS_PATH = "/ws/worker"

    /**
     * Converts a central `publicBaseUrl` (or worker `serverUrl`) into a normalized worker WebSocket URL:
     * `https://` / `wss://` -> `wss://`, `http://` / `ws://` -> `ws://`, preserving custom ports,
     * IPv6 literal hosts, and any reverse-proxy subpath prefix, while ensuring a `/ws/worker` suffix.
     */
    @JvmStatic
    fun publicBaseUrlToWorkerWsUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "Worker serverUrl cannot be blank" }
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid worker serverUrl '$rawUrl': ${e.message}", e)
        }
        val wsScheme = when (uri.scheme?.lowercase()) {
            "https", "wss" -> "wss"
            "http", "ws" -> "ws"
            else -> throw IllegalArgumentException("Unsupported worker serverUrl scheme '${uri.scheme}': $rawUrl")
        }
        val authority = uri.rawAuthority?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing host/authority in worker serverUrl: $rawUrl")
        require(!uri.host.isNullOrBlank()) { "Missing host in worker serverUrl: $rawUrl" }
        val normalizedPath = uri.rawPath.orEmpty().trimEnd('/')
        val wsPath = if (normalizedPath.endsWith(DEFAULT_WS_PATH)) {
            normalizedPath
        } else {
            "$normalizedPath$DEFAULT_WS_PATH"
        }
        return "$wsScheme://$authority$wsPath"
    }

    /**
     * Resolves `(wsUrl, httpBaseUrl)` from a worker's configured `serverUrl`.
     * `httpBaseUrl` maps `wss`->`https`, `ws`->`http` and strips trailing `/ws/worker` while
     * preserving any reverse-proxy subpath prefix.
     */
    @JvmStatic
    fun resolveEndpoints(rawUrl: String): Pair<String, String> {
        val wsUrl = publicBaseUrlToWorkerWsUrl(rawUrl)
        val uri = URI(wsUrl)
        val httpScheme = if (uri.scheme.equals("wss", ignoreCase = true)) "https" else "http"
        val basePath = uri.rawPath.orEmpty().trimEnd('/').removeSuffix(DEFAULT_WS_PATH).trimEnd('/')
        val httpBaseUrl = "$httpScheme://${uri.rawAuthority}$basePath"
        return wsUrl to httpBaseUrl
    }
}

val workerConfig: WorkerConfig get() = ConfigLoader.worker.worker
