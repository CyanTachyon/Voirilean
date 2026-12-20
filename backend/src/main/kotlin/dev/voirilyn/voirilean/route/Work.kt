package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.jobs.*
import dev.voirilyn.voirilean.plugin.rateLimit.RateLimit
import dev.voirilyn.voirilean.route.utils.agentUser
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getPage
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import dev.voirilyn.voirilean.utils.toEnumOrNull
import dev.voirilyn.voirilean.workspace.WorkspaceZipBuilder
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

fun Route.workRoutes() = authenticate("auth-agent") {
    val cards = getKoin().get<Cards>()
    val projectAdmins = getKoin().get<ProjectAdmins>()
    val sessions = getKoin().get<Sessions>()
    val jobs = getKoin().get<Jobs>()
    val workspaceManager = getKoin().get<WorkspaceManager>()
    val projectService = getKoin().get<ProjectService>()
    val projectDependencyService = getKoin().get<ProjectDependencyService>()
    val projectDocsService = getKoin().get<ProjectDocsService>()
    val cardService = getKoin().get<CardService>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val jobService = getKoin().get<JobService>()
    val jobLogStore = getKoin().get<JobLogStore>()
    val cardSplitService = getKoin().get<CardSplitService>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val zipBuilder = getKoin().get<WorkspaceZipBuilder>()

    install(createRouteScopedPlugin("CheckWorkspaceVersion") {
        onCall { call ->
            val workspaceZipPath = ConfigLoader.central.ktor.deployment.rootPath.trimEnd('/') + "/work/workspace.zip"
            if (call.request.path() == workspaceZipPath || call.request.path() == "/work/workspace.zip") {
                return@onCall
            }
            val rawHeader = call.request.header("X-Voirilean-Workspace-Version")?.trim()
            val wsVersion = if (rawHeader.isNullOrEmpty()) {
                1
            } else {
                rawHeader.toIntOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 X-Voirilean-Workspace-Version 请求头"))
            }
            if (wsVersion != systemConfig.workspaceVersion) {
                finishCall(HttpStatus.VersionTooOld)
            }
        }
    })

    route("work") {
        get("/workspace.zip") {
            val u = call.agentUser
            val bytes = zipBuilder.buildZip(u)
            call.response.header(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(
                    ContentDisposition.Parameters.FileName,
                    "voirilean-workspace-${u.username}.zip"
                ).toString()
            )
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondBytes(bytes, ContentType.Application.Zip, HttpStatusCode.OK)
        }

        get("/me") {
            val user = call.agentUser
            val projectList = projectService.listProjectSummaries()
            val myActive = sessions.listActiveByUser(user.id).map { s ->
                AgentActiveSessionBrief(
                    sessionId = s.id,
                    projectId = s.projectId,
                    cardId = s.cardId,
                    cardCode = s.cardId.cardCode(),
                    state = s.state,
                    expiresAt = s.expiresAt,
                )
            }
            val adminProjects = projectAdmins.listProjectIdsByUser(user.id)
            finishCall(
                HttpStatus.OK,
                AgentWhoAmIResponse(
                    username = user.username,
                    displayName = user.displayName,
                    permission = user.permission,
                    canCreateProject = user.permission.isAdmin() || user.canCreateProject,
                    activeSessions = myActive,
                    projects = projectList,
                    adminProjectIds = adminProjects,
                )
            )
        }

        get("/projects") {
            call.agentUser
            finishCall(HttpStatus.OK, ProjectListResponse(projectService.listProjectSummaries()))
        }

        get("/project/{projectId}/docs") {
            call.agentUser
            val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
            val entries = projectDocsService.listFilesInProject(
                project.id,
                call.request.queryParameters["dir"] ?: "",
                call.request.queryParameters["recursive"]?.toBooleanStrictOrNull() ?: true,
            )
            finishCall(HttpStatus.OK, entries)
        }

        get("/project/{projectId}/doc") {
            call.agentUser
            val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
            val path = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
            val start = call.request.queryParameters["startLine"]?.toIntOrNull()
            val end = call.request.queryParameters["endLine"]?.toIntOrNull()
            finishCall(HttpStatus.OK, projectDocsService.readProjectFile(project.id, path, start, end))
        }

        get("/project/{projectId}/doc/download") {
            call.agentUser
            val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
            val path = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
            val (norm, bytes) = projectDocsService.readProjectFileRaw(project.id, path)
            val fileName = norm.substringAfterLast('/')
            call.response.header(HttpHeaders.ContentDisposition, """attachment; filename="${fileName.replace("\"", "_")}"""")
            call.respondBytes(bytes, ContentType.Application.OctetStream)
        }

        get("/project/{projectId}/dependencies") {
            call.agentUser
            val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
            finishCall(HttpStatus.OK, projectDependencyService.listProjectDependencies(project.id))
        }

        get("/project/{projectId}/dependency-requests") {
            call.agentUser
            val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
            val status = call.request.queryParameters["status"]?.toEnumOrNull<DependencyRequestStatus>()
            finishCall(HttpStatus.OK, projectDependencyService.listDependencyRequests(project.id, status))
        }

        get("/project/{projectId}/search") {
            call.agentUser
            val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
            val q = call.request.queryParameters["q"] ?: ""
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 60
            finishCall(HttpStatus.OK, projectDependencyService.searchDeclarations(project.id, q, limit))
        }

        delete("/project/{projectId}/dependency-requests/{reqId}") {
            val user = call.agentUser
            val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
            val reqId = call.parameters["reqId"]?.toDependencyRequestIdOrNull()
                ?: finishCall(HttpStatus.BadRequest.subStatus("无效依赖申请 UUID"))
            finishCall(HttpStatus.OK, projectDependencyService.cancelDependencyRequest(user, project.id, reqId))
        }

        rateLimit(RateLimit.WorkWrite.rateLimitName) {
            post("/project/{projectId}/shared-docs") {
                call.agentUser
                val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
                if (project.status == ProjectStatus.ARCHIVED) {
                    finishCall(HttpStatus.Conflict.subStatus("项目已归档，禁止修改 docs/shared/ 共享文档"))
                }
                val req = call.receive<ProjectDocUploadRequest>()
                val (docPath, rev) = projectDocsService.uploadTextDoc(
                    projectId = project.id,
                    rawPath = req.path,
                    content = req.content,
                    requiredRoot = ProjectDocsService.AGENT_SHARED_DOCS_ROOT,
                )
                finishCall(HttpStatus.Created, DocUploadResponse(path = docPath, revisionSeq = rev.seq))
            }

            post("/project/{projectId}/shared-docs/upload") {
                call.agentUser
                val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
                if (project.status == ProjectStatus.ARCHIVED) {
                    finishCall(HttpStatus.Conflict.subStatus("项目已归档，禁止修改 docs/shared/ 共享文档"))
                }
                val multipart = call.receiveMultipart(formFieldLimit = fileConfig.maxDocUploadBytes)
                val (paths, rev) = projectDocsService.uploadMultipartDocs(
                    projectId = project.id,
                    defaultDir = call.request.queryParameters["dir"],
                    multipart = multipart,
                    requiredRoot = ProjectDocsService.AGENT_SHARED_DOCS_ROOT,
                )
                finishCall(
                    HttpStatus.Created,
                    DocsBatchUploadResponse(count = paths.size, paths = paths, revisionSeq = rev.seq)
                )
            }

            post("/project/{projectId}/shared-docs/rename") {
                call.agentUser
                val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
                if (project.status == ProjectStatus.ARCHIVED) {
                    finishCall(HttpStatus.Conflict.subStatus("项目已归档，禁止修改 docs/shared/ 共享文档"))
                }
                val req = call.receive<ProjectDocRenameRequest>()
                val (fromNorm, toNorm, rev) = projectDocsService.renameDocs(
                    projectId = project.id,
                    fromPath = req.fromPath,
                    toPath = req.toPath,
                    requiredRoot = ProjectDocsService.AGENT_SHARED_DOCS_ROOT,
                )
                finishCall(HttpStatus.OK, DocRenameResponse(fromPath = fromNorm, toPath = toNorm, revisionSeq = rev.seq))
            }

            delete("/project/{projectId}/shared-docs") {
                call.agentUser
                val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
                if (project.status == ProjectStatus.ARCHIVED) {
                    finishCall(HttpStatus.Conflict.subStatus("项目已归档，禁止修改 docs/shared/ 共享文档"))
                }
                val rawPath = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
                val recursive = call.request.queryParameters["recursive"]?.toBooleanStrictOrNull() ?: false
                val (deletedCount, rev) = projectDocsService.deleteDocs(
                    projectId = project.id,
                    rawPath = rawPath,
                    recursive = recursive,
                    requiredRoot = ProjectDocsService.AGENT_SHARED_DOCS_ROOT,
                )
                finishCall(HttpStatus.OK, DocDeleteResponse(deletedCount = deletedCount, revisionSeq = rev.seq))
            }

            post("/project/{projectId}/dependency-requests") {
                val user = call.agentUser
                val project = projectService.resolveProjectOrFail(call.parameters["projectId"])
                val req = call.receive<SubmitDependencyRequestBody>()
                finishCall(HttpStatus.Created, projectDependencyService.submitDependencyRequest(user, project.id, req))
            }
        }

        post("/cards") {
            val user = call.agentUser
            val req = call.receive<AdminCreateCardRequest>()
            finishCall(HttpStatus.Created, cardService.createCardSummaryForWork(user, req))
        }

        get("/card/list") {
            call.agentUser
            val (begin, count) = call.getPage(defaultCount = 20, maxCount = 100)
            val statusParam = call.request.queryParameters["status"]
            val statuses = statusParam?.split(',')
                ?.mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toEnumOrNull<CardStatus>() }
                ?.toSet()
            val res = cardService.listCardsForWork(
                projectIdParam = call.request.queryParameters["projectId"],
                statuses = statuses,
                kind = call.request.queryParameters["kind"]?.toEnumOrNull<CardKind>(),
                group = call.request.queryParameters["group"]?.takeIf { it.isNotBlank() },
                readyOnly = call.request.queryParameters["readyOnly"]?.toBooleanStrictOrNull() ?: false,
                search = call.request.queryParameters["q"]?.take(100),
                begin = begin,
                count = count,
            )
            finishCall(HttpStatus.OK, res)
        }

        get("/card/{id}") {
            call.agentUser
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectIdParam = call.request.queryParameters["projectId"]
            finishCall(HttpStatus.OK, cardService.getCardDetail(rawId, projectIdParam))
        }

        post("/session") {
            val user = call.agentUser
            val req = call.receive<CreateSessionRequest>()
            finishCall(HttpStatus.Created, sessionLifecycle.createSession(user, req.projectId, req.cardId.trim()))
        }

        route("/session/{id}") {
            fun RoutingContext.sessionIdParam(): SessionId =
                call.parameters["id"]?.toSessionIdOrNull() ?: finishCall(HttpStatus.BadRequest.subStatus("无效会话 UUID"))

            get("/status") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 20).coerceIn(1, 100)
                finishCall(HttpStatus.OK, sessionLifecycle.getSessionStatus(user, sid, limit))
            }

            post("/giveup") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = runCatching { call.receive<GiveUpRequest>() }.getOrElse { GiveUpRequest() }
                finishCall(HttpStatus.OK, sessionLifecycle.giveUp(user, sid, req))
            }

            post("/split") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = call.receive<SplitCardRequest>()
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                val res = cardSplitService.submitSplit(user, sess, req)
                sessionLifecycle.touchSession(sid)
                jobDispatcher.wake()
                finishCall(HttpStatus.Accepted, res)
            }

            post("/submit_terminal") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = call.receive<SubmitTerminalRequest>()
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                val res = cardSplitService.submitTerminal(sess, req)
                sessionLifecycle.touchSession(sid)
                jobDispatcher.wake()
                finishCall(HttpStatus.Accepted, res)
            }

            post("/check") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = runCatching { call.receive<CheckRequest>() }.getOrElse { CheckRequest() }
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                val res = jobService.submitCheck(sess, req)
                sessionLifecycle.touchSession(sid)
                if (res.jobId != null) jobDispatcher.wake()
                val status = if (res.jobId == null) HttpStatus.OK else HttpStatus.Accepted
                finishCall(status, res)
            }

            post("/finish") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = call.receive<FinishRequest>()
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                val res = jobService.submitAcceptance(sess, req)
                sessionLifecycle.touchSession(sid)
                jobDispatcher.wake()
                finishCall(HttpStatus.Accepted, res)
            }

            suspend fun RoutingContext.withSessionCard(
                editable: Boolean = false,
                editBlockedMsg: String = "正在正式验收中，禁止修改文件",
                block: suspend (SessionRecord, CardRecord) -> Unit,
            ) {
                val user = call.agentUser
                val sid = sessionIdParam()
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                if (editable && !sess.state.isEditable()) {
                    finishCall(HttpStatus.InvalidSessionState.subStatus(editBlockedMsg))
                }
                sessionLifecycle.touchSession(sid)
                val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
                block(sess, card)
            }

            rateLimit(RateLimit.WorkWrite.rateLimitName) {
                post("/list_files") {
                    val req = runCatching { call.receive<ListFilesRequest>() }.getOrElse { ListFilesRequest() }
                    withSessionCard { sess, card -> finishCall(HttpStatus.OK, workspaceManager.listFiles(sess, card, req)) }
                }

                post("/read_file") {
                    val req = call.receive<ReadFileRequest>()
                    withSessionCard { sess, card -> finishCall(HttpStatus.OK, workspaceManager.readFile(sess, card, req)) }
                }

                post("/write_file") {
                    val req = call.receive<WriteFileRequest>()
                    withSessionCard(editable = true, editBlockedMsg = "正在正式验收中，禁止修改文件") { sess, card ->
                        finishCall(HttpStatus.OK, workspaceManager.writeFile(sess, card, req))
                    }
                }

                post("/delete_file") {
                    val req = call.receive<DeleteFileRequest>()
                    withSessionCard(editable = true, editBlockedMsg = "正在正式验收中，禁止删除文件") { sess, card ->
                        finishCall(HttpStatus.OK, workspaceManager.deleteFile(sess, card, req))
                    }
                }

                post("/replace_file") {
                    val req = call.receive<ReplaceFileRequest>()
                    withSessionCard(editable = true, editBlockedMsg = "正在正式验收中，禁止替换文件") { sess, card ->
                        finishCall(HttpStatus.OK, workspaceManager.replaceFile(sess, card, req))
                    }
                }
            }

            get("/job/{jobId}/log") {
                val user = call.agentUser
                val sid = sessionIdParam()
                sessionLifecycle.requireOwnedSession(sid, user, requireActive = false)
                val jobId = call.parameters["jobId"]?.toJobIdOrNull() ?: finishCall(HttpStatus.BadRequest)
                val job = jobs.findSummaryById(jobId) ?: finishCall(HttpStatus.NotFound)
                if (job.sessionId != sid) finishCall(HttpStatus.NotFound)
                val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0L
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 65536
                finishCall(HttpStatus.OK, jobLogStore.readLogSlice(job, offset, limit))
            }

            post("/job/{jobId}/cancel") {
                val user = call.agentUser
                val sid = sessionIdParam()
                sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                val jobId = call.parameters["jobId"]?.toJobIdOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效作业 UUID"))
                val req = runCatching { call.receive<ReasonRequest>() }.getOrNull()
                val res = jobService.cancelJob(user, jobId, expectedSessionId = sid, reason = req?.reason)
                jobDispatcher.wake()
                finishCall(HttpStatus.OK, res)
            }
        }
    }
}
