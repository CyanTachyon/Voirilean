package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.JobId.Companion.toJobIdOrNull
import dev.voirilyn.voirilean.dataClass.SessionId.Companion.toSessionIdOrNull
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.*
import dev.voirilyn.voirilean.plugin.rateLimit.RateLimit
import dev.voirilyn.voirilean.route.utils.agentUser
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getPage
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import dev.voirilyn.voirilean.utils.toEnumOrNull
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.datetime.Clock

fun Route.workRoutes() = authenticate("auth-agent") {
    val cards = getKoin().get<Cards>()
    val sessions = getKoin().get<Sessions>()
    val users = getKoin().get<Users>()
    val jobs = getKoin().get<Jobs>()
    val sourceStore = getKoin().get<SourceStore>()
    val workspaceManager = getKoin().get<WorkspaceManager>()
    val projectService = getKoin().get<ProjectService>()
    val projectDocsService = getKoin().get<ProjectDocsService>()
    val cardService = getKoin().get<CardService>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val jobService = getKoin().get<JobService>()
    val jobLogStore = getKoin().get<JobLogStore>()
    val cardSplitService = getKoin().get<CardSplitService>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val jobDispatcher = getKoin().get<JobDispatcher>()

    install(createRouteScopedPlugin("CheckAgentProtocol") {
        onCall { call ->
            val rawHeader = call.request.header("X-Voirilean-Protocol")?.trim()
            val proto = if (rawHeader.isNullOrEmpty()) {
                1
            } else {
                rawHeader.toIntOrNull()
                    ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 X-Voirilean-Protocol 请求头"))
            }
            if (proto < systemConfig.minAgentProtocol) {
                finishCall(HttpStatus.VersionTooOld)
            }
        }
    })

    route("work") {
        get("/me") {
            val user = call.agentUser
            val projectList = projectService.listProjectSummaries()
            val myActive = sessions.listActive().filter { it.userId == user.id }.map { s ->
                AgentActiveSessionBrief(
                    sessionId = s.id,
                    projectId = s.projectId,
                    cardId = s.cardId,
                    cardCode = s.cardId.cardCode(),
                    state = s.state,
                    expiresAt = s.expiresAt,
                )
            }
            finishCall(
                HttpStatus.OK,
                AgentWhoAmIResponse(
                    username = user.username,
                    displayName = user.displayName,
                    permission = user.permission,
                    canCreateCard = user.canCreateCard,
                    canSplitCard = user.canSplitCard,
                    canApproveTerminal = user.canApproveTerminal,
                    activeSessions = myActive,
                    projects = projectList,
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

            post("/heartbeat") {
                val user = call.agentUser
                finishCall(HttpStatus.OK, sessionLifecycle.heartbeat(user, sessionIdParam()))
            }

            get("/status") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 20).coerceIn(1, 100)
                val initialSess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = false)
                if (initialSess.state.isActive()) {
                    sessionLifecycle.touchSession(sid)
                }
                // Fetch jobs before re-reading session so any terminal job transition committed atomically
                // with a session state update (e.g. REVIEW -> VALIDATION_FAILED/COMPLETED) is reflected in sess.
                val jobViews = jobService.listViewsForSession(sid, limit)
                val sess = sessions.findById(sid) ?: initialSess
                val card = cards.findById(sess.cardId)
                val owner = users.findById(sess.userId)
                val latestMainline = sourceStore.currentRevision(sess.projectId).id
                val changed = if (sess.state.isActive()) {
                    workspaceManager.listChangedFiles(sess, card?.targetPath?.let(::setOf) ?: emptySet())
                } else emptyList()
                val remaining = if (sess.state.isActive()) (sess.expiresAt - Clock.System.now()).inWholeSeconds.coerceAtLeast(0) else 0L
                val feedbacks = if (card != null) sessionLifecycle.loadFeedbackViews(card.id) else emptyList()

                finishCall(
                    HttpStatus.OK,
                    SessionStatusView(
                        sessionId = sess.id,
                        projectId = sess.projectId,
                        cardId = sess.cardId,
                        cardCode = card?.code ?: sess.cardId.cardCode(),
                        cardTitle = card?.title ?: sess.cardId.value,
                        cardKind = card?.kind ?: CardKind.PROOF,
                        userId = sess.userId,
                        username = owner?.username ?: "user#${sess.userId}",
                        state = sess.state,
                        baseRevisionId = sess.baseRevisionId,
                        latestMainlineRevisionId = latestMainline,
                        publishedRevisionId = sess.publishedRevisionId,
                        ownedPaths = card?.ownedPaths ?: emptyList(),
                        targetPath = card?.targetPath,
                        notesPaths = card?.notesPaths ?: emptyList(),
                        changedFiles = changed,
                        feedbacks = feedbacks,
                        lastActivityAt = sess.lastActivityAt,
                        expiresAt = sess.expiresAt,
                        remainingSeconds = remaining,
                        failureReason = sess.failureReason,
                        createdAt = sess.createdAt,
                        finishedAt = sess.finishedAt,
                        jobs = jobViews,
                    )
                )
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
                sessionLifecycle.touchSession(sid)
                val res = cardSplitService.submitSplit(user, sess, req) { lock ->
                    workerRegistry.hasOnlineReadyWorker(lock, requireAcceptance = false)
                }
                jobDispatcher.wake()
                finishCall(HttpStatus.Accepted, res)
            }

            post("/submit_terminal") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = call.receive<SubmitTerminalRequest>()
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                sessionLifecycle.touchSession(sid)
                val res = cardSplitService.submitTerminal(user, sess, req) { lock ->
                    workerRegistry.hasOnlineReadyWorker(lock, requireAcceptance = false)
                }
                jobDispatcher.wake()
                finishCall(HttpStatus.Accepted, res)
            }

            post("/refresh") {
                val user = call.agentUser
                finishCall(HttpStatus.OK, sessionLifecycle.refresh(user, sessionIdParam()))
            }

            post("/check") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = runCatching { call.receive<CheckRequest>() }.getOrElse { CheckRequest() }
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                sessionLifecycle.touchSession(sid)
                val res = jobService.submitCheck(user, sess, req)
                if (res.jobId != null) jobDispatcher.wake()
                val status = if (res.jobId == null) HttpStatus.OK else HttpStatus.Accepted
                finishCall(status, res)
            }

            post("/finish") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = call.receive<FinishRequest>()
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                sessionLifecycle.touchSession(sid)
                val res = jobService.submitAcceptance(user, sess, req)
                jobDispatcher.wake()
                finishCall(HttpStatus.Accepted, res)
            }

            rateLimit(RateLimit.WorkWrite.rateLimitName) {
                post("/list_files") {
                    val user = call.agentUser
                    val sid = sessionIdParam()
                    val req = runCatching { call.receive<ListFilesRequest>() }.getOrElse { ListFilesRequest() }
                    val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                    sessionLifecycle.touchSession(sid)
                    val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
                    finishCall(HttpStatus.OK, workspaceManager.listFiles(sess, card, req))
                }

                post("/read_file") {
                    val user = call.agentUser
                    val sid = sessionIdParam()
                    val req = call.receive<ReadFileRequest>()
                    val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                    sessionLifecycle.touchSession(sid)
                    val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
                    finishCall(HttpStatus.OK, workspaceManager.readFile(sess, card, req))
                }

                post("/write_file") {
                    val user = call.agentUser
                    val sid = sessionIdParam()
                    val req = call.receive<WriteFileRequest>()
                    val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                    if (!sess.state.isEditable()) {
                        finishCall(HttpStatus.InvalidSessionState.subStatus("正在正式验收中，禁止修改文件"))
                    }
                    sessionLifecycle.touchSession(sid)
                    val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
                    finishCall(HttpStatus.OK, workspaceManager.writeFile(sess, card, req))
                }

                post("/delete_file") {
                    val user = call.agentUser
                    val sid = sessionIdParam()
                    val req = call.receive<DeleteFileRequest>()
                    val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                    if (!sess.state.isEditable()) {
                        finishCall(HttpStatus.InvalidSessionState.subStatus("正在正式验收中，禁止删除文件"))
                    }
                    sessionLifecycle.touchSession(sid)
                    val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
                    finishCall(HttpStatus.OK, workspaceManager.deleteFile(sess, card, req))
                }

                post("/replace_file") {
                    val user = call.agentUser
                    val sid = sessionIdParam()
                    val req = call.receive<ReplaceFileRequest>()
                    val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                    if (!sess.state.isEditable()) {
                        finishCall(HttpStatus.InvalidSessionState.subStatus("正在正式验收中，禁止替换文件"))
                    }
                    sessionLifecycle.touchSession(sid)
                    val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
                    finishCall(HttpStatus.OK, workspaceManager.replaceFile(sess, card, req))
                }
            }

            get("/job/{jobId}/log") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = false)
                if (sess.state.isActive()) sessionLifecycle.touchSession(sid)
                val jobId = call.parameters["jobId"]?.toJobIdOrNull() ?: finishCall(HttpStatus.BadRequest)
                val job = jobs.findSummaryById(jobId) ?: finishCall(HttpStatus.NotFound)
                if (job.sessionId != sid) finishCall(HttpStatus.NotFound)
                val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0L
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 65536
                finishCall(HttpStatus.OK, jobLogStore.readLogSlice(job, offset, limit))
            }
        }
    }
}
