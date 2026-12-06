package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import dev.voirilyn.voirilean.dataClass.ProjectPolicyConfig
import kotlinx.serialization.Serializable

@Serializable
data class SystemConfig(
    @YamlComment("平台显示名称")
    val projectName: String = "Voirilean",
    @YamlComment("前端构建静态资源目录（留空则不托管前端静态文件，仅提供 API）")
    val frontendDir: String = "../frontend/dist",
    @YamlComment("Agent 工作区模板目录（为空则从 classpath:/agent-workspace 读取）")
    val workspaceTemplateDir: String? = null,
    @YamlComment("最低允许的 Agent 协议版本")
    val minAgentProtocol: Int = 1,
    @YamlComment("对外公开基础 URL（写入下载工作区 credentials.json，末尾不带 /）")
    val publicBaseUrl: String = "http://127.0.0.1:8080",
    @YamlComment("新项目默认治理策略")
    val defaultProjectPolicy: ProjectPolicyConfig = ProjectPolicyConfig(),
)

val systemConfig: SystemConfig get() = ConfigLoader.central.system
