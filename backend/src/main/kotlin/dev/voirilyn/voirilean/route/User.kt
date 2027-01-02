package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.JwtAuth
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.EmailCodeVerifyResult
import dev.voirilyn.voirilean.database.ProjectAdmins
import dev.voirilyn.voirilean.database.Sessions
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.mail.EmailService
import dev.voirilyn.voirilean.plugin.rateLimit.RateLimit
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.loginUser
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import dev.voirilyn.voirilean.workspace.WorkerBundlePlatform
import dev.voirilyn.voirilean.workspace.WorkerBundleService
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.ratelimit.*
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
    val snapshotService = getKoin().get<PanelSnapshotService>()
    val workerBundleService = getKoin().get<WorkerBundleService>()
    val emailService = getKoin().get<EmailService>()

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
            val base = systemConfig.publicBaseUrl.trim().trimEnd('/')
            val mcpToken = users.findById(u.id)?.mcpToken ?: finishCall(HttpStatus.NotFound)
            val mcpProfile = UserMcpProfile(
                mcpUrl = "$base/api/mcp",
                secretUrl = "$base/api/mcp/$mcpToken",
            )
            finishCall(
                HttpStatus.OK,
                u.copy(
                    canCreateProject = u.permission.isAdmin() || u.canCreateProject,
                    activeSessionsCount = activeSessions,
                    workerNodesCount = nodesCount,
                    adminProjectIds = adminProjects,
                    mcp = mcpProfile,
                )
            )
        }

        patch("/profile") {
            val u = call.loginUser
            val req = call.receive<UpdateProfileRequest>()
            val displayName = req.displayName.trim()
            if (displayName.isEmpty() || displayName.length > 64) {
                finishCall(HttpStatus.BadRequest.subStatus("显示名称长度须在 1-64 个字符之间"))
            }
            val updated = users.updateDisplayName(u.id, displayName) ?: finishCall(HttpStatus.NotFound)
            val adminProjects = projectAdmins.listProjectIdsByUser(u.id)
            finishCall(HttpStatus.OK, updated.toAuthUser(adminProjects))
        }

        suspend fun validateChangeEmail(userId: UserId, rawNewEmail: String, password: String): String {
            val newEmail = EmailService.normalizeEmail(rawNewEmail)
                ?: finishCall(HttpStatus.BadRequest.subStatus("新邮箱格式不合法"))
            val rec = users.findById(userId) ?: finishCall(HttpStatus.NotFound)
            if (newEmail == rec.email) {
                finishCall(HttpStatus.BadRequest.subStatus("新邮箱与当前邮箱相同"))
            }
            val passwordOk = withContext(Dispatchers.Default) { JwtAuth.verifyPassword(password, rec.passwordHash) }
            if (!passwordOk) {
                finishCall(HttpStatus.PasswordError.subStatus("当前密码不正确"))
            }
            if (users.findByEmail(newEmail) != null) {
                finishCall(HttpStatus.DuplicateAccount.subStatus("该邮箱已被其他账号使用"))
            }
            return newEmail
        }

        rateLimit(RateLimit.EmailSend.rateLimitName) {
            post("/email/send-code") {
                val u = call.loginUser
                val req = call.receive<SendChangeEmailCodeRequest>()
                val newEmail = validateChangeEmail(u.id, req.newEmail, req.password)
                val cooldown = mapEmailErrors { emailService.issueAndSendCode(newEmail, EmailCodePurpose.CHANGE_EMAIL, u.id) }
                finishCall(HttpStatus.OK, EmailCodeSentResponse(cooldown, "验证码已发送至新邮箱，10 分钟内有效"))
            }
        }

        post("/email") {
            val u = call.loginUser
            val req = call.receive<ChangeEmailRequest>()
            val code = req.code.trim().ifEmpty { finishCall(HttpStatus.BadRequest.subStatus("请输入邮箱验证码")) }
            val newEmail = validateChangeEmail(u.id, req.newEmail, req.password)
            val verified = emailService.verifyAndConsume(newEmail, EmailCodePurpose.CHANGE_EMAIL, code, u.id)
            if (verified !is EmailCodeVerifyResult.Verified) finishCall(HttpStatus.BadRequest.subStatus(verified.errorMessage()))
            catchUniqueViolation("该邮箱已被其他账号使用") { users.updateEmail(u.id, newEmail) ?: finishCall(HttpStatus.NotFound) }
            finishCall(HttpStatus.OK, mapOf("email" to newEmail))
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
            val (token, _) = JwtAuth.makeToken(u.id)
            finishCall(HttpStatus.OK, mapOf("token" to token))
        }

        post("/uuid/reset") {
            val u = call.loginUser
            users.resetWorkUuid(u.id)
            finishCall(HttpStatus.OK)
        }

        post("/mcp-token/reset") {
            val u = call.loginUser
            users.resetMcpToken(u.id)
            finishCall(HttpStatus.OK)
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
            val node = workerNodes.findOrCreateForBundle(u.id, nodeName)
            val workerToken = node.authToken ?: error("Worker node ${node.id} missing authToken")
            snapshotService.notifyWorkersChanged()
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
                    workerBundleService.streamWorkerBundleZip(workerToken, platform, nodeName, this@respondOutputStream)
                }
            }
        }
    }
}
