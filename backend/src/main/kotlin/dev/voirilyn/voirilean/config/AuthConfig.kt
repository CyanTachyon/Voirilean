package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
data class AuthConfig(
    @YamlComment("是否开启注册邀请码限制")
    val inviteCodeEnabled: Boolean = true,
    @YamlComment("主邀请码（inviteCodeEnabled=true 时生效）")
    val inviteCode: String = "CHANGE_ME_INVITE",
    @YamlComment("额外的可用邀请码列表")
    val inviteCodes: List<String> = emptyList(),
    @YamlComment("JWT 登录令牌有效期（天）")
    val tokenValidityDays: Long = 30,
    @YamlComment("是否允许未登录用户只读查看进度面板")
    val publicDashboardRead: Boolean = true,
    @YamlComment("是否允许自主注册新用户")
    val allowSelfRegister: Boolean = true,
) {
    fun isInviteCodeValid(code: String?): Boolean {
        if (!inviteCodeEnabled) return true
        if (code.isNullOrBlank()) return false
        return code == inviteCode || code in inviteCodes
    }
}

val authConfig: AuthConfig by config(
    "auth.yml",
    AuthConfig()
)
