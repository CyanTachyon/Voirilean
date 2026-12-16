package dev.voirilyn.voirilean.utils

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.*
import kotlinx.coroutines.Dispatchers
import kotlin.time.Duration.Companion.seconds

fun createWorkerHttpClient(): HttpClient = HttpClient(CIO) {
    engine {
        dispatcher = Dispatchers.IO
        requestTimeout = 0
        endpoint {
            connectTimeout = 15_000
            socketTimeout = 120_000
            keepAliveTime = 30_000
        }
    }
    install(HttpTimeout) {
        connectTimeoutMillis = 15_000
        socketTimeoutMillis = 120_000
    }
    install(WebSockets) {
        pingInterval = 15.seconds
        maxFrameSize = 8L * 1024 * 1024
    }
}
