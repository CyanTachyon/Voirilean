package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.JwtAuth
import dev.voirilyn.voirilean.config.authConfig
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.plugin.rateLimit.RateLimit
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val usernameRegex = Regex("^[A-Za-z0-9_.-]{3,64}$")
private val DUMMY_BCRYPT_HASH: String by lazy { JwtAuth.encryptPassword("voirilean-dummy-timing-guard") }

fun Route.authRoutes() = route("api/auth") {
    val users = getKoin().get<Users>()

    get("/config") {
        finishCall(
            HttpStatus.OK,
            AuthSiteConfig(
                projectName = systemConfig.projectName,
                allowSelfRegister = authConfig.allowSelfRegister,
                inviteCodeRequired = authConfig.inviteCodeEnabled,
                publicDashboardRead = authConfig.publicDashboardRead,
            )
        )
    }

    rateLimit(RateLimit.AuthRegister.rateLimitName) {
        post("/register") {
            if (!authConfig.allowSelfRegister) {
                finishCall(HttpStatus.InviteCodeInvalid.subStatus("当前已关闭自主注册"))
            }
            val req = call.receive<RegisterRequest>()
            val username = req.username.trim()
            if (!usernameRegex.matches(username)) {
                finishCall(HttpStatus.BadRequest.subStatus("用户名格式不合法（需 3-64 位字母数字或 _.-）"))
            }
            if (req.password.length < 6) {
                finishCall(HttpStatus.BadRequest.subStatus("密码长度至少 6 位"))
            }
            if (!authConfig.isInviteCodeValid(req.inviteCode?.trim())) {
                finishCall(HttpStatus.InviteCodeInvalid)
            }
            if (users.findByUsername(username) != null) {
                finishCall(HttpStatus.DuplicateAccount.subStatus("用户名已被注册"))
            }
            val email = req.email?.trim()?.takeIf { it.isNotEmpty() }
            if (email != null && users.findByEmail(email) != null) {
                finishCall(HttpStatus.DuplicateAccount.subStatus("邮箱已被注册"))
            }
            val created = try {
                users.createUser(
                    username = username,
                    displayName = req.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: username,
                    email = email,
                    password = req.password,
                    permission = Permission.USER,
                )
            } catch (e: org.jetbrains.exposed.exceptions.ExposedSQLException) {
                if (e.sqlState == "23505") {
                    finishCall(HttpStatus.DuplicateAccount.subStatus("用户名或邮箱已被注册"))
                }
                throw e
            }
            val (token, expiresAt) = JwtAuth.makeToken(created.id)
            finishCall(HttpStatus.Created, AuthResponse(token, expiresAt, created.toPublicDto()))
        }
    }

    rateLimit(RateLimit.AuthLogin.rateLimitName) {
        post("/login") {
            val req = call.receive<LoginRequest>()
            val user = users.findByUsername(req.username.trim())
            val hashToCheck = user?.passwordHash ?: DUMMY_BCRYPT_HASH
            val verified = withContext(Dispatchers.Default) {
                JwtAuth.verifyPassword(req.password, hashToCheck)
            }
            if (user == null || user.disabled || !verified) {
                finishCall(HttpStatus.PasswordError)
            }
            val (token, expiresAt) = JwtAuth.makeToken(user.id)
            finishCall(HttpStatus.OK, AuthResponse(token, expiresAt, user.toPublicDto()))
        }
    }
}
