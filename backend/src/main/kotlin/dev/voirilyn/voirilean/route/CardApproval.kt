package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dataClass.AdminApproveTerminalRequest
import dev.voirilyn.voirilean.jobs.CardService
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.loginUser
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*

fun Route.cardApprovalRoutes() = authenticate("auth-jwt") {
    val cardService = getKoin().get<CardService>()

    route("api/cards") {
        get("/{id}/approval-context") {
            val actor = call.loginUser
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]
            finishCall(HttpStatus.OK, cardService.getApprovalContext(actor, rawId, projectId))
        }

        post("/{id}/approve") {
            val actor = call.loginUser
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]
            val req = runCatching { call.receive<AdminApproveTerminalRequest>() }.getOrElse { AdminApproveTerminalRequest() }
            finishCall(HttpStatus.OK, cardService.approveTerminal(actor, rawId, projectId, req))
        }
    }
}
