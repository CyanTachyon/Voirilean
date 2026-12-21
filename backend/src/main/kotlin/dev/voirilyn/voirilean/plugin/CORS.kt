@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.cors

import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.debug
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.cors.routing.*
import java.net.URI

fun Application.installCORS() = install(CORS) {
    ConfigLoader.central.serverHost.forEach {
        allowHost(it, schemes = listOf("http", "https", "ws", "wss"))
    }
    ConfigLoader.central.mcp.allowedOrigins.forEach { rawOrigin ->
        runCatching { URI(rawOrigin.trim()) }.getOrNull()?.let { uri ->
            val host = uri.host ?: return@let
            val scheme = uri.scheme?.lowercase() ?: "https"
            val hostWithPort = if (uri.port > 0) "$host:${uri.port}" else host
            allowHost(hostWithPort, schemes = listOf(scheme))
        }
    }
    allowNonSimpleContentTypes = true
    HttpMethod.DefaultMethods.forEach { allowMethod(it) }
    allowCredentials = true
    allowHeaders { true }
    exposeHeader(HttpHeaders.ContentLength)
    exposeHeader(HttpHeaders.ContentDisposition)
    exposeHeader(HttpHeaders.WWWAuthenticate)
    exposeHeader("X-Estimated-Content-Length")

    if (debug) {
        anyHost()
    }
}
