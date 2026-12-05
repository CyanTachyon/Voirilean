package dev.voirilyn.voirilean

import at.favre.lib.crypto.bcrypt.BCrypt
import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.config.authConfig
import dev.voirilyn.voirilean.dataClass.AuthUser
import dev.voirilyn.voirilean.dataClass.UserId
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.utils.FileUtils
import io.ktor.server.application.*
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.toJavaInstant
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.security.SecureRandom
import java.util.Date
import kotlin.time.Duration.Companion.days

object JwtAuth : KoinComponent {
    private val logger = VoirileanLogger.getLogger<JwtAuth>()
    private val users: Users by inject()

    private lateinit var secretKey: String
    private lateinit var algorithm: Algorithm
    private lateinit var jwtVerifier: JWTVerifier

    fun initJwtAuth() {
        val key = ConfigLoader.central.jwt.secret
        if (key.isBlank() || key == "CHANGE_ME_TO_A_LONG_RANDOM_SECRET") {
            logger.warning("jwt.secret is missing or default, generating ephemeral secret for this run")
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            secretKey = FileUtils.toHex(bytes)
        } else {
            secretKey = key
        }
        algorithm = Algorithm.HMAC512(secretKey)
        jwtVerifier = JWT.require(algorithm).withIssuer("Voirilean").build()
    }

    fun makeToken(userId: UserId): Pair<String, Instant> {
        val now = Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())
        val expires = now + authConfig.tokenValidityDays.days
        val token = JWT.create()
            .withSubject("Authentication")
            .withClaim("type", "VoirileanUser")
            .withClaim("id", userId.value)
            .withClaim("iatMs", now.toEpochMilliseconds())
            .withIssuer("Voirilean")
            .withIssuedAt(Date.from(now.toJavaInstant()))
            .withExpiresAt(Date.from(expires.toJavaInstant()))
            .sign(algorithm)
        return token to expires
    }

    suspend fun verifyToken(token: String): AuthUser? {
        val decoded = runCatching { jwtVerifier.verify(token) }.getOrNull() ?: return null
        if (decoded.getClaim("type").asString() != "VoirileanUser") return null
        val userId = decoded.getClaim("id").asInt()?.let(::UserId) ?: return null
        val user = users.findById(userId) ?: return null
        if (user.disabled) return null
        val issuedAtMs = decoded.getClaim("iatMs").asLong() ?: decoded.issuedAt?.time ?: return null
        if (issuedAtMs < user.lastPasswordChange.toEpochMilliseconds()) return null
        return user.toAuthUser()
    }

    private val hasher = BCrypt.with(BCrypt.Version.VERSION_2B)
    private val verifier = BCrypt.verifyer(BCrypt.Version.VERSION_2B)

    fun encryptPassword(password: String): String =
        hasher.hashToString(12, password.toCharArray())

    fun verifyPassword(password: String, hash: String): Boolean =
        verifier.verify(password.toCharArray(), hash).verified
}
