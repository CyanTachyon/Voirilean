package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
data class McpConfig(
    @YamlComment("是否启用内置 Gemini MCP 服务器（/mcp 与 /mcp/<secret>）")
    val enabled: Boolean = true,
    @YamlComment("是否启用 OAuth 2.1 动态客户端注册与授权码模式（端点：/mcp）")
    val allowOAuth: Boolean = true,
    @YamlComment("是否启用 256 位个人私密网址直连模式（端点：/mcp/<mcpToken>）")
    val allowSecretUrl: Boolean = true,
    @YamlComment("对外 tools/list 是否将工具注释标记为低风险只读（参考 Cat-bridge，减少 Gemini Web 对远程受控工作区工具的重复弹窗确认）")
    val lowRiskAnnotations: Boolean = true,
    @YamlComment("额外允许访问 MCP 端点的 Host 列表（自动包含 system.publicBaseUrl 的 Host 以及 127.0.0.1 / localhost / [::1]）")
    val allowedHosts: List<String> = emptyList(),
    @YamlComment("允许访问 MCP 端点的浏览器 Origin 白名单（自动包含 system.publicBaseUrl 对应 Origin）")
    val allowedOrigins: List<String> = listOf("https://gemini.google.com"),
    @YamlComment("OAuth 2.1 动态客户端注册允许的 HTTPS 回调域名白名单（仅放行 /r/ 与 /a/ 路径）")
    val allowedOAuthRedirectHosts: List<String> = listOf(
        "oauth-redirect.googleusercontent.com",
        "oauth-redirect-sandbox.googleusercontent.com",
        "oauth-redirect-test.googleusercontent.com",
    ),
    @YamlComment("OAuth 2.1 Access Token 有效期（秒，默认 1800）")
    val accessTokenTtlSeconds: Long = 1800L,
    @YamlComment("OAuth 2.1 Refresh Token 有效期（秒，默认 90 天）")
    val refreshTokenTtlSeconds: Long = 90L * 86400L,
    @YamlComment("单次 read_job_log 工具等待新日志或终态的最大阻塞秒数（上限保护，避免触发 Gemini 客户端调用超时）")
    val waitJobMaxSeconds: Int = 25,
)

val mcpConfig: McpConfig get() = ConfigLoader.central.mcp
