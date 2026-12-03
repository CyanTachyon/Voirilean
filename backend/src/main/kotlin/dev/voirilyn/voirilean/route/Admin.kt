package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.AcceptanceId.Companion.toAcceptanceIdOrNull
import dev.voirilyn.voirilean.dataClass.DiagnosticId.Companion.toDiagnosticIdOrNull
import dev.voirilyn.voirilean.dataClass.SessionId.Companion.toSessionIdOrNull
import dev.voirilyn.voirilean.dataClass.UserId.Companion.toUserIdOrNull
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getPage
import dev.voirilyn.voirilean.route.utils.requireAdmin
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*

private val cardIdRegex = Regex("^[A-Za-z0-9_-]{1,64}$")

fun Route.adminRoutes() = authenticate("auth-jwt") {
    val cards = getKoin().get<Cards>()
    val campaigns = getKoin().get<Campaigns>()
    val users = getKoin().get<Users>()
    val sessions = getKoin().get<Sessions>()
    val diagnostics = getKoin().get<Diagnostics>()
    val acceptances = getKoin().get<Acceptances>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val snapshotService = getKoin().get<PanelSnapshotService>()

    fun validateOwnedPaths(paths: List<String>) {
        if (paths.isEmpty()) finishCall(HttpStatus.BadRequest.subStatus("ownedPaths 不能为空"))
        for (p in paths) {
            val norm = FileUtils.normalizeRelativePath(p.trimEnd('/'))
            if (norm in fileConfig.protectedPaths) {
                finishCall(HttpStatus.BadRequest.subStatus("受保护路径不能划归任务所有: $p"))
            }
        }
    }

    fun CampaignRecord.toAdminView() = AdminCampaignView(
        id = id,
        title = title,
        goal = goal,
        documentPath = documentPath,
        rootCardIds = rootCardIds,
        gates = gates,
        isCurrent = isCurrent,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    route("api/admin") {
        post("/cards") {
            val admin = call.requireAdmin()
            val req = call.receive<AdminCreateCardRequest>()
            if (!cardIdRegex.matches(req.id)) finishCall(HttpStatus.BadRequest.subStatus("无效任务卡 ID"))
            if (cards.findById(CardId(req.id)) != null) finishCall(HttpStatus.Conflict.subStatus("任务卡 ID 已存在"))
            validateOwnedPaths(req.ownedPaths)

            val allCards = cards.listAll().associateBy { it.id.value }
            val unknownDeps = req.dependsOn.filter { it !in allCards }
            if (unknownDeps.isNotEmpty()) {
                finishCall(HttpStatus.BadRequest.subStatus("未知前置依赖: ${unknownDeps.joinToString(", ")}"))
            }
            val depsDone = req.dependsOn.all { allCards[it]?.status?.isTerminalComplete() == true }
            val initialStatus = if (req.status == CardStatus.READY && !depsDone) CardStatus.BLOCKED else req.status
            val created = cards.create(req, initialStatus, admin.id)
            snapshotService.notifyChanged()
            finishCall(
                HttpStatus.Created,
                CardDetail(
                    id = created.id,
                    title = created.title,
                    kind = created.kind,
                    groupCode = created.groupCode,
                    status = created.status,
                    priority = created.priority,
                    campaignId = created.campaignId,
                    scope = created.scope,
                    description = created.description,
                    dependsOn = created.dependsOn.map { d ->
                        CardDependencyView(CardId(d), allCards[d]?.title ?: d, allCards[d]?.status ?: CardStatus.PLANNED)
                    },
                    ownedPaths = created.ownedPaths,
                    deliverables = created.deliverables,
                    notesPaths = created.notesPaths,
                    claimable = created.status == CardStatus.READY && depsDone,
                    unclaimableReason = if (depsDone) null else "前置依赖未完成",
                    activeSession = null,
                    reviewSummary = created.reviewSummary,
                    resultRevisionId = created.resultRevisionId,
                    createdAt = created.createdAt,
                    updatedAt = created.updatedAt,
                )
            )
        }

        put("/cards/{id}") {
            call.requireAdmin()
            val id = call.parameters["id"]?.let(::CardId) ?: finishCall(HttpStatus.BadRequest)
            val existing = cards.findById(id) ?: finishCall(HttpStatus.NotFound)
            val req = call.receive<AdminUpdateCardRequest>()
            if (req.ownedPaths != null) {
                validateOwnedPaths(req.ownedPaths)
                if (sessions.findActiveByCard(id) != null && req.ownedPaths != existing.ownedPaths) {
                    finishCall(HttpStatus.Conflict.subStatus("任务正在活跃会话中，不能修改 ownedPaths"))
                }
            }
            val updated = cards.updateCard(id, req) ?: finishCall(HttpStatus.NotFound)
            snapshotService.notifyChanged()
            finishCall(HttpStatus.OK, AdminCardStateView(id = updated.id.value, status = updated.status.name))
        }

        delete("/cards/{id}") {
            call.requireAdmin()
            val id = call.parameters["id"]?.let(::CardId) ?: finishCall(HttpStatus.BadRequest)
            if (sessions.findActiveByCard(id) != null) {
                finishCall(HttpStatus.Conflict.subStatus("无法归档正在进行的任务卡"))
            }
            cards.updateStatus(id, CardStatus.ARCHIVED)
            snapshotService.notifyChanged()
            finishCall(HttpStatus.OK, AdminCardStateView(id = id.value, status = CardStatus.ARCHIVED.name))
        }

        get("/campaigns") {
            call.requireAdmin()
            finishCall(HttpStatus.OK, campaigns.listAll().map { it.toAdminView() })
        }

        post("/campaigns") {
            call.requireAdmin()
            val req = call.receive<AdminCampaignRequest>()
            if (!cardIdRegex.matches(req.id)) finishCall(HttpStatus.BadRequest.subStatus("无效攻坚目标 ID"))
            if (req.title.isBlank()) finishCall(HttpStatus.BadRequest.subStatus("攻坚目标标题不能为空"))
            val saved = campaigns.upsert(req)
            snapshotService.notifyChanged()
            finishCall(HttpStatus.OK, saved.toAdminView())
        }

        put("/campaigns/{id}") {
            call.requireAdmin()
            val id = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            if (!cardIdRegex.matches(id)) finishCall(HttpStatus.BadRequest.subStatus("无效攻坚目标 ID"))
            val req = call.receive<AdminCampaignRequest>().copy(id = id)
            if (req.title.isBlank()) finishCall(HttpStatus.BadRequest.subStatus("攻坚目标标题不能为空"))
            val saved = campaigns.upsert(req)
            snapshotService.notifyChanged()
            finishCall(HttpStatus.OK, saved.toAdminView())
        }

        delete("/campaigns/{id}") {
            call.requireAdmin()
            val id = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            if (!campaigns.deleteById(id)) finishCall(HttpStatus.NotFound)
            snapshotService.notifyChanged()
            finishCall(HttpStatus.OK, AdminDeleteCampaignView(id = id, deleted = true))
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
            val target = users.findById(targetId) ?: finishCall(HttpStatus.NotFound)
            val req = call.receive<AdminUpdateUserRequest>()
            val removingAdmin = target.permission == Permission.ADMIN && !target.disabled &&
                ((req.permission != null && req.permission != Permission.ADMIN) || req.disabled == true)
            if (removingAdmin && users.countAdmins() <= 1) {
                finishCall(HttpStatus.Conflict.subStatus("不能降级或禁用最后一个管理员账号"))
            }
            if (admin.id == targetId && req.disabled == true) {
                finishCall(HttpStatus.BadRequest.subStatus("不能禁用自己"))
            }
            val updated = users.updateUserAdmin(targetId, req.permission, req.disabled, req.displayName)
                ?: finishCall(HttpStatus.NotFound)
            finishCall(
                HttpStatus.OK,
                AdminUserView(
                    id = updated.id,
                    username = updated.username,
                    displayName = updated.displayName,
                    email = updated.email,
                    permission = updated.permission,
                    workUuid = updated.workUuid,
                    disabled = updated.disabled,
                    createdAt = updated.createdAt,
                    updatedAt = updated.updatedAt,
                )
            )
        }

        post("/sessions/{id}/force_close") {
            call.requireAdmin()
            val sid = call.parameters["id"]?.toSessionIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = runCatching { call.receive<GiveUpRequest>() }.getOrNull()
            finishCall(HttpStatus.OK, sessionLifecycle.forceCloseByAdmin(sid, req?.reason, workerRegistry))
        }

        post("/jobs/{category}/{id}/cancel") {
            call.requireAdmin()
            val category = call.parameters["category"]?.lowercase()
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val reason = runCatching { call.receive<GiveUpRequest>() }.getOrNull()?.reason ?: "Cancelled by admin"
            when (category) {
                "diagnostic" -> {
                    val id = rawId.toDiagnosticIdOrNull() ?: finishCall(HttpStatus.BadRequest)
                    val diag = diagnostics.findById(id) ?: finishCall(HttpStatus.NotFound)
                    if (diag.state.isTerminal()) finishCall(HttpStatus.Conflict.subStatus("作业已结束"))
                    diag.workerNodeId?.let { workerRegistry.sendCancel(it, diag.id.value, reason) }
                    diagnostics.markFinished(id, DiagnosticState.CANCELLED, 143, reason, diag.buildSeedUsed, null, diag.logExcerpt)
                    finishCall(HttpStatus.OK, AdminCancelJobView(jobId = id.value, state = "CANCELLED"))
                }
                "acceptance" -> {
                    val id = rawId.toAcceptanceIdOrNull() ?: finishCall(HttpStatus.BadRequest)
                    val acc = acceptances.findById(id) ?: finishCall(HttpStatus.NotFound)
                    if (acc.state.isTerminal()) finishCall(HttpStatus.Conflict.subStatus("作业已结束"))
                    acc.workerNodeId?.let { workerRegistry.sendCancel(it, acc.id.value, reason) }
                    acceptances.markFinished(id, AcceptanceState.CANCELLED, 143, reason)
                    finishCall(HttpStatus.OK, AdminCancelJobView(jobId = id.value, state = "CANCELLED"))
                }
                else -> finishCall(HttpStatus.BadRequest.subStatus("category 必须是 diagnostic 或 acceptance"))
            }
        }
    }
}
