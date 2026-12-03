@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.autoHead

import io.ktor.server.application.*
import io.ktor.server.plugins.autohead.*

fun Application.installAutoHead() = install(AutoHeadResponse)
