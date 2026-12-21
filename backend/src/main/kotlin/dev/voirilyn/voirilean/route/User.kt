package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.JwtAuth
import dev.voirilyn.voirilean.config.mcpConfig
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.ProjectAdmins
import dev.voirilyn.voirilean.database.Sessions
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.mcp.McpOAuthService
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.loginUser
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import dev.voirilyn.voirilean.workspace.WorkerBundlePlatform
import dev.voirilyn.voirilean.workspace.WorkerBundleService
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun Route.userRoutes() = authenticate("auth-jwt") {
    val users = getKoin().get<Users>()
    val projectAdmins = getKoin().get<ProjectAdmins>()
    val sessions = getKoin().get<Sessions>()
    val workerNodes = getKoin().get<WorkerNodes>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val workerBundleService = getKoin().get<WorkerBundleService>()
    val mcpOAuthService = getKoin().get<McpOAuthService>()

    suspend fun suggestUniqueNodeName(userId: UserId): String {
        val existing = workerNodes.listByOwner(userId).map { it.nodeName }.toHashSet()
        var idx = 1
        while ("worker-$idx" in existing) idx++
        return "worker-$idx"
    }

    route("api/user") {
        get("/me") {
            val u = call.loginUser
            val activeSessions = sessions.countActiveByUser(u.id)
            val nodesCount = workerNodes.countByOwner(u.id)
            val adminProjects = projectAdmins.listProjectIdsByUser(u.id)
            val mcpCfg = mcpConfig
            val mcpToken = if (mcpCfg.enabled && mcpCfg.allowSecretUrl) users.ensureMcpToken(u.id) else null
            val mcpProfile = UserMcpProfile(
                enabled = mcpCfg.enabled,
                allowOAuth = mcpCfg.allowOAuth,
                allowSecretUrl = mcpCfg.allowSecretUrl,
                oauthUrl = if (mcpCfg.enabled && mcpCfg.allowOAuth) mcpOAuthService.resourceUrl() else null,
                secretUrl = if (mcpCfg.enabled && mcpCfg.allowSecretUrl && mcpToken != null) mcpOAuthService.secretUrlFor(mcpToken) else null,
                mcpToken = mcpToken,
            )
            finishCall(
                HttpStatus.OK,
                UserProfile(
                    id = u.id,
                    username = u.username,
                    displayName = u.displayName,
                    email = u.email,
                    permission = u.permission,
                    canCreateProject = u.permission.isAdmin() || u.canCreateProject,
                    workUuid = u.workUuid,
                    activeSessionsCount = activeSessions,
                    workerNodesCount = nodesCount,
                    adminProjectIds = adminProjects,
                    mcp = mcpProfile,
                )
            )
        }

        post("/password") {
            val u = call.loginUser
            val req = call.receive<ChangePasswordRequest>()
            if (req.newPassword.length < 6) {
                finishCall(HttpStatus.BadRequest.subStatus("新密码长度至少 6 位"))
            }
            val rec = users.findById(u.id) ?: finishCall(HttpStatus.NotFound)
            val passwordOk = withContext(Dispatchers.Default) {
                JwtAuth.verifyPassword(req.oldPassword, rec.passwordHash)
            }
            if (!passwordOk) {
                finishCall(HttpStatus.PasswordError.subStatus("原密码不正确"))
            }
            users.changePassword(u.id, req.newPassword)
            mcpOAuthService.revokeAllForUser(u.id)
            val (token, _) = JwtAuth.makeToken(u.id)
            finishCall(HttpStatus.OK, ChangePasswordResponse(token))
        }

        post("/uuid/reset") {
            val u = call.loginUser
            val newUuid = users.resetWorkUuid(u.id)
            jobDispatcher.disconnectOwnerWorkers(u.id, "Work UUID rotated")
            finishCall(HttpStatus.OK, ResetUuidResponse(newUuid))
        }

        post("/mcp-token/reset") {
            val u = call.loginUser
            val newToken = users.resetMcpToken(u.id)
            val secretUrl = if (mcpConfig.enabled && mcpConfig.allowSecretUrl) {
                mcpOAuthService.secretUrlFor(newToken)
            } else {
                null
            }
            finishCall(HttpStatus.OK, ResetMcpTokenResponse(mcpToken = newToken, secretUrl = secretUrl))
        }

        post("/mcp-oauth/revoke-all") {
            val u = call.loginUser
            val revoked = mcpOAuthService.revokeAllForUser(u.id)
            finishCall(HttpStatus.OK, RevokeMcpOAuthResponse(revokedCount = revoked))
        }

        get("/worker-bundle/status") {
            val u = call.loginUser
            val suggested = suggestUniqueNodeName(u.id)
            finishCall(HttpStatus.OK, workerBundleService.statusForUser(suggested))
        }

        post("/worker-bundle/prepare") {
            val u = call.loginUser
            if (!systemConfig.workerBundle.enabled) {
                finishCall(HttpStatus.Forbidden.subStatus("服务端未启用算力节点打包下载"))
            }
            val rawPlatform = call.request.queryParameters["platform"]?.trim()?.takeIf { it.isNotEmpty() }
            val platform = if (rawPlatform != null) {
                val parsed = WorkerBundlePlatform.fromId(rawPlatform)
                    ?: finishCall(HttpStatus.BadRequest.subStatus("不支持的平台: $rawPlatform"))
                if (!workerBundleService.isPlatformEnabled(parsed)) {
                    finishCall(HttpStatus.BadRequest.subStatus("该平台未启用: $rawPlatform"))
                }
                parsed
            } else {
                null
            }
            workerBundleService.triggerPrepare(platform)
            val suggested = suggestUniqueNodeName(u.id)
            finishCall(HttpStatus.Accepted, workerBundleService.statusForUser(suggested))
        }

        get("/worker-bundle.zip") {
            val u = call.loginUser
            if (!systemConfig.workerBundle.enabled) {
                finishCall(HttpStatus.Forbidden.subStatus("服务端未启用算力节点打包下载"))
            }
            val rawPlatform = call.request.queryParameters["platform"]?.trim()?.takeIf { it.isNotEmpty() } ?: "jar-only"
            val platform = WorkerBundlePlatform.fromId(rawPlatform)
                ?: finishCall(HttpStatus.BadRequest.subStatus("不支持的平台: $rawPlatform"))
            if (!workerBundleService.isPlatformEnabled(platform)) {
                finishCall(HttpStatus.BadRequest.subStatus("该平台未启用: $rawPlatform"))
            }
            val requestedNodeName = call.request.queryParameters["nodeName"]?.trim()?.takeIf { it.isNotEmpty() }
            val nodeName = requestedNodeName ?: suggestUniqueNodeName(u.id)
            if (!NODE_NAME_REGEX.matches(nodeName)) {
                finishCall(HttpStatus.BadRequest.subStatus("节点名称仅支持 1~64 位字母、数字、下划线、点或连字符"))
            }
            if (workerBundleService.resolveWorkerJar() == null) {
                finishCall(HttpStatus.ServiceUnavailable.subStatus("服务端未能定位当前运行的 voirilean.jar，请在 central.yaml 配置 system.workerBundle.workerJarPath"))
            }
            if (platform.includesJre && workerBundleService.cachedJreZip(platform) == null) {
                workerBundleService.triggerPrepare(platform)
                finishCall(HttpStatus.Conflict.subStatus("平台 ${platform.label} 的 OpenJDK 17 JRE 正在后台下载准备中，请稍候重试（或暂选通用精简版）"))
            }
            call.response.header(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(
                    ContentDisposition.Parameters.FileName,
                    "voirilean-worker-$nodeName-${platform.id}.zip"
                ).toString()
            )
            call.response.header(HttpHeaders.CacheControl, "no-store")
            workerBundleService.estimateBundleBytes(platform)?.takeIf { it > 0L }?.let { est ->
                call.response.header("X-Estimated-Content-Length", est.toString())
            }
            call.respondOutputStream(ContentType.Application.Zip, HttpStatusCode.OK) {
                withContext(Dispatchers.IO) {
                    workerBundleService.streamWorkerBundleZip(u, platform, nodeName, this@respondOutputStream)
                }
            }
        }
    }
}
