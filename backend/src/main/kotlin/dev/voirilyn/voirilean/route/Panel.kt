package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dashboard.OperationsService
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.route.utils.finishCall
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

    authenticate("auth-jwt", optional = true) {
        route("api") {
            get("/snapshot") {
                val overview = call.request.queryParameters["view"] == "overview"
                val snap = snapshotService.getSnapshot(overview)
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
                val snap = snapshotService.getSnapshot(overview = false)
                val node = snap.nodes.find { it.id == id } ?: finishCall(HttpStatus.NotFound.subStatus("任务未登记"))
                finishCall(HttpStatus.OK, TaskDetailResponse(snap.fingerprint, node))
            }

            get("/module") {
                val id = call.request.queryParameters["id"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 id"))
                val snap = snapshotService.getSnapshot(overview = false)
                val mod = snap.modules.find { it.id == id } ?: finishCall(HttpStatus.NotFound.subStatus("模块未登记"))
                finishCall(HttpStatus.OK, mod)
            }

            get("/module-search") {
                val q = (call.request.queryParameters["q"] ?: "").trim().lowercase()
                if (q.length > 200) finishCall(HttpStatus.BadRequest.subStatus("搜索词过长"))
                val snap = snapshotService.getSnapshot(overview = false)
                val ids = if (q.isEmpty()) emptyList() else snap.modules.filter { mod ->
                    mod.declarations.any { d -> (d.name + " " + d.signature).lowercase().contains(q) }
                }.map { it.id }
                finishCall(HttpStatus.OK, ModuleSearchResponse(snap.fingerprint, q, ids))
            }

            get("/document") {
                val path = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path"))
                val line = call.request.queryParameters["line"]?.toIntOrNull()
                val doc = snapshotService.readDocument(path, line) ?: finishCall(HttpStatus.NotFound.subStatus("文档不存在"))
                val etag = "\"${doc.fingerprint}\""
                if (call.request.header(HttpHeaders.IfNoneMatch) == etag) {
                    call.response.header(HttpHeaders.ETag, etag)
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                call.response.header(HttpHeaders.ETag, etag)
                finishCall(HttpStatus.OK, doc)
            }

            get("/operations") {
                finishCall(HttpStatus.OK, operationsService.getOperationsSnapshot())
            }

            get("/leaderboard") {
                finishCall(HttpStatus.OK, operationsService.getLeaderboard())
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
