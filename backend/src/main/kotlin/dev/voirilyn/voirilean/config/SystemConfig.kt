package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
data class SystemConfig(
    @YamlComment("项目名称（用于面板显示与生成快照）")
    val projectName: String = "Voirilean",
    @YamlComment("构建后的前端 dist 目录路径（相对 workDir 或绝对路径）")
    val frontendDir: String = "../frontend/dist",
    @YamlComment("可选的自定义工作区模板目录（null 表示使用内置资源）")
    val workspaceTemplateDir: String? = null,
    @YamlComment("允许的最低 Agent 工作区协议版本")
    val minAgentProtocol: Int = 1,
    @YamlComment("公网基准访问地址（写入个人工作区 credentials.json，末尾不要带 /）")
    val publicBaseUrl: String = "http://127.0.0.1:8080",
    @YamlComment("需要接入并自动生成根 import 的 Lean 库列表")
    val leanLibraries: List<String> = listOf("DeformationQuantization"),
    @YamlComment("需要接入并纳入公理审计的测试库列表")
    val testLibraries: List<String> = listOf("DeformationQuantizationTest"),
    @YamlComment("显式全项目公理审计入口文件相对路径")
    val axiomAuditModule: String = "DeformationQuantizationTest/AxiomAudit.lean",
    @YamlComment("验收时是否自动生成根导入与 AxiomAudit.lean")
    val autoGenerateImports: Boolean = true,
)

val systemConfig: SystemConfig by config(
    "system.yml",
    SystemConfig()
)
