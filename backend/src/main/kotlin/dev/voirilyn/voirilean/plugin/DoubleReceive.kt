@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.doubleReceive

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.doublereceive.*
import io.ktor.server.request.*

fun Application.installDoubleReceive() = install(DoubleReceive) {
    cacheRawRequest = true
    excludeFromCache { call, _ -> !call.request.contentType().match(ContentType.Application.Json) }
}
