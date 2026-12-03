@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.compression

import io.ktor.server.application.*
import io.ktor.server.plugins.compression.*

fun Application.installCompression() = install(Compression) {
    gzip {
        priority = 1.0
        minimumSize(1024)
    }
    deflate {
        priority = 0.9
        minimumSize(1024)
    }
}
