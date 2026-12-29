package dev.voirilyn.voirilean.agent

import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.config.McpServerConfig
import dev.voirilyn.voirilean.config.WebSearchConfig
import dev.voirilyn.voirilean.config.agentCentralConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.contentNegotiationJson
import dev.voirilyn.voirilean.utils.ArchiveDownloader
import dev.voirilyn.voirilean.utils.ArchiveKind
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.workDir
import dev.voirilyn.voirilean.worker.ProcessRunner
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

@Serializable
data class SidecarProfilePayload(
    val profileId: String? = null,
    val provider: String,
    val authType: LlmAuthType = LlmAuthType.API_KEY,
    val baseUrl: String? = null,
    val userAgent: String? = null,
    val model: String,
    val credential: String,
    val reasoningEffort: String? = null,
)

@Serializable
data class SidecarStartRunRequest(
    val runId: String,
    val attemptId: String? = null,
    val profile: SidecarProfilePayload,
    val systemPrompt: String,
    val userPrompt: String,
    val maxSteps: Int,
    val maxTotalTokens: Long,
    val initialStepCount: Int = 0,
    val initialPromptTokens: Long = 0L,
    val initialCompletionTokens: Long = 0L,
    val initialCachedTokens: Long = 0L,
    val initialCacheWriteTokens: Long = 0L,
    val webSearch: WebSearchConfig? = null,
    val mcpServers: List<McpServerConfig> = emptyList(),
    val allowPrivateBaseUrl: Boolean = false,
)

@Serializable
data class McpDiscoveredToolView(val name: String, val description: String = "")

@Serializable
data class TestMcpServerResponse(
    val ok: Boolean,
    val latencyMs: Long = 0L,
    val tools: List<McpDiscoveredToolView> = emptyList(),
    val error: String? = null,
)

@Serializable
private data class SidecarTestMcpRequest(val server: McpServerConfig, val allowPrivateBaseUrl: Boolean)

/**
 * Supervises and communicates with the local Bun `agent-sidecar` process over 127.0.0.1.
 * Extracts `/agent-sidecar/server.js` from `voirilean.jar` and auto-detects or downloads portable `bun`.
 */
class AgentSidecarClient {
    companion object {
        fun buildProxyEnv(proxyUrl: String, noProxy: List<String>): Map<String, String> {
            val proxy = proxyUrl.trim()
            if (proxy.isEmpty()) return emptyMap()
            val bypass = (listOf("127.0.0.1", "localhost", "::1") + noProxy)
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")
            return mapOf(
                "HTTP_PROXY" to proxy, "HTTPS_PROXY" to proxy,
                "http_proxy" to proxy, "https_proxy" to proxy,
                "NO_PROXY" to bypass, "no_proxy" to bypass,
            )
        }
    }

    private val logger = VoirileanLogger.getLogger<AgentSidecarClient>()
    private val startMutex = Mutex()
    private val client = HttpClient(CIO) {
        install(HttpTimeout) { connectTimeoutMillis = 10_000; requestTimeoutMillis = 90_000; socketTimeoutMillis = 90_000 }
    }

    val sharedSecret: String = ByteArray(32).also { SecureRandom().nextBytes(it) }.let {
        Base64.getUrlEncoder().withoutPadding().encodeToString(it)
    }

    @Volatile private var process: Process? = null
    @Volatile private var resolvedUrl: String? = null

    private fun extractEmbeddedSidecar(): File {
        val bytes = javaClass.getResourceAsStream("/agent-sidecar/server.js")?.use { it.readBytes() }
            ?: error("JAR 内未包含内置 agent-sidecar/server.js，请使用 ./gradlew buildFatJar 重新构建或配置外部 agent.sidecarUrl")
        val target = File(dataDir, "agent-sidecar/server.js").apply { parentFile?.mkdirs() }
        val sha = FileUtils.sha256Hex(bytes)
        if (!target.isFile || runCatching { FileUtils.sha256File(target) }.getOrNull() != sha) {
            FileUtils.atomicWriteBytes(target, bytes)
            logger.info("Extracted embedded agent-sidecar/server.js (${bytes.size / 1024} KiB, sha256=${sha.take(12)})")
        }
        return target
    }

    private fun isValidBun(cmd: String): Boolean =
        runCatching { ProcessRunner.runQuick(listOf(cmd, "--version"), 5).exitCode == 0 }.getOrDefault(false)

    private suspend fun resolveOrDownloadBun(): String {
        val os = System.getProperty("os.name").lowercase()
        val isArm = System.getProperty("os.arch").lowercase().let { "aarch64" in it || "arm64" in it }
        val (platform, exeName) = when {
            "win" in os -> "windows-x64" to "bun.exe"
            "mac" in os || "darwin" in os -> (if (isArm) "darwin-aarch64" else "darwin-x64") to "bun"
            else -> (if (isArm) "linux-aarch64" else "linux-x64") to "bun"
        }
        val cachedBin = File(dataDir, "agent-sidecar/bin/$exeName")
        val homeBin = File(System.getProperty("user.home", ""), ".bun/bin/$exeName")
        listOfNotNull(exeName, homeBin.takeIf { it.isFile }?.absolutePath, cachedBin.takeIf { it.isFile }?.absolutePath)
            .firstOrNull(::isValidBun)?.let { return it }

        val dlDir = File(dataDir, "agent-sidecar").apply { mkdirs() }
        logger.info("Local bun not found; downloading portable bun ($platform) into ${cachedBin.parentFile.absolutePath}…")
        val (zipFile, _) = ArchiveDownloader.downloadFirstValid(
            urls = agentCentralConfig.bunDownloadUrls.map { it.replace("{platform}", platform) },
            destFileForUrl = { File(dlDir, "bun-$platform.zip.tmp") },
            timeoutSeconds = 300L, userAgent = "Voirilean-Central/1.0", minBytes = 1024 * 1024L,
            validateArchive = { f, _ -> ArchiveDownloader.detectArchiveKind(f) == ArchiveKind.ZIP },
            errorPrefix = "自动下载便携版 bun ($platform) 失败（也可在宿主机手动安装 bun）",
        )
        try {
            val tmpBin = File(cachedBin.parentFile.apply { mkdirs() }, "$exeName.tmp")
            ZipFile(zipFile).use { zf ->
                val entry = zf.entries().asSequence().firstOrNull { !it.isDirectory && (it.name == exeName || it.name.endsWith("/$exeName")) }
                    ?: error("下载的 bun 压缩包内未找到可执行文件 $exeName")
                zf.getInputStream(entry).use { ins -> tmpBin.outputStream().use { ins.copyTo(it) } }
            }
            runCatching { tmpBin.setExecutable(true, false) }
            FileUtils.moveAtomically(tmpBin, cachedBin)
            if (!isValidBun(cachedBin.absolutePath)) error("下载的 bun 无法正常执行 (${cachedBin.absolutePath})")
            logger.info("Portable bun ready at ${cachedBin.absolutePath}")
            return cachedBin.absolutePath
        } finally {
            zipFile.delete()
        }
    }

    suspend fun ensureRunning(): String = startMutex.withLock {
        val cfg = agentCentralConfig
        cfg.sidecarUrl.trim().trimEnd('/').takeIf { it.isNotEmpty() }?.let { resolvedUrl = it; return@withLock it }
        if (process?.isAlive == true && resolvedUrl != null) return@withLock resolvedUrl!!

        val port = if (cfg.sidecarBindPort > 0) cfg.sidecarBindPort else ServerSocket(0).use { it.localPort }
        val baseUrl = "http://127.0.0.1:$port"
        val dep = ConfigLoader.central.ktor.deployment
        val proc = ProcessBuilder(resolveOrDownloadBun(), extractEmbeddedSidecar().absolutePath).apply {
            directory(workDir)
            redirectErrorStream(true)
            environment().putAll(mapOf(
                "SIDECAR_HOST" to "127.0.0.1", "SIDECAR_PORT" to port.toString(),
                "SIDECAR_SHARED_SECRET" to sharedSecret,
                "CENTRAL_CALLBACK_URL" to "http://127.0.0.1:${dep.port}${dep.rootPath.trimEnd('/')}",
            ) + buildProxyEnv(cfg.proxyUrl, cfg.noProxy))
        }.start()
        process = proc; resolvedUrl = baseUrl

        val logSecrets = listOfNotNull(sharedSecret, cfg.proxyUrl.trim().takeIf { it.isNotEmpty() })
        Thread({
            runCatching {
                proc.inputStream.bufferedReader().forEachLine {
                    logger.info("[agent-sidecar] ${AgentCrypto.redactSecrets(it, logSecrets)}")
                }
            }
        }, "agent-sidecar-log").apply { isDaemon = true; start() }

        val deadline = System.currentTimeMillis() + 15_000L
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) { process = null; error("agent-sidecar exited prematurely with code ${proc.exitValue()}") }
            if (runCatching { req(HttpMethod.Get, "$baseUrl/health").status.isSuccess() }.getOrDefault(false)) {
                logger.info("agent-sidecar ready at $baseUrl (pid=${proc.pid()})")
                return@withLock baseUrl
            }
            delay(250L)
        }
        stop()
        error("agent-sidecar did not become healthy within 15s at $baseUrl")
    }

    private suspend fun req(method: HttpMethod, fullUrl: String, jsonBody: String? = null): HttpResponse =
        client.request(fullUrl) {
            this.method = method
            header("Authorization", "Bearer $sharedSecret")
            if (jsonBody != null) { contentType(ContentType.Application.Json); setBody(jsonBody) }
        }

    private suspend fun call(method: HttpMethod, path: String, jsonBody: String? = null): HttpResponse =
        req(method, "${ensureRunning()}$path", jsonBody)

    private suspend inline fun <reified T> callDecoded(method: HttpMethod, path: String, jsonBody: String? = null): T {
        val resp = call(method, path, jsonBody)
        val text = resp.bodyAsText()
        if (!resp.status.isSuccess()) error("Sidecar $path failed (HTTP ${resp.status.value}): ${text.take(300)}")
        return contentNegotiationJson.decodeFromString(text)
    }

    suspend fun listProviders(): List<CatalogProviderView> = callDecoded(HttpMethod.Get, "/providers")

    suspend fun startOAuth(provider: String): OAuthFlowStatusView =
        callDecoded(HttpMethod.Post, "/oauth/start", contentNegotiationJson.encodeToString(mapOf("provider" to provider)))

    suspend fun getOAuthFlow(flowId: String): Pair<OAuthFlowStatusView, String?>? {
        val resp = call(HttpMethod.Get, "/oauth/flows/$flowId")
        if (resp.status == HttpStatusCode.NotFound) return null
        val text = resp.bodyAsText()
        if (!resp.status.isSuccess()) error("OAuth poll failed (HTTP ${resp.status.value})")
        val obj = contentNegotiationJson.parseToJsonElement(text).jsonObject
        return contentNegotiationJson.decodeFromJsonElement<OAuthFlowStatusView>(obj) to obj["credentialJson"]?.jsonPrimitive?.contentOrNull
    }

    suspend fun submitOAuthInput(flowId: String, value: String): Boolean =
        call(HttpMethod.Post, "/oauth/flows/$flowId/input", contentNegotiationJson.encodeToString(SubmitOAuthInputRequest(value))).status.isSuccess()

    suspend fun cancelOAuthFlow(flowId: String) {
        resolvedUrl?.let { runCatching { req(HttpMethod.Post, "$it/oauth/flows/$flowId/cancel") } }
    }

    suspend fun testProfile(payload: SidecarProfilePayload): TestLlmProfileResponse {
        val resp = call(HttpMethod.Post, "/test-profile", contentNegotiationJson.encodeToString(payload))
        val text = resp.bodyAsText()
        return runCatching { contentNegotiationJson.decodeFromString<TestLlmProfileResponse>(text) }
            .getOrElse { TestLlmProfileResponse(ok = false, error = "Sidecar HTTP ${resp.status.value}: ${text.take(400)}") }
    }

    suspend fun testMcpServer(server: McpServerConfig, allowPrivateBaseUrl: Boolean): TestMcpServerResponse {
        val resp = call(HttpMethod.Post, "/test-mcp", contentNegotiationJson.encodeToString(SidecarTestMcpRequest(server, allowPrivateBaseUrl)))
        val text = resp.bodyAsText()
        return runCatching { contentNegotiationJson.decodeFromString<TestMcpServerResponse>(text) }
            .getOrElse { TestMcpServerResponse(ok = false, error = "Sidecar HTTP ${resp.status.value}: ${text.take(400)}") }
    }

    suspend fun startRun(payload: SidecarStartRunRequest) {
        val resp = call(HttpMethod.Post, "/runs/start", contentNegotiationJson.encodeToString(payload))
        if (!resp.status.isSuccess()) error("Sidecar startRun failed (HTTP ${resp.status.value}): ${resp.bodyAsText().take(400)}")
    }

    suspend fun stopRun(runId: String) {
        resolvedUrl?.let { runCatching { req(HttpMethod.Post, "$it/runs/$runId/stop") } }
    }

    suspend fun steerRun(runId: String, message: String): Boolean =
        resolvedUrl?.let { req(HttpMethod.Post, "$it/runs/$runId/steer", contentNegotiationJson.encodeToString(SteerAgentRunRequest(message))).status.isSuccess() } ?: false

    /** Stops the managed local sidecar when no runs are active so updated proxy env takes effect immediately on next call. */
    suspend fun restartIfIdle(): Boolean = startMutex.withLock {
        val url = resolvedUrl ?: return@withLock false
        if (process?.isAlive != true) return@withLock false
        val active = runCatching {
            contentNegotiationJson.parseToJsonElement(req(HttpMethod.Get, "$url/health").bodyAsText())
                .jsonObject["activeRuns"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        }.getOrNull() ?: return@withLock false
        if (active > 0) return@withLock false
        stop()
        logger.info("Stopped idle agent-sidecar to apply updated proxy configuration on next request")
        true
    }

    fun stop() {
        val p = process; process = null; resolvedUrl = null
        if (p != null) {
            runCatching { p.descendants().forEach { it.destroyForcibly() } }
            runCatching { p.destroy(); if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly() }
        }
    }

    fun close() { stop(); runCatching { client.close() } }
}
