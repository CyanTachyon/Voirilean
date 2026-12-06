@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.compression

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.compression.*

fun Application.installCompression() = install(Compression) {
    gzip {
        priority = 1.0
        minimumSize(1024)
        excludeContentType(ContentType.Application.Zip)
    }
    deflate {
        priority = 0.9
        minimumSize(1024)
        excludeContentType(ContentType.Application.Zip)
    }
}
