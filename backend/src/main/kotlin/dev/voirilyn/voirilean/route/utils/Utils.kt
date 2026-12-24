@file:Suppress("unused", "NOTHING_TO_INLINE")

package dev.voirilyn.voirilean.route.utils

import dev.voirilyn.voirilean.config.authConfig
import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.ProjectAdmins
import dev.voirilyn.voirilean.plugin.authentication.AgentPrincipal
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.respond
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*

class CallFinish(message: String, val block: suspend ApplicationCall.() -> Unit) : RuntimeException(message) {
    companion object
}

inline fun finishCall(httpStatus: HttpStatus): Nothing =
    throw CallFinish(httpStatus.toString()) { respond(httpStatus) }

inline fun <reified T> finishCall(httpStatus: HttpStatus, body: T): Nothing =
    throw CallFinish(httpStatus.toString()) { respond<T>(httpStatus, body) }

inline fun <T> ApplicationCall.reqId(name: String, parse: (String) -> T?, invalidMsg: String? = null): T =
    parameters[name]?.let(parse) ?: finishCall(if (invalidMsg != null) HttpStatus.BadRequest.subStatus(invalidMsg) else HttpStatus.BadRequest)

inline fun ApplicationCall.cardLookupParams(): Pair<String, String?> =
    (parameters["id"] ?: finishCall(HttpStatus.BadRequest)) to request.queryParameters["projectId"]

inline fun ApplicationCall.getPage(defaultCount: Int = 20, maxCount: Int = 100): Pair<Long, Int> {
    val begin = request.queryParameters["begin"]?.toLongOrNull() ?: 0L
    val count = request.queryParameters["count"]?.toIntOrNull() ?: defaultCount
    if (begin < 0 || count < 1 || count > maxCount) {
        finishCall(HttpStatus.BadRequest.subStatus("begin 必须 >= 0 且 count 必须在 1..$maxCount 之间"))
    }
    return begin to count
}

@JvmName("getLoginUserOrNull")
inline fun ApplicationCall.getLoginUser(): AuthUser? = this.principal<AuthUser>()

val ApplicationCall.loginUser: AuthUser
    inline get() = getLoginUser() ?: finishCall(HttpStatus.Unauthorized)

val ApplicationCall.agentPrincipal: AgentPrincipal
    inline get() = this.principal<AgentPrincipal>() ?: finishCall(HttpStatus.InvalidUserUuid)

val ApplicationCall.agentUser: AuthUser
    inline get() = agentPrincipal.user

inline fun ApplicationCall.requireDashboardRead() {
    if (!authConfig.publicDashboardRead && getLoginUser() == null) {
        finishCall(HttpStatus.Unauthorized.subStatus("未开放匿名查看，请先登录"))
    }
}

inline fun ApplicationCall.requireAdmin(): AuthUser {
    val user = loginUser
    if (!user.permission.isAdmin()) finishCall(HttpStatus.AdminRequired)
    return user
}

suspend fun ApplicationCall.requireProjectAdmin(projectId: ProjectId, projectAdmins: ProjectAdmins): AuthUser {
    val user = loginUser
    projectAdmins.requireProjectAdmin(user, projectId)
    return user
}

fun Route.registerProjectDocMutationRoutes(
    prefix: String,
    projectDocsService: ProjectDocsService,
    requiredRoot: String = "docs",
    resolveProjectId: suspend RoutingContext.() -> ProjectId,
) {
    fun ApplicationCall.docActor(): AuthUser? = getLoginUser() ?: principal<AgentPrincipal>()?.user

    post(prefix) {
        val pid = resolveProjectId()
        val req = call.receive<ProjectDocUploadRequest>()
        val (docPath, rev) = projectDocsService.uploadTextDoc(pid, req.path, req.content, requiredRoot, actor = call.docActor())
        finishCall(HttpStatus.Created, DocMutationResponse(path = docPath, revisionSeq = rev.seq))
    }

    post("$prefix/upload") {
        val pid = resolveProjectId()
        val multipart = call.receiveMultipart(formFieldLimit = fileConfig.maxDocUploadBytes)
        val (paths, rev) = projectDocsService.uploadMultipartDocs(
            projectId = pid,
            defaultDir = call.request.queryParameters["dir"],
            multipart = multipart,
            requiredRoot = requiredRoot,
            actor = call.docActor(),
        )
        finishCall(HttpStatus.Created, DocMutationResponse(paths = paths, count = paths.size, revisionSeq = rev.seq))
    }

    post("$prefix/rename") {
        val pid = resolveProjectId()
        val req = call.receive<ProjectDocRenameRequest>()
        val (fromNorm, toNorm, rev) = projectDocsService.renameDocs(pid, req.fromPath, req.toPath, requiredRoot, actor = call.docActor())
        finishCall(HttpStatus.OK, DocMutationResponse(fromPath = fromNorm, toPath = toNorm, revisionSeq = rev.seq))
    }

    delete(prefix) {
        val pid = resolveProjectId()
        val rawPath = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
        val recursive = call.request.queryParameters["recursive"]?.toBooleanStrictOrNull() ?: false
        val (deletedCount, rev) = projectDocsService.deleteDocs(pid, rawPath, recursive, requiredRoot, actor = call.docActor())
        finishCall(HttpStatus.OK, DocMutationResponse(deletedCount = deletedCount, revisionSeq = rev.seq))
    }
}
