package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
data class WorkerConfig(
    @YamlComment("中央服务器主机地址或域名")
    val centralHost: String = "127.0.0.1",
    @YamlComment("中央服务器端口")
    val centralPort: Int = 8080,
    @YamlComment("是否使用 wss TLS 加密连接中央服务器")
    val useTls: Boolean = false,
    @YamlComment("WebSocket 接入路径")
    val wsPath: String = "/ws/worker",
    @YamlComment("所属用户的 workUuid（在面板个人工作区/资料中查看）")
    val userUuid: String = "00000000-0000-0000-0000-000000000000",
    @YamlComment("本从属服务器节点名称（同一用户下唯一）")
    val nodeName: String = "worker-1",
    @YamlComment("断线重连初始退避（毫秒）")
    val reconnectInitialMs: Long = 1000,
    @YamlComment("断线重连最大退避（毫秒）")
    val reconnectMaxMs: Long = 30000,
    @YamlComment("心跳发送周期（秒）")
    val heartbeatIntervalSeconds: Long = 15,
)

val workerConfig: WorkerConfig by config(
    "worker.yml",
    WorkerConfig()
)
