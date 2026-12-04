package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
data class SystemConfig(
    @YamlComment("平台显示名称")
    val projectName: String = "Voirilean",
    @YamlComment("前端构建静态资源目录（为空则仅从 classpath 读取）")
    val frontendDir: String = "../frontend/dist",
    @YamlComment("Agent 工作区模板目录（为空则从 classpath:/agent-workspace 读取）")
    val workspaceTemplateDir: String? = null,
    @YamlComment("最低允许的 Agent 协议版本")
    val minAgentProtocol: Int = 1,
    @YamlComment("对外公开基础 URL，写入 Agent 工作区配置")
    val publicBaseUrl: String = "http://127.0.0.1:8080",
    @YamlComment("新项目默认自动生成 src/Main.lean 与 test/Test.lean")
    val autoGenerateImports: Boolean = true,
    @YamlComment("新项目默认单次 split 允许的最多子节点数")
    val defaultMaxChildrenPerSplit: Int = 32,
    @YamlComment("新项目默认最大拆卡深度")
    val defaultMaxSplitDepth: Int = 10,
    @YamlComment("新项目默认触发回退的连续 INVALID_STATEMENT 次数")
    val defaultInvalidStatementThreshold: Int = 3,
    @YamlComment("新项目默认是否按同一用户对 INVALID_STATEMENT 去重")
    val defaultDeduplicateInvalidBySameUser: Boolean = false,
    @YamlComment("新项目默认提交终极 Card 后是否需要人工审批")
    val defaultRequireTerminalApproval: Boolean = true,
    @YamlComment("新项目默认当 TERMINAL 被判定为命题错误时是否自动回退到 GENESIS")
    val defaultAutoRollbackGenesis: Boolean = false,
    @YamlComment("新项目默认验收时是否强制要求非空 notes/<CardCode>.tex")
    val defaultRequireCardNotes: Boolean = true,
)

val systemConfig: SystemConfig by config(
    "system.yml",
    SystemConfig()
)
