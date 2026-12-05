package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
data class SessionConfig(
    @YamlComment("会话无活动自动超时时长（秒），超时后自动标记 TIMED_OUT 并清理虚拟覆写")
    val inactivityTimeoutSeconds: Long = 7200,
    @YamlComment("超时回收后台扫描间隔（秒）")
    val sweepIntervalSeconds: Long = 30,
    @YamlComment("全局最大同时活跃会话数")
    val maxActiveSessionsGlobal: Int = 32,
    @YamlComment("单个用户最大同时活跃会话数")
    val maxActiveSessionsPerUser: Int = 4,
    @YamlComment("是否允许同一会话同时存在多个在途作业")
    val allowConcurrentJobsPerSession: Boolean = false,
)

val sessionConfig: SessionConfig get() = ConfigLoader.central.sessions
