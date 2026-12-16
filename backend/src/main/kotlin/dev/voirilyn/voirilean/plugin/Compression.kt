@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.compression

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.compression.*

private val JAVA_ARCHIVE_CONTENT_TYPE = ContentType("application", "java-archive")

fun Application.installCompression() = install(Compression) {
    gzip {
        priority = 1.0
        minimumSize(1024)
        excludeContentType(ContentType.Application.Zip)
        excludeContentType(ContentType.Application.OctetStream)
        excludeContentType(JAVA_ARCHIVE_CONTENT_TYPE)
    }
    deflate {
        priority = 0.9
        minimumSize(1024)
        excludeContentType(ContentType.Application.Zip)
        excludeContentType(ContentType.Application.OctetStream)
        excludeContentType(JAVA_ARCHIVE_CONTENT_TYPE)
    }
}
