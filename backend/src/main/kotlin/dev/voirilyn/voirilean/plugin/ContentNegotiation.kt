@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.contentNegotiation

import dev.voirilyn.voirilean.debug
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.ClassDiscriminatorMode
import kotlinx.serialization.json.Json

@OptIn(ExperimentalSerializationApi::class)
val contentNegotiationJson = Json {
    encodeDefaults = true
    prettyPrint = debug
    ignoreUnknownKeys = true
    isLenient = true
    explicitNulls = true
    allowSpecialFloatingPointValues = true
    decodeEnumsCaseInsensitive = true
    allowTrailingComma = true
    classDiscriminatorMode = ClassDiscriminatorMode.NONE
    allowComments = true
}

val dataJson = Json(contentNegotiationJson) {
    prettyPrint = false
    encodeDefaults = false
}

val showJson = Json(contentNegotiationJson) {
    prettyPrint = true
}

@OptIn(ExperimentalSerializationApi::class)
val wsJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    isLenient = true
    explicitNulls = false
    classDiscriminator = "type"
    classDiscriminatorMode = ClassDiscriminatorMode.POLYMORPHIC
}

fun Application.installContentNegotiation() = install(ContentNegotiation) {
    json(contentNegotiationJson)
}
