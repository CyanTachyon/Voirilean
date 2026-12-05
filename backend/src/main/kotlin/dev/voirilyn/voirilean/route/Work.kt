package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.AcceptanceId.Companion.toAcceptanceIdOrNull
import dev.voirilyn.voirilean.dataClass.DiagnosticId.Companion.toDiagnosticIdOrNull
import dev.voirilyn.voirilean.dataClass.SessionId.Companion.toSessionIdOrNull
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.*
import dev.voirilyn.voirilean.plugin.rateLimit.RateLimit
import dev.voirilyn.voirilean.route.utils.agentUser
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getPage
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.FileUtils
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
    val projects = getKoin().get<Projects>()
    val cards = getKoin().get<Cards>()
    val sessions = getKoin().get<Sessions>()
    val users = getKoin().get<Users>()
    val diagnostics = getKoin().get<Diagnostics>()
    val acceptances = getKoin().get<Acceptances>()
    val sourceStore = getKoin().get<SourceStore>()
    val workspaceManager = getKoin().get<WorkspaceManager>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val diagnosticService = getKoin().get<DiagnosticService>()
    val acceptanceService = getKoin().get<AcceptanceService>()
    val cardSplitService = getKoin().get<CardSplitService>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val snapshotService = getKoin().get<PanelSnapshotService>()

    install(createRouteScopedPlugin("CheckAgentProtocol") {
        onCall { call ->
            val proto = call.request.header("X-Voirilean-Protocol")?.toIntOrNull()
            if (proto != null && proto < systemConfig.minAgentProtocol) {
                finishCall(HttpStatus.VersionTooOld)
            }
        }
    })

    suspend fun resolveProjectOrFail(param: String?): ProjectRecord {
        if (!param.isNullOrBlank()) {
            val pid = param.trim().toProjectIdOrNull()
                ?: finishCall(HttpStatus.BadRequest.subStatus("无效 projectId: $param"))
            return projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: $param"))
        }
        return projects.listAll().firstOrNull()
            ?: finishCall(HttpStatus.NotFound.subStatus("平台中尚无项目，请先由管理员创建项目"))
    }

    route("work") {
        get("/me") {
            val user = call.agentUser
            val projectList = snapshotService.listProjectSummaries()
            val activeForUser = sessions.listActive().filter { it.userId == user.id }
            val myActive = activeForUser.map { s ->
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
            finishCall(HttpStatus.OK, ProjectListResponse(snapshotService.listProjectSummaries()))
        }

        get("/project/{projectId}/docs") {
            call.agentUser
            val project = resolveProjectOrFail(call.parameters["projectId"])
            val entries = workspaceManager.listFilesInProject(
                project.id,
                call.request.queryParameters["dir"] ?: "",
                call.request.queryParameters["recursive"]?.toBooleanStrictOrNull() ?: true,
            )
            finishCall(HttpStatus.OK, entries)
        }

        get("/project/{projectId}/doc") {
            call.agentUser
            val project = resolveProjectOrFail(call.parameters["projectId"])
            val path = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
            val start = call.request.queryParameters["startLine"]?.toIntOrNull()
            val end = call.request.queryParameters["endLine"]?.toIntOrNull()
            finishCall(HttpStatus.OK, workspaceManager.readProjectFile(project.id, path, start, end))
        }

        get("/project/{projectId}/doc/download") {
            call.agentUser
            val project = resolveProjectOrFail(call.parameters["projectId"])
            val path = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
            val (norm, bytes) = workspaceManager.readProjectFileRaw(project.id, path)
            val fileName = norm.substringAfterLast('/')
            call.response.header(HttpHeaders.ContentDisposition, """attachment; filename="${fileName.replace("\"", "_")}"""")
            call.respondBytes(bytes, ContentType.Application.OctetStream)
        }

        post("/cards") {
            val user = call.agentUser
            if (!user.permission.isAdmin() && !user.canCreateCard) {
                finishCall(HttpStatus.Forbidden.subStatus("当前用户未获授权创建任务卡 (canCreateCard=false)"))
            }
            val req = call.receive<AdminCreateCardRequest>()
            val project = projects.findById(req.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            if (!CARD_CODE_REGEX.matches(req.code) || req.code == "GENESIS" || req.code == "TERMINAL") {
                finishCall(HttpStatus.BadRequest.subStatus("无效或保留卡片代号: ${req.code}"))
            }
            if (req.kind == CardKind.GENESIS || req.kind == CardKind.TERMINAL || req.kind == CardKind.SPEC) {
                finishCall(HttpStatus.BadRequest.subStatus("GENESIS / TERMINAL / SPEC 卡片不允许通过此接口创建，请使用 split 或 submit_terminal"))
            }
            if (cards.findByProjectAndCode(project.id, req.code) != null) {
                finishCall(HttpStatus.Conflict.subStatus("卡片代号 '${req.code}' 已存在"))
            }
            val cleanOwned = runCatching { CardGraphValidator.validateOwnedImplPaths(req.ownedPaths, req.code) }
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "ownedPaths 不合法")) }

            if (req.targetCode.isNullOrBlank()) {
                finishCall(HttpStatus.BadRequest.subStatus("自主建卡必须提供非空 Lean targetCode"))
            }
            val targetPath = "src/Targets/${req.code}.lean"
            val scan = SourceChecks.scanTexts(mapOf(targetPath to req.targetCode), jobConfig.forbiddenTokens)
            if (!scan.passed) {
                val v = scan.violations.first()
                finishCall(HttpStatus.BadRequest.subStatus("targetCode 禁止包含 '${v.token}' (line ${v.line})"))
            }

            val allCards = cards.listByProject(project.id).associateBy { it.code }
            val normDeps = req.dependsOn.map { CardId(it.trim()).cardCode() }.distinct()
            val unknownDeps = normDeps.filter { it !in allCards || allCards[it]!!.status.isVoided() }
            if (unknownDeps.isNotEmpty()) {
                finishCall(HttpStatus.BadRequest.subStatus("未知或已作废前置依赖: ${unknownDeps.joinToString(", ")}"))
            }
            val depsDone = normDeps.all { allCards[it]?.status?.isTerminalComplete() == true }
            val initialStatus = if (depsDone) CardStatus.READY else CardStatus.BLOCKED
            val targetSha = FileUtils.sha256Hex(req.targetCode)

            val created = cards.insertCard(
                projectId = project.id,
                code = req.code,
                title = req.title,
                kind = req.kind,
                groupCode = req.groupCode,
                status = initialStatus,
                priority = req.priority,
                scope = req.scope,
                description = req.description,
                dependsOn = normDeps,
                ownedPaths = cleanOwned,
                deliverables = req.deliverables ?: cleanOwned.filter { it.startsWith("src/Impl/") },
                notesPaths = if (req.notesPaths.isEmpty()) listOf("notes/${req.code}.tex") else req.notesPaths,
                targetPath = targetPath,
                targetCode = req.targetCode,
                targetSha256 = targetSha,
                createdBy = user.id,
            )
            snapshotService.notifyChanged(created.projectId)
            finishCall(
                HttpStatus.Created,
                CardSummary(
                    id = created.id,
                    projectId = created.projectId,
                    code = created.code,
                    title = created.title,
                    kind = created.kind,
                    groupCode = created.groupCode,
                    status = created.status,
                    priority = created.priority,
                    dependsOn = created.dependsOn,
                    ownedPaths = created.ownedPaths,
                    targetPath = created.targetPath,
                    targetSha256 = created.targetSha256,
                    splitDepth = created.splitDepth,
                    invalidStatementStreak = created.invalidStatementStreak,
                    claimable = created.status == CardStatus.READY && depsDone,
                    activeSession = null,
                    updatedAt = created.updatedAt,
                )
            )
        }

        get("/card/list") {
            call.agentUser
            val (begin, count) = call.getPage(defaultCount = 20, maxCount = 100)
            val project = resolveProjectOrFail(call.request.queryParameters["projectId"])
            val statusParam = call.request.queryParameters["status"]
            val statuses = statusParam?.split(',')
                ?.mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toEnumOrNull<CardStatus>() }
                ?.toSet()
            val kind = call.request.queryParameters["kind"]?.toEnumOrNull<CardKind>()
            val group = call.request.queryParameters["group"]?.takeIf { it.isNotBlank() }
            val readyOnly = call.request.queryParameters["readyOnly"]?.toBooleanStrictOrNull() ?: false
            val q = call.request.queryParameters["q"]?.take(100)

            val projectCardsList = cards.listByProject(project.id)
            val allCards = projectCardsList.associateBy { it.code }
            val allCardsById = projectCardsList.associateBy { it.id }
            val activeSessions = sessions.listActiveByProject(project.id)
            val userMap = users.findByIds(activeSessions.map { it.userId }.distinct())
            val activeByCard = activeSessions.associateBy { it.cardId }

            fun isClaimable(card: CardRecord): Boolean {
                if (card.status != CardStatus.READY) return false
                if (activeByCard.containsKey(card.id)) return false
                val depsOk = card.dependsOn.all { allCards[CardId(it).cardCode()]?.status?.isTerminalComplete() == true }
                if (!depsOk) return false
                val myImpl = CardGraphValidator.ownedCodePaths(card.ownedPaths)
                return activeSessions.none { s ->
                    val other = allCardsById[s.cardId] ?: return@none false
                    CardGraphValidator.pathsOverlap(myImpl, CardGraphValidator.ownedCodePaths(other.ownedPaths))
                }
            }

            if (readyOnly) {
                val filtered = allCards.values
                    .filter {
                        (statuses.isNullOrEmpty() || it.status in statuses) &&
                            (kind == null || it.kind == kind) &&
                            (group == null || it.groupCode == group) &&
                            (q.isNullOrBlank() || it.code.contains(q, true) || it.title.contains(q, true)) &&
                            isClaimable(it)
                    }
                    .sortedWith(compareByDescending<CardRecord> { it.priority }.thenBy { it.code })
                val pageList = filtered.drop(begin.toInt()).take(count)
                val dtoList = pageList.map { card ->
                    val act = activeByCard[card.id]
                    CardSummary(
                        id = card.id,
                        projectId = card.projectId,
                        code = card.code,
                        title = card.title,
                        kind = card.kind,
                        groupCode = card.groupCode,
                        status = card.status,
                        priority = card.priority,
                        dependsOn = card.dependsOn,
                        ownedPaths = card.ownedPaths,
                        targetPath = card.targetPath,
                        targetSha256 = card.targetSha256,
                        splitDepth = card.splitDepth,
                        invalidStatementStreak = card.invalidStatementStreak,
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
                projectId = project.id,
                statuses = statuses,
                kind = kind,
                groupCode = group,
                search = q,
                begin = begin,
                count = count,
            )
            val dtoSlice = slice.map { card ->
                val act = activeByCard[card.id]
                CardSummary(
                    id = card.id,
                    projectId = card.projectId,
                    code = card.code,
                    title = card.title,
                    kind = card.kind,
                    groupCode = card.groupCode,
                    status = card.status,
                    priority = card.priority,
                    dependsOn = card.dependsOn,
                    ownedPaths = card.ownedPaths,
                    targetPath = card.targetPath,
                    targetSha256 = card.targetSha256,
                    splitDepth = card.splitDepth,
                    invalidStatementStreak = card.invalidStatementStreak,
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
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectIdParam = call.request.queryParameters["projectId"]
            val card = if (rawId.contains(':')) {
                cards.findById(CardId(rawId))
            } else {
                val p = resolveProjectOrFail(projectIdParam)
                cards.findByProjectAndCode(p.id, rawId)
            } ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))

            val allCards = cards.listByProject(card.projectId).associateBy { it.code }
            val activeSessions = sessions.listActiveByProject(card.projectId)
            val act = activeSessions.firstOrNull { it.cardId == card.id }
            val actUser = act?.let { users.findById(it.userId) }

            val depsView = card.dependsOn.map { dep ->
                val code = CardId(dep).cardCode()
                val dc = allCards[code]
                CardDependencyView(dc?.id ?: CardId.of(card.projectId, code), code, dc?.title ?: code, dc?.status ?: CardStatus.PLANNED)
            }
            val missingDeps = depsView.filter { !it.status.isTerminalComplete() }.map { it.code }
            val myImpl = CardGraphValidator.ownedCodePaths(card.ownedPaths)
            val allCardsById = allCards.values.associateBy { it.id }
            val pathConflict = activeSessions.firstOrNull { s ->
                s.cardId != card.id &&
                    allCardsById[s.cardId]?.let { other ->
                        CardGraphValidator.pathsOverlap(myImpl, CardGraphValidator.ownedCodePaths(other.ownedPaths))
                    } == true
            }
            val unclaimableReason = when {
                card.status.isTerminalComplete() -> "任务已完成"
                card.status.isVoided() -> "任务已作废 (${card.status})"
                card.status == CardStatus.PENDING_APPROVAL -> "TERMINAL 卡片等待审批 (PENDING_APPROVAL)"
                card.status == CardStatus.NEEDS_HUMAN_REVIEW -> "卡片等待人工介入 (NEEDS_HUMAN_REVIEW)"
                act != null -> "已被用户 ${actUser?.username ?: act.userId} 领取"
                missingDeps.isNotEmpty() -> "前置依赖未完成: ${missingDeps.joinToString(", ")}"
                pathConflict != null -> "路径与活跃任务 ${pathConflict.cardId.cardCode()} 重叠"
                card.status != CardStatus.READY -> "任务状态为 ${card.status}"
                else -> null
            }
            finishCall(
                HttpStatus.OK,
                CardDetail(
                    id = card.id,
                    projectId = card.projectId,
                    code = card.code,
                    title = card.title,
                    kind = card.kind,
                    groupCode = card.groupCode,
                    status = card.status,
                    priority = card.priority,
                    scope = card.scope,
                    description = card.description,
                    dependsOn = depsView,
                    ownedPaths = card.ownedPaths,
                    deliverables = card.deliverables,
                    notesPaths = card.notesPaths,
                    targetPath = card.targetPath,
                    targetCode = card.targetCode,
                    targetSha256 = card.targetSha256,
                    splitDepth = card.splitDepth,
                    createdBySplitId = card.createdBySplitId,
                    invalidStatementStreak = card.invalidStatementStreak,
                    claimable = unclaimableReason == null,
                    unclaimableReason = unclaimableReason,
                    activeSession = act?.let { s ->
                        ActiveSessionBrief(s.id, s.userId, actUser?.username ?: "user#${s.userId}", s.state, s.expiresAt)
                    },
                    feedbacks = sessionLifecycle.loadFeedbackViews(card.id),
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
            val res = sessionLifecycle.createSession(user, req.projectId, req.cardId.trim())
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
                val latestMainline = sourceStore.currentPointer(sess.projectId).revisionId
                val changed = if (sess.state.isActive()) {
                    sessionLifecycle.sessionLocks.withLock(sid) {
                        workspaceManager.listChangedFiles(sess, card?.targetPath?.let(::setOf) ?: emptySet())
                    }
                } else emptyList()
                val remaining = if (sess.state.isActive()) (exp - Clock.System.now()).inWholeSeconds.coerceAtLeast(0) else 0L
                val diagViews = diagnosticService.listViewsForSession(sid, limit)
                val accViews = acceptanceService.listViewsForSession(sid, limit)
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
                val req = runCatching { call.receive<GiveUpRequest>() }.getOrElse { GiveUpRequest() }
                finishCall(HttpStatus.OK, sessionLifecycle.giveUp(user, sid, req, workerRegistry))
            }

            post("/split") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = call.receive<SplitCardRequest>()
                val res = sessionLifecycle.sessionLocks.withLock(sid) {
                    val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                    sessionLifecycle.touchSession(sid)
                    cardSplitService.submitSplit(user, sess, req) { lock ->
                        workerRegistry.hasOnlineReadyWorker(lock, requireAcceptance = false)
                    }
                }
                finishCall(HttpStatus.Accepted, res)
            }

            post("/submit_terminal") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val req = call.receive<SubmitTerminalRequest>()
                val res = sessionLifecycle.sessionLocks.withLock(sid) {
                    val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
                    sessionLifecycle.touchSession(sid)
                    cardSplitService.submitTerminal(user, sess, req) { lock ->
                        workerRegistry.hasOnlineReadyWorker(lock, requireAcceptance = false)
                    }
                }
                finishCall(HttpStatus.Accepted, res)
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
                        workspaceManager.listFiles(sess, card.ownedPaths, req, card.kind)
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
                        workspaceManager.readFile(sess, card.ownedPaths, req, card.kind)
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
                        workspaceManager.writeFile(sess, card.ownedPaths, req, card.kind)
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
                        workspaceManager.deleteFile(sess, card.ownedPaths, req, card.kind)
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
                        workspaceManager.replaceFile(sess, card.ownedPaths, req, card.kind)
                    }
                    finishCall(HttpStatus.OK, res)
                }
            }

            get("/diagnostic/{diagId}/log") {
                val user = call.agentUser
                val sid = sessionIdParam()
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = false)
                if (sess.state.isActive()) sessionLifecycle.touchSession(sid)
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
                val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = false)
                if (sess.state.isActive()) sessionLifecycle.touchSession(sid)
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
