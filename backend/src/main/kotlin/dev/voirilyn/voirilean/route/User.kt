package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.JwtAuth
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Sessions
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.loginUser
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import dev.voirilyn.voirilean.workspace.WorkspaceZipBuilder
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

fun Route.userRoutes() = authenticate("auth-jwt") {
    val users = getKoin().get<Users>()
    val sessions = getKoin().get<Sessions>()
    val workerNodes = getKoin().get<WorkerNodes>()
    val zipBuilder = getKoin().get<WorkspaceZipBuilder>()

    route("api/user") {
        get("/me") {
            val u = call.loginUser
            val rec = users.findById(u.id) ?: finishCall(HttpStatus.NotFound)
            val activeSessions = sessions.countActiveByUser(u.id)
            val nodesCount = workerNodes.countByOwner(u.id)
            finishCall(
                HttpStatus.OK,
                UserProfile(
                    id = rec.id,
                    username = rec.username,
                    displayName = rec.displayName,
                    email = rec.email,
                    permission = rec.permission,
                    canCreateCard = rec.canCreateCard,
                    canSplitCard = rec.canSplitCard,
                    canApproveTerminal = rec.canApproveTerminal,
                    workUuid = rec.workUuid,
                    activeSessionsCount = activeSessions,
                    workerNodesCount = nodesCount,
                    createdAt = rec.createdAt,
                )
            )
        }

        post("/password") {
            val u = call.loginUser
            val req = call.receive<ChangePasswordRequest>()
            if (req.newPassword.length < 6) {
                finishCall(HttpStatus.BadRequest.subStatus("新密码长度至少 6 位"))
            }
            val rec = users.findById(u.id) ?: finishCall(HttpStatus.NotFound)
            if (!JwtAuth.verifyPassword(req.oldPassword, rec.passwordHash)) {
                finishCall(HttpStatus.PasswordError.subStatus("原密码不正确"))
            }
            users.changePassword(u.id, req.newPassword)
            val (token, expiresAt) = JwtAuth.makeToken(u.id)
            finishCall(HttpStatus.OK, ChangePasswordResponse(token, expiresAt))
        }

        post("/uuid/reset") {
            val u = call.loginUser
            val newUuid = users.resetWorkUuid(u.id)
            finishCall(HttpStatus.OK, ResetUuidResponse(newUuid))
        }

        get("/workspace.zip") {
            val u = call.loginUser
            val rec = users.findById(u.id) ?: finishCall(HttpStatus.NotFound)
            val bytes = zipBuilder.buildZip(rec.toAuthUser())
            call.response.header(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(
                    ContentDisposition.Parameters.FileName,
                    "voirilean-workspace-${rec.username}.zip"
                ).toString()
            )
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondBytes(bytes, ContentType.Application.Zip, HttpStatusCode.OK)
        }
    }
}
