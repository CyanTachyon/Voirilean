@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.authentication

import dev.voirilyn.voirilean.JwtAuth
import dev.voirilyn.voirilean.agent.AgentRunService
import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.dataClass.AuthUser
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import dev.voirilyn.voirilean.utils.toUUIDOrNull
import io.ktor.http.*
import io.ktor.http.auth.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*

class AgentUuidAuthConfig(name: String?) : AuthenticationProvider.Config(name)

class AgentUuidAuthProvider(config: AgentUuidAuthConfig) : AuthenticationProvider(config) {
    override suspend fun onAuthenticate(context: AuthenticationContext) {
        val call = context.call
        val rawUuid = call.request.header("X-User-UUID")?.trim()
        if (rawUuid.isNullOrBlank()) {
            context.challenge("AgentUuid", AuthenticationFailedCause.NoCredentials) { challenge, _ ->
                challenge.complete()
                finishCall(HttpStatus.InvalidUserUuid)
            }
            return
        }
        if (rawUuid.startsWith("agt_")) {
            val principal = getKoin().get<AgentRunService>().resolveRunToken(rawUuid)
            if (principal != null) {
                context.principal(principal)
                return
            }
            context.challenge("AgentUuid", AuthenticationFailedCause.InvalidCredentials) { challenge, _ ->
                challenge.complete()
                finishCall(HttpStatus.InvalidUserUuid)
            }
            return
        }
        val uuid = rawUuid.toUUIDOrNull()
        if (uuid == null) {
            context.challenge("AgentUuid", AuthenticationFailedCause.InvalidCredentials) { challenge, _ ->
                challenge.complete()
                finishCall(HttpStatus.InvalidUserUuid)
            }
            return
        }
        val users = getKoin().get<Users>()
        val user = users.findByWorkUuid(uuid.toString())
        if (user == null || user.disabled) {
            context.challenge("AgentUuid", AuthenticationFailedCause.InvalidCredentials) { challenge, _ ->
                challenge.complete()
                finishCall(HttpStatus.InvalidUserUuid)
            }
            return
        }
        context.principal(AgentPrincipal(user.toAuthUser()))
    }
}

data class AgentPrincipal(val user: AuthUser, val agentRunToken: String? = null)

fun AuthenticationConfig.agentUuid(name: String, configure: AgentUuidAuthConfig.() -> Unit = {}) {
    register(AgentUuidAuthProvider(AgentUuidAuthConfig(name).apply(configure)))
}

fun Application.installAuthentication() = install(Authentication) {
    bearer("auth-jwt") {
        authHeader { call ->
            val eventsPath = ConfigLoader.central.ktor.deployment.rootPath.trimEnd('/') + "/api/events"
            val raw = call.request.header(HttpHeaders.Authorization)
                ?: if (call.request.path() == eventsPath || call.request.path() == "/api/events") {
                    call.request.queryParameters["token"]?.let { "Bearer $it" }
                } else {
                    null
                }
            runCatching { raw?.let(::parseAuthorizationHeader) }.getOrNull()
        }
        authenticate { credential ->
            val user = JwtAuth.verifyToken(credential.token) ?: return@authenticate null
            user
        }
    }

    agentUuid("auth-agent")
}
