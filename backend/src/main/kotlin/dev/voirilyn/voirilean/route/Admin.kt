package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.JobId.Companion.toJobIdOrNull
import dev.voirilyn.voirilean.dataClass.SessionId.Companion.toSessionIdOrNull
import dev.voirilyn.voirilean.dataClass.UserId.Companion.toUserIdOrNull
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.SqlDatabase
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.jobs.CardService
import dev.voirilyn.voirilean.jobs.JobService
import dev.voirilyn.voirilean.jobs.ProjectService
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getPage
import dev.voirilyn.voirilean.route.utils.loginUser
import dev.voirilyn.voirilean.route.utils.requireAdmin
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*

fun Route.adminRoutes() = authenticate("auth-jwt") {
    val projects = getKoin().get<Projects>()
    val users = getKoin().get<Users>()
    val projectService = getKoin().get<ProjectService>()
    val projectDocsService = getKoin().get<ProjectDocsService>()
    val cardService = getKoin().get<CardService>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val jobService = getKoin().get<JobService>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val snapshotService = getKoin().get<PanelSnapshotService>()

    route("api/admin") {
        install(createRouteScopedPlugin("RequireAdmin") {
            on(AuthenticationChecked) { call ->
                call.requireAdmin()
            }
        })

        post("/projects") {
            val req = call.receive<CreateProjectRequest>()
            finishCall(HttpStatus.Created, projectService.createProject(call.loginUser, req))
        }

        route("/projects/{id}") {
            fun RoutingContext.projectIdParam(): ProjectId =
                call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)

            get {
                val summary = projectService.getProjectSummary(projectIdParam())
                    ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                finishCall(HttpStatus.OK, summary)
            }

            patch("/config") {
                val req = call.receive<UpdateProjectConfigRequest>()
                finishCall(HttpStatus.OK, projectService.updateProjectConfig(call.loginUser, projectIdParam(), req))
            }

            put("/overview") {
                val req = call.receive<UpdateProjectOverviewRequest>()
                val rev = projectService.updateProjectOverview(call.loginUser, projectIdParam(), req.content)
                finishCall(HttpStatus.OK, mapOf("revisionId" to rev.id.value, "seq" to rev.seq.toString()))
            }

            get("/files") {
                val pid = projectIdParam()
                projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                finishCall(HttpStatus.OK, projectDocsService.listAllProjectFilesWithTargets(pid))
            }

            get("/docs") {
                val pid = projectIdParam()
                projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                finishCall(HttpStatus.OK, projectDocsService.listFilesInProject(pid, "docs", recursive = true))
            }

            post("/docs") {
                val req = call.receive<ProjectDocUploadRequest>()
                val (docPath, rev) = projectDocsService.uploadTextDoc(projectIdParam(), req.path, req.content, call.loginUser.id)
                finishCall(HttpStatus.Created, mapOf("path" to docPath, "revisionId" to rev.id.value))
            }

            post("/docs/upload") {
                val multipart = call.receiveMultipart(formFieldLimit = fileConfig.maxDocUploadBytes)
                val (paths, rev) = projectDocsService.uploadMultipartDocs(
                    projectId = projectIdParam(),
                    defaultDir = call.request.queryParameters["dir"],
                    multipart = multipart,
                    actorId = call.loginUser.id,
                )
                finishCall(
                    HttpStatus.Created,
                    mapOf("count" to paths.size.toString(), "paths" to paths.joinToString(","), "revisionId" to rev.id.value)
                )
            }

            post("/docs/rename") {
                val req = call.receive<ProjectDocRenameRequest>()
                val (fromNorm, toNorm, rev) = projectDocsService.renameDocs(projectIdParam(), req.fromPath, req.toPath, call.loginUser.id)
                finishCall(HttpStatus.OK, mapOf("fromPath" to fromNorm, "toPath" to toNorm, "revisionId" to rev.id.value))
            }

            delete("/docs") {
                val rawPath = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
                val recursive = call.request.queryParameters["recursive"]?.toBooleanStrictOrNull() ?: false
                val (deletedCount, rev) = projectDocsService.deleteDocs(projectIdParam(), rawPath, recursive, call.loginUser.id)
                finishCall(HttpStatus.OK, mapOf("deletedCount" to deletedCount.toString(), "revisionId" to rev.id.value))
            }
        }

        post("/cards") {
            val req = call.receive<AdminCreateCardRequest>()
            finishCall(HttpStatus.Created, cardService.createCardDetailForAdmin(call.loginUser, req))
        }

        put("/cards/{id}") {
            val id = call.parameters["id"]?.let(::CardId) ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<AdminUpdateCardRequest>()
            val updated = cardService.updateCard(id, req)
            finishCall(HttpStatus.OK, AdminCardStateView(id = updated.id.value, status = updated.status.name))
        }

        post("/cards/{id}/rollback") {
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]
            val req = runCatching { call.receive<AdminRollbackDecisionRequest>() }
                .getOrElse { AdminRollbackDecisionRequest("reopen") }
            finishCall(HttpStatus.OK, cardService.rollbackOrReopenCard(call.loginUser, rawId, projectId, req))
        }

        delete("/cards/{id}") {
            val id = call.parameters["id"]?.let(::CardId) ?: finishCall(HttpStatus.BadRequest)
            finishCall(HttpStatus.OK, cardService.archiveCard(id))
        }

        get("/users") {
            val (begin, count) = call.getPage(defaultCount = 20, maxCount = 100)
            finishCall(HttpStatus.OK, users.listUsers(begin, count).map(UserRecord::toAdminView))
        }

        patch("/users/{id}") {
            val admin = call.loginUser
            val targetId = call.parameters["id"]?.toUserIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<AdminUpdateUserRequest>()
            if (admin.id == targetId && req.disabled == true) {
                finishCall(HttpStatus.BadRequest.subStatus("不能禁用自己"))
            }
            val updated = SqlDatabase.tx {
                val target = users.findById(targetId) ?: finishCall(HttpStatus.NotFound)
                val removingAdmin = target.permission == Permission.ADMIN && !target.disabled &&
                    ((req.permission != null && req.permission != Permission.ADMIN) || req.disabled == true)
                if (removingAdmin && users.countAdmins() <= 1) {
                    finishCall(HttpStatus.Conflict.subStatus("不能降级或禁用最后一个管理员账号"))
                }
                users.updateUserAdmin(
                    userId = targetId,
                    permission = req.permission,
                    disabled = req.disabled,
                    displayName = req.displayName,
                    canCreateCard = req.canCreateCard,
                    canSplitCard = req.canSplitCard,
                    canApproveTerminal = req.canApproveTerminal,
                ) ?: finishCall(HttpStatus.NotFound)
            }
            finishCall(HttpStatus.OK, updated.toAdminView())
        }

        post("/sessions/{id}/force_close") {
            val sid = call.parameters["id"]?.toSessionIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = runCatching { call.receive<GiveUpRequest>() }.getOrNull()
            finishCall(HttpStatus.OK, sessionLifecycle.forceCloseByAdmin(call.loginUser, sid, req?.reason))
        }

        post("/jobs/{id}/cancel") {
            val id = call.parameters["id"]?.toJobIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val reason = runCatching { call.receive<GiveUpRequest>() }.getOrNull()?.reason ?: "Cancelled by admin"
            val (cancelledJob, projectNotified) = jobService.cancelJobByAdmin(id, reason)
            cancelledJob.workerNodeId?.let { jobDispatcher.cancelJobDispatch(it, cancelledJob.id.value, reason) }
            if (projectNotified) snapshotService.notifyChanged(cancelledJob.projectId)
            snapshotService.notifyJobsChanged()
            finishCall(HttpStatus.OK, AdminCancelJobView(jobId = id.value, state = "CANCELLED"))
        }
    }
}
