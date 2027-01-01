package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.JwtAuth
import dev.voirilyn.voirilean.agent.AgentSidecarClient
import dev.voirilyn.voirilean.config.AdminSettingsView
import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.config.McpServerConfig
import dev.voirilyn.voirilean.config.agentCentralConfig
import dev.voirilyn.voirilean.config.requireHttpUrl
import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.AdvisoryLockKey
import dev.voirilyn.voirilean.database.ProjectAdmins
import dev.voirilyn.voirilean.database.SqlDatabase
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.advisoryXactLock
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.jobs.CardService
import dev.voirilyn.voirilean.jobs.JobService
import dev.voirilyn.voirilean.jobs.ProjectDependencyService
import dev.voirilyn.voirilean.jobs.ProjectService
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.mail.EmailService
import dev.voirilyn.voirilean.mail.EmailServiceException
import dev.voirilyn.voirilean.route.utils.*
import dev.voirilyn.voirilean.source.GitMirrorService
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun resolveAdminInboxScope(
    actor: AuthUser,
    listManagedProjectIds: suspend (UserId) -> List<ProjectId>,
): Set<ProjectId>? {
    if (actor.permission.isAdmin()) return null
    val managed = listManagedProjectIds(actor.id)
    if (managed.isEmpty()) {
        finishCall(HttpStatus.AdminRequired.subStatus("需要全局管理员或至少一个项目的项目管理员权限"))
    }
    return managed.toSet()
}

internal fun Route.registerAdminInboxRoute(
    listManagedProjectIds: suspend (UserId) -> List<ProjectId>,
    loadInbox: suspend (Set<ProjectId>?) -> AdminInboxResponse,
) {
    get("/inbox") {
        val managedProjectIds = resolveAdminInboxScope(call.loginUser, listManagedProjectIds)
        finishCall(HttpStatus.OK, loadInbox(managedProjectIds))
    }
}

fun Route.adminRoutes() = authenticate("auth-jwt") {
    val projectAdmins = getKoin().get<ProjectAdmins>()
    val users = getKoin().get<Users>()
    val projectService = getKoin().get<ProjectService>()
    val projectDependencyService = getKoin().get<ProjectDependencyService>()
    val projectDocsService = getKoin().get<ProjectDocsService>()
    val gitMirrorService = getKoin().get<GitMirrorService>()
    val cardService = getKoin().get<CardService>()
    val jobService = getKoin().get<JobService>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val emailService = getKoin().get<EmailService>()
    val panelSnapshotService = getKoin().get<PanelSnapshotService>()
    val operationsQueryService = getKoin().get<OperationsQueryService>()

    route("api/admin") {
        registerAdminInboxRoute(projectAdmins::listProjectIdsByUser, operationsQueryService::getAdminInbox)
        post("/projects") {
            val actor = call.loginUser
            if (!actor.permission.isAdmin() && !actor.canCreateProject) {
                finishCall(HttpStatus.AdminRequired.subStatus("需要全局管理员或「允许新建项目」权限"))
            }
            finishCall(HttpStatus.Created, projectService.createProject(actor, call.receive()))
        }

        route("/projects/{id}") {
            suspend fun RoutingContext.requireManagedProjectId(): ProjectId =
                call.reqId("id", String::toProjectIdOrNull).also { call.requireProjectAdmin(it, projectAdmins) }

            patch("/config") {
                val pid = requireManagedProjectId()
                finishCall(HttpStatus.OK, projectService.updateProjectConfig(pid, call.receive(), call.loginUser))
            }

            get("/git") { finishCall(HttpStatus.OK, gitMirrorService.getGitView(requireManagedProjectId())) }
            put("/git") { finishCall(HttpStatus.OK, gitMirrorService.updateGitConfig(requireManagedProjectId(), call.receive())) }
            post("/git/sync") { finishCall(HttpStatus.OK, gitMirrorService.manualSync(requireManagedProjectId())) }

            registerProjectDocMutationRoutes("/docs", projectDocsService) { requireManagedProjectId() }

            get("/admin-candidates") {
                val pid = requireManagedProjectId()
                finishCall(HttpStatus.OK, projectService.searchProjectAdminCandidates(pid, call.request.queryParameters["q"] ?: ""))
            }

            post("/admins") {
                val pid = requireManagedProjectId()
                finishCall(HttpStatus.OK, projectService.addProjectAdmin(call.loginUser, pid, call.receive()))
            }

            delete("/admins/{userId}") {
                val pid = requireManagedProjectId()
                finishCall(HttpStatus.OK, projectService.removeProjectAdmin(pid, call.reqId("userId", String::toUserIdOrNull)))
            }

            post("/dependencies") {
                val pid = requireManagedProjectId()
                finishCall(HttpStatus.OK, projectDependencyService.adminUpsertDependency(call.loginUser, pid, call.receive()))
            }

            delete("/dependencies/{depProjectId}") {
                val pid = requireManagedProjectId()
                val depPid = call.reqId("depProjectId", String::toProjectIdOrNull, "无效 depProjectId")
                val force = call.request.queryParameters["force"]?.toBooleanStrictOrNull() ?: false
                finishCall(HttpStatus.OK, projectDependencyService.adminRemoveDependency(call.loginUser, pid, depPid, force))
            }

            post("/dependency-requests/{reqId}/review") {
                val pid = requireManagedProjectId()
                val reqId = call.reqId("reqId", String::toDependencyRequestIdOrNull, "无效依赖申请 UUID")
                finishCall(HttpStatus.OK, projectDependencyService.reviewDependencyRequest(call.loginUser, pid, reqId, call.receive()))
            }

            post("/rebuild") {
                val pid = requireManagedProjectId()
                val req = runCatching { call.receive<PendingRebuildPayload>() }.getOrElse { PendingRebuildPayload() }
                val res = jobService.submitProjectRebuild(call.loginUser, pid, clean = req.clean)
                jobDispatcher.wake()
                finishCall(HttpStatus.Created, res)
            }
        }

        post("/cards") {
            val req = call.receive<AdminCreateCardRequest>()
            val actor = call.requireProjectAdmin(req.projectId, projectAdmins)
            finishCall(HttpStatus.Created, cardService.createCard(actor, req, isAdmin = true))
        }

        post("/cards/{id}/rollback") {
            val (rawId, projectId) = call.cardLookupParams()
            val req = runCatching { call.receive<AdminRollbackDecisionRequest>() }.getOrElse { AdminRollbackDecisionRequest("reopen") }
            cardService.rollbackOrReopenCard(call.loginUser, rawId, projectId, req)
            finishCall(HttpStatus.OK)
        }

        post("/cards/{id}/status") {
            val (rawId, projectId) = call.cardLookupParams()
            finishCall(HttpStatus.OK, cardService.adminMarkCardStatus(call.loginUser, rawId, projectId, call.receive()))
        }

        get("/users") {
            call.requireAdmin()
            val (begin, count) = call.getPage(defaultCount = 20, maxCount = 100)
            val slice = users.listUsers(begin, count)
            val adminMap = projectAdmins.listProjectIdsByUsers(slice.list.map { it.id })
            finishCall(HttpStatus.OK, slice.map { it.toAdminView(adminMap[it.id].orEmpty()) })
        }

        patch("/users/{id}") {
            val admin = call.requireAdmin()
            val targetId = call.reqId("id", String::toUserIdOrNull)
            val req = call.receive<AdminUpdateUserRequest>()
            if (admin.id == targetId && req.disabled == true) finishCall(HttpStatus.BadRequest.subStatus("不能禁用自己"))
            val normalizedEmail = req.email?.let { EmailService.normalizeEmail(it) ?: finishCall(HttpStatus.BadRequest.subStatus("邮箱格式不合法")) }
            val hashedPassword = req.newPassword?.let { pwd ->
                if (pwd.length < 6) finishCall(HttpStatus.BadRequest.subStatus("新密码长度至少 6 位"))
                withContext(Dispatchers.Default) { JwtAuth.encryptPassword(pwd) }
            }
            val updated = catchUniqueViolation("该邮箱已被其他账号使用") {
                SqlDatabase.tx {
                    advisoryXactLock(AdvisoryLockKey.USER_ADMIN_UPDATE)
                    val target = users.findById(targetId) ?: finishCall(HttpStatus.NotFound)
                    val removingAdmin = target.permission == Permission.ADMIN && !target.disabled &&
                        ((req.permission != null && req.permission != Permission.ADMIN) || req.disabled == true)
                    if (removingAdmin && users.countAdmins() <= 1) finishCall(HttpStatus.Conflict.subStatus("不能降级或禁用最后一个管理员账号"))
                    users.updateUserAdmin(targetId, req.permission, req.disabled, req.canCreateProject, normalizedEmail, hashedPassword)
                        ?: finishCall(HttpStatus.NotFound)
                }
            }
            if (updated.disabled) jobDispatcher.disconnectOwnerWorkers(targetId, "User disabled by admin")
            finishCall(HttpStatus.OK, updated.toAdminView(projectAdmins.listProjectIdsByUser(updated.id)))
        }

        post("/mail/test") {
            call.requireAdmin()
            val to = EmailService.normalizeEmail(call.receive<AdminTestMailRequest>().to)
                ?: finishCall(HttpStatus.BadRequest.subStatus("收件邮箱格式不合法"))
            try {
                emailService.sendTestEmail(to)
            } catch (e: EmailServiceException) {
                finishCall(e.status.subStatus(e.message))
            } catch (e: Exception) {
                finishCall(HttpStatus.ServiceUnavailable.subStatus("测试邮件发送失败：${e.message ?: e::class.simpleName}"))
            }
            finishCall(HttpStatus.OK)
        }

        get("/settings") {
            call.requireAdmin()
            finishCall(HttpStatus.OK, ConfigLoader.central.toAdminSettingsView())
        }

        put("/settings") {
            call.requireAdmin()
            val req = call.receive<AdminSettingsView>()
            val prevSys = ConfigLoader.central.system
            val prevAgent = ConfigLoader.central.agent
            val updated = ConfigLoader.updateCentral { it.applyAdminSettings(req) }
            if (prevSys.publicBaseUrl != updated.system.publicBaseUrl || prevSys.workerBundle != updated.system.workerBundle) {
                panelSnapshotService.notifyWorkersChanged()
            }
            if (prevAgent.proxyUrl != updated.agent.proxyUrl || prevAgent.noProxy != updated.agent.noProxy) {
                getKoin().get<AgentSidecarClient>().restartIfIdle()
            }
            finishCall(HttpStatus.OK, updated.toAdminSettingsView())
        }

        post("/mcp/test") {
            call.requireAdmin()
            val raw = call.receive<McpServerConfig>()
            val url = runCatching { requireHttpUrl(raw.url, "MCP 地址", trimTrailingSlash = false) }
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "MCP 地址不合法")) }
            val storedHeaders = agentCentralConfig.mcpServers.firstOrNull { it.name == raw.name.trim() }?.headers.orEmpty()
            val merged = raw.copy(name = raw.name.trim().ifEmpty { "test" }, url = url, headers = raw.mergeStoredHeaders(storedHeaders))
            val res = getKoin().get<AgentSidecarClient>().testMcpServer(merged, agentCentralConfig.allowPrivateBaseUrl)
            finishCall(HttpStatus.OK, res)
        }

        post("/sessions/{id}/force_close") {
            val sid = call.reqId("id", String::toSessionIdOrNull)
            val req = runCatching { call.receive<ReasonRequest>() }.getOrNull()
            finishCall(HttpStatus.OK, sessionLifecycle.forceCloseByAdmin(call.loginUser, sid, req?.reason))
        }
    }
}
