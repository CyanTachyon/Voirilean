package dev.voirilyn.voirilean.mail

import dev.voirilyn.voirilean.JwtAuth
import dev.voirilyn.voirilean.config.MailConfig
import dev.voirilyn.voirilean.config.MailSecurity
import dev.voirilyn.voirilean.config.mailConfig
import dev.voirilyn.voirilean.dataClass.EmailCodePurpose
import dev.voirilyn.voirilean.dataClass.UserId
import dev.voirilyn.voirilean.database.EmailCodeIssueResult
import dev.voirilyn.voirilean.database.EmailCodeVerifyResult
import dev.voirilyn.voirilean.database.EmailVerificationCodes
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import jakarta.mail.Authenticator
import jakarta.mail.Message
import jakarta.mail.PasswordAuthentication
import jakarta.mail.Session
import jakarta.mail.Transport
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Date
import java.util.Properties
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.minutes

data class EmailMessage(val to: String, val subject: String, val textBody: String, val htmlBody: String)

class EmailServiceException(val status: HttpStatus, message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

class EmailService(private val codes: EmailVerificationCodes) {
    private val logger = VoirileanLogger.getLogger<EmailService>()
    private val random = SecureRandom()

    suspend fun issueAndSendCode(
        rawEmail: String,
        purpose: EmailCodePurpose,
        userId: UserId? = null,
        asyncScope: CoroutineScope? = null,
    ): Int {
        val email = normalizeEmail(rawEmail) ?: throw EmailServiceException(HttpStatus.BadRequest, "邮箱格式不合法")
        val cfg = requireConfiguredMail()
        val now = Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())
        val code = "%06d".format(random.nextInt(1_000_000))
        val hash = computeCodeHash(JwtAuth.deriveHmacKey(HMAC_PURPOSE), email, purpose, code)
        val issued = codes.issue(email, purpose, userId, hash, now, now + CODE_TTL, COOLDOWN_SECONDS, MAX_CODES_PER_HOUR)
        val insertedId = when (issued) {
            is EmailCodeIssueResult.Issued -> issued.id
            is EmailCodeIssueResult.RateLimited -> throw EmailServiceException(HttpStatus.TooManyRequests, issued.message)
        }
        val msg = buildCodeEmail(email, purpose, code)
        if (asyncScope != null) {
            asyncScope.launch(Dispatchers.IO) {
                runCatching { sendViaSmtp(cfg, msg) }
                    .onFailure { logger.warning("Async verification email send failed for purpose=$purpose", it) }
            }
            return COOLDOWN_SECONDS
        }
        try {
            sendViaSmtp(cfg, msg)
        } catch (e: Exception) {
            runCatching { codes.deleteById(insertedId) }
            logger.warning("Failed to send verification email (purpose=$purpose)", e)
            throw EmailServiceException(HttpStatus.ServiceUnavailable, "验证码邮件发送失败，请稍后重试或联系管理员检查邮件配置", e)
        }
        return COOLDOWN_SECONDS
    }

    suspend fun verifyAndConsume(
        rawEmail: String,
        purpose: EmailCodePurpose,
        rawCode: String,
        expectedUserId: UserId? = null,
    ): EmailCodeVerifyResult {
        val email = normalizeEmail(rawEmail) ?: return EmailCodeVerifyResult.Invalid
        val code = rawCode.trim()
        val expectedHash = if (CODE_REGEX.matches(code)) {
            computeCodeHash(JwtAuth.deriveHmacKey(HMAC_PURPOSE), email, purpose, code).toByteArray(Charsets.UTF_8)
        } else null
        val now = Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())
        return codes.verifyAndConsume(email, purpose, expectedUserId, now, MAX_VERIFY_ATTEMPTS) { stored ->
            expectedHash != null && MessageDigest.isEqual(stored.toByteArray(Charsets.UTF_8), expectedHash)
        }
    }

    suspend fun sendTestEmail(rawTo: String) {
        val to = normalizeEmail(rawTo) ?: throw EmailServiceException(HttpStatus.BadRequest, "收件邮箱格式不合法")
        val cfg = requireConfiguredMail()
        val text = "这是一封来自 Voirilean 的测试邮件。收到此邮件说明您的 SMTP 发信配置工作正常。"
        sendViaSmtp(cfg, EmailMessage(to, "[Voirilean] 系统邮箱 SMTP 连通性测试", text, htmlShell("Voirilean 系统邮箱测试", "<p style=\"margin:0;line-height:1.6;color:#3f3f46;\">$text</p>")))
    }

    private fun requireConfiguredMail(): MailConfig = mailConfig.also {
        if (!it.isConfigured()) throw EmailServiceException(HttpStatus.ServiceUnavailable, "系统邮箱尚未配置，请先在 central.yaml 的 mail 节填写 SMTP 配置")
    }

    companion object {
        const val COOLDOWN_SECONDS = 60
        const val MAX_CODES_PER_HOUR = 10
        const val MAX_VERIFY_ATTEMPTS = 5
        private const val HMAC_PURPOSE = "email-verification-code"
        val CODE_TTL = 10.minutes
        private val CODE_REGEX = Regex("^\\d{6}$")
        private val EMAIL_REGEX = Regex(
            "^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$"
        )

        fun normalizeEmail(raw: String?): String? {
            val trimmed = raw?.trim()?.lowercase() ?: return null
            if (trimmed.isEmpty() || trimmed.length > 254 || trimmed.any { it.isWhitespace() || it == '\r' || it == '\n' }) return null
            return if (EMAIL_REGEX.matches(trimmed)) trimmed else null
        }

        fun computeCodeHash(key: ByteArray, normalizedEmail: String, purpose: EmailCodePurpose, code: String): String =
            FileUtils.toHex(Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                doFinal("${purpose.name}:$normalizedEmail:$code".toByteArray(Charsets.UTF_8))
            })

        private fun htmlShell(title: String, bodyHtml: String) =
            """<div style="font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;max-width:520px;margin:0 auto;padding:24px;color:#18181b;"><h2 style="margin:0 0 12px;font-size:18px;">$title</h2>$bodyHtml</div>"""

        fun buildCodeEmail(to: String, purpose: EmailCodePurpose, code: String): EmailMessage {
            val action = when (purpose) {
                EmailCodePurpose.REGISTER -> "注册账号"
                EmailCodePurpose.RESET_PASSWORD -> "重置登录密码"
                EmailCodePurpose.CHANGE_EMAIL -> "换绑账号邮箱"
            }
            val text = "您正在进行 Voirilean ${action}操作，验证码为：$code（10 分钟内有效，请勿泄露给他人）。如非本人操作请忽略此邮件。"
            val body = """<p style="margin:0 0 16px;line-height:1.6;color:#3f3f46;">您正在进行 <strong>$action</strong> 操作，请在 10 分钟内输入以下 6 位验证码：</p><div style="font-family:ui-monospace,SFMono-Regular,Menlo,monospace;font-size:28px;font-weight:700;letter-spacing:6px;padding:14px 20px;background:#f4f4f5;border-radius:10px;display:inline-block;color:#09090b;">$code</div><p style="margin:16px 0 0;font-size:13px;color:#71717a;">请勿将验证码泄露给他人。如非本人操作，请直接忽略此邮件。</p>"""
            return EmailMessage(to, "[Voirilean] ${action}验证码：$code", text, htmlShell("Voirilean ${action}验证", body))
        }

        suspend fun sendViaSmtp(cfg: MailConfig, msg: EmailMessage) = withContext(Dispatchers.IO) {
            if (!cfg.isConfigured()) throw EmailServiceException(HttpStatus.ServiceUnavailable, "系统邮箱尚未配置，请先在 central.yaml 的 mail 节填写 SMTP 配置")
            val timeoutMs = (cfg.timeoutSeconds.coerceIn(3, 60) * 1000).toString()
            val hasAuth = cfg.username.isNotBlank()
            val props = Properties().apply {
                put("mail.transport.protocol", "smtp")
                put("mail.smtp.host", cfg.host.trim())
                put("mail.smtp.port", cfg.port.toString())
                put("mail.smtp.connectiontimeout", timeoutMs)
                put("mail.smtp.timeout", timeoutMs)
                put("mail.smtp.writetimeout", timeoutMs)
                put("mail.smtp.auth", hasAuth.toString())
                if (cfg.security == MailSecurity.SSL) {
                    put("mail.smtp.ssl.enable", "true"); put("mail.smtp.ssl.checkserveridentity", "true")
                } else if (cfg.security == MailSecurity.STARTTLS) {
                    put("mail.smtp.starttls.enable", "true"); put("mail.smtp.starttls.required", "true"); put("mail.smtp.ssl.checkserveridentity", "true")
                }
            }
            val auth = if (hasAuth) object : Authenticator() {
                override fun getPasswordAuthentication() = PasswordAuthentication(cfg.username, cfg.password)
            } else null
            val mime = MimeMessage(Session.getInstance(props, auth)).apply {
                setFrom(InternetAddress(cfg.effectiveFromAddress(), cfg.fromName.trim().ifEmpty { "Voirilean" }, "UTF-8"))
                setRecipient(Message.RecipientType.TO, InternetAddress(msg.to, false))
                setSubject(msg.subject, "UTF-8")
                sentDate = Date()
                setContent(MimeMultipart("alternative").apply {
                    addBodyPart(MimeBodyPart().apply { setText(msg.textBody, "UTF-8", "plain") })
                    addBodyPart(MimeBodyPart().apply { setText(msg.htmlBody, "UTF-8", "html") })
                })
            }
            Transport.send(mime)
        }
    }
}
