package dev.voirilyn.voirilean.mcp

import dev.voirilyn.voirilean.JwtAuth
import dev.voirilyn.voirilean.config.mcpConfig
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.AuthUser
import dev.voirilyn.voirilean.dataClass.UserId
import dev.voirilyn.voirilean.database.McpOAuthRecords
import dev.voirilyn.voirilean.database.ProjectAdmins
import dev.voirilyn.voirilean.database.SqlDatabase
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.utils.FileUtils
import io.ktor.http.*
import io.ktor.server.application.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.encodeToString
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

class McpOAuthService(
    private val users: Users,
    private val projectAdmins: ProjectAdmins,
    private val records: McpOAuthRecords,
) {
    private val random = SecureRandom()
    private val regLock = Any()
    private val authLock = Any()
    private val regTimestamps = ArrayDeque<Long>()
    private val authTimestamps = ArrayDeque<Long>()

    companion object {
        const val SCOPE = "mcp"
        private const val RATE_WINDOW_MS = 60_000L
        private const val MAX_REG_PER_WINDOW = 20
        private const val MAX_AUTH_PER_WINDOW = 20
        private const val MAX_CLIENTS = 256L
        private const val MAX_PENDING = 64L
        private val SECRET_TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{32,64}$")
        private val TICKET_REGEX = Regex("^[A-Za-z0-9_-]{32,128}$")
    }

    fun issuerUrl(): String = systemConfig.publicBaseUrl.trim().trimEnd('/')
    fun resourceUrl(): String = "${issuerUrl()}/mcp"
    fun secretUrlFor(mcpToken: String): String = "${issuerUrl()}/mcp/$mcpToken"
    fun protectedResourceMetadataUrl(): String = "${issuerUrl()}/.well-known/oauth-protected-resource/mcp"
    fun wwwAuthenticateHeader(): String = """Bearer resource_metadata="${protectedResourceMetadataUrl()}", scope="$SCOPE""""

    fun protectedResourceMetadata() = OAuthProtectedResourceMetadata(
        resource = resourceUrl(),
        authorizationServers = listOf(issuerUrl()),
    )

    fun authorizationServerMetadata(): OAuthAuthorizationServerMetadata {
        val issuer = issuerUrl()
        return OAuthAuthorizationServerMetadata(
            issuer = issuer,
            authorizationEndpoint = "$issuer/oauth/authorize",
            tokenEndpoint = "$issuer/oauth/token",
            registrationEndpoint = "$issuer/oauth/register",
            revocationEndpoint = "$issuer/oauth/revoke",
        )
    }

    fun validateTransportSecurity(call: ApplicationCall): HttpStatusCode? =
        McpTransportSecurity.validate(call, issuerUrl())

    suspend fun registerClient(req: OAuthClientRegistrationRequest): OAuthClientRegistrationResponse {
        if (!allowWindow(regLock, regTimestamps, MAX_REG_PER_WINDOW)) {
            throw McpOAuthException(HttpStatusCode.TooManyRequests, "invalid_client_metadata", "Too many client registrations; try again later.")
        }
        if (req.redirectUris.isEmpty() || !req.redirectUris.all(McpTransportSecurity::isAllowedRedirectUri)) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_redirect_uri", "OAuth redirect URI is not permitted.")
        }
        val authMethod = req.tokenEndpointAuthMethod?.trim()?.ifEmpty { null } ?: "client_secret_post"
        if (authMethod !in setOf("none", "client_secret_post", "client_secret_basic")) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_client_metadata", "Unsupported token_endpoint_auth_method.")
        }
        val scopes = parseScopes(req.scope)
        if (scopes.isNotEmpty() && scopes != setOf(SCOPE)) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_client_metadata", "Unsupported scope.")
        }
        val now = Clock.System.now()
        records.purgeExpired(now)
        if (records.countValidByKind(McpOAuthRecords.KIND_CLIENT, now) >= MAX_CLIENTS) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_client_metadata", "Client registration limit reached.")
        }

        val clientId = "vl_${randomToken(24)}"
        val plainSecret = if (authMethod == "none") null else randomToken(32)
        val issuedAtSec = now.epochSeconds
        val stored = StoredOAuthClient(
            clientId = clientId,
            clientName = req.clientName?.trim()?.take(128)?.ifEmpty { null },
            clientSecretHash = plainSecret?.let(FileUtils::sha256Hex),
            tokenEndpointAuthMethod = authMethod,
            redirectUris = req.redirectUris,
            issuedAtEpochSec = issuedAtSec,
        )
        records.put(
            kind = McpOAuthRecords.KIND_CLIENT,
            keyHash = FileUtils.sha256Hex(clientId),
            clientId = clientId,
            userId = null,
            subject = null,
            expiresAt = now + 3600.seconds,
            payloadJson = mcpJson.encodeToString(stored),
        )
        return OAuthClientRegistrationResponse(
            clientId = clientId,
            clientSecret = plainSecret,
            clientIdIssuedAt = issuedAtSec,
            clientSecretExpiresAt = plainSecret?.let { issuedAtSec + 365L * 86400L },
            clientName = stored.clientName,
            redirectUris = stored.redirectUris,
            grantTypes = listOf("authorization_code", "refresh_token"),
            responseTypes = listOf("code"),
            tokenEndpointAuthMethod = authMethod,
        )
    }

    suspend fun startAuthorize(
        responseType: String?, clientId: String?, redirectUri: String?, state: String?,
        scope: String?, codeChallenge: String?, codeChallengeMethod: String?, resource: String?,
    ): String {
        if (!allowWindow(authLock, authTimestamps, MAX_AUTH_PER_WINDOW)) {
            throw McpOAuthException(HttpStatusCode.ServiceUnavailable, "temporarily_unavailable", "Too many authorization requests.")
        }
        if (responseType?.trim() != "code") {
            throw McpOAuthException(HttpStatusCode.BadRequest, "unsupported_response_type", "Only response_type=code is supported.")
        }
        val cid = clientId?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_request", "Missing client_id.")
        val client = loadClient(cid)
            ?: throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_client", "Unknown or expired OAuth client.")
        val rUri = redirectUri?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_request", "Missing redirect_uri.")
        if (rUri !in client.redirectUris || !McpTransportSecurity.isAllowedRedirectUri(rUri)) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_request", "Invalid redirect_uri.")
        }
        val challenge = codeChallenge?.trim()?.takeIf { it.length in 32..128 }
            ?: throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_request", "Missing or invalid code_challenge.")
        if (codeChallengeMethod?.trim() != "S256") {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_request", "Only code_challenge_method=S256 is supported.")
        }
        val scopes = parseScopes(scope)
        if (scopes.isNotEmpty() && scopes != setOf(SCOPE)) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_scope", "Only scope '$SCOPE' is supported.")
        }
        val normResource = resource?.trim()?.takeIf { it.isNotEmpty() }
        if (normResource != null && normResource != resourceUrl()) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_request", "Invalid MCP resource.")
        }

        val now = Clock.System.now()
        records.purgeExpired(now)
        if (records.countValidByKind(McpOAuthRecords.KIND_PENDING, now) >= MAX_PENDING) {
            throw McpOAuthException(HttpStatusCode.ServiceUnavailable, "temporarily_unavailable", "Too many pending authorizations.")
        }
        val ticket = randomToken(32)
        val pending = StoredPendingAuth(cid, client.clientName, rUri, state?.take(512), challenge, normResource)
        records.put(McpOAuthRecords.KIND_PENDING, FileUtils.sha256Hex(ticket), cid, null, null, now + 600.seconds, mcpJson.encodeToString(pending))
        return McpOAuthHtml.renderAuthorizePage(ticket, pending, resourceUrl(), null)
    }
    suspend fun completeAuthorize(ticket: String?, action: String?, username: String?, password: String?): AuthorizePostOutcome {
        val cleanTicket = ticket?.trim() ?: ""
        if (!TICKET_REGEX.matches(cleanTicket)) {
            return AuthorizePostOutcome.RenderPage(McpOAuthHtml.renderErrorPage("授权请求无效或已过期，请返回 Gemini 重新发起连接。"), HttpStatusCode.BadRequest)
        }
        val ticketHash = FileUtils.sha256Hex(cleanTicket)
        val now = Clock.System.now()
        val pendingRow = records.getValid(McpOAuthRecords.KIND_PENDING, ticketHash, now)
            ?: return AuthorizePostOutcome.RenderPage(McpOAuthHtml.renderErrorPage("授权请求已过期或已被使用，请返回 Gemini 重新发起连接。"), HttpStatusCode.Gone)
        val pending = mcpJson.decodeFromString<StoredPendingAuth>(pendingRow.payloadJson)

        if (action?.trim()?.lowercase() == "deny") {
            records.consumeValid(McpOAuthRecords.KIND_PENDING, ticketHash, now)
            return AuthorizePostOutcome.Redirect(appendQuery(pending.redirectUri, listOfNotNull("error" to "access_denied", pending.state?.let { "state" to it })))
        }
        val uname = username?.trim() ?: ""
        val pwd = password ?: ""
        if (uname.isEmpty() || pwd.isEmpty()) {
            return AuthorizePostOutcome.RenderPage(McpOAuthHtml.renderAuthorizePage(cleanTicket, pending, resourceUrl(), "请输入 Voirilean 用户名和密码。"), HttpStatusCode.BadRequest)
        }
        val user = users.findByUsername(uname)
        if (user == null || user.disabled || !withContext(Dispatchers.Default) { JwtAuth.verifyPassword(pwd, user.passwordHash) }) {
            return AuthorizePostOutcome.RenderPage(McpOAuthHtml.renderAuthorizePage(cleanTicket, pending, resourceUrl(), "用户名或密码错误，或账号已被禁用。"), HttpStatusCode.Unauthorized)
        }
        val consumed = SqlDatabase.tx { records.consumeValid(McpOAuthRecords.KIND_PENDING, ticketHash, now) }
            ?: return AuthorizePostOutcome.RenderPage(McpOAuthHtml.renderErrorPage("授权请求已被使用或已过期。"), HttpStatusCode.Gone)
        val p = mcpJson.decodeFromString<StoredPendingAuth>(consumed.payloadJson)

        val plainCode = randomToken(32)
        val storedCode = StoredAuthCode(p.clientId, user.id.value, p.redirectUri, p.codeChallenge, p.resource, p.scope)
        records.put(McpOAuthRecords.KIND_CODE, FileUtils.sha256Hex(plainCode), p.clientId, user.id, null, now + 180.seconds, mcpJson.encodeToString(storedCode))
        return AuthorizePostOutcome.Redirect(appendQuery(p.redirectUri, listOfNotNull("code" to plainCode, p.state?.let { "state" to it })))
    }

    suspend fun exchangeToken(params: Parameters, authHeader: String?): OAuthTokenResponse {
        val (clientId, clientSecret) = extractClientCredentials(params, authHeader)
            ?: throw McpOAuthException(HttpStatusCode.Unauthorized, "invalid_client", "Missing client_id.")
        val client = loadClient(clientId)
            ?: throw McpOAuthException(HttpStatusCode.Unauthorized, "invalid_client", "Unknown or expired OAuth client.")
        verifyClientSecret(client, clientSecret)
        return when (val gt = params["grant_type"]?.trim()) {
            "authorization_code" -> exchangeAuthCode(client, params)
            "refresh_token" -> exchangeRefresh(client, params)
            else -> throw McpOAuthException(HttpStatusCode.BadRequest, "unsupported_grant_type", "Unsupported grant_type: $gt")
        }
    }

    private suspend fun exchangeAuthCode(client: StoredOAuthClient, params: Parameters): OAuthTokenResponse {
        val rawCode = params["code"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_request", "Missing code.")
        val verifier = params["code_verifier"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_request", "Missing code_verifier.")
        val redirectUri = params["redirect_uri"]?.trim()?.takeIf { it.isNotEmpty() }
        val reqResource = params["resource"]?.trim()?.takeIf { it.isNotEmpty() }
        val now = Clock.System.now()
        val row = SqlDatabase.tx { records.consumeValid(McpOAuthRecords.KIND_CODE, FileUtils.sha256Hex(rawCode), now) }
            ?: throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_grant", "Invalid or expired authorization code.")
        val code = mcpJson.decodeFromString<StoredAuthCode>(row.payloadJson)
        val expectedResource = resourceUrl()
        if (code.clientId != client.clientId || (redirectUri != null && redirectUri != code.redirectUri)) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_grant", "Authorization code mismatch.")
        }
        if ((code.resource != null && code.resource != expectedResource) || (reqResource != null && reqResource != expectedResource)) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_target", "Resource mismatch.")
        }
        if (!verifyPkceS256(verifier, code.codeChallenge)) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_grant", "PKCE verification failed.")
        }
        val user = users.findById(UserId(code.userId))
        if (user == null || user.disabled) throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_grant", "User account unavailable.")
        return issueTokens(client.clientId, user.id, existingRefreshToken = null)
    }

    private suspend fun exchangeRefresh(client: StoredOAuthClient, params: Parameters): OAuthTokenResponse {
        val rawRefresh = params["refresh_token"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_request", "Missing refresh_token.")
        val scopes = parseScopes(params["scope"])
        if (scopes.isNotEmpty() && scopes != setOf(SCOPE)) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_scope", "Invalid scope.")
        }
        val expectedResource = resourceUrl()
        val reqResource = params["resource"]?.trim()?.takeIf { it.isNotEmpty() }
        if (reqResource != null && reqResource != expectedResource) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_target", "Resource mismatch.")
        }
        val now = Clock.System.now()
        val row = records.getValid(McpOAuthRecords.KIND_REFRESH, FileUtils.sha256Hex(rawRefresh), now)
            ?: throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_grant", "Invalid or expired refresh_token.")
        val stored = mcpJson.decodeFromString<StoredTokenPayload>(row.payloadJson)
        if (stored.clientId != client.clientId || stored.resource != expectedResource) {
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_grant", "Refresh token mismatch.")
        }
        val user = users.findById(UserId(stored.userId))
        if (user == null || user.disabled) throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_grant", "User account unavailable.")
        if (stored.issuedAtMs < user.lastPasswordChange.toEpochMilliseconds()) {
            records.revokeByUser(user.id)
            throw McpOAuthException(HttpStatusCode.BadRequest, "invalid_grant", "Session invalidated by password change.")
        }
        // Google Persistent Linking requires returning the exact same refresh_token.
        return issueTokens(client.clientId, user.id, existingRefreshToken = rawRefresh)
    }

    private suspend fun issueTokens(clientId: String, userId: UserId, existingRefreshToken: String?): OAuthTokenResponse {
        val now = Clock.System.now()
        val accessTtl = mcpConfig.accessTokenTtlSeconds.coerceIn(60L, 86400L)
        val refreshTtl = mcpConfig.refreshTokenTtlSeconds.coerceIn(3600L, 365L * 86400L)
        val refreshPlain = existingRefreshToken ?: randomToken(36)
        val accessPlain = randomToken(36)
        val refreshHash = FileUtils.sha256Hex(refreshPlain)
        val accessHash = FileUtils.sha256Hex(accessPlain)
        val subject = "link-" + FileUtils.sha256Hex("${issuerUrl()}/$refreshHash").take(32)
        val payloadStr = mcpJson.encodeToString(
            StoredTokenPayload(clientId, userId.value, subject, resourceUrl(), SCOPE, now.toEpochMilliseconds())
        )
        SqlDatabase.tx {
            records.purgeExpired(now)
            records.extendClientExpiry(clientId, now + 365.days)
            records.put(McpOAuthRecords.KIND_REFRESH, refreshHash, clientId, userId, subject, now + refreshTtl.seconds, payloadStr)
            records.put(McpOAuthRecords.KIND_ACCESS, accessHash, clientId, userId, subject, now + accessTtl.seconds, payloadStr)
        }
        return OAuthTokenResponse(accessToken = accessPlain, expiresIn = accessTtl, refreshToken = refreshPlain)
    }

    suspend fun revokeToken(params: Parameters, authHeader: String?) {
        val rawToken = params["token"]?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val client = extractClientCredentials(params, authHeader)?.let { (cid, sec) ->
            loadClient(cid)?.also { verifyClientSecret(it, sec) }
        }
        val now = Clock.System.now()
        val hash = FileUtils.sha256Hex(rawToken)
        SqlDatabase.tx {
            val refreshRow = records.getValid(McpOAuthRecords.KIND_REFRESH, hash, now)
            if (refreshRow != null && (client == null || refreshRow.clientId == client.clientId)) {
                refreshRow.subject?.let { records.revokeBySubject(refreshRow.clientId, listOf(McpOAuthRecords.KIND_ACCESS, McpOAuthRecords.KIND_REFRESH), it) }
                records.revokeByKeys(refreshRow.clientId, listOf(McpOAuthRecords.KIND_REFRESH), listOf(hash))
                return@tx
            }
            val accessRow = records.getValid(McpOAuthRecords.KIND_ACCESS, hash, now)
            if (accessRow != null && (client == null || accessRow.clientId == client.clientId)) {
                records.revokeByKeys(accessRow.clientId, listOf(McpOAuthRecords.KIND_ACCESS), listOf(hash))
            }
        }
    }

    suspend fun revokeAllForUser(userId: UserId): Int = records.revokeByUser(userId)

    suspend fun authenticateBearer(rawAuthHeader: String?): AuthUser? {
        val trimmed = rawAuthHeader?.trim() ?: return null
        if (!trimmed.startsWith("Bearer ", ignoreCase = true)) return null
        val token = trimmed.substring(7).trim().ifEmpty { return null }
        val row = records.getValid(McpOAuthRecords.KIND_ACCESS, FileUtils.sha256Hex(token)) ?: return null
        val payload = runCatching { mcpJson.decodeFromString<StoredTokenPayload>(row.payloadJson) }.getOrNull() ?: return null
        if (payload.resource != resourceUrl()) return null
        val user = users.findById(UserId(payload.userId)) ?: return null
        if (user.disabled || payload.issuedAtMs < user.lastPasswordChange.toEpochMilliseconds()) return null
        return user.toAuthUser(projectAdmins.listProjectIdsByUser(user.id))
    }

    suspend fun authenticateSecretToken(rawSecret: String): AuthUser? {
        val candidate = rawSecret.trim()
        if (!SECRET_TOKEN_REGEX.matches(candidate)) return null
        val user = users.findByMcpToken(candidate) ?: return null
        val stored = user.mcpToken ?: return null
        if (user.disabled || !MessageDigest.isEqual(stored.toByteArray(Charsets.UTF_8), candidate.toByteArray(Charsets.UTF_8))) return null
        return user.toAuthUser(projectAdmins.listProjectIdsByUser(user.id))
    }

    private suspend fun loadClient(clientId: String): StoredOAuthClient? =
        records.getValid(McpOAuthRecords.KIND_CLIENT, FileUtils.sha256Hex(clientId))
            ?.let { runCatching { mcpJson.decodeFromString<StoredOAuthClient>(it.payloadJson) }.getOrNull() }

    private fun verifyClientSecret(client: StoredOAuthClient, provided: String?) {
        val expected = client.clientSecretHash ?: return
        if (provided.isNullOrEmpty()) throw McpOAuthException(HttpStatusCode.Unauthorized, "invalid_client", "Missing client_secret.")
        if (!MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), FileUtils.sha256Hex(provided).toByteArray(Charsets.UTF_8))) {
            throw McpOAuthException(HttpStatusCode.Unauthorized, "invalid_client", "Invalid client_secret.")
        }
    }

    private fun extractClientCredentials(params: Parameters, authHeader: String?): Pair<String, String?>? {
        val trimmed = authHeader?.trim()
        if (!trimmed.isNullOrEmpty() && trimmed.startsWith("Basic ", ignoreCase = true)) {
            val decoded = runCatching { String(Base64.getDecoder().decode(trimmed.substring(6).trim()), Charsets.UTF_8) }.getOrNull()
            val sep = decoded?.indexOf(':') ?: -1
            if (decoded != null && sep > 0) return decoded.substring(0, sep) to decoded.substring(sep + 1)
        }
        val cid = params["client_id"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return cid to params["client_secret"]?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun verifyPkceS256(verifier: String, challenge: String): Boolean {
        if (verifier.length !in 43..128) return false
        val computed = Base64.getUrlEncoder().withoutPadding().encodeToString(FileUtils.sha256Bytes(verifier.toByteArray(Charsets.US_ASCII)))
        return MessageDigest.isEqual(computed.toByteArray(Charsets.US_ASCII), challenge.toByteArray(Charsets.US_ASCII))
    }

    private fun parseScopes(raw: String?): Set<String> =
        raw?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    private fun allowWindow(lock: Any, queue: ArrayDeque<Long>, limit: Int): Boolean = synchronized(lock) {
        val nowMs = System.currentTimeMillis()
        while (queue.isNotEmpty() && queue.first() <= nowMs - RATE_WINDOW_MS) queue.removeFirst()
        if (queue.size >= limit) return false
        queue.addLast(nowMs)
        true
    }

    private fun randomToken(bytesCount: Int): String =
        ByteArray(bytesCount).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    private fun appendQuery(base: String, params: List<Pair<String, String>>): String {
        if (params.isEmpty()) return base
        val sep = if ('?' in base) '&' else '?'
        return base + sep + params.joinToString("&") { (k, v) -> "${URLEncoder.encode(k, Charsets.UTF_8)}=${URLEncoder.encode(v, Charsets.UTF_8)}" }
    }
}
