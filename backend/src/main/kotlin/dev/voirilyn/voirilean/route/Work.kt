package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.AcceptanceId.Companion.toAcceptanceIdOrNull
import dev.voirilyn.voirilean.dataClass.DiagnosticId.Companion.toDiagnosticIdOrNull
import dev.voirilyn.voirilean.dataClass.SessionId.Companion.toSessionIdOrNull
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.AcceptanceService
import dev.voirilyn.voirilean.jobs.DiagnosticService
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.plugin.rateLimit.RateLimit
import dev.voirilyn.voirilean.route.utils.agentUser
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getPage
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import dev.voirilyn.voirilean.utils.toEnumOrNull
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import kotlinx.datetime.Clock

fun Route.workRoutes() = authenticate("auth-agent") {
    val cards = getKoin().get<Cards>()
    val sessions = getKoin().get<Sessions>()
    val users = getKoin().get<Users>()
    val diagnostics = getKoin().get<Diagnostics>()
    val acceptances = getKoin().get<Acceptances>()
    val campaigns = getKoin().get<Campaigns>()
    val sourceStore = getKoin().get<SourceStore>()
    val workspaceManager = getKoin().get<WorkspaceManager>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val diagnosticService = getKoin().get<DiagnosticService>()
    val acceptanceService = getKoin().get<AcceptanceService>()
    val workerRegistry = getKoin().get<WorkerRegistry>()

    install(createRouteScopedPlugin("CheckAgentProtocol") {
        onCall { call ->
            val proto = call.request.header("X-Voirilean-Protocol")?.toIntOrNull()
            if (proto != null && proto < systemConfig.minAgentProtocol) {
                finishCall(HttpStatus.VersionTooOld)
            }
        }
    })

    route("work") {
        get("/card/list") {
            call.agentUser
            val (begin, count) = call.getPage(defaultCount = 20, maxCount = 100)
            val statusParam = call.request.queryParameters["status"]
            val statuses = statusParam?.split(',')
                ?.mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toEnumOrNull<CardStatus>() }
                ?.toSet()
            val kind = call.request.queryParameters["kind"]?.toEnumOrNull<CardKind>()
            val group = call.request.queryParameters["group"]?.takeIf { it.isNotBlank() }
            val campaignParam = call.request.queryParameters["campaign"]?.takeIf { it.isNotBlank() }
            val campaignId = if (campaignParam == "current") campaigns.findCurrent()?.id else campaignParam
            val readyOnly = call.request.queryParameters["readyOnly"]?.toBooleanStrictOrNull() ?: false
            val q = call.request.queryParameters["q"]?.take(100)

            val allCards = cards.listAll().associateBy { it.id.value }
            val activeSessions = sessions.listActive()
            val userMap = users.findByIds(activeSessions.map { it.userId }.distinct())
            val activeByCard = activeSessions.associateBy { it.cardId }

            fun isClaimable(card: CardRecord): Boolean {
                if (card.status != CardStatus.READY) return false
                if (activeByCard.containsKey(card.id)) return false
                val depsOk = card.dependsOn.all { allCards[it]?.status?.isTerminalComplete() == true }
                if (!depsOk) return false
                return activeSessions.none { s ->
                    val other = allCards[s.cardId.value] ?: return@none false
                    sessionLifecycle.pathsOverlap(card.ownedPaths, other.ownedPaths)
                }
            }

            if (readyOnly) {
                val filtered = allCards.values
                    .filter {
                        (statuses.isNullOrEmpty() || it.status in statuses) &&
                            (kind == null || it.kind == kind) &&
                            (group == null || it.groupCode == group) &&
                            (campaignId == null || it.campaignId == campaignId) &&
                            (q.isNullOrBlank() || it.id.value.contains(q, true) || it.title.contains(q, true)) &&
                            isClaimable(it)
                    }
                    .sortedWith(compareByDescending<CardRecord> { it.priority }.thenBy { it.id.value })
                val pageList = filtered.drop(begin.toInt()).take(count)
                val dtoList = pageList.map { card ->
                    val act = activeByCard[card.id]
                    CardSummary(
                        id = card.id,
                        title = card.title,
                        kind = card.kind,
                        groupCode = card.groupCode,
                        status = card.status,
                        priority = card.priority,
                        campaignId = card.campaignId,
                        dependsOn = card.dependsOn,
                        ownedPaths = card.ownedPaths,
                        claimable = true,
                        activeSession = act?.let { s ->
                            ActiveSessionBrief(s.id, s.userId, userMap[s.userId]?.username ?: "user#${s.userId}", s.state, s.expiresAt)
                        },
                        updatedAt = card.updatedAt,
                    )
                }
                finishCall(HttpStatus.OK, Slice(filtered.size.toLong(), begin, dtoList))
            }

            val slice = cards.listCards(
                statuses = statuses,
                kind = kind,
                groupCode = group,
                campaignId = campaignId,
                search = q,
                begin = begin,
                count = count,
            )
            val dtoSlice = slice.map { card ->
                val act = activeByCard[card.id]
                CardSummary(
                    id = card.id,
                    title = card.title,
                    kind = card.kind,
                    groupCode = card.groupCode,
                    status = card.status,
                    priority = card.priority,
                    campaignId = card.campaignId,
                    dependsOn = card.dependsOn,
                    ownedPaths = card.ownedPaths,
                    claimable = isClaimable(card),
                    activeSession = act?.let { s ->
                        ActiveSessionBrief(s.id, s.userId, userMap[s.userId]?.username ?: "user#${s.userId}", s.state, s.expiresAt)
                    },
                    updatedAt = card.updatedAt,
                )
            }
            finishCall(HttpStatus.OK, dtoSlice)
        }

        get("/card/{id}") {
            call.agentUser
            val id = call.parameters["id"]?.let(::CardId) ?: finishCall(HttpStatus.BadRequest)
            val card = cards.findById(id) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            val allCards = cards.listAll().associateBy { it.id.value }
            val activeSessions = sessions.listActive()
            val act = activeSessions.firstOrNull { it.cardId == id }
            val actUser = act?.let { users.findById(it.userId) }

            val depsView = card.dependsOn.map { depId ->
                val dep = allCards[depId]
                CardDependencyView(CardId(depId), dep?.title ?: depId, dep?.status ?: CardStatus.PLANNED)
            }
            val missingDeps = depsView.filter { !it.status.isTerminalComplete() }.map { it.id.value }
            val pathConflict = activeSessions.firstOrNull { s ->
                s.cardId != id && (allCards[s.cardId.value]?.let { sessionLifecycle.pathsOverlap(card.ownedPaths, it.ownedPaths) } == true)
            }
            val unclaimableReason = when {
                card.status.isTerminalComplete() -> "任务已完成"
                card.status == CardStatus.ARCHIVED -> "任务已归档"
                act != null -> "已被用户 ${actUser?.username ?: act.userId} 领取"
                missingDeps.isNotEmpty() -> "前置依赖未完成: ${missingDeps.joinToString(", ")}"
                pathConflict != null -> "路径与活跃任务 ${pathConflict.cardId} 重叠"
                card.status != CardStatus.READY -> "任务状态为 ${card.status}"
                else -> null
            }
            finishCall(
                HttpStatus.OK,
                CardDetail(
                    id = card.id,
                    title = card.title,
                    kind = card.kind,
                    groupCode = card.groupCode,
                    status = card.status,
                    priority = card.priority,
                    campaignId = card.campaignId,
                    scope = card.scope,
                    description = card.description,
                    dependsOn = depsView,
                    ownedPaths = card.ownedPaths,
                    deliverables = card.deliverables,
                    notesPaths = card.notesPaths,
                    claimable = unclaimableReason == null,
                    unclaimableReason = unclaimableReason,
                    activeSession = act?.let { s ->
                        ActiveSessionBrief(s.id, s.userId, actUser?.username ?: "user#${s.userId}", s.state, s.expiresAt)
                    },
                    reviewSummary = card.reviewSummary,
                    resultRevisionId = card.resultRevisionId,
                    createdAt = card.createdAt,
                    updatedAt = card.updatedAt,
                )
            )
        }

        post("/session") {
            val user = call.agentUser
            val req = call.receive<CreateSessionRequest>()
            val cardId = CardId(req.cardId.trim())
            val res = sessionLifecycle.createSession(user, cardId)
            finishCall(HttpStatus.Created, res)
        }

        route("/session/{id}") {
            fun RoutingContext.sessionIdParam(): SessionId =
                call.parameters["id"]?.toSessionIdOrNull() ?: finishCall(HttpStatus.BadRequest.subStatus("无效会话 UUID"))

            post("/heartbeat") {
                val user = call.agentUser
                val sid = sessionIdParam()
                finishCall(HttpStatus.OK, sessionLifecycle.heartbeat(user, sid))
            }

            get("/status") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 20).coerceIn(1, 100)
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = false)
                val card = cards.findById(sess.cardId)
                val owner = users.findById(sess.userId)
                var lastAct = sess.lastActivityAt
                var exp = sess.expiresAt
                if (sess.state.isActive()) {
                    val touched = sessionLifecycle.touchSession(sid)
                    lastAct = touched.first
                    exp = touched.second
                }
                val latestMainline = sourceStore.currentPointer().revisionId
                val changed = if (sess.state.isActive()) workspaceManager.listChangedFiles(sess) else emptyList()
                val remaining = if (sess.state.isActive()) (exp - Clock.System.now()).inWholeSeconds.coerceAtLeast(0) else 0L
                val diagViews = diagnosticService.listViewsForSession(sid, limit)
                val accViews = acceptanceService.listViewsForSession(sid, limit)

                finishCall(
                    HttpStatus.OK,
                    SessionStatusView(
                        sessionId = sess.id,
                        cardId = sess.cardId,
                        cardTitle = card?.title ?: sess.cardId.value,
                        userId = sess.userId,
                        username = owner?.username ?: "user#${sess.userId}",
                        state = sess.state,
                        baseRevisionId = sess.baseRevisionId,
                        latestMainlineRevisionId = latestMainline,
                        publishedRevisionId = sess.publishedRevisionId,
                        ownedPaths = card?.ownedPaths ?: emptyList(),
                        changedFiles = changed,
                        lastActivityAt = lastAct,
                        expiresAt = exp,
                        remainingSeconds = remaining,
                        failureReason = sess.failureReason,
                        createdAt = sess.createdAt,
                        finishedAt = sess.finishedAt,
                        diagnostics = diagViews,
                        acceptances = accViews,
                    )
                )
            }

            post("/giveup") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = runCatching { call.receive<GiveUpRequest>() }.getOrNull()
                finishCall(HttpStatus.OK, sessionLifecycle.giveUp(user, sid, req?.reason, workerRegistry))
            }

            post("/refresh") {
                val user = call.agentUser
                val sid = sessionIdParam()
                finishCall(HttpStatus.OK, sessionLifecycle.refresh(user, sid))
            }

            post("/check") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = runCatching { call.receive<CheckRequest>() }.getOrElse { CheckRequest() }
                val res = sessionLifecycle.sessionLocks.withLock(sid) {
                    val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                    sessionLifecycle.touchSession(sid)
                    diagnosticService.submitDiagnostic(user, sess, req)
                }
                finishCall(HttpStatus.Accepted, res)
            }

            post("/finish") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = call.receive<FinishRequest>()
                val res = sessionLifecycle.sessionLocks.withLock(sid) {
                    val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                    sessionLifecycle.touchSession(sid)
                    acceptanceService.submitAcceptance(user, sess, req)
                }
                finishCall(HttpStatus.Accepted, res)
            }

            rateLimit(RateLimit.WorkWrite.rateLimitName) {
                post("/list_files") {
                    val user = call.agentUser
                    val sid = sessionIdParam()
                    val req = runCatching { call.receive<ListFilesRequest>() }.getOrElse { ListFilesRequest() }
                    val res = sessionLifecycle.sessionLocks.withLock(sid) {
                        val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                        sessionLifecycle.touchSession(sid)
                        val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
                        workspaceManager.listFiles(sess, card.ownedPaths, req)
                    }
                    finishCall(HttpStatus.OK, res)
                }

                post("/read_file") {
                    val user = call.agentUser
                    val sid = sessionIdParam()
                    val req = call.receive<ReadFileRequest>()
                    val res = sessionLifecycle.sessionLocks.withLock(sid) {
                        val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                        sessionLifecycle.touchSession(sid)
                        val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
                        workspaceManager.readFile(sess, card.ownedPaths, req)
                    }
                    finishCall(HttpStatus.OK, res)
                }

                post("/write_file") {
                    val user = call.agentUser
                    val sid = sessionIdParam()
                    val req = call.receive<WriteFileRequest>()
                    val res = sessionLifecycle.sessionLocks.withLock(sid) {
                        val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                        if (!sess.state.isEditable()) {
                            finishCall(HttpStatus.InvalidSessionState.subStatus("正在正式验收中，禁止修改文件"))
                        }
                        sessionLifecycle.touchSession(sid)
                        val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
                        workspaceManager.writeFile(sess, card.ownedPaths, req)
                    }
                    finishCall(HttpStatus.OK, res)
                }

                post("/delete_file") {
                    val user = call.agentUser
                    val sid = sessionIdParam()
                    val req = call.receive<DeleteFileRequest>()
                    val res = sessionLifecycle.sessionLocks.withLock(sid) {
                        val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                        if (!sess.state.isEditable()) {
                            finishCall(HttpStatus.InvalidSessionState.subStatus("正在正式验收中，禁止删除文件"))
                        }
                        sessionLifecycle.touchSession(sid)
                        val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
                        workspaceManager.deleteFile(sess, card.ownedPaths, req)
                    }
                    finishCall(HttpStatus.OK, res)
                }

                post("/replace_file") {
                    val user = call.agentUser
                    val sid = sessionIdParam()
                    val req = call.receive<ReplaceFileRequest>()
                    val res = sessionLifecycle.sessionLocks.withLock(sid) {
                        val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                        if (!sess.state.isEditable()) {
                            finishCall(HttpStatus.InvalidSessionState.subStatus("正在正式验收中，禁止替换文件"))
                        }
                        sessionLifecycle.touchSession(sid)
                        val card = cards.findById(sess.cardId) ?: finishCall(HttpStatus.NotFound)
                        workspaceManager.replaceFile(sess, card.ownedPaths, req)
                    }
                    finishCall(HttpStatus.OK, res)
                }
            }

            get("/diagnostic/{diagId}/log") {
                val user = call.agentUser
                val sid = sessionIdParam()
                sessionLifecycle.requireOwnedSession(sid, user, requireActive = false)
                val diagId = call.parameters["diagId"]?.toDiagnosticIdOrNull() ?: finishCall(HttpStatus.BadRequest)
                val diag = diagnostics.findById(diagId) ?: finishCall(HttpStatus.NotFound)
                if (diag.sessionId != sid) finishCall(HttpStatus.NotFound)
                val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0L
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 65536
                finishCall(HttpStatus.OK, diagnosticService.readLogSlice(diag, offset, limit))
            }

            get("/acceptance/{accId}/log") {
                val user = call.agentUser
                val sid = sessionIdParam()
                sessionLifecycle.requireOwnedSession(sid, user, requireActive = false)
                val accId = call.parameters["accId"]?.toAcceptanceIdOrNull() ?: finishCall(HttpStatus.BadRequest)
                val acc = acceptances.findById(accId) ?: finishCall(HttpStatus.NotFound)
                if (acc.sessionId != sid) finishCall(HttpStatus.NotFound)
                val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0L
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 65536
                finishCall(HttpStatus.OK, acceptanceService.readLogSlice(acc, offset, limit))
            }
        }
    }
}
