@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.cors

import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.debug
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.cors.routing.*

fun Application.installCORS() = install(CORS) {
    ConfigLoader.central.serverHost.forEach {
        allowHost(it, schemes = listOf("http", "https", "ws", "wss"))
    }
    allowNonSimpleContentTypes = true
    HttpMethod.DefaultMethods.forEach { allowMethod(it) }
    allowCredentials = true
    allowHeaders { true }
    exposeHeader(HttpHeaders.ContentLength)
    exposeHeader(HttpHeaders.ContentDisposition)
    exposeHeader("X-Estimated-Content-Length")

    if (debug) {
        anyHost()
    }
}
