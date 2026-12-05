@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.statusPages

import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.rateLimit.RateLimit
import dev.voirilyn.voirilean.route.utils.CallFinish
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.respond
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import kotlin.time.Duration.Companion.seconds

private fun ApplicationCall.hasResponseBody() =
    this.response.headers[HttpHeaders.ContentType] != null ||
        (this.response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L) > 0L

fun Application.installStatusPages() = install(StatusPages) {
    val logger = VoirileanLogger.getLogger()

    exception<CallFinish> { call, finish ->
        logger.finest("CallFinish in ${call.request.path()}", finish)
        finish.block(call)
    }
    exception<BadRequestException> { call, err ->
        logger.config("BadRequest in ${call.request.path()}: ${err.message}")
        call.respond(HttpStatus.BadRequest.subStatus(err.message))
    }
    exception<IllegalArgumentException> { call, err ->
        call.respond(HttpStatus.BadRequest.subStatus(err.message))
    }
    exception<SecurityException> { call, err ->
        call.respond(HttpStatus.Forbidden.subStatus(err.message))
    }
    exception<Throwable> { call, throwable ->
        if (call.response.status() == null) {
            logger.warning("Unhandled exception at ${call.request.path()}", throwable)
            call.respond(HttpStatus.InternalServerError)
        } else {
            logger.config("Exception thrown after status already set at ${call.request.path()}", throwable)
        }
    }

    status(HttpStatusCode.NotFound) { _ -> if (!call.hasResponseBody()) call.respond(HttpStatus.NotFound) }
    status(HttpStatusCode.Forbidden) { _ -> if (!call.hasResponseBody()) call.respond(HttpStatus.Forbidden) }
    status(HttpStatusCode.Unauthorized) { _ -> if (!call.hasResponseBody()) call.respond(HttpStatus.Unauthorized) }
    status(HttpStatusCode.BadRequest) { _ -> if (!call.hasResponseBody()) call.respond(HttpStatus.BadRequest) }
    status(HttpStatusCode.UnsupportedMediaType) { _ -> if (!call.hasResponseBody()) call.respond(HttpStatus.UnsupportedMediaType) }

    status(HttpStatusCode.TooManyRequests) { _ ->
        val time = call.response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()?.seconds
        val typeName = call.response.headers["X-RateLimit-Type"]
        val type = RateLimit.list.find { it.rawRateLimitName == typeName }
        if (time == null) return@status call.respond(HttpStatus.TooManyRequests)
        if (type == null) return@status call.respond(HttpStatus.TooManyRequests.copy(message = "请求过于频繁, 请${time}后再试"))
        type.customResponse(call, time)
    }
}
