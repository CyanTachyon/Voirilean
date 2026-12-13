package dev.voirilyn.voirilean.utils

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.websocket.*
import kotlinx.coroutines.Dispatchers
import kotlin.time.Duration.Companion.seconds

fun createWorkerHttpClient(): HttpClient = HttpClient(CIO) {
    engine {
        dispatcher = Dispatchers.IO
        requestTimeout = 120_000
    }
    install(WebSockets) {
        pingInterval = 15.seconds
        maxFrameSize = 8L * 1024 * 1024
    }
}
