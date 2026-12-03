@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.cors

import dev.voirilyn.voirilean.debug
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.cors.routing.*

fun Application.installCORS() = install(CORS) {
    val serverHost = this@installCORS.environment.config.propertyOrNull("serverHost")
    val servers = if (serverHost == null) emptyList()
    else runCatching { serverHost.getList() }.getOrElse { listOf(serverHost.getString()) }

    servers.forEach { allowHost(it, schemes = listOf("http", "https", "ws", "wss")) }
    allowNonSimpleContentTypes = true
    HttpMethod.DefaultMethods.forEach { allowMethod(it) }
    allowCredentials = true
    allowHeaders { true }

    if (debug) {
        anyHost()
    }
}
