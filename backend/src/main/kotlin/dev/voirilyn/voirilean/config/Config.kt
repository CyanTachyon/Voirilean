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
import dev.voirilyn.voirilean.logger.ToFileHandler
import dev.voirilyn.voirilean.logger.VoirileanLogger
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File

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
    val driver: String? = null,
    val lazyInit: Boolean = false,
    val poolSize: Int = 10,
)

@Serializable
data class DatabaseRootConfig(
    val sql: SqlDbConfig = SqlDbConfig(),
)

@Serializable
data class KtorSubsetConfig(
    val ktor: KtorConfig = KtorConfig(),
    val serverHost: List<String> = listOf("127.0.0.1", "localhost"),
    val jwt: JwtConfig = JwtConfig(),
    val database: DatabaseRootConfig = DatabaseRootConfig(),
)

@Serializable
data class CentralYamlConfig(
    @YamlComment("HTTP 服务监听配置")
    val ktor: KtorConfig = KtorConfig(),
    @YamlComment("CORS 允许的前端域名（支持通配符例如 *.example.com；debug=true 时自动放行全部）")
    val serverHost: List<String> = listOf("127.0.0.1", "localhost"),
    @YamlComment("JWT 令牌签名配置")
    val jwt: JwtConfig = JwtConfig(),
    @YamlComment("PostgreSQL 数据库连接配置")
    val database: DatabaseRootConfig = DatabaseRootConfig(),
    @YamlComment("平台全局与新项目默认策略")
    val system: SystemConfig = SystemConfig(),
    @YamlComment("注册、邀请码与看板读权限配置")
    val auth: AuthConfig = AuthConfig(),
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
    @YamlComment("算力槽位、内存配额与暖缓存容量配置（供内置本地执行器使用）")
    val capacity: CapacityConfig = CapacityConfig(),
    @YamlComment("日志过滤与落盘配置")
    val logger: LoggerConfig = LoggerConfig(),
)

@Serializable
data class WorkerYamlConfig(
    @YamlComment("从属算力节点连接中央服务器的配置")
    val worker: WorkerConfig = WorkerConfig(),
    @YamlComment("多版本 Lean 工具链自动供给与隔离模式配置")
    val runtime: RuntimeConfig = RuntimeConfig(),
    @YamlComment("本节点算力槽位、内存配额与暖缓存容量配置")
    val capacity: CapacityConfig = CapacityConfig(),
    @YamlComment("日志过滤与落盘配置")
    val logger: LoggerConfig = LoggerConfig(),
)

object ConfigLoader {
    private val logger by lazy { VoirileanLogger.getLogger<ConfigLoader>() }

    val configSerializer = Yaml(
        configuration = YamlConfiguration(
            sequenceStyle = SequenceStyle.Flow,
            strictMode = false,
            anchorsAndAliases = AnchorsAndAliases.Permitted(null),
        )
    )

    @Volatile
    var central: CentralYamlConfig = CentralYamlConfig()
        private set

    @Volatile
    var worker: WorkerYamlConfig = WorkerYamlConfig()
        private set

    @Volatile
    var activeMode: ServerMode = ServerMode.CENTRAL
        private set

    @Volatile
    var activeConfigFile: File? = null
        private set

    val runtime: RuntimeConfig
        get() = if (activeMode == ServerMode.WORKER) worker.runtime else central.runtime

    val capacity: CapacityConfig
        get() = if (activeMode == ServerMode.WORKER) worker.capacity else central.capacity

    var loggerCfg: LoggerConfig
        get() = if (activeMode == ServerMode.WORKER) worker.logger else central.logger
        set(value) {
            if (activeMode == ServerMode.WORKER) {
                worker = worker.copy(logger = value)
            } else {
                central = central.copy(logger = value)
            }
            applyLoggerConfig(value)
        }

    /** Initializes central config from a single YAML file. Returns true if the file was newly generated. */
    fun initCentral(file: File): Boolean {
        activeMode = ServerMode.CENTRAL
        activeConfigFile = file
        if (!file.exists()) {
            val defaults = CentralYamlConfig()
            file.parentFile?.mkdirs()
            file.writeText(configSerializer.encodeToString(defaults))
            central = defaults
            applyLoggerConfig(defaults.logger)
            return true
        }
        reloadAll()
        return false
    }

    /** Initializes worker config from a single YAML file. Returns true if the file was newly generated. */
    fun initWorker(file: File): Boolean {
        activeMode = ServerMode.WORKER
        activeConfigFile = file
        if (!file.exists()) {
            val defaults = WorkerYamlConfig()
            file.parentFile?.mkdirs()
            file.writeText(configSerializer.encodeToString(defaults))
            worker = defaults
            applyLoggerConfig(defaults.logger)
            return true
        }
        reloadAll()
        return false
    }

    fun reloadAll() {
        val file = activeConfigFile ?: return
        val text = file.readText()
        if (activeMode == ServerMode.WORKER) {
            val parsed = configSerializer.decodeFromString<WorkerYamlConfig>(text)
            worker = parsed
            applyLoggerConfig(parsed.logger)
        } else {
            val parsed = configSerializer.decodeFromString<CentralYamlConfig>(text)
            central = parsed
            applyLoggerConfig(parsed.logger)
        }
        logger.config("Reloaded config from ${file.absolutePath}")
    }

    fun encodeKtorSubset(cfg: CentralYamlConfig = central): String =
        configSerializer.encodeToString(
            KtorSubsetConfig(
                ktor = cfg.ktor,
                serverHost = cfg.serverHost,
                jwt = cfg.jwt,
                database = cfg.database,
            )
        )

    fun sections(): Set<String> = if (activeMode == ServerMode.WORKER) {
        setOf("worker", "runtime", "capacity", "logger")
    } else {
        setOf("ktor", "serverHost", "database", "system", "auth", "sessions", "jobs", "files", "localExecutor", "runtime", "capacity", "logger")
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
