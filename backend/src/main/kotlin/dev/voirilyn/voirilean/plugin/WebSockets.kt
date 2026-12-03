@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.webSockets

import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import io.ktor.serialization.kotlinx.*
import io.ktor.server.application.*
import io.ktor.server.websocket.*
import kotlin.time.Duration.Companion.seconds

fun Application.installWebSockets() = install(WebSockets) {
    pingPeriod = 15.seconds
    timeout = 30.seconds
    maxFrameSize = Long.MAX_VALUE
    masking = false
    contentConverter = KotlinxWebsocketSerializationConverter(wsJson)
}
