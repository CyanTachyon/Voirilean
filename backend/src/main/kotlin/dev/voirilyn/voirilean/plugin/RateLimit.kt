@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.rateLimit

import dev.voirilyn.voirilean.plugin.authentication.AgentPrincipal
import dev.voirilyn.voirilean.route.utils.getLoginUser
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.respond
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.response.*
import java.util.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

sealed interface RateLimit {
    val rawRateLimitName: String
    val limit: Int
    val duration: Duration
    val rateLimitName: RateLimitName get() = RateLimitName(rawRateLimitName)
    suspend fun customResponse(call: ApplicationCall, duration: Duration)
    suspend fun getKey(call: ApplicationCall): Any

    companion object {
        val list = listOf<RateLimit>(AuthRegister, AuthLogin, EmailSend, WorkWrite)
    }

    data object AuthRegister : RateLimit {
        override val rawRateLimitName = "AuthRegister"
        override val limit = 10
        override val duration = 1.minutes
        override suspend fun customResponse(call: ApplicationCall, duration: Duration) {
            call.respond(HttpStatus.TooManyRequests.copy(message = "注册请求过于频繁，请${duration}后再试"))
        }
        override suspend fun getKey(call: ApplicationCall): Any =
            call.request.origin.remoteHost
    }

    data object AuthLogin : RateLimit {
        override val rawRateLimitName = "AuthLogin"
        override val limit = 20
        override val duration = 1.minutes
        override suspend fun customResponse(call: ApplicationCall, duration: Duration) {
            call.respond(HttpStatus.TooManyRequests.copy(message = "登录尝试过于频繁，请${duration}后再试"))
        }
        override suspend fun getKey(call: ApplicationCall): Any =
            call.request.origin.remoteHost
    }

    data object EmailSend : RateLimit {
        override val rawRateLimitName = "EmailSend"
        override val limit = 6
        override val duration = 1.minutes
        override suspend fun customResponse(call: ApplicationCall, duration: Duration) {
            call.respond(HttpStatus.TooManyRequests.copy(message = "验证码请求过于频繁，请${duration}后再试"))
        }
        override suspend fun getKey(call: ApplicationCall): Any =
            call.getLoginUser()?.id ?: call.request.origin.remoteHost
    }

    data object WorkWrite : RateLimit {
        override val rawRateLimitName = "WorkWrite"
        override val limit = 120
        override val duration = 10.seconds
        override suspend fun customResponse(call: ApplicationCall, duration: Duration) {
            call.respond(HttpStatus.TooManyRequests.copy(message = "工作区操作过于频繁，请${duration}后再试"))
        }
        override suspend fun getKey(call: ApplicationCall): Any =
            call.principal<AgentPrincipal>()?.user?.id
                ?: call.getLoginUser()?.id
                ?: "anon:${call.request.origin.remoteHost}"
    }
}

fun Application.installRateLimit() = install(io.ktor.server.plugins.ratelimit.RateLimit) {
    RateLimit.list.forEach { rateLimit ->
        register(rateLimit.rateLimitName) {
            rateLimiter(limit = rateLimit.limit, refillPeriod = rateLimit.duration)
            requestKey { rateLimit.getKey(call = it) }
            modifyResponse { call, state ->
                call.response.headers.appendIfAbsent("X-RateLimit-Type", rateLimit.rawRateLimitName, false)
                when (state) {
                    is RateLimiter.State.Available -> {
                        call.response.headers.appendIfAbsent("X-RateLimit-Limit", state.limit.toString())
                        call.response.headers.appendIfAbsent("X-RateLimit-Remaining", state.remainingTokens.toString())
                        call.response.headers.appendIfAbsent("X-RateLimit-Reset", (state.refillAtTimeMillis / 1000).toString())
                    }
                    is RateLimiter.State.Exhausted -> {
                        call.response.headers.appendIfAbsent(HttpHeaders.RetryAfter, state.toWait.inWholeSeconds.toString())
                    }
                }
            }
        }
    }
}
