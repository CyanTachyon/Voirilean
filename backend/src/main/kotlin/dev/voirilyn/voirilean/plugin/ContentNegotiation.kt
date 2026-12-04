@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.contentNegotiation

import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.debug
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.ClassDiscriminatorMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass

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
    serializersModule = SerializersModule {
        polymorphic(WorkerFrame::class) {
            subclass(WorkerFrame.WorkerHello::class)
            subclass(WorkerFrame.CentralWelcome::class)
            subclass(WorkerFrame.CentralConfigUpdate::class)
            subclass(WorkerFrame.WorkerHeartbeat::class)
            subclass(WorkerFrame.CentralPrepareRuntime::class)
            subclass(WorkerFrame.WorkerRuntimeProgress::class)
            subclass(WorkerFrame.WorkerRuntimeReady::class)
            subclass(WorkerFrame.WorkerRuntimeFailed::class)
            subclass(WorkerFrame.CentralJobAssign::class)
            subclass(WorkerFrame.WorkerJobAccepted::class)
            subclass(WorkerFrame.WorkerJobRejected::class)
            subclass(WorkerFrame.CentralBlobsComplete::class)
            subclass(WorkerFrame.WorkerJobProgress::class)
            subclass(WorkerFrame.WorkerJobResult::class)
            subclass(WorkerFrame.CentralJobCancel::class)
            subclass(WorkerFrame.WorkerCancelAck::class)
        }
    }
}

fun Application.installContentNegotiation() = install(ContentNegotiation) {
    json(contentNegotiationJson)
}
