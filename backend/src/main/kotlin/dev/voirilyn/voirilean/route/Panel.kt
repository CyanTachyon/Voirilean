package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dashboard.LeaderboardService
import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dashboard.QueueMetricsService
import dev.voirilyn.voirilean.dashboard.UsageStatsService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Cards
import dev.voirilyn.voirilean.database.Jobs
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.jobs.CardService
import dev.voirilyn.voirilean.jobs.JobAttemptProgressTracker
import dev.voirilyn.voirilean.jobs.JobService
import dev.voirilyn.voirilean.jobs.ProjectDependencyService
import dev.voirilyn.voirilean.jobs.ProjectService
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.route.utils.*
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import dev.voirilyn.voirilean.utils.toEnumOrNull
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

internal suspend fun ApplicationCall.respondProjectDocRaw(
    snapshotService: PanelSnapshotService,
    projectDocsService: ProjectDocsService,
) {
    val project = snapshotService.resolveProject(request.queryParameters["projectId"])
        ?: finishCall(HttpStatus.NotFound.subStatus("当前无项目"))
    val rawPath = request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
    val asAttachment = request.queryParameters["download"]?.toBooleanStrictOrNull() ?: false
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
    response.header("X-Content-Type-Options", "nosniff")
    if (ext == "svg") response.header("Content-Security-Policy", "sandbox; default-src 'none'; style-src 'unsafe-inline'")
    response.header(HttpHeaders.ContentDisposition, """${if (asAttachment) "attachment" else "inline"}; filename="${fileName.replace("\"", "_")}"""")
    respondBytes(bytes, contentType)
}

fun Route.panelRoutes() {
    val snapshotService = getKoin().get<PanelSnapshotService>()
    val projectService = getKoin().get<ProjectService>()
    val projectDependencyService = getKoin().get<ProjectDependencyService>()
    val cardService = getKoin().get<CardService>()
    val operationsQueryService = getKoin().get<OperationsQueryService>()
    val queueMetricsService = getKoin().get<QueueMetricsService>()
    val leaderboardService = getKoin().get<LeaderboardService>()
    val usageStatsService = getKoin().get<UsageStatsService>()
    val projectDocsService = getKoin().get<ProjectDocsService>()
    val jobService = getKoin().get<JobService>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val projects = getKoin().get<Projects>()
    val cards = getKoin().get<Cards>()
    val jobs = getKoin().get<Jobs>()
    val jobLogStore = getKoin().get<JobLogStore>()
    val progressTracker = getKoin().get<JobAttemptProgressTracker>()

    authenticate("auth-jwt") {
        post("api/cards/{id}/approve") {
            val (rawId, projectId) = call.cardLookupParams()
            val req = runCatching { call.receive<AdminApproveTerminalRequest>() }.getOrElse { AdminApproveTerminalRequest() }
            cardService.approveTerminal(call.loginUser, rawId, projectId, req)
            finishCall(HttpStatus.OK)
        }

        post("api/jobs/{id}/cancel") {
            val jobId = call.reqId("id", String::toJobIdOrNull, "无效作业 UUID")
            val req = runCatching { call.receive<ReasonRequest>() }.getOrNull()
            val res = jobService.cancelJob(call.loginUser, jobId, expectedSessionId = null, reason = req?.reason)
            jobDispatcher.wake()
            finishCall(HttpStatus.OK, res)
        }
    }

    authenticate("auth-jwt", optional = true) {
        route("api") {
            get("/projects") {
                call.requireDashboardRead()
                finishCall(HttpStatus.OK, ProjectListResponse(projectService.listProjectSummaries()))
            }

            get("/pulse") {
                call.requireDashboardRead()
                finishCall(HttpStatus.OK, operationsQueryService.getGlobalPulse())
            }

            route("/projects/{id}") {
                suspend fun RoutingContext.requireExistingProject(): ProjectRecord {
                    call.requireDashboardRead()
                    val pid = call.reqId("id", String::toProjectIdOrNull, "无效 projectId")
                    return projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                }

                get("/cards") {
                    val project = requireExistingProject()
                    val rawStatus = call.request.queryParameters["status"]?.trim()?.takeIf { it.isNotEmpty() }
                    val statusFilter = rawStatus?.let {
                        it.toEnumOrNull<CardStatus>() ?: finishCall(HttpStatus.BadRequest.subStatus("无效 status 参数: $it"))
                    }
                    finishCall(HttpStatus.OK, cards.listProjectCardItems(project.id, statusFilter))
                }

                get("/files") {
                    val project = requireExistingProject()
                    finishCall(HttpStatus.OK, projectDocsService.listAllProjectFilesWithTargets(project.id, editableDocs = true))
                }

                get("/admins") { finishCall(HttpStatus.OK, projectService.listProjectAdmins(requireExistingProject().id)) }
                get("/dependencies") { finishCall(HttpStatus.OK, projectDependencyService.listProjectDependencies(requireExistingProject().id)) }
            }

            route("/cards/{id}") {
                get("/approval-context") {
                    call.requireDashboardRead()
                    val (rawId, projectId) = call.cardLookupParams()
                    finishCall(HttpStatus.OK, cardService.getApprovalContext(rawId, projectId))
                }

                get("/detail") {
                    call.requireDashboardRead()
                    val (rawId, projectId) = call.cardLookupParams()
                    finishCall(HttpStatus.OK, cardService.getPanelCardDetail(rawId, projectId))
                }
            }

            get("/sessions/{id}") {
                call.requireDashboardRead()
                finishCall(HttpStatus.OK, sessionLifecycle.getPanelSessionDetail(call.reqId("id", String::toSessionIdOrNull, "无效会话 UUID")))
            }

            route("/jobs/{id}") {
                fun RoutingContext.requireJobId(): JobId {
                    call.requireDashboardRead()
                    return call.reqId("id", String::toJobIdOrNull, "无效作业 UUID")
                }

                get("/detail") { finishCall(HttpStatus.OK, operationsQueryService.getPanelJobDetail(requireJobId())) }

                get("/log") {
                    val jobId = requireJobId()
                    val summary = jobs.findSummaryById(jobId) ?: finishCall(HttpStatus.NotFound.subStatus("作业不存在"))
                    val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0L
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 65536
                    finishCall(HttpStatus.OK, jobLogStore.readLogSlice(summary, offset, limit, progressTracker.resolvePhase(summary.id.value, summary.state)))
                }
            }

            get("/snapshot") {
                call.requireDashboardRead()
                val omitModules = call.request.queryParameters["omitModules"]?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: false
                val ctx = snapshotService.resolveSnapshotContext(call.request.queryParameters["projectId"], omitModules)
                if (call.request.header(HttpHeaders.IfNoneMatch) == ctx.etag) {
                    call.response.header(HttpHeaders.ETag, ctx.etag)
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                val snap = snapshotService.getSnapshot(ctx, omitModules)
                val responseEtag = snapshotService.formatEtag(ctx.project?.id?.value, snap.stateVersion, ctx.workerReadinessKey, omitModules)
                call.response.header(HttpHeaders.ETag, responseEtag)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                finishCall(HttpStatus.OK, snap)
            }

            get("/module") {
                call.requireDashboardRead()
                val id = call.request.queryParameters["id"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 id"))
                val mod = snapshotService.getModuleDetail(call.request.queryParameters["projectId"], id)
                    ?: finishCall(HttpStatus.NotFound.subStatus("模块未登记"))
                finishCall(HttpStatus.OK, mod)
            }

            get("/module-search") {
                call.requireDashboardRead()
                val q = (call.request.queryParameters["q"] ?: "").trim()
                if (q.length > 200) finishCall(HttpStatus.BadRequest.subStatus("搜索词过长"))
                finishCall(HttpStatus.OK, snapshotService.searchModules(call.request.queryParameters["projectId"], q))
            }

            get("/document") {
                call.requireDashboardRead()
                val path = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path"))
                val project = snapshotService.resolveProject(call.request.queryParameters["projectId"])
                    ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                val (etag, doc) = projectDocsService.readDocument(project, path, call.request.header(HttpHeaders.IfNoneMatch))
                    ?: finishCall(HttpStatus.NotFound.subStatus("文档不存在"))
                call.response.header(HttpHeaders.ETag, etag)
                if (doc == null) { call.respond(HttpStatusCode.NotModified); return@get }
                finishCall(HttpStatus.OK, doc)
            }

            get("/project/doc/raw") {
                call.requireDashboardRead()
                call.respondProjectDocRaw(snapshotService, projectDocsService)
            }

            get("/operations") {
                call.requireDashboardRead()
                val projectId = call.request.queryParameters["projectId"]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    raw.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 projectId"))
                }
                finishCall(HttpStatus.OK, operationsQueryService.getOperationsSnapshot(projectId))
            }

            get("/operations/history") {
                call.requireDashboardRead()
                val q = call.request.queryParameters
                val (begin, count) = call.getPage(defaultCount = 50, maxCount = 200)
                val projectId = q["projectId"]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    raw.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 projectId"))
                }
                val lane = (q["lane"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "all").also {
                    if (it !in setOf("all", "acceptance", "typecheck", "diagnostic", "formal", "other")) {
                        finishCall(HttpStatus.BadRequest.subStatus("无效的 lane 参数: $it"))
                    }
                }
                val state = (q["state"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "all").also {
                    if (it !in setOf("all", "succeeded", "failed", "cancelled")) {
                        finishCall(HttpStatus.BadRequest.subStatus("无效的 state 参数: $it"))
                    }
                }
                val domino = when (val raw = q["domino"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "all") {
                    "all" -> null
                    "true" -> true
                    "false" -> false
                    else -> finishCall(HttpStatus.BadRequest.subStatus("无效的 domino 参数: $raw"))
                }
                val search = q["q"]?.trim()?.takeIf { it.isNotEmpty() }?.also {
                    if (it.length > 200) finishCall(HttpStatus.BadRequest.subStatus("搜索词过长"))
                }
                finishCall(
                    HttpStatus.OK,
                    operationsQueryService.getOperationsHistory(begin, count, projectId, lane, state, domino, search),
                )
            }

            get("/leaderboard") {
                call.requireDashboardRead()
                finishCall(
                    HttpStatus.OK,
                    leaderboardService.getLeaderboard(
                        call.request.queryParameters["projectId"],
                        call.request.queryParameters["scope"],
                        call.getLoginUser() != null,
                    ),
                )
            }

            get("/leaderboard/compute") {
                call.requireDashboardRead()
                finishCall(HttpStatus.OK, leaderboardService.getComputeLeaderboard())
            }

            get("/leaderboard/{userId}/tasks") {
                call.requireDashboardRead()
                val userId = call.reqId("userId", String::toUserIdOrNull, "无效的 userId")
                val (begin, count) = call.getPage(defaultCount = 20, maxCount = 100)
                val result = leaderboardService.getLeaderboardUserTasks(
                    userId = userId,
                    projectIdParam = call.request.queryParameters["projectId"],
                    scopeParam = call.request.queryParameters["scope"],
                    begin = begin,
                    count = count,
                ) ?: finishCall(HttpStatus.NotFound.subStatus("未找到该用户"))
                finishCall(HttpStatus.OK, result)
            }

            get("/queue-metrics") {
                call.requireDashboardRead()
                finishCall(HttpStatus.OK, queueMetricsService.getQueueMetrics())
            }

            get("/stats/usage") {
                call.requireDashboardRead()
                val q = call.request.queryParameters
                val gran = q["granularity"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                if (gran != null && gran !in setOf("hour", "day", "week")) finishCall(HttpStatus.BadRequest.subStatus("无效的 granularity 参数: $gran"))
                val endAt = q["endAt"]?.trim()?.takeIf { it.isNotEmpty() }?.let { it.toLongOrNull()?.takeIf { v -> v > 0L } ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 endAt 参数")) }
                val tzOffset = q["tzOffset"]?.trim()?.takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 tzOffset 参数")) }
                val userId = q["userId"]?.trim()?.takeIf { it.isNotEmpty() }?.let { it.toUserIdOrNull() ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 userId 参数")) }
                val projectId = q["projectId"]?.trim()?.takeIf { it.isNotEmpty() }?.let { it.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 projectId 参数")) }
                val tableScope = q["tableScope"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                if (tableScope != null && tableScope !in setOf("window", "all")) finishCall(HttpStatus.BadRequest.subStatus("无效的 tableScope 参数: $tableScope"))
                finishCall(HttpStatus.OK, usageStatsService.getUsageStats(gran, q["range"], endAt, tzOffset, userId, q["model"]?.trim()?.takeIf { it.isNotEmpty() }?.take(128), projectId, tableScope))
            }

            route("/events") {
                install(createRouteScopedPlugin("RequireSseDashboardRead") {
                    on(AuthenticationChecked) { call -> call.requireDashboardRead() }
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
                            sendMutex.withLock { send(ServerSentEvent(comments = "keepalive")) }
                        }
                    }
                    try {
                        snapshotService.revisionUpdates.collect { ev ->
                            val matchesProject = ev.eventType != "project_changed" ||
                                targetProjectId == null || ev.projectId == null || ev.projectId == targetProjectId
                            if (matchesProject) {
                                val data = ev.rawJson ?: run {
                                    val pidJson = ev.projectId?.let { ""","projectId":"$it"""" } ?: ""
                                    """{"revision":"${ev.revision}"$pidJson}"""
                                }
                                sendMutex.withLock { send(ServerSentEvent(data = data, event = ev.eventType, id = ev.revision)) }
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
