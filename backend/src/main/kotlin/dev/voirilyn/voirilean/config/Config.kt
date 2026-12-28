package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.AnchorsAndAliases
import com.charleskorn.kaml.SequenceStyle
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlComment
import com.charleskorn.kaml.YamlConfiguration
import dev.voirilyn.voirilean.ServerMode
import dev.voirilyn.voirilean.console.ColorDisplayMode
import dev.voirilyn.voirilean.console.Console
import dev.voirilyn.voirilean.console.EffectDisplayMode
import dev.voirilyn.voirilean.dataClass.WorkerCapacityConfig
import dev.voirilyn.voirilean.logger.ToFileHandler
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File
import java.net.URI
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.regex.Pattern
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

@Serializable
data class KtorDeploymentConfig(
    @YamlComment("监听地址")
    val host: String = "0.0.0.0",
    @YamlComment("监听端口")
    val port: Int = 8080,
    val rootPath: String = "",
)

@Serializable
data class KtorConfig(
    val deployment: KtorDeploymentConfig = KtorDeploymentConfig(),
)

@Serializable
data class JwtConfig(
    @YamlComment("JWT 签名密钥（留空时每次启动自动生成随机临时密钥；生产环境请修改为持久化高熵随机字符串）")
    val secret: String = "",
)

@Serializable
data class SqlDbConfig(
    val user: String = "voirilean",
    val password: String = "CHANGE_ME",
    val url: String = "jdbc:postgresql://127.0.0.1:5432/voirilean",
    val poolSize: Int = 10,
)

@Serializable
data class DatabaseRootConfig(
    val sql: SqlDbConfig = SqlDbConfig(),
)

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

@Serializable
enum class MailSecurity {
    SSL,
    STARTTLS,
    NONE,
}

@Serializable
data class MailConfig(
    @YamlComment("SMTP 服务器主机名（如 smtp.qq.com / smtp.gmail.com / smtp.resend.com；留空时无法发信）")
    val host: String = "",
    @YamlComment("SMTP 端口（SSL 常用 465，STARTTLS 常用 587，明文测试常用 25/1025）")
    val port: Int = 465,
    @YamlComment("传输加密方式：SSL（隐式 TLS，通常配合 465）、STARTTLS（显式升级，通常配合 587）、NONE（明文，仅限本机测试）")
    val security: MailSecurity = MailSecurity.SSL,
    @YamlComment("SMTP 认证用户名（多数邮局为完整发件邮箱；无需认证时留空）")
    val username: String = "",
    @YamlComment("SMTP 认证密码或授权码")
    val password: String = "",
    @YamlComment("发件人邮箱地址（留空时回退使用 username）")
    val fromAddress: String = "",
    @YamlComment("发件人显示名称")
    val fromName: String = "Voirilean",
    @YamlComment("SMTP 连接与读写超时（秒）")
    val timeoutSeconds: Int = 15,
) {
    fun effectiveFromAddress(): String = fromAddress.trim().ifEmpty { username.trim() }
    fun isConfigured(): Boolean = host.isNotBlank() && effectiveFromAddress().isNotBlank()
}

@Serializable
data class FileConfig(
    @YamlComment("单次写入文件最大字节数（默认 2 MiB）")
    val maxWriteBytes: Long = 2L * 1024 * 1024,
    @YamlComment("参考文档（docs/，含 PDF 等二进制文件）单文件最大上传/下载字节数（默认 32 MiB）")
    val maxDocUploadBytes: Long = 32L * 1024 * 1024,
    @YamlComment("单次读取文件最大字节数（默认 1 MiB）")
    val maxReadBytes: Long = 1L * 1024 * 1024,
    @YamlComment("单次 read_file 默认/最大返回行数")
    val maxReadLines: Int = 2000,
    @YamlComment("单次 list_files 最大返回条目数")
    val maxListEntries: Int = 2000,
    @YamlComment("受保护路径（普通任务永远不允许修改或删除）")
    val protectedPaths: List<String> = listOf(
        "lean-toolchain",
        "lakefile.toml",
        "lakefile.lean",
        "lake-manifest.json",
        "test/Test/AxiomAudit.lean",
    ),
    @YamlComment("允许自由读写的实验目录前缀")
    val scratchPrefix: String = "scratch/",
)

@Serializable
data class JobConfig(
    @YamlComment("诊断作业最大执行超时（秒）")
    val diagnosticTimeoutSeconds: Long = 3600,
    @YamlComment("SPLIT_TYPECHECK 预检最大执行超时（秒）")
    val splitTypecheckTimeoutSeconds: Long = 600,
    @YamlComment("正式验收最大执行超时（秒）")
    val acceptanceTimeoutSeconds: Long = 7200,
    @YamlComment("节点资源失败时自动重新入队最大次数")
    val maxDiagnosticRetries: Int = 2,
    @YamlComment("从属节点心跳超时判定（秒）")
    val workerHeartbeatTimeoutSeconds: Long = 45,
    @YamlComment("中央已验收编译产物（.olean/.trace/.c）共享缓存最大总字节数（0 表示关闭中央编译产物共享缓存）")
    val artifactCacheMaxBytes: Long = 8L * 1024 * 1024 * 1024,
    @YamlComment("允许的 Lean 标准公理列表")
    val allowedAxioms: List<String> = listOf("propext", "Classical.choice", "Quot.sound"),
    @YamlComment("源码静态词法检查禁止出现的关键字")
    val forbiddenTokens: List<String> = listOf(
        "sorry",
        "sorryAx",
        "admit",
        "axiom",
        "native_decide",
        "implemented_by",
        "unsafe",
        "extern",
        "Lean.ofReduceBool",
        "Lean.trustCompiler",
    ),
)

@Serializable
data class LocalExecutorConfig(
    val enabled: Boolean = true,
    val allowDiagnostic: Boolean = true,
    val allowTypecheck: Boolean = true,
    val allowAcceptance: Boolean = true,
    val preferRemoteForDiagnostic: Boolean = true,
    val label: String = "中央服务器 (Central)",
)

@Serializable
data class LoggerConfig(
    @YamlComment("过滤器，根据 whiteList 决定符合哪些条件的 log 会被打印/过滤")
    val matchers: List<String> = emptyList(),
    @YamlComment("是否为白名单模式，true 表示仅打印匹配 matchers 的日志")
    val whiteList: Boolean = true,
    @YamlComment("日志等级 (OFF, SEVERE, WARNING, INFO, CONFIG, FINE, FINER, FINEST, ALL)")
    @SerialName("level")
    val levelName: String = "INFO",
    @YamlComment("是否在日志中显示日志名称")
    val showLoggerName: Boolean = false,
    @YamlComment("日志颜色样式，可选值: RGB, SIMPLE, NONE")
    val color: ColorDisplayMode = ColorDisplayMode.RGB,
    @YamlComment("是否在日志中使用样式")
    val effect: Boolean = true,
    @YamlComment("日志文件保存时间，格式为 ISO8601")
    val logFileSaveTime: Duration = 7.days,
) {
    @Transient
    val level: Level = Level.parse(levelName)

    @Transient
    val pattern: Pattern = Pattern.compile(matchers.joinToString("|") { "($it)" })

    fun check(record: LogRecord): Boolean =
        matchers.isEmpty() || pattern.matcher(record.message ?: "").find() == whiteList
}

@Serializable
enum class IsolationMode {
    AUTO,
    SUBPROCESS,
    SYSTEMD_CGROUP,
    BUBBLEWRAP,
}

@Serializable
data class LocalToolchainSpec(
    val toolchainDir: String = "",
    val lakePath: String = "lake",
    val leanPath: String = "lean",
)

@Serializable
data class RuntimeConfig(
    @YamlComment("Worker 多版本隔离工具链缓存目录")
    val toolchainsDir: String = "./runtime/toolchains",
    @YamlComment("Worker 按环境哈希隔离的 Lake 包缓存根目录")
    val packagesDir: String = "./runtime/packages",
    @YamlComment("是否允许从中央按需自动下载并准备缺失的 Lean 工具链与依赖")
    val autoProvision: Boolean = true,
    @YamlComment("官方 Lean release / 镜像站前缀列表")
    val toolchainDownloadMirrors: List<String> = listOf(
        "https://releases.lean-lang.org/lean4",
        "https://github.com/leanprover/lean4/releases/download",
    ),
    @YamlComment("单次工具链下载、lake update 与 Mathlib cache 拉取超时（秒，默认 1800）")
    val packageDownloadTimeoutSeconds: Long = 1800,
    @YamlComment("离线/预装本地工具链映射，键为 leanVersion（如 leanprover/lean4:v4.16.0）")
    val offlineLocalToolchains: Map<String, LocalToolchainSpec> = emptyMap(),
    @YamlComment("触发自动下发工具链前要求的最小可用磁盘空间（字节，默认 2 GiB）")
    val minFreeDiskBytesForProvision: Long = 2L * 1024 * 1024 * 1024,
    @YamlComment(
        "Worker 执行 Lean 构建的隔离模式（默认 AUTO；Linux 下 fail-closed，绝不静默降级为无隔离）：",
        "  - AUTO: 默认模式；在 Linux 上自动启用 BUBBLEWRAP（若可用并自动叠加 systemd-run --user cgroup 硬限制），若无 bwrap 则自动回退至 SYSTEMD_CGROUP，若两者均不可用则直接报错（需安装 bubblewrap 或显式设为 SUBPROCESS）；在 Windows / macOS 上自动使用 SUBPROCESS",
        "  - SUBPROCESS: 跨平台普通子进程模式（无内核内存/网络/文件系统隔离，仅靠进程树超时清理）",
        "  - SYSTEMD_CGROUP: Linux 专用；通过 systemd-run --user 在共享 voirilean-jobs.slice 总硬限（MemoryMax/MemorySwapMax=2G）下对单作业施加 MemoryHigh 均分软限、MemoryMax 弹性硬限及 TasksMax/CPUQuota/RuntimeMaxSec/KillMode=control-group（宿主机不支持 slice set-property 时自动回退单作业 MemoryMax=perSlotMem/MemorySwapMax=0），共享宿主机文件系统与网络；systemd-run 不可用时直接报错",
        "  - BUBBLEWRAP: Linux 强隔离模式；使用 bwrap 只读挂载根文件系统、--tmpfs 遮蔽工作目录/数据目录/宿主 HOME 与 /root、仅按需只读挂载 Lean 工具链与包缓存并读写挂载当前作业目录，同时 --unshare-net 断网、--die-with-parent 防孤儿；若宿主机支持 systemd-run --user 则自动在外层叠加 cgroup 资源硬限制；bwrap 不可用时直接报错",
    )
    val isolationMode: IsolationMode = IsolationMode.AUTO,
    @YamlComment("bwrap 可执行文件路径（仅 Linux 且 isolationMode=AUTO/BUBBLEWRAP 生效）")
    val bwrapPath: String = "/usr/bin/bwrap",
)

@Serializable
data class SessionConfig(
    @YamlComment("会话无活动自动超时时长（秒），超时后自动标记 ABORTED 并清理虚拟覆写")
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

@Serializable
data class WorkerBundleConfig(
    @YamlComment("是否启用面板「个人中心」算力节点部署包下载")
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
)

@Serializable
data class WorkerConfig(
    @YamlComment("中央服务器接入地址（支持 ws:// 或 wss://；亦可填写 http:// 或 https://，将自动转换为对应 WebSocket 地址并补全 /ws/worker）")
    val serverUrl: String = "ws://127.0.0.1:8080/ws/worker",
    @YamlComment("所属用户的 workUuid（在面板「个人中心 → 工作区」中查看）")
    val userUuid: String = "00000000-0000-0000-0000-000000000000",
    @YamlComment("本从属服务器节点名称（同一用户下唯一）")
    val nodeName: String = "worker-1",
    @YamlComment("断线重连初始退避（毫秒）")
    val reconnectInitialMs: Long = 1000,
    @YamlComment("断线重连最大退避（毫秒）")
    val reconnectMaxMs: Long = 30000,
)

object WorkerServerUrls {
    private const val DEFAULT_WS_PATH = "/ws/worker"

    private fun parseNormalized(rawUrl: String): Triple<Boolean, String, String> {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "Worker serverUrl cannot be blank" }
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid worker serverUrl '$rawUrl': ${e.message}", e)
        }
        val secure = when (uri.scheme?.lowercase()) {
            "https", "wss" -> true
            "http", "ws" -> false
            else -> throw IllegalArgumentException("Unsupported worker serverUrl scheme '${uri.scheme}': $rawUrl")
        }
        val authority = uri.rawAuthority?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing host/authority in worker serverUrl: $rawUrl")
        require(!uri.host.isNullOrBlank()) { "Missing host in worker serverUrl: $rawUrl" }
        val basePath = uri.rawPath.orEmpty().trimEnd('/').removeSuffix(DEFAULT_WS_PATH).trimEnd('/')
        return Triple(secure, authority, basePath)
    }

    fun publicBaseUrlToWorkerWsUrl(rawUrl: String): String {
        val (secure, authority, basePath) = parseNormalized(rawUrl)
        return "${if (secure) "wss" else "ws"}://$authority$basePath$DEFAULT_WS_PATH"
    }

    fun resolveEndpoints(rawUrl: String): Pair<String, String> {
        val (secure, authority, basePath) = parseNormalized(rawUrl)
        val wsUrl = "${if (secure) "wss" else "ws"}://$authority$basePath$DEFAULT_WS_PATH"
        val httpBaseUrl = "${if (secure) "https" else "http"}://$authority$basePath"
        return wsUrl to httpBaseUrl
    }
}

@Serializable
data class WebSearchConfig(
    @YamlComment("外部联网搜索后端：NONE / DEEPSEEK / TAVILY / BRAVE / SEARXNG")
    val provider: String = "NONE",
    @YamlComment("DeepSeek / Tavily / Brave Search API Key（留空时不可用）")
    val apiKey: String = "",
    @YamlComment("SearXNG 或自定义搜索端点基础 URL（DeepSeek 默认 https://api.deepseek.com）")
    val baseUrl: String = "",
)

@Serializable
data class McpServerConfig(
    @YamlComment("MCP 服务器唯一标识（仅允许字母/数字/下划线/短横线，工具名前缀为 mcp__<name>__<tool>）")
    val name: String = "",
    @YamlComment("是否启用该 MCP 服务器")
    val enabled: Boolean = true,
    @YamlComment("远程 Streamable HTTP MCP 地址（如 https://mcp.tavily.com/mcp/）")
    val url: String = "",
    @YamlComment("可选：自定义 HTTP 请求头（如 Authorization: Bearer xxx；落盘视图自动脱敏）")
    val headers: Map<String, String> = emptyMap(),
    @YamlComment("可选：仅暴露白名单中的工具名（留空表示暴露该 MCP 的全部工具）")
    val allowedTools: List<String> = emptyList(),
    @YamlComment("单次连接与工具调用超时时间（秒，默认 30）")
    val timeoutSeconds: Int = 30,
) {
    fun mergeStoredHeaders(stored: Map<String, String>): Map<String, String> = buildMap {
        for ((kRaw, v) in headers) {
            val k = kRaw.trim()
            if (k.isEmpty()) continue
            val resolved = if (v.isEmpty() && stored.containsKey(k)) stored.getValue(k) else v
            if (resolved.isNotEmpty()) put(k, resolved)
        }
    }
}

@Serializable
data class AgentCentralConfig(
    @YamlComment("是否启用平台内置托管 Agent 功能")
    val enabled: Boolean = false,
    @YamlComment("用户 LLM API Key AES-256-GCM 主加密密钥（32 字节 Base64，可用 openssl rand -base64 32 生成；开启后必填）")
    val encryptionKey: String = "",
    @YamlComment("可选：指向已独立部署的 agent-sidecar 地址（如 http://127.0.0.1:18765）；留空则由中央自动拉起并看护本地子进程")
    val sidecarUrl: String = "",
    @YamlComment("本地拉起 agent-sidecar 监听的 127.0.0.1 端口（0 表示自动选空闲端口）")
    val sidecarBindPort: Int = 0,
    @YamlComment("本机未安装 bun 时自动下载便携版 bun 的 URL 模板（支持 {platform}=linux-x64/linux-aarch64/darwin-aarch64/darwin-x64/windows-x64）")
    val bunDownloadUrls: List<String> = listOf(
        "https://github.com/oven-sh/bun/releases/download/bun-v1.3.10/bun-{platform}.zip",
    ),
    @YamlComment("单个用户同时运行的托管 Agent 上限")
    val maxConcurrentRunsPerUser: Int = 2,
    @YamlComment("全平台同时运行的托管 Agent 上限")
    val maxGlobalRuns: Int = 8,
    @YamlComment("单次运行允许设置的最大墙钟时长上限（分钟，默认 1440 即 24 小时）")
    val maxDurationMinutes: Int = 1440,
    @YamlComment("是否允许用户配置内网/本地 LLM baseUrl（如 Ollama / vLLM）；默认 false 防 SSRF")
    val allowPrivateBaseUrl: Boolean = false,
    @YamlComment("服务端重启后是否自动接续重启前处于运行中的托管 Agent")
    val autoResumeOnRestart: Boolean = true,
    @YamlComment("可选：仅注入给本地 agent-sidecar 子进程的出站 HTTP/HTTPS 代理（如 http://127.0.0.1:8888；留空直连，不影响中央与 Worker 通信）")
    val proxyUrl: String = "",
    @YamlComment("可选：不走代理的直连域名/IP 列表（始终自动追加 127.0.0.1,localhost,::1 保障回环回调直连）")
    val noProxy: List<String> = listOf(
        ".deepseek.com", ".kimi.com", ".moonshot.cn", ".bigmodel.cn", ".aliyuncs.com", ".minimaxi.com",
    ),
    @YamlComment("沙箱外联网搜索工具配置")
    val webSearch: WebSearchConfig = WebSearchConfig(),
    @YamlComment("平台统一外接远程 HTTP MCP 服务器列表（供所有内置托管 Agent 使用）")
    val mcpServers: List<McpServerConfig> = emptyList(),
)

@Serializable
data class CentralYamlConfig(
    @YamlComment("配置文件结构版本号（请勿手动修改；低于当前程序内置版本时，启动或重载会自动补齐增删的配置项并更新此版本号）")
    val configVersion: Int = 0,
    @YamlComment("HTTP 服务监听配置")
    val ktor: KtorConfig = KtorConfig(),
    @YamlComment("CORS 允许的前端域名（支持通配符例如 *.example.com；debug=true 时自动放行全部）")
    val serverHost: List<String> = listOf("127.0.0.1", "localhost"),
    @YamlComment("JWT 令牌签名配置")
    val jwt: JwtConfig = JwtConfig(),
    @YamlComment("PostgreSQL 数据库连接配置")
    val database: DatabaseRootConfig = DatabaseRootConfig(),
    @YamlComment("平台全局与工作区配置")
    val system: SystemConfig = SystemConfig(),
    @YamlComment("注册、邀请码与看板读权限配置")
    val auth: AuthConfig = AuthConfig(),
    @YamlComment("系统发信 SMTP 邮件配置（注册验证码、找回密码、换绑邮箱必需）")
    val mail: MailConfig = MailConfig(),
    @YamlComment("Agent 会话并发与超时回收策略")
    val sessions: SessionConfig = SessionConfig(),
    @YamlComment("Lean 诊断与正式验收作业配置")
    val jobs: JobConfig = JobConfig(),
    @YamlComment("文件大小上限与受保护路径策略")
    val files: FileConfig = FileConfig(),
    @YamlComment("中央服务器内置本地 Lean 执行器配置")
    val localExecutor: LocalExecutorConfig = LocalExecutorConfig(),
    @YamlComment("多版本 Lean 工具链与隔离模式配置（供内置本地执行器使用）")
    val runtime: RuntimeConfig = RuntimeConfig(),
    @YamlComment("内置托管 Agent 中央编排、API Key 加密与 Sidecar 配置")
    val agent: AgentCentralConfig = AgentCentralConfig(),
    @YamlComment("日志过滤与落盘配置")
    val logger: LoggerConfig = LoggerConfig(),
) {
    fun toAdminSettingsView() = AdminSettingsView(
        auth = auth,
        mail = mail.copy(password = ""),
        system = system.copy(
            frontendDir = "", workspaceTemplateDir = "",
            workerBundle = system.workerBundle.copy(jreCacheDir = "", workerJarPath = null, jreDownloadUrls = emptyList(), localJreOverrides = emptyMap()),
        ),
        sessions = sessions, jobs = jobs, files = files,
        agent = agent.copy(
            encryptionKey = "", sidecarUrl = "", sidecarBindPort = 0, bunDownloadUrls = emptyList(),
            webSearch = agent.webSearch.copy(apiKey = ""),
            mcpServers = agent.mcpServers.map { s -> s.copy(headers = s.headers.mapValues { "" }) },
        ),
        logger = logger,
        hasMailPassword = mail.password.isNotBlank(),
        hasWebSearchApiKey = agent.webSearch.apiKey.isNotBlank(),
        hasAgentEncryptionKey = agent.encryptionKey.isNotBlank(),
    )

    fun applyAdminSettings(req: AdminSettingsView): CentralYamlConfig {
        fun cleanList(xs: List<String>) = xs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        fun mergeSecret(incoming: String, clear: Boolean, existing: String) = when {
            clear -> ""; incoming.isNotEmpty() -> incoming; else -> existing
        }

        val wb = req.system.workerBundle
        val ses = req.sessions; val j = req.jobs; val f = req.files; val ag = req.agent
        val baseUrl = requireHttpUrl(req.system.publicBaseUrl, "publicBaseUrl")
        val cleanPlatforms = cleanList(wb.platforms)
        val rawScratch = f.scratchPrefix.trim().trimStart('/')
        val searchProvider = ag.webSearch.provider.trim().uppercase()
        val searchBaseUrl = ag.webSearch.baseUrl.trim().let { if (it.isEmpty()) "" else requireHttpUrl(it, "webSearch.baseUrl") }
        val proxyUrl = ag.proxyUrl.trim().let { if (it.isEmpty()) "" else requireHttpUrl(it, "agent.proxyUrl", trimTrailingSlash = false) }
        val existingMcpByName = agent.mcpServers.associateBy { it.name }
        val mcpNameRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,31}$")
        val cleanMcpServers = ag.mcpServers.map { raw ->
            val name = raw.name.trim()
            require(mcpNameRegex.matches(name)) { "MCP 服务器标识名不合法（仅允许 1~32 位字母/数字/下划线/短横线且须字母数字开头）: '$name'" }
            val url = requireHttpUrl(raw.url, "MCP[$name].url", trimTrailingSlash = false)
            require(raw.timeoutSeconds in 5..300) { "MCP[$name].timeoutSeconds 须在 5..300 秒之间" }
            val mergedHeaders = raw.mergeStoredHeaders(existingMcpByName[name]?.headers.orEmpty())
            McpServerConfig(name, raw.enabled, url, mergedHeaders, cleanList(raw.allowedTools), raw.timeoutSeconds)
        }
        require(cleanMcpServers.map { it.name }.distinct().size == cleanMcpServers.size) { "MCP 服务器标识名不能重复" }

        require(req.mail.port in 1..65535) { "mail.port 须在 1..65535 之间" }
        require(cleanPlatforms.all { it in setOf("linux-x64", "linux-arm64", "macos-arm64", "macos-x64", "windows-x64") }) { "存在不支持的算力节点平台" }
        require(rawScratch.isNotEmpty() && !rawScratch.contains("..") && !rawScratch.contains('\\')) { "scratchPrefix 不合法" }
        require(searchProvider in setOf("NONE", "DEEPSEEK", "TAVILY", "BRAVE", "SEARXNG")) { "不支持的 webSearch.provider: $searchProvider" }
        require(
            req.auth.tokenValidityDays >= 1L && req.mail.timeoutSeconds >= 1 && req.system.workspaceVersion >= 1 &&
                wb.downloadTimeoutSeconds >= 1L &&
                ses.inactivityTimeoutSeconds >= 1L && ses.sweepIntervalSeconds >= 1L && ses.maxActiveSessionsGlobal >= 1 && ses.maxActiveSessionsPerUser >= 1 &&
                j.diagnosticTimeoutSeconds >= 1L && j.splitTypecheckTimeoutSeconds >= 1L && j.acceptanceTimeoutSeconds >= 1L &&
                j.maxDiagnosticRetries >= 0 && j.workerHeartbeatTimeoutSeconds >= 1L && j.artifactCacheMaxBytes >= 0L &&
                f.maxWriteBytes >= 1L && f.maxDocUploadBytes >= 1L && f.maxReadBytes >= 1L && f.maxReadLines >= 1 && f.maxListEntries >= 1 &&
                ag.maxConcurrentRunsPerUser >= 1 && ag.maxGlobalRuns >= 1 && ag.maxDurationMinutes >= 1 &&
                req.logger.logFileSaveTime.inWholeDays >= 1L
        ) { "数值配置项不能小于允许的最小值（正数项须 >= 1，可选上限项须 >= 0）" }

        return copy(
            auth = req.auth.copy(inviteCode = req.auth.inviteCode.trim(), inviteCodes = cleanList(req.auth.inviteCodes)),
            mail = req.mail.copy(
                host = req.mail.host.trim(), username = req.mail.username.trim(),
                password = mergeSecret(req.mail.password, req.clearMailPassword, mail.password),
                fromAddress = req.mail.fromAddress.trim(), fromName = req.mail.fromName.trim().ifEmpty { "Voirilean" },
            ),
            system = system.copy(
                workspaceVersion = req.system.workspaceVersion, publicBaseUrl = baseUrl,
                workerBundle = system.workerBundle.copy(enabled = wb.enabled, platforms = cleanPlatforms, downloadTimeoutSeconds = wb.downloadTimeoutSeconds),
            ),
            sessions = ses,
            jobs = j.copy(allowedAxioms = cleanList(j.allowedAxioms), forbiddenTokens = cleanList(j.forbiddenTokens)),
            files = f.copy(protectedPaths = cleanList(f.protectedPaths), scratchPrefix = if (rawScratch.endsWith("/")) rawScratch else "$rawScratch/"),
            agent = agent.copy(
                enabled = ag.enabled, maxConcurrentRunsPerUser = ag.maxConcurrentRunsPerUser, maxGlobalRuns = ag.maxGlobalRuns,
                maxDurationMinutes = ag.maxDurationMinutes, allowPrivateBaseUrl = ag.allowPrivateBaseUrl,
                autoResumeOnRestart = ag.autoResumeOnRestart, proxyUrl = proxyUrl, noProxy = cleanList(ag.noProxy),
                webSearch = WebSearchConfig(searchProvider, mergeSecret(ag.webSearch.apiKey, req.clearWebSearchApiKey, agent.webSearch.apiKey), searchBaseUrl),
                mcpServers = cleanMcpServers,
            ),
            logger = LoggerConfig(
                matchers = cleanList(req.logger.matchers), whiteList = req.logger.whiteList,
                levelName = req.logger.levelName.trim().uppercase(), showLoggerName = req.logger.showLoggerName,
                color = logger.color, effect = logger.effect, logFileSaveTime = req.logger.logFileSaveTime,
            ),
        )
    }
}

@Serializable
data class AdminSettingsView(
    val auth: AuthConfig, val mail: MailConfig, val system: SystemConfig, val sessions: SessionConfig,
    val jobs: JobConfig, val files: FileConfig, val agent: AgentCentralConfig, val logger: LoggerConfig,
    val hasMailPassword: Boolean = false, val hasWebSearchApiKey: Boolean = false, val hasAgentEncryptionKey: Boolean = false,
    val clearMailPassword: Boolean = false, val clearWebSearchApiKey: Boolean = false,
)

@Serializable
data class WorkerYamlConfig(
    @YamlComment("配置文件结构版本号（请勿手动修改；低于当前程序内置版本时，启动或重载会自动补齐增删的配置项并更新此版本号）")
    val configVersion: Int = 0,
    @YamlComment("从属算力节点连接中央服务器的配置")
    val worker: WorkerConfig = WorkerConfig(),
    @YamlComment("多版本 Lean 工具链自动供给与隔离模式配置")
    val runtime: RuntimeConfig = RuntimeConfig(),
    @YamlComment("日志过滤与落盘配置")
    val logger: LoggerConfig = LoggerConfig(),
)

object ConfigLoader {
    const val CURRENT_CONFIG_VERSION: Int = 12

    private val logger by lazy { VoirileanLogger.getLogger<ConfigLoader>() }

    val configSerializer = Yaml(
        configuration = YamlConfiguration(
            sequenceStyle = SequenceStyle.Flow,
            strictMode = false,
            anchorsAndAliases = AnchorsAndAliases.Permitted(null),
        )
    )

    @Volatile
    var central: CentralYamlConfig = CentralYamlConfig(configVersion = CURRENT_CONFIG_VERSION)
        private set

    @Volatile
    var worker: WorkerYamlConfig = WorkerYamlConfig(configVersion = CURRENT_CONFIG_VERSION)
        private set

    @Volatile
    var activeMode: ServerMode = ServerMode.CENTRAL
        private set

    @Volatile
    var activeConfigFile: File? = null
        private set

    val runtime: RuntimeConfig
        get() = if (activeMode == ServerMode.WORKER) worker.runtime else central.runtime

    @Volatile
    var activeCapacity: WorkerCapacityConfig = WorkerCapacityConfig()
        private set

    fun applyWorkerCapacity(value: WorkerCapacityConfig) {
        activeCapacity = value
    }

    private inline fun <reified T> initConfigFile(
        mode: ServerMode,
        file: File,
        defaults: T,
        setCfg: (T) -> Unit,
        loggerOf: (T) -> LoggerConfig,
    ): Boolean {
        val targetFile = file.absoluteFile
        activeMode = mode
        activeConfigFile = targetFile
        if (!targetFile.exists()) {
            FileUtils.atomicWriteText(targetFile, configSerializer.encodeToString(defaults) + "\n")
            setCfg(defaults)
            applyLoggerConfig(loggerOf(defaults))
            return true
        }
        reloadAll()
        return false
    }

    private inline fun <reified T> loadOrUpgrade(
        file: File,
        text: String,
        label: String,
        versionOf: (T) -> Int,
        upgrade: (T) -> T,
        setCfg: (T) -> Unit,
        loggerOf: (T) -> LoggerConfig,
    ) {
        val parsed = configSerializer.decodeFromString<T>(text)
        val oldVersion = versionOf(parsed)
        val effective = if (oldVersion < CURRENT_CONFIG_VERSION) {
            upgrade(parsed).also { upgraded ->
                FileUtils.atomicWriteText(file, configSerializer.encodeToString(upgraded) + "\n")
                logger.info("Auto-upgraded $label config ${file.absolutePath} from configVersion=$oldVersion to $CURRENT_CONFIG_VERSION")
            }
        } else {
            parsed
        }
        setCfg(effective)
        applyLoggerConfig(loggerOf(effective))
    }

    /** Initializes central config from a single YAML file. Returns true if the file was newly generated. */
    fun initCentral(file: File): Boolean = initConfigFile(
        mode = ServerMode.CENTRAL,
        file = file,
        defaults = CentralYamlConfig(configVersion = CURRENT_CONFIG_VERSION),
        setCfg = { central = it },
        loggerOf = { it.logger },
    )

    /** Initializes worker config from a single YAML file. Returns true if the file was newly generated. */
    fun initWorker(file: File): Boolean = initConfigFile(
        mode = ServerMode.WORKER,
        file = file,
        defaults = WorkerYamlConfig(configVersion = CURRENT_CONFIG_VERSION),
        setCfg = { worker = it },
        loggerOf = { it.logger },
    )

    fun reloadAll() {
        val file = activeConfigFile?.absoluteFile ?: return
        val text = file.readText()
        if (activeMode == ServerMode.WORKER) {
            loadOrUpgrade<WorkerYamlConfig>(
                file = file,
                text = text,
                label = "worker",
                versionOf = { it.configVersion },
                upgrade = { it.copy(configVersion = CURRENT_CONFIG_VERSION) },
                setCfg = { worker = it },
                loggerOf = { it.logger },
            )
        } else {
            loadOrUpgrade<CentralYamlConfig>(
                file = file,
                text = text,
                label = "central",
                versionOf = { it.configVersion },
                upgrade = { it.copy(configVersion = CURRENT_CONFIG_VERSION) },
                setCfg = { central = it },
                loggerOf = { it.logger },
            )
        }
        logger.config("Reloaded config from ${file.absolutePath}")
    }

    fun updateCentral(transform: (CentralYamlConfig) -> CentralYamlConfig): CentralYamlConfig {
        val file = activeConfigFile?.absoluteFile
        val base = if (file != null && file.isFile) {
            configSerializer.decodeFromString<CentralYamlConfig>(file.readText())
        } else {
            central
        }
        val updated = transform(base).copy(configVersion = CURRENT_CONFIG_VERSION)
        if (file != null) {
            FileUtils.atomicWriteText(file, configSerializer.encodeToString(updated) + "\n")
        }
        central = updated
        applyLoggerConfig(updated.logger)
        logger.info("Updated and hot-reloaded central config${file?.let { " at ${it.absolutePath}" }.orEmpty()}")
        return updated
    }

    internal fun setLoggerConfig(value: LoggerConfig) {
        if (activeMode == ServerMode.WORKER) {
            worker = worker.copy(logger = value)
        } else {
            central = central.copy(logger = value)
        }
        applyLoggerConfig(value)
    }

    private fun applyLoggerConfig(new: LoggerConfig) {
        runCatching {
            VoirileanLogger.globalLogger.logger.level = new.level
            Console.ansiEffectMode = if (new.effect) EffectDisplayMode.ON else EffectDisplayMode.OFF
            Console.ansiColorMode = new.color
            ToFileHandler.clearOld(new.logFileSaveTime)
        }
    }
}

val authConfig: AuthConfig get() = ConfigLoader.central.auth
val mailConfig: MailConfig get() = ConfigLoader.central.mail
val agentCentralConfig: AgentCentralConfig get() = ConfigLoader.central.agent
val capacityConfig: WorkerCapacityConfig get() = ConfigLoader.activeCapacity
val fileConfig: FileConfig get() = ConfigLoader.central.files
val jobConfig: JobConfig get() = ConfigLoader.central.jobs
val localExecutorConfig: LocalExecutorConfig get() = ConfigLoader.central.localExecutor
val runtimeConfig: RuntimeConfig get() = ConfigLoader.runtime
val sessionConfig: SessionConfig get() = ConfigLoader.central.sessions
val systemConfig: SystemConfig get() = ConfigLoader.central.system
val workerConfig: WorkerConfig get() = ConfigLoader.worker.worker

var loggerConfig: LoggerConfig
    get() = if (ConfigLoader.activeMode == ServerMode.WORKER) ConfigLoader.worker.logger else ConfigLoader.central.logger
    set(value) = ConfigLoader.setLoggerConfig(value)

fun requireHttpUrl(raw: String, label: String, trimTrailingSlash: Boolean = true): String =
    raw.trim().let { if (trimTrailingSlash) it.trimEnd('/') else it }.also { s ->
        val u = runCatching { URI(s) }.getOrNull()
        require(u != null && u.scheme?.lowercase() in setOf("http", "https") && !u.host.isNullOrBlank()) {
            "$label 必须为合法的 http:// 或 https:// 地址"
        }
    }
