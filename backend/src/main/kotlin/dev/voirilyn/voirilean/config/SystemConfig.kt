package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import dev.voirilyn.voirilean.dataClass.ProjectPolicyConfig
import kotlinx.serialization.Serializable

@Serializable
data class WorkerBundleConfig(
    @YamlComment("是否启用面板「参与协作」算力节点部署包下载")
    val enabled: Boolean = true,
    @YamlComment("中央服务器启动后是否在后台自动预下载各平台 OpenJDK 17 JRE 用于后续打包")
    val autoDownloadJreOnStartup: Boolean = true,
    @YamlComment("支持打包与预下载的目标平台列表（可选：linux-x64, linux-arm64, macos-arm64, macos-x64, windows-x64）")
    val platforms: List<String> = listOf("linux-x64", "linux-arm64", "macos-arm64", "macos-x64", "windows-x64"),
    @YamlComment("缓存已下载与标准化后的 OpenJDK 17 JRE 包目录（相对 workDir 或绝对路径）")
    val jreCacheDir: String = "./data/worker-jres",
    @YamlComment("可选：显式指定打包进算力节点 ZIP 的 voirilean.jar 路径（留空时自动定位当前运行中的服务端 JAR）")
    val workerJarPath: String? = null,
    @YamlComment(
        "OpenJDK 17 JRE 下载源模板列表（按顺序尝试；支持占位符 {os}=linux/mac/windows, {arch}=x64/aarch64）。",
        "默认使用 Eclipse Temurin OpenJDK 17 LTS（基于上游 OpenJDK jdk17u 构建并通过 TCK 认证，提供全平台 JRE 17 独立归档）；",
        "管理员可在前置位置添加内网镜像或通过 localJreOverrides 指定本地 OpenJDK 17 JRE 包。"
    )
    val jreDownloadUrls: List<String> = listOf(
        "https://api.adoptium.net/v3/binary/latest/17/ga/{os}/{arch}/jre/hotspot/normal/eclipse",
    ),
    @YamlComment("可选：为指定平台覆盖本地已准备好的 OpenJDK 17 JRE 压缩包（.tar.gz/.zip）或目录，优先于联网下载")
    val localJreOverrides: Map<String, String> = emptyMap(),
    @YamlComment("单次 JRE 下载超时（秒，默认 600）")
    val downloadTimeoutSeconds: Long = 600,
)

@Serializable
data class SystemConfig(
    @YamlComment("前端构建静态资源目录（留空则不托管前端静态文件，仅提供 API）")
    val frontendDir: String = "../frontend/dist",
    @YamlComment("Agent 工作区模板目录（相对 workDir 或绝对路径，默认 data/workspaceTemplate；目录不存在或为空时自动将 JAR 内置默认模板写入该目录，打包始终从此目录读取）")
    val workspaceTemplateDir: String = "data/workspaceTemplate",
    @YamlComment("当前 Agent 工作区版本号（默认 1；下载新工作区时原样写入 credentials.json，与该值不一致的工作区请求 /work/** 无论高于或低于均返回 426 提示重新下载；修改工作区模板后调整该值即可强制全体刷新）")
    val workspaceVersion: Int = 1,
    @YamlComment("对外公开基础 URL（写入下载工作区 credentials.json，并自动转换为算力节点 worker.yaml 的 ws/wss 地址，末尾不带 /）")
    val publicBaseUrl: String = "http://127.0.0.1:8080",
    @YamlComment("算力节点一键打包与 OpenJDK 17 JRE 预缓存配置")
    val workerBundle: WorkerBundleConfig = WorkerBundleConfig(),
    @YamlComment("新项目默认治理策略")
    val defaultProjectPolicy: ProjectPolicyConfig = ProjectPolicyConfig(),
)

val systemConfig: SystemConfig get() = ConfigLoader.central.system
