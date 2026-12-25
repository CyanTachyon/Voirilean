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
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.toJavaInstant
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Date
import kotlin.time.Duration.Companion.days

object JwtAuth : KoinComponent {
    private val logger = VoirileanLogger.getLogger<JwtAuth>()
    private val users: Users by inject()

    private lateinit var algorithm: Algorithm
    private lateinit var jwtVerifier: JWTVerifier
    @Volatile
    private var secretBytes: ByteArray = ByteArray(32).also(SecureRandom()::nextBytes)

    fun initJwtAuth() {
        val secret = ConfigLoader.central.jwt.secret.ifBlank {
            logger.warning("jwt.secret is blank, generating ephemeral secret for this run")
            ByteArray(32).also(SecureRandom()::nextBytes).let(FileUtils::toHex)
        }
        secretBytes = secret.toByteArray(Charsets.UTF_8)
        algorithm = Algorithm.HMAC512(secret)
        jwtVerifier = JWT.require(algorithm).withIssuer("Voirilean").build()
    }

    fun deriveHmacKey(purpose: String): ByteArray =
        MessageDigest.getInstance("SHA-256").run {
            update(purpose.toByteArray(Charsets.UTF_8))
            update(':'.code.toByte())
            update(secretBytes)
            digest()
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
        val issuedAtMs = decoded.getClaim("iatMs").asLong() ?: return null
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
