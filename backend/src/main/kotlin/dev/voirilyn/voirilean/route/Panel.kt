package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dashboard.OperationsService
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Cards
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sse.*
import io.ktor.sse.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

fun Route.panelRoutes() {
    val snapshotService = getKoin().get<PanelSnapshotService>()
    val operationsService = getKoin().get<OperationsService>()
    val workspaceManager = getKoin().get<WorkspaceManager>()
    val cards = getKoin().get<Cards>()

    authenticate("auth-jwt", optional = true) {
        route("api") {
            get("/projects") {
                finishCall(HttpStatus.OK, ProjectListResponse(snapshotService.listProjectSummaries()))
            }

            get("/snapshot") {
                val overview = call.request.queryParameters["view"] == "overview"
                val projectId = call.request.queryParameters["projectId"]
                val snap = snapshotService.getSnapshot(projectId, overview)
                val etag = "\"${if (overview) "overview-" else ""}${snap.fingerprint}\""
                if (call.request.header(HttpHeaders.IfNoneMatch) == etag) {
                    call.response.header(HttpHeaders.ETag, etag)
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                call.response.header(HttpHeaders.ETag, etag)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                finishCall(HttpStatus.OK, snap)
            }

            get("/task") {
                val id = call.request.queryParameters["id"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 id"))
                val projectId = call.request.queryParameters["projectId"]
                val snap = snapshotService.getSnapshot(projectId, overview = false)
                val node = snap.nodes.find { it.id == id } ?: finishCall(HttpStatus.NotFound.subStatus("任务未登记"))
                finishCall(HttpStatus.OK, TaskDetailResponse(snap.fingerprint, node))
            }

            get("/module") {
                val id = call.request.queryParameters["id"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 id"))
                val projectId = call.request.queryParameters["projectId"]
                val snap = snapshotService.getSnapshot(projectId, overview = false)
                val mod = snap.modules.find { it.id == id } ?: finishCall(HttpStatus.NotFound.subStatus("模块未登记"))
                finishCall(HttpStatus.OK, mod)
            }

            get("/module-search") {
                val q = (call.request.queryParameters["q"] ?: "").trim().lowercase()
                if (q.length > 200) finishCall(HttpStatus.BadRequest.subStatus("搜索词过长"))
                val projectId = call.request.queryParameters["projectId"]
                val snap = snapshotService.getSnapshot(projectId, overview = false)
                val ids = if (q.isEmpty()) emptyList() else snap.modules.filter { mod ->
                    mod.declarations.any { d -> (d.name + " " + d.signature).lowercase().contains(q) }
                }.map { it.id }
                finishCall(HttpStatus.OK, ModuleSearchResponse(snap.fingerprint, q, ids))
            }

            get("/document") {
                val path = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path"))
                val projectId = call.request.queryParameters["projectId"]
                val line = call.request.queryParameters["line"]?.toIntOrNull()
                val doc = snapshotService.readDocument(projectId, path, line)
                    ?: finishCall(HttpStatus.NotFound.subStatus("文档不存在"))
                val etag = "\"${doc.fingerprint}\""
                if (call.request.header(HttpHeaders.IfNoneMatch) == etag) {
                    call.response.header(HttpHeaders.ETag, etag)
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                call.response.header(HttpHeaders.ETag, etag)
                finishCall(HttpStatus.OK, doc)
            }

            get("/project/overview") {
                val project = snapshotService.resolveProject(call.request.queryParameters["projectId"])
                    ?: finishCall(HttpStatus.NotFound.subStatus("当前无项目"))
                val doc = workspaceManager.readProjectFile(project.id, project.overviewPath)
                finishCall(HttpStatus.OK, doc)
            }

            get("/project/files") {
                val project = snapshotService.resolveProject(call.request.queryParameters["projectId"])
                    ?: finishCall(HttpStatus.NotFound.subStatus("当前无项目"))
                val entries = workspaceManager.listAllProjectFilesWithTargets(project.id, cards.listByProject(project.id))
                finishCall(HttpStatus.OK, entries)
            }

            get("/project/docs") {
                val project = snapshotService.resolveProject(call.request.queryParameters["projectId"])
                    ?: finishCall(HttpStatus.NotFound.subStatus("当前无项目"))
                val docs = workspaceManager.listFilesInProject(project.id, "docs", recursive = true)
                    .filter { it.type == WorkspaceEntryType.FILE && it.name != ".keep" }
                finishCall(HttpStatus.OK, docs)
            }

            get("/project/doc/raw") {
                val project = snapshotService.resolveProject(call.request.queryParameters["projectId"])
                    ?: finishCall(HttpStatus.NotFound.subStatus("当前无项目"))
                val rawPath = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
                val asAttachment = call.request.queryParameters["download"]?.toBooleanStrictOrNull() ?: false
                val normReq = FileUtils.normalizeRelativePath(rawPath)
                val (norm, bytes) = runCatching { workspaceManager.readProjectFileRaw(project.id, normReq) }.getOrElse { err ->
                    if (normReq.startsWith("src/Targets/") && normReq.endsWith(".lean")) {
                        val code = normReq.removePrefix("src/Targets/").removeSuffix(".lean")
                        val targetCode = cards.findByProjectAndCode(project.id, code)?.targetCode
                        if (targetCode != null) {
                            normReq to targetCode.toByteArray(Charsets.UTF_8)
                        } else throw err
                    } else throw err
                }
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
                call.response.header(HttpHeaders.ContentDisposition, """$dispType; filename="${fileName.replace("\"", "_")}"""")
                call.respondBytes(bytes, contentType)
            }

            get("/operations") {
                finishCall(HttpStatus.OK, operationsService.getOperationsSnapshot())
            }

            get("/leaderboard") {
                val projectId = call.request.queryParameters["projectId"]
                val scope = call.request.queryParameters["scope"]
                finishCall(HttpStatus.OK, operationsService.getLeaderboard(projectId, scope))
            }

            get("/leaderboard/{userId}/tasks") {
                val rawUid = call.parameters["userId"]?.toIntOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 userId"))
                val projectId = call.request.queryParameters["projectId"]
                val scope = call.request.queryParameters["scope"]
                val page = call.request.queryParameters["page"]?.toIntOrNull() ?: 1
                val pageSize = call.request.queryParameters["pageSize"]?.toIntOrNull() ?: 20
                val result = operationsService.getLeaderboardUserTasks(UserId(rawUid), projectId, scope, page, pageSize)
                    ?: finishCall(HttpStatus.NotFound.subStatus("未找到该用户"))
                finishCall(HttpStatus.OK, result)
            }

            get("/queue-observations") {
                finishCall(HttpStatus.OK, operationsService.getQueueObservations())
            }

            get("/queue-performance") {
                finishCall(HttpStatus.OK, operationsService.getQueuePerformance())
            }

            sse("/events") {
                val initial = snapshotService.getSnapshot(overview = true)
                send(ServerSentEvent(data = """{"revision":"${initial.fingerprint}"}""", event = "revision", id = initial.fingerprint))

                val keepAlive = launch {
                    while (isActive) {
                        delay(25_000)
                        send(ServerSentEvent(comments = "keepalive"))
                    }
                }
                try {
                    snapshotService.revisionUpdates.collect {
                        val snap = snapshotService.getSnapshot(overview = true)
                        send(ServerSentEvent(data = """{"revision":"${snap.fingerprint}"}""", event = "revision", id = snap.fingerprint))
                    }
                } finally {
                    keepAlive.cancel()
                }
            }
        }
    }
}
