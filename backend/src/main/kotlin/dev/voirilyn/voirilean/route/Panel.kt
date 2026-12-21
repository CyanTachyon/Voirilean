package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dashboard.LeaderboardService
import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dashboard.QueueMetricsService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.ProjectAdmins
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.jobs.CardService
import dev.voirilyn.voirilean.jobs.JobService
import dev.voirilyn.voirilean.jobs.ProjectDependencyService
import dev.voirilyn.voirilean.jobs.ProjectService
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getLoginUser
import dev.voirilyn.voirilean.route.utils.getPage
import dev.voirilyn.voirilean.route.utils.loginUser
import dev.voirilyn.voirilean.route.utils.requireDashboardRead
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sse.*
import io.ktor.sse.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

fun Route.panelRoutes() {
    val snapshotService = getKoin().get<PanelSnapshotService>()
    val projectService = getKoin().get<ProjectService>()
    val projectDependencyService = getKoin().get<ProjectDependencyService>()
    val cardService = getKoin().get<CardService>()
    val operationsQueryService = getKoin().get<OperationsQueryService>()
    val queueMetricsService = getKoin().get<QueueMetricsService>()
    val leaderboardService = getKoin().get<LeaderboardService>()
    val projectDocsService = getKoin().get<ProjectDocsService>()
    val jobService = getKoin().get<JobService>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val projectAdmins = getKoin().get<ProjectAdmins>()

    authenticate("auth-jwt") {
        route("api/cards") {
            post("/{id}/approve") {
                val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
                val projectId = call.request.queryParameters["projectId"]
                val req = runCatching { call.receive<AdminApproveTerminalRequest>() }.getOrElse { AdminApproveTerminalRequest() }
                finishCall(HttpStatus.OK, cardService.approveTerminal(call.loginUser, rawId, projectId, req))
            }
        }

        route("api/jobs") {
            post("/{id}/cancel") {
                val jobId = call.parameters["id"]?.toJobIdOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效作业 UUID"))
                val req = runCatching { call.receive<ReasonRequest>() }.getOrNull()
                val res = jobService.cancelJob(call.loginUser, jobId, expectedSessionId = null, reason = req?.reason)
                jobDispatcher.wake()
                finishCall(HttpStatus.OK, res)
            }
        }
    }

    authenticate("auth-jwt", optional = true) {
        route("api") {
            get("/projects") {
                call.requireDashboardRead()
                finishCall(HttpStatus.OK, ProjectListResponse(projectService.listProjectSummaries()))
            }

            get("/projects/{id}/cards") {
                call.requireDashboardRead()
                val pid = call.parameters["id"]?.toProjectIdOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效 projectId"))
                val rawStatus = call.request.queryParameters["status"]?.trim()?.takeIf { it.isNotEmpty() }
                val statusFilter = if (rawStatus != null) {
                    CardStatus.entries.firstOrNull { it.name.equals(rawStatus, ignoreCase = true) }
                        ?: finishCall(HttpStatus.BadRequest.subStatus("无效 status 参数: $rawStatus"))
                } else null
                val project = snapshotService.resolveProject(pid.value)
                    ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                finishCall(HttpStatus.OK, snapshotService.listProjectCards(project.id, statusFilter))
            }

            get("/projects/{id}/files") {
                call.requireDashboardRead()
                val pid = call.parameters["id"]?.toProjectIdOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效 projectId"))
                val project = snapshotService.resolveProject(pid.value)
                    ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                val viewer = call.getLoginUser()
                val canManage = viewer != null && projectAdmins.canManageProject(viewer, project.id)
                finishCall(HttpStatus.OK, projectDocsService.listAllProjectFilesWithTargets(project.id, editableDocs = canManage))
            }

            get("/projects/{id}/admins") {
                call.requireDashboardRead()
                val pid = call.parameters["id"]?.toProjectIdOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效 projectId"))
                val project = snapshotService.resolveProject(pid.value)
                    ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                finishCall(HttpStatus.OK, projectService.listProjectAdmins(project.id))
            }

            get("/projects/{id}/dependencies") {
                call.requireDashboardRead()
                val pid = call.parameters["id"]?.toProjectIdOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效 projectId"))
                val project = snapshotService.resolveProject(pid.value)
                    ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                finishCall(HttpStatus.OK, projectDependencyService.listProjectDependencies(project.id))
            }

            get("/cards/{id}/approval-context") {
                call.requireDashboardRead()
                val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
                val projectId = call.request.queryParameters["projectId"]
                finishCall(HttpStatus.OK, cardService.getApprovalContext(rawId, projectId))
            }

            get("/cards/{id}/detail") {
                call.requireDashboardRead()
                val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
                val projectId = call.request.queryParameters["projectId"]
                val includePrivate = call.getLoginUser() != null
                finishCall(HttpStatus.OK, cardService.getPanelCardDetail(rawId, projectId, includePrivate))
            }

            get("/sessions/{id}") {
                call.requireDashboardRead()
                val sid = call.parameters["id"]?.toSessionIdOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效会话 UUID"))
                val includePrivate = call.getLoginUser() != null
                finishCall(HttpStatus.OK, sessionLifecycle.getPanelSessionDetail(sid, includePrivate))
            }

            get("/jobs/{id}/detail") {
                call.requireDashboardRead()
                val jobId = call.parameters["id"]?.toJobIdOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效作业 UUID"))
                finishCall(HttpStatus.OK, operationsQueryService.getPanelJobDetail(jobId))
            }

            get("/jobs/{id}/log") {
                call.requireDashboardRead()
                val jobId = call.parameters["id"]?.toJobIdOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效作业 UUID"))
                val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0L
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 65536
                finishCall(HttpStatus.OK, jobService.readPanelJobLog(jobId, offset, limit))
            }

            get("/snapshot") {
                call.requireDashboardRead()
                val overview = call.request.queryParameters["view"] == "overview"
                val omitModules = call.request.queryParameters["omitModules"]?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: false
                val projectId = call.request.queryParameters["projectId"]
                val ctx = snapshotService.resolveSnapshotContext(projectId, overview, omitModules)
                if (call.request.header(HttpHeaders.IfNoneMatch) == ctx.etag) {
                    call.response.header(HttpHeaders.ETag, ctx.etag)
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                val snap = snapshotService.getSnapshot(ctx, overview, omitModules)
                val responseEtag = snapshotService.formatEtag(
                    projectId = ctx.project?.id?.value,
                    stateVersion = snap.stateVersion,
                    workerReadinessKey = ctx.workerReadinessKey,
                    overview = overview,
                    omitModules = omitModules,
                )
                call.response.header(HttpHeaders.ETag, responseEtag)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                finishCall(HttpStatus.OK, snap)
            }

            get("/module") {
                call.requireDashboardRead()
                val id = call.request.queryParameters["id"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 id"))
                val projectId = call.request.queryParameters["projectId"]
                val mod = snapshotService.getModuleDetail(projectId, id)
                    ?: finishCall(HttpStatus.NotFound.subStatus("模块未登记"))
                finishCall(HttpStatus.OK, mod)
            }

            get("/module-search") {
                call.requireDashboardRead()
                val q = (call.request.queryParameters["q"] ?: "").trim()
                if (q.length > 200) finishCall(HttpStatus.BadRequest.subStatus("搜索词过长"))
                val projectId = call.request.queryParameters["projectId"]
                finishCall(HttpStatus.OK, snapshotService.searchModules(projectId, q))
            }

            get("/document") {
                call.requireDashboardRead()
                val path = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path"))
                val project = snapshotService.resolveProject(call.request.queryParameters["projectId"])
                    ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                val ifNoneMatch = call.request.header(HttpHeaders.IfNoneMatch)
                val (etag, doc) = projectDocsService.readDocument(project, path, ifNoneMatch)
                    ?: finishCall(HttpStatus.NotFound.subStatus("文档不存在"))
                call.response.header(HttpHeaders.ETag, etag)
                if (doc == null) {
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                finishCall(HttpStatus.OK, doc)
            }

            get("/project/doc/raw") {
                call.requireDashboardRead()
                val project = snapshotService.resolveProject(call.request.queryParameters["projectId"])
                    ?: finishCall(HttpStatus.NotFound.subStatus("当前无项目"))
                val rawPath = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
                val asAttachment = call.request.queryParameters["download"]?.toBooleanStrictOrNull() ?: false
                val (norm, bytes) = projectDocsService.readProjectFileRaw(project.id, rawPath)
                val fileName = norm.substringAfterLast('/')
                val ext = fileName.substringAfterLast('.', "").lowercase()
                val contentType = when (ext) {
                    "pdf" -> ContentType.Application.Pdf
                    "png" -> ContentType.Image.PNG
                    "jpg", "jpeg" -> ContentType.Image.JPEG
                    "gif" -> ContentType.Image.GIF
                    "webp" -> ContentType("image", "webp")
                    "svg" -> ContentType.Image.SVG
                    "json" -> ContentType.Application.Json.withCharset(Charsets.UTF_8)
                    "md", "tex", "txt", "lean", "toml", "bib", "yaml", "yml" -> ContentType.Text.Plain.withCharset(Charsets.UTF_8)
                    else -> ContentType.Application.OctetStream
                }
                val dispType = if (asAttachment) "attachment" else "inline"
                call.response.header("X-Content-Type-Options", "nosniff")
                if (ext == "svg") {
                    call.response.header("Content-Security-Policy", "sandbox; default-src 'none'; style-src 'unsafe-inline'")
                }
                call.response.header(HttpHeaders.ContentDisposition, """$dispType; filename="${fileName.replace("\"", "_")}"""")
                call.respondBytes(bytes, contentType)
            }

            get("/operations") {
                call.requireDashboardRead()
                val (begin, count) = call.getPage(defaultCount = 50, maxCount = 200)
                val projectId = call.request.queryParameters["projectId"]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    raw.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 projectId"))
                }
                finishCall(HttpStatus.OK, operationsQueryService.getOperationsSnapshot(begin, count, projectId))
            }

            get("/leaderboard") {
                call.requireDashboardRead()
                val includePrivate = call.getLoginUser() != null
                val projectId = call.request.queryParameters["projectId"]
                val scope = call.request.queryParameters["scope"]
                finishCall(HttpStatus.OK, leaderboardService.getLeaderboard(projectId, scope, includePrivate))
            }

            get("/leaderboard/{userId}/tasks") {
                call.requireDashboardRead()
                val rawUid = call.parameters["userId"]?.toIntOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 userId"))
                val projectId = call.request.queryParameters["projectId"]
                val scope = call.request.queryParameters["scope"]
                val page = call.request.queryParameters["page"]?.toIntOrNull() ?: 1
                val pageSize = call.request.queryParameters["pageSize"]?.toIntOrNull() ?: 20
                val result = leaderboardService.getLeaderboardUserTasks(
                    UserId(rawUid),
                    projectId,
                    scope,
                    page,
                    pageSize,
                ) ?: finishCall(HttpStatus.NotFound.subStatus("未找到该用户"))
                finishCall(HttpStatus.OK, result)
            }

            get("/queue-metrics") {
                call.requireDashboardRead()
                finishCall(HttpStatus.OK, queueMetricsService.getQueueMetrics())
            }

            route("/events") {
                install(createRouteScopedPlugin("RequireSseDashboardRead") {
                    on(AuthenticationChecked) { call ->
                        call.requireDashboardRead()
                    }
                })
                sse {
                    val sendMutex = Mutex()
                    val targetProjectId = call.request.queryParameters["projectId"]?.takeIf { it.isNotBlank() }
                    val initRev = snapshotService.currentRevisionSeq()
                    sendMutex.withLock {
                        send(ServerSentEvent(data = """{"revision":"$initRev"}""", event = "connected", id = initRev))
                    }

                    val keepAlive = launch {
                        while (isActive) {
                            delay(25_000)
                            sendMutex.withLock {
                                send(ServerSentEvent(comments = "keepalive"))
                            }
                        }
                    }
                    try {
                        snapshotService.revisionUpdates.collect { ev ->
                            val matchesProject = ev.eventType != "project_changed" ||
                                targetProjectId == null ||
                                ev.projectId == null ||
                                ev.projectId == targetProjectId
                            if (matchesProject) {
                                val pidJson = ev.projectId?.let { ""","projectId":"$it"""" } ?: ""
                                sendMutex.withLock {
                                    send(
                                        ServerSentEvent(
                                            data = """{"revision":"${ev.revision}"$pidJson}""",
                                            event = ev.eventType,
                                            id = ev.revision,
                                        )
                                    )
                                }
                            }
                        }
                    } finally {
                        keepAlive.cancel()
                    }
                }
            }
        }
    }
}
