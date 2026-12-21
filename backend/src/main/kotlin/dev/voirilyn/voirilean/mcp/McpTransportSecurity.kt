package dev.voirilyn.voirilean.mcp

import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.config.mcpConfig
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import java.net.URI

internal object McpTransportSecurity {
    fun validate(call: ApplicationCall, issuerUrl: String): HttpStatusCode? {
        val rawHost = call.request.header(HttpHeaders.Host)?.trim()
        if (rawHost.isNullOrEmpty() || !isAllowedHost(rawHost, issuerUrl)) {
            return HttpStatusCode(421, "Misdirected Request")
        }
        val rawOrigin = call.request.header(HttpHeaders.Origin)?.trim()
        if (!rawOrigin.isNullOrEmpty() && !isAllowedOrigin(rawOrigin, issuerUrl)) {
            return HttpStatusCode.Forbidden
        }
        return null
    }

    fun isAllowedHost(rawHost: String, issuerUrl: String): Boolean {
        val normalized = rawHost.trim().lowercase()
        if (normalized.isEmpty()) return false
        val hostOnly = extractHostWithoutPort(normalized)
        val allowedExact = hashSetOf<String>()
        val allowedBare = hashSetOf("127.0.0.1", "localhost", "[::1]", "::1")

        parseUriOrNull(issuerUrl)?.let { uri ->
            val h = uri.host?.lowercase()
            if (!h.isNullOrEmpty()) {
                allowedBare.add(h)
                if (uri.port > 0) allowedExact.add("$h:${uri.port}") else allowedExact.add(h)
            }
        }
        for (entry in mcpConfig.allowedHosts) {
            val e = entry.trim().lowercase()
            if (e.isNotEmpty()) {
                allowedExact.add(e)
                allowedBare.add(extractHostWithoutPort(e))
            }
        }
        for (entry in ConfigLoader.central.serverHost) {
            val e = entry.trim().lowercase()
            if (e.isNotEmpty() && !e.contains('*')) {
                allowedExact.add(e)
                allowedBare.add(extractHostWithoutPort(e))
            }
        }
        return normalized in allowedExact || hostOnly in allowedBare
    }

    fun isAllowedOrigin(rawOrigin: String, issuerUrl: String): Boolean {
        val normalized = normalizeOrigin(rawOrigin) ?: return false
        val allowed = hashSetOf<String>()
        normalizeOrigin(issuerUrl)?.let { allowed.add(it) }
        for (entry in mcpConfig.allowedOrigins) {
            normalizeOrigin(entry)?.let { allowed.add(it) }
        }
        return normalized in allowed
    }

    fun isAllowedRedirectUri(rawUri: String): Boolean {
        val uri = parseUriOrNull(rawUri) ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.rawFragment != null) return false
        val host = uri.host?.lowercase() ?: return false
        val allowedHosts = mcpConfig.allowedOAuthRedirectHosts.map { it.trim().lowercase() }.toSet()
        if (host !in allowedHosts) return false
        val path = uri.rawPath ?: return false
        return path.startsWith("/r/") || path.startsWith("/a/")
    }

    private fun parseUriOrNull(raw: String): URI? = runCatching { URI(raw) }.getOrNull()

    private fun extractHostWithoutPort(hostHeader: String): String {
        if (hostHeader.startsWith("[")) {
            val endBracket = hostHeader.indexOf(']')
            return if (endBracket > 0) hostHeader.substring(0, endBracket + 1) else hostHeader
        }
        val colon = hostHeader.indexOf(':')
        return if (colon > 0) hostHeader.substring(0, colon) else hostHeader
    }

    private fun normalizeOrigin(raw: String): String? {
        val uri = parseUriOrNull(raw.trim().trimEnd('/')) ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val port = uri.port
        val defaultPort = if (scheme == "https") 443 else 80
        return if (port > 0 && port != defaultPort) "$scheme://$host:$port" else "$scheme://$host"
    }
}
