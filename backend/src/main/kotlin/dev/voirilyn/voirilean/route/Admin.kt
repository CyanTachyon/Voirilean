package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.JobId.Companion.toJobIdOrNull
import dev.voirilyn.voirilean.dataClass.SessionId.Companion.toSessionIdOrNull
import dev.voirilyn.voirilean.dataClass.SplitId.Companion.toSplitIdOrNull
import dev.voirilyn.voirilean.dataClass.UserId.Companion.toUserIdOrNull
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.jobs.*
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getPage
import dev.voirilyn.voirilean.route.utils.requireAdmin
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import kotlinx.datetime.Clock
import kotlin.time.Duration.Companion.seconds

fun Route.adminRoutes() = authenticate("auth-jwt") {
    val projects = getKoin().get<Projects>()
    val users = getKoin().get<Users>()
    val sessions = getKoin().get<Sessions>()
    val jobs = getKoin().get<Jobs>()
    val projectService = getKoin().get<ProjectService>()
    val projectDocsService = getKoin().get<ProjectDocsService>()
    val cardService = getKoin().get<CardService>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val splitRollbackService = getKoin().get<SplitRollbackService>()
    val cardSplitService = getKoin().get<CardSplitService>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val snapshotService = getKoin().get<PanelSnapshotService>()

    route("api/admin") {
        get("/projects") {
            call.requireAdmin()
            finishCall(HttpStatus.OK, projectService.listProjectSummaries())
        }

        post("/projects") {
            val admin = call.requireAdmin()
            val req = call.receive<CreateProjectRequest>()
            finishCall(HttpStatus.Created, projectService.createProject(admin, req))
        }

        get("/projects/{id}") {
            call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val summary = projectService.getProjectSummary(pid)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            finishCall(HttpStatus.OK, summary)
        }

        patch("/projects/{id}/config") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<UpdateProjectConfigRequest>()
            finishCall(HttpStatus.OK, projectService.updateProjectConfig(admin, pid, req))
        }

        put("/projects/{id}/overview") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<UpdateProjectOverviewRequest>()
            val rev = projectService.updateProjectOverview(admin, pid, req.content)
            finishCall(HttpStatus.OK, mapOf("revisionId" to rev.id.value, "seq" to rev.seq.toString()))
        }

        get("/projects/{id}/files") {
            call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            finishCall(HttpStatus.OK, projectDocsService.listAllProjectFilesWithTargets(pid))
        }

        get("/projects/{id}/docs") {
            call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            finishCall(HttpStatus.OK, projectDocsService.listFilesInProject(pid, "docs", recursive = true))
        }

        post("/projects/{id}/docs") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<ProjectDocUploadRequest>()
            val (docPath, rev) = projectDocsService.uploadTextDoc(pid, req.path, req.content, admin.id)
            finishCall(HttpStatus.Created, mapOf("path" to docPath, "revisionId" to rev.id.value))
        }

        post("/projects/{id}/docs/batch") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<ProjectDocBatchUploadRequest>()
            val (paths, rev) = projectDocsService.uploadBatchTextDocs(pid, req.files, admin.id)
            finishCall(
                HttpStatus.Created,
                mapOf(
                    "count" to paths.size.toString(),
                    "paths" to paths.joinToString(","),
                    "revisionId" to rev.id.value,
                )
            )
        }

        post("/projects/{id}/docs/upload") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val multipart = call.receiveMultipart(formFieldLimit = fileConfig.maxDocUploadBytes)
            val (paths, rev) = projectDocsService.uploadMultipartDocs(
                projectId = pid,
                defaultDir = call.request.queryParameters["dir"],
                multipart = multipart,
                actorId = admin.id,
            )
            finishCall(
                HttpStatus.Created,
                mapOf(
                    "count" to paths.size.toString(),
                    "paths" to paths.joinToString(","),
                    "revisionId" to rev.id.value,
                )
            )
        }

        post("/projects/{id}/docs/rename") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<ProjectDocRenameRequest>()
            val (fromNorm, toNorm, rev) = projectDocsService.renameDocs(pid, req.fromPath, req.toPath, admin.id)
            finishCall(HttpStatus.OK, mapOf("fromPath" to fromNorm, "toPath" to toNorm, "revisionId" to rev.id.value))
        }

        delete("/projects/{id}/docs") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val rawPath = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
            val recursive = call.request.queryParameters["recursive"]?.toBooleanStrictOrNull() ?: false
            val (deletedCount, rev) = projectDocsService.deleteDocs(pid, rawPath, recursive, admin.id)
            finishCall(HttpStatus.OK, mapOf("deletedCount" to deletedCount.toString(), "revisionId" to rev.id.value))
        }

        post("/cards") {
            val admin = call.requireAdmin()
            val req = call.receive<AdminCreateCardRequest>()
            finishCall(HttpStatus.Created, cardService.createCardDetailForAdmin(admin, req))
        }

        put("/cards/{id}") {
            call.requireAdmin()
            val id = call.parameters["id"]?.let(::CardId) ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<AdminUpdateCardRequest>()
            val updated = cardService.updateCard(id, req)
            finishCall(HttpStatus.OK, AdminCardStateView(id = updated.id.value, status = updated.status.name))
        }

        post("/cards/{id}/approve") {
            val admin = call.requireAdmin()
            val id = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]
            val req = runCatching { call.receive<AdminApproveTerminalRequest>() }.getOrElse { AdminApproveTerminalRequest() }
            finishCall(HttpStatus.OK, cardService.approveTerminal(admin, id, projectId, req))
        }

        post("/cards/{id}/rollback") {
            val admin = call.requireAdmin()
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]
            val req = runCatching { call.receive<AdminRollbackDecisionRequest>() }
                .getOrElse { AdminRollbackDecisionRequest("reopen") }
            finishCall(HttpStatus.OK, cardService.rollbackOrReopenCard(admin, rawId, projectId, req))
        }

        post("/splits/{splitId}/rollback") {
            call.requireAdmin()
            val sid = call.parameters["splitId"]?.toSplitIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]?.toProjectIdOrNull()
                ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 projectId"))
            val req = runCatching { call.receive<GiveUpRequest>() }.getOrNull()
            val reverted = splitRollbackService.adminRollbackSplit(projectId, sid, req?.reason ?: "Rolled back by admin")
            finishCall(HttpStatus.OK, mapOf("splitId" to sid.value, "revertedCards" to reverted.joinToString(",")))
        }

        delete("/cards/{id}") {
            call.requireAdmin()
            val id = call.parameters["id"]?.let(::CardId) ?: finishCall(HttpStatus.BadRequest)
            finishCall(HttpStatus.OK, cardService.archiveCard(id))
        }

        get("/users") {
            call.requireAdmin()
            val (begin, count) = call.getPage(defaultCount = 20, maxCount = 100)
            val slice = users.listUsers(begin, count).map {
                AdminUserView(
                    id = it.id,
                    username = it.username,
                    displayName = it.displayName,
                    email = it.email,
                    permission = it.permission,
                    canCreateCard = it.canCreateCard,
                    canSplitCard = it.canSplitCard,
                    canApproveTerminal = it.canApproveTerminal,
                    workUuid = it.workUuid,
                    disabled = it.disabled,
                    createdAt = it.createdAt,
                    updatedAt = it.updatedAt,
                )
            }
            finishCall(HttpStatus.OK, slice)
        }

        patch("/users/{id}") {
            val admin = call.requireAdmin()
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
            finishCall(
                HttpStatus.OK,
                AdminUserView(
                    id = updated.id,
                    username = updated.username,
                    displayName = updated.displayName,
                    email = updated.email,
                    permission = updated.permission,
                    canCreateCard = updated.canCreateCard,
                    canSplitCard = updated.canSplitCard,
                    canApproveTerminal = updated.canApproveTerminal,
                    workUuid = updated.workUuid,
                    disabled = updated.disabled,
                    createdAt = updated.createdAt,
                    updatedAt = updated.updatedAt,
                )
            )
        }

        post("/sessions/{id}/force_close") {
            val admin = call.requireAdmin()
            val sid = call.parameters["id"]?.toSessionIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = runCatching { call.receive<GiveUpRequest>() }.getOrNull()
            finishCall(HttpStatus.OK, sessionLifecycle.forceCloseByAdmin(admin, sid, req?.reason))
        }

        post("/jobs/{id}/cancel") {
            call.requireAdmin()
            val id = call.parameters["id"]?.toJobIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val reason = runCatching { call.receive<GiveUpRequest>() }.getOrNull()?.reason ?: "Cancelled by admin"
            val (cancelledJob, projectNotified) = SqlDatabase.tx {
                val job = jobs.findById(id) ?: finishCall(HttpStatus.NotFound)
                if (job.state.isTerminal()) finishCall(HttpStatus.Conflict.subStatus("作业已结束"))
                val marked = jobs.markFinished(
                    id = id,
                    state = JobState.CANCELLED,
                    exitCode = 143,
                    failureReason = reason,
                    buildSeedUsed = job.buildSeedUsed,
                    logExcerpt = job.logExcerpt,
                )
                if (!marked) finishCall(HttpStatus.Conflict.subStatus("作业已结束"))
                var notified = false
                if (job.kind == JobKind.ACCEPTANCE) {
                    val sess = sessions.findById(job.sessionId)
                    if (sess != null && sess.state == SessionState.REVIEW) {
                        sessions.updateState(job.sessionId, SessionState.ACTIVE, failureReason = reason)
                        sessions.touchActivity(job.sessionId, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
                        projects.bumpStateVersion(job.projectId)
                        notified = true
                    }
                }
                if (job.kind.isTypecheck()) {
                    cardSplitService.applyTypecheckResult(job, false, reason)
                    notified = true
                }
                job to notified
            }
            cancelledJob.workerNodeId?.let { jobDispatcher.cancelJobDispatch(it, cancelledJob.id.value, reason) }
            if (projectNotified) snapshotService.notifyChanged(cancelledJob.projectId)
            snapshotService.notifyJobsChanged()
            finishCall(HttpStatus.OK, AdminCancelJobView(jobId = id.value, state = "CANCELLED"))
        }
    }
}
