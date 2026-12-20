package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.ProjectAdmins
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.SqlDatabase
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.jobs.CardService
import dev.voirilyn.voirilean.jobs.JobService
import dev.voirilyn.voirilean.jobs.ProjectDependencyService
import dev.voirilyn.voirilean.jobs.ProjectService
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getPage
import dev.voirilyn.voirilean.route.utils.loginUser
import dev.voirilyn.voirilean.route.utils.requireAdmin
import dev.voirilyn.voirilean.route.utils.requireProjectAdmin
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*

fun Route.adminRoutes() = authenticate("auth-jwt") {
    val projects = getKoin().get<Projects>()
    val projectAdmins = getKoin().get<ProjectAdmins>()
    val users = getKoin().get<Users>()
    val projectService = getKoin().get<ProjectService>()
    val projectDependencyService = getKoin().get<ProjectDependencyService>()
    val projectDocsService = getKoin().get<ProjectDocsService>()
    val cardService = getKoin().get<CardService>()
    val jobService = getKoin().get<JobService>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val jobDispatcher = getKoin().get<JobDispatcher>()

    route("api/admin") {
        // Global ADMIN or users with `canCreateProject` may create a new project;
        // non-global-admin creators are automatically registered as Project Admin of the created project.
        post("/projects") {
            val actor = call.loginUser
            if (!actor.permission.isAdmin() && !actor.canCreateProject) {
                finishCall(HttpStatus.AdminRequired.subStatus("需要全局管理员或「允许新建项目」权限"))
            }
            val req = call.receive<CreateProjectRequest>()
            finishCall(HttpStatus.Created, projectService.createProject(actor, req))
        }

        // Project-scoped: allowed for global ADMIN or Project Admin of {id}.
        route("/projects/{id}") {
            suspend fun RoutingContext.requireManagedProjectId(): ProjectId {
                val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
                call.requireProjectAdmin(pid, projectAdmins)
                return pid
            }

            patch("/config") {
                val pid = requireManagedProjectId()
                val req = call.receive<UpdateProjectConfigRequest>()
                finishCall(HttpStatus.OK, projectService.updateProjectConfig(pid, req))
            }

            put("/overview") {
                val pid = requireManagedProjectId()
                val req = call.receive<UpdateProjectOverviewRequest>()
                val rev = projectService.updateProjectOverview(pid, req.content)
                finishCall(HttpStatus.OK, RevisionCommitResponse(revisionSeq = rev.seq))
            }

            get("/files") {
                val pid = requireManagedProjectId()
                projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                finishCall(HttpStatus.OK, projectDocsService.listAllProjectFilesWithTargets(pid))
            }

            post("/docs") {
                val pid = requireManagedProjectId()
                val req = call.receive<ProjectDocUploadRequest>()
                val (docPath, rev) = projectDocsService.uploadTextDoc(pid, req.path, req.content)
                finishCall(HttpStatus.Created, DocUploadResponse(path = docPath, revisionSeq = rev.seq))
            }

            post("/docs/upload") {
                val pid = requireManagedProjectId()
                val multipart = call.receiveMultipart(formFieldLimit = fileConfig.maxDocUploadBytes)
                val (paths, rev) = projectDocsService.uploadMultipartDocs(
                    projectId = pid,
                    defaultDir = call.request.queryParameters["dir"],
                    multipart = multipart,
                )
                finishCall(
                    HttpStatus.Created,
                    DocsBatchUploadResponse(count = paths.size, paths = paths, revisionSeq = rev.seq)
                )
            }

            post("/docs/rename") {
                val pid = requireManagedProjectId()
                val req = call.receive<ProjectDocRenameRequest>()
                val (fromNorm, toNorm, rev) = projectDocsService.renameDocs(pid, req.fromPath, req.toPath)
                finishCall(HttpStatus.OK, DocRenameResponse(fromPath = fromNorm, toPath = toNorm, revisionSeq = rev.seq))
            }

            delete("/docs") {
                val pid = requireManagedProjectId()
                val rawPath = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
                val recursive = call.request.queryParameters["recursive"]?.toBooleanStrictOrNull() ?: false
                val (deletedCount, rev) = projectDocsService.deleteDocs(pid, rawPath, recursive)
                finishCall(HttpStatus.OK, DocDeleteResponse(deletedCount = deletedCount, revisionSeq = rev.seq))
            }

            get("/admins") {
                val pid = requireManagedProjectId()
                finishCall(HttpStatus.OK, projectService.listProjectAdmins(pid))
            }

            get("/admin-candidates") {
                val pid = requireManagedProjectId()
                val q = call.request.queryParameters["q"] ?: ""
                finishCall(HttpStatus.OK, projectService.searchProjectAdminCandidates(pid, q))
            }

            post("/admins") {
                val pid = requireManagedProjectId()
                val req = call.receive<AddProjectAdminRequest>()
                finishCall(HttpStatus.OK, projectService.addProjectAdmin(call.loginUser, pid, req))
            }

            delete("/admins/{userId}") {
                val pid = requireManagedProjectId()
                val targetUserId = call.parameters["userId"]?.toUserIdOrNull() ?: finishCall(HttpStatus.BadRequest)
                finishCall(HttpStatus.OK, projectService.removeProjectAdmin(pid, targetUserId))
            }

            post("/dependencies") {
                val pid = requireManagedProjectId()
                val req = call.receive<AdminUpsertDependencyRequest>()
                finishCall(HttpStatus.OK, projectDependencyService.adminUpsertDependency(call.loginUser, pid, req))
            }

            delete("/dependencies/{depProjectId}") {
                val pid = requireManagedProjectId()
                val depPid = call.parameters["depProjectId"]?.toProjectIdOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效 depProjectId"))
                val force = call.request.queryParameters["force"]?.toBooleanStrictOrNull() ?: false
                finishCall(HttpStatus.OK, projectDependencyService.adminRemoveDependency(call.loginUser, pid, depPid, force))
            }

            post("/dependency-requests/{reqId}/review") {
                val pid = requireManagedProjectId()
                val reqId = call.parameters["reqId"]?.toDependencyRequestIdOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效依赖申请 UUID"))
                val req = call.receive<ReviewDependencyRequestBody>()
                finishCall(HttpStatus.OK, projectDependencyService.reviewDependencyRequest(call.loginUser, pid, reqId, req))
            }

            post("/rebuild") {
                val pid = requireManagedProjectId()
                val req = runCatching { call.receive<RebuildProjectRequest>() }.getOrElse { RebuildProjectRequest() }
                val res = jobService.submitProjectRebuild(call.loginUser, pid, clean = req.clean)
                jobDispatcher.wake()
                finishCall(HttpStatus.Created, res)
            }
        }

        // Project-scoped card actions (authorize against target card's project).
        post("/cards") {
            val req = call.receive<AdminCreateCardRequest>()
            val actor = call.requireProjectAdmin(req.projectId, projectAdmins)
            finishCall(HttpStatus.Created, cardService.createCardDetailForAdmin(actor, req))
        }

        post("/cards/{id}/rollback") {
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]
            val req = runCatching { call.receive<AdminRollbackDecisionRequest>() }
                .getOrElse { AdminRollbackDecisionRequest("reopen") }
            finishCall(HttpStatus.OK, cardService.rollbackOrReopenCard(call.loginUser, rawId, projectId, req))
        }

        post("/cards/{id}/status") {
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]
            val req = call.receive<AdminMarkCardStatusRequest>()
            finishCall(HttpStatus.OK, cardService.adminMarkCardStatus(call.loginUser, rawId, projectId, req))
        }

        // Global-only: user accounts & global permissions require global ADMIN.
        get("/users") {
            call.requireAdmin()
            val (begin, count) = call.getPage(defaultCount = 20, maxCount = 100)
            val slice = users.listUsers(begin, count)
            val adminMap = projectAdmins.listProjectIdsByUsers(slice.list.map { it.id })
            finishCall(HttpStatus.OK, slice.map { it.toAdminView(adminMap[it.id].orEmpty()) })
        }

        patch("/users/{id}") {
            val admin = call.requireAdmin()
            val targetId = call.parameters["id"]?.toUserIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<AdminUpdateUserRequest>()
            if (admin.id == targetId && req.disabled == true) {
                finishCall(HttpStatus.BadRequest.subStatus("不能禁用自己"))
            }
            val updated = SqlDatabase.tx {
                exec("SELECT pg_advisory_xact_lock(701234568)")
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
                    canCreateProject = req.canCreateProject,
                ) ?: finishCall(HttpStatus.NotFound)
            }
            if (updated.disabled) {
                jobDispatcher.disconnectOwnerWorkers(targetId, "User disabled by admin")
            }
            finishCall(HttpStatus.OK, updated.toAdminView(projectAdmins.listProjectIdsByUser(updated.id)))
        }

        // Project-scoped: allowed for global ADMIN or Project Admin of the session's project.
        post("/sessions/{id}/force_close") {
            val sid = call.parameters["id"]?.toSessionIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = runCatching { call.receive<ReasonRequest>() }.getOrNull()
            finishCall(HttpStatus.OK, sessionLifecycle.forceCloseByAdmin(call.loginUser, sid, req?.reason))
        }
    }
}
