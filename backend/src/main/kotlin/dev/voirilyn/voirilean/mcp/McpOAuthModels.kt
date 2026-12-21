package dev.voirilyn.voirilean.mcp

import io.ktor.http.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

class McpOAuthException(
    val status: HttpStatusCode,
    val error: String,
    val errorDescription: String,
) : RuntimeException("$error: $errorDescription")

@Serializable
data class OAuthProtectedResourceMetadata(
    val resource: String,
    @SerialName("authorization_servers") val authorizationServers: List<String>,
    @SerialName("scopes_supported") val scopesSupported: List<String> = listOf(McpOAuthService.SCOPE),
    @SerialName("bearer_methods_supported") val bearerMethodsSupported: List<String> = listOf("header"),
)

@Serializable
data class OAuthAuthorizationServerMetadata(
    val issuer: String,
    @SerialName("authorization_endpoint") val authorizationEndpoint: String,
    @SerialName("token_endpoint") val tokenEndpoint: String,
    @SerialName("registration_endpoint") val registrationEndpoint: String,
    @SerialName("revocation_endpoint") val revocationEndpoint: String,
    @SerialName("response_types_supported") val responseTypesSupported: List<String> = listOf("code"),
    @SerialName("grant_types_supported") val grantTypesSupported: List<String> = listOf("authorization_code", "refresh_token"),
    @SerialName("token_endpoint_auth_methods_supported") val tokenEndpointAuthMethodsSupported: List<String> = listOf(
        "none",
        "client_secret_post",
        "client_secret_basic",
    ),
    @SerialName("code_challenge_methods_supported") val codeChallengeMethodsSupported: List<String> = listOf("S256"),
    @SerialName("scopes_supported") val scopesSupported: List<String> = listOf(McpOAuthService.SCOPE),
)

@Serializable
data class OAuthClientRegistrationRequest(
    @SerialName("client_name") val clientName: String? = null,
    @SerialName("redirect_uris") val redirectUris: List<String> = emptyList(),
    @SerialName("grant_types") val grantTypes: List<String>? = null,
    @SerialName("response_types") val responseTypes: List<String>? = null,
    @SerialName("token_endpoint_auth_method") val tokenEndpointAuthMethod: String? = null,
    val scope: String? = null,
)

@Serializable
data class OAuthClientRegistrationResponse(
    @SerialName("client_id") val clientId: String,
    @SerialName("client_secret") val clientSecret: String? = null,
    @SerialName("client_id_issued_at") val clientIdIssuedAt: Long,
    @SerialName("client_secret_expires_at") val clientSecretExpiresAt: Long? = null,
    @SerialName("client_name") val clientName: String? = null,
    @SerialName("redirect_uris") val redirectUris: List<String>,
    @SerialName("grant_types") val grantTypes: List<String>,
    @SerialName("response_types") val responseTypes: List<String>,
    @SerialName("token_endpoint_auth_method") val tokenEndpointAuthMethod: String,
    val scope: String = McpOAuthService.SCOPE,
)

@Serializable
data class OAuthTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String = "Bearer",
    @SerialName("expires_in") val expiresIn: Long,
    @SerialName("refresh_token") val refreshToken: String,
    val scope: String = McpOAuthService.SCOPE,
)

@Serializable
data class OAuthErrorResponse(
    val error: String,
    @SerialName("error_description") val errorDescription: String,
)

@Serializable
internal data class StoredOAuthClient(
    val clientId: String,
    val clientName: String? = null,
    val clientSecretHash: String? = null,
    val tokenEndpointAuthMethod: String = "none",
    val redirectUris: List<String>,
    val issuedAtEpochSec: Long,
)

@Serializable
internal data class StoredPendingAuth(
    val clientId: String,
    val clientName: String? = null,
    val redirectUri: String,
    val state: String? = null,
    val codeChallenge: String,
    val resource: String? = null,
    val scope: String = McpOAuthService.SCOPE,
)

@Serializable
internal data class StoredAuthCode(
    val clientId: String,
    val userId: Int,
    val redirectUri: String,
    val codeChallenge: String,
    val resource: String? = null,
    val scope: String = McpOAuthService.SCOPE,
)

@Serializable
internal data class StoredTokenPayload(
    val clientId: String,
    val userId: Int,
    val subject: String,
    val resource: String,
    val scope: String = McpOAuthService.SCOPE,
    val issuedAtMs: Long,
)

sealed interface AuthorizePostOutcome {
    data class Redirect(val location: String) : AuthorizePostOutcome
    data class RenderPage(val html: String, val status: HttpStatusCode = HttpStatusCode.OK) : AuthorizePostOutcome
}

internal object McpOAuthHtml {
    private fun escapeHtml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    fun renderAuthorizePage(ticket: String, pending: StoredPendingAuth, resourceUrl: String, errorMessage: String?): String {
        val clientLabel = escapeHtml(pending.clientName ?: pending.clientId)
        val resourceLabel = escapeHtml(pending.resource ?: resourceUrl)
        val errHtml = errorMessage?.let { "<div class=\"err\">${escapeHtml(it)}</div>" } ?: ""
        return """<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Voirilean — 授权接入 MCP</title>
<style>
body{margin:0;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;background:#0f1115;color:#f1f5f9;display:flex;align-items:center;justify-content:center;min-height:100vh;padding:20px;box-sizing:border-box}
.card{width:100%;max-width:420px;background:#171a21;border:1px solid #2b3140;padding:28px;box-sizing:border-box}
h1{margin:0 0 8px;font-size:20px;font-weight:600}p{margin:0 0 16px;color:#94a3b8;font-size:13px;line-height:1.6}
.meta{background:#101318;border:1px solid #252b38;padding:12px;margin-bottom:18px;font-size:12px;color:#cbd5e1;word-break:break-all}.meta div{margin:4px 0}
.err{background:rgba(239,68,68,.12);border:1px solid #ef4444;color:#fca5a5;padding:10px 12px;margin-bottom:16px;font-size:13px}
label{display:block;font-size:12px;color:#cbd5e1;margin-bottom:6px}
input{width:100%;box-sizing:border-box;padding:10px 12px;margin-bottom:14px;background:#0f1115;border:1px solid #334155;color:#f8fafc;font-size:14px}
.actions{display:flex;gap:10px;margin-top:8px}
button{flex:1;padding:10px 14px;font-size:14px;font-weight:500;cursor:pointer;border:1px solid #334155;background:#1e2430;color:#e2e8f0}
button.primary{background:#22c55e;border-color:#22c55e;color:#052e16;font-weight:600}
</style></head><body><div class="card">
<h1>授权接入 Voirilean MCP</h1>
<p>外部客户端请求以您的 Voirilean 账号权限接入 MCP 服务，用于查看项目文档、领取任务卡、读写会话工作区并提交远程 Lean 诊断与验收。</p>
<div class="meta"><div><strong>客户端：</strong>$clientLabel</div><div><strong>资源端点：</strong>$resourceLabel</div><div><strong>权限范围：</strong>mcp</div></div>
$errHtml
<form method="post" action="/oauth/authorize">
<input type="hidden" name="ticket" value="${escapeHtml(ticket)}">
<label for="username">Voirilean 用户名</label><input id="username" name="username" type="text" autocomplete="username" required>
<label for="password">密码</label><input id="password" name="password" type="password" autocomplete="current-password" required>
<div class="actions"><button type="submit" name="action" value="deny" formnovalidate>拒绝</button><button type="submit" name="action" value="approve" class="primary">确认授权</button></div>
</form></div></body></html>"""
    }

    fun renderErrorPage(message: String): String = """<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><title>Voirilean — 授权失败</title>
<style>body{margin:0;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;background:#0f1115;color:#f1f5f9;display:flex;align-items:center;justify-content:center;min-height:100vh;padding:20px}.card{max-width:420px;background:#171a21;border:1px solid #2b3140;padding:28px}h1{margin:0 0 10px;font-size:18px}p{margin:0;color:#cbd5e1;font-size:14px;line-height:1.6}</style>
</head><body><div class="card"><h1>无法完成授权</h1><p>${escapeHtml(message)}</p></div></body></html>"""
}
