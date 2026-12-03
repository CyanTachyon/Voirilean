@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.sse

import io.ktor.server.application.*
import io.ktor.server.sse.*

fun Application.installSSE() = install(SSE)
