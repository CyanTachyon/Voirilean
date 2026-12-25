package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.JwtAuth
import dev.voirilyn.voirilean.config.authConfig
import dev.voirilyn.voirilean.config.mailConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.EmailCodeVerifyResult
import dev.voirilyn.voirilean.database.ProjectAdmins
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.mail.EmailService
import dev.voirilyn.voirilean.mail.EmailServiceException
import dev.voirilyn.voirilean.plugin.rateLimit.RateLimit
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.exceptions.ExposedSQLException

private val usernameRegex = Regex("^[A-Za-z0-9_.-]{3,64}$")
private val DUMMY_BCRYPT_HASH: String by lazy { JwtAuth.encryptPassword("voirilean-dummy-timing-guard") }

internal fun EmailCodeVerifyResult.errorMessage(): String = when (this) {
    is EmailCodeVerifyResult.Verified -> ""
    EmailCodeVerifyResult.ExpiredOrMissing -> "验证码不存在或已过期，请重新获取"
    EmailCodeVerifyResult.TooManyAttempts -> "验证码错误次数过多，已作废，请重新获取"
    EmailCodeVerifyResult.Invalid -> "邮箱验证码不正确"
}

internal inline fun <T> mapEmailErrors(block: () -> T): T = try {
    block()
} catch (e: EmailServiceException) {
    finishCall(if (e.status == HttpStatus.TooManyRequests) e.status.copy(message = e.message ?: e.status.message) else e.status.subStatus(e.message))
}

internal inline fun <T> catchUniqueViolation(message: String, block: () -> T): T = try {
    block()
} catch (e: ExposedSQLException) {
    if (e.sqlState == "23505") finishCall(HttpStatus.DuplicateAccount.subStatus(message))
    throw e
}

fun Route.authRoutes() = route("api/auth") {
    val users = getKoin().get<Users>()
    val projectAdmins = getKoin().get<ProjectAdmins>()
    val emailService = getKoin().get<EmailService>()

    get("/config") {
        finishCall(HttpStatus.OK, AuthSiteConfig(authConfig.allowSelfRegister, authConfig.inviteCodeEnabled))
    }

    rateLimit(RateLimit.EmailSend.rateLimitName) {
        post("/email/send-code") {
            val req = call.receive<SendAuthEmailCodeRequest>()
            val email = EmailService.normalizeEmail(req.email) ?: finishCall(HttpStatus.BadRequest.subStatus("邮箱格式不合法"))
            when (req.purpose) {
                EmailCodePurpose.REGISTER -> {
                    if (!authConfig.allowSelfRegister) finishCall(HttpStatus.InviteCodeInvalid.subStatus("当前已关闭自主注册"))
                    if (!authConfig.isInviteCodeValid(req.inviteCode?.trim())) finishCall(HttpStatus.InviteCodeInvalid)
                    if (users.findByEmail(email) != null) finishCall(HttpStatus.DuplicateAccount.subStatus("该邮箱已被注册"))
                    val cooldown = mapEmailErrors { emailService.issueAndSendCode(email, EmailCodePurpose.REGISTER) }
                    finishCall(HttpStatus.OK, EmailCodeSentResponse(cooldown, "验证码已发送，10 分钟内有效"))
                }
                EmailCodePurpose.RESET_PASSWORD -> {
                    if (!mailConfig.isConfigured()) finishCall(HttpStatus.ServiceUnavailable.subStatus("系统邮箱尚未配置，请联系管理员"))
                    val target = users.findByEmail(email)
                    if (target != null && !target.disabled) {
                        runCatching { emailService.issueAndSendCode(email, EmailCodePurpose.RESET_PASSWORD, target.id, call.application) }
                    }
                    finishCall(HttpStatus.OK, EmailCodeSentResponse(EmailService.COOLDOWN_SECONDS, "若该邮箱已注册，验证码已发送，10 分钟内有效"))
                }
                EmailCodePurpose.CHANGE_EMAIL -> finishCall(HttpStatus.BadRequest.subStatus("换绑邮箱请使用已登录接口"))
            }
        }
    }

    rateLimit(RateLimit.AuthRegister.rateLimitName) {
        post("/register") {
            if (!authConfig.allowSelfRegister) finishCall(HttpStatus.InviteCodeInvalid.subStatus("当前已关闭自主注册"))
            val req = call.receive<RegisterRequest>()
            val username = req.username.trim()
            if (!usernameRegex.matches(username)) finishCall(HttpStatus.BadRequest.subStatus("用户名格式不合法（需 3-64 位字母数字或 _.-）"))
            if (req.password.length < 6) finishCall(HttpStatus.BadRequest.subStatus("密码长度至少 6 位"))
            if (!authConfig.isInviteCodeValid(req.inviteCode?.trim())) finishCall(HttpStatus.InviteCodeInvalid)
            val email = EmailService.normalizeEmail(req.email) ?: finishCall(HttpStatus.BadRequest.subStatus("请填写有效的邮箱地址"))
            val code = req.emailCode.trim().ifEmpty { finishCall(HttpStatus.BadRequest.subStatus("请输入邮箱验证码")) }
            if (users.findByUsername(username) != null || users.findByEmail(email) != null) {
                finishCall(HttpStatus.DuplicateAccount.subStatus("用户名或邮箱已被注册"))
            }
            val verified = emailService.verifyAndConsume(email, EmailCodePurpose.REGISTER, code)
            if (verified !is EmailCodeVerifyResult.Verified) finishCall(HttpStatus.BadRequest.subStatus(verified.errorMessage()))
            val created = catchUniqueViolation("用户名或邮箱已被注册") {
                users.createUser(username, req.displayName?.trim()?.ifEmpty { null } ?: username, email, req.password, Permission.USER)
            }
            val (token, _) = JwtAuth.makeToken(created.id)
            finishCall(HttpStatus.Created, AuthResponse(token, created.toAuthUser()))
        }
    }

    rateLimit(RateLimit.AuthLogin.rateLimitName) {
        post("/login") {
            val req = call.receive<LoginRequest>()
            val user = users.findByUsernameOrEmail(req.username)
            val verified = withContext(Dispatchers.Default) { JwtAuth.verifyPassword(req.password, user?.passwordHash ?: DUMMY_BCRYPT_HASH) }
            if (user == null || user.disabled || !verified) finishCall(HttpStatus.PasswordError)
            val (token, _) = JwtAuth.makeToken(user.id)
            finishCall(HttpStatus.OK, AuthResponse(token, user.toAuthUser(projectAdmins.listProjectIdsByUser(user.id))))
        }

        post("/password/reset") {
            val req = call.receive<ResetPasswordRequest>()
            val email = EmailService.normalizeEmail(req.email) ?: finishCall(HttpStatus.BadRequest.subStatus("邮箱格式不合法"))
            if (req.newPassword.length < 6) finishCall(HttpStatus.BadRequest.subStatus("新密码长度至少 6 位"))
            val verified = emailService.verifyAndConsume(email, EmailCodePurpose.RESET_PASSWORD, req.code)
            val target = if (verified is EmailCodeVerifyResult.Verified) {
                verified.userId?.let { users.findById(it) } ?: users.findByEmail(email)
            } else null
            if (target == null || target.disabled) finishCall(HttpStatus.BadRequest.subStatus("验证码无效、已过期或尝试次数过多，请重新获取"))
            users.changePassword(target.id, req.newPassword)
            finishCall(HttpStatus.OK)
        }
    }
}
