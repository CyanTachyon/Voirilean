package dev.voirilyn.voirilean.agent

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object AgentCrypto {
    private const val PREFIX = "v1:"
    private const val IV_BYTES = 12
    private val rng = SecureRandom()

    fun parseKey(base64Key: String): ByteArray {
        val raw = base64Key.trim()
        require(raw.isNotEmpty()) { "未配置 agent.encryptionKey（需 32 字节 Base64 主密钥，可用 openssl rand -base64 32 生成）" }
        val bytes = runCatching { Base64.getDecoder().decode(raw) }.getOrElse {
            throw IllegalArgumentException("agent.encryptionKey 不是有效的 Base64 字符串")
        }
        require(bytes.size == 32) { "agent.encryptionKey 解码后必须为 32 字节（AES-256），当前为 ${bytes.size} 字节" }
        return bytes
    }

    private fun gcmCipher(mode: Int, base64Key: String, iv: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(parseKey(base64Key), "AES"), GCMParameterSpec(128, iv))
        }

    fun encrypt(plaintext: String, base64Key: String): String {
        val iv = ByteArray(IV_BYTES).also(rng::nextBytes)
        val ct = gcmCipher(Cipher.ENCRYPT_MODE, base64Key, iv).doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.getEncoder().encodeToString(iv + ct)
    }

    fun decrypt(ciphertext: String, base64Key: String): String {
        require(ciphertext.startsWith(PREFIX)) { "不支持的密文格式" }
        val combined = Base64.getDecoder().decode(ciphertext.removePrefix(PREFIX))
        require(combined.size > IV_BYTES + 16) { "密文长度无效" }
        val pt = gcmCipher(Cipher.DECRYPT_MODE, base64Key, combined.copyOfRange(0, IV_BYTES))
            .doFinal(combined.copyOfRange(IV_BYTES, combined.size))
        return String(pt, Charsets.UTF_8)
    }

    fun maskApiKey(raw: String): String {
        val s = raw.trim()
        if (s.length <= 8) return "****"
        return "${if (s.startsWith("sk-")) s.take(5) else s.take(3)}...${s.takeLast(4)}"
    }

    fun redactSecrets(text: String, secrets: Collection<String>, minLength: Int = 6): String =
        secrets.filter { it.length >= minLength }.fold(text) { acc, s -> acc.replace(s, "***") }

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
