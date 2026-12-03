package dev.voirilyn.voirilean.utils

import dev.voirilyn.voirilean.plugin.contentNegotiation.contentNegotiationJson
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.websocket.*
import io.ktor.serialization.kotlinx.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.Dispatchers
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import kotlin.time.Duration.Companion.seconds

fun createWorkerHttpClient(): HttpClient = HttpClient(CIO) {
    engine {
        dispatcher = Dispatchers.IO
        requestTimeout = 30_000
    }
    install(ContentNegotiation) {
        json(contentNegotiationJson)
    }
    install(WebSockets) {
        pingInterval = 15.seconds
        maxFrameSize = Long.MAX_VALUE
        contentConverter = KotlinxWebsocketSerializationConverter(wsJson)
    }
}
