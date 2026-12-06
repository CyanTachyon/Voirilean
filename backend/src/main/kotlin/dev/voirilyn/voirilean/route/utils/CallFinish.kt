@file:Suppress("NOTHING_TO_INLINE")

package dev.voirilyn.voirilean.route.utils

import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.respond
import io.ktor.server.application.*

class CallFinish(message: String, val block: suspend ApplicationCall.() -> Unit) : RuntimeException(message) {
    companion object
}

inline fun finishCall(httpStatus: HttpStatus): Nothing =
    throw CallFinish(httpStatus.toString()) { respond(httpStatus) }

inline fun <reified T> finishCall(httpStatus: HttpStatus, body: T): Nothing =
    throw CallFinish(httpStatus.toString()) { respond<T>(httpStatus, body) }
