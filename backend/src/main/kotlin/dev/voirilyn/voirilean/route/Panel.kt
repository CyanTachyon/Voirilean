package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dashboard.LeaderboardService
import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dashboard.QueueMetricsService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.jobs.CardService
import dev.voirilyn.voirilean.jobs.ProjectService
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getLoginUser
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
    val cardService = getKoin().get<CardService>()
    val operationsQueryService = getKoin().get<OperationsQueryService>()
    val queueMetricsService = getKoin().get<QueueMetricsService>()
    val leaderboardService = getKoin().get<LeaderboardService>()
    val projectDocsService = getKoin().get<ProjectDocsService>()

    authenticate("auth-jwt") {
        route("api/cards") {
            get("/{id}/approval-context") {
                val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
                val projectId = call.request.queryParameters["projectId"]
                finishCall(HttpStatus.OK, cardService.getApprovalContext(call.loginUser, rawId, projectId))
            }

            post("/{id}/approve") {
                val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
                val projectId = call.request.queryParameters["projectId"]
                val req = runCatching { call.receive<AdminApproveTerminalRequest>() }.getOrElse { AdminApproveTerminalRequest() }
                finishCall(HttpStatus.OK, cardService.approveTerminal(call.loginUser, rawId, projectId, req))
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
                val project = snapshotService.resolveProject(pid.value)
                    ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                finishCall(HttpStatus.OK, snapshotService.listProjectCards(project.id))
            }

            get("/snapshot") {
                call.requireDashboardRead()
                val includePrivate = call.getLoginUser() != null
                val overview = call.request.queryParameters["view"] == "overview"
                val projectId = call.request.queryParameters["projectId"]
                val (project, etag) = snapshotService.computeSnapshotEtag(projectId, overview, includePrivate)
                if (call.request.header(HttpHeaders.IfNoneMatch) == etag) {
                    call.response.header(HttpHeaders.ETag, etag)
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                val snap = snapshotService.getSnapshot(projectId, overview, preResolved = project, includePrivateUserInfo = includePrivate)
                call.response.header(HttpHeaders.ETag, etag)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                finishCall(HttpStatus.OK, snap)
            }

            get("/task") {
                call.requireDashboardRead()
                val id = call.request.queryParameters["id"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 id"))
                val projectId = call.request.queryParameters["projectId"]
                val detail = snapshotService.getTaskDetail(projectId, id)
                    ?: finishCall(HttpStatus.NotFound.subStatus("任务未登记"))
                finishCall(HttpStatus.OK, detail)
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
                val line = call.request.queryParameters["line"]?.toIntOrNull()
                val doc = projectDocsService.readDocument(project, path, line)
                    ?: finishCall(HttpStatus.NotFound.subStatus("文档不存在"))
                val etag = "\"${doc.contentHash}\""
                if (call.request.header(HttpHeaders.IfNoneMatch) == etag) {
                    call.response.header(HttpHeaders.ETag, etag)
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                call.response.header(HttpHeaders.ETag, etag)
                finishCall(HttpStatus.OK, doc)
            }

            get("/project/overview") {
                call.requireDashboardRead()
                val project = snapshotService.resolveProject(call.request.queryParameters["projectId"])
                    ?: finishCall(HttpStatus.NotFound.subStatus("当前无项目"))
                finishCall(HttpStatus.OK, projectDocsService.readProjectFile(project.id, project.overviewPath))
            }

            get("/project/docs") {
                call.requireDashboardRead()
                val project = snapshotService.resolveProject(call.request.queryParameters["projectId"])
                    ?: finishCall(HttpStatus.NotFound.subStatus("当前无项目"))
                val docs = projectDocsService.listFilesInProject(project.id, "docs", recursive = true)
                    .filter { it.type == WorkspaceEntryType.FILE && it.name != ".keep" }
                finishCall(HttpStatus.OK, docs)
            }

            get("/project/doc/raw") {
                call.requireDashboardRead()
                val project = snapshotService.resolveProject(call.request.queryParameters["projectId"])
                    ?: finishCall(HttpStatus.NotFound.subStatus("当前无项目"))
                val rawPath = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
                val asAttachment = call.request.queryParameters["download"]?.toBooleanStrictOrNull() ?: false
                val (norm, bytes) = projectDocsService.readProjectFileRaw(project.id, rawPath, includeVirtualTargets = true)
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
                val includePrivate = call.getLoginUser() != null
                finishCall(HttpStatus.OK, operationsQueryService.getOperationsSnapshot(includePrivate))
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
                val includePrivate = call.getLoginUser() != null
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
                    includePrivateUserInfo = includePrivate,
                ) ?: finishCall(HttpStatus.NotFound.subStatus("未找到该用户"))
                finishCall(HttpStatus.OK, result)
            }

            get("/queue-metrics") {
                call.requireDashboardRead()
                finishCall(HttpStatus.OK, queueMetricsService.getQueueMetrics())
            }

            route("/events") {
                install(createRouteScopedPlugin("RequireSseDashboardRead") {
                    onCall { call ->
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
