package dev.voirilyn.voirilean

import com.charleskorn.kaml.Yaml
import dev.voirilyn.voirilean.JwtAuth.initJwtAuth
import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.console.AnsiEffect
import dev.voirilyn.voirilean.console.Console
import dev.voirilyn.voirilean.console.SimpleAnsiColor
import dev.voirilyn.voirilean.dataClass.Permission
import dev.voirilyn.voirilean.database.SqlDatabase
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.dispatch.CentralLocalExecutor
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.TelemetryStore
import dev.voirilyn.voirilean.jobs.AcceptanceService
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.authentication.installAuthentication
import dev.voirilyn.voirilean.plugin.autoHead.installAutoHead
import dev.voirilyn.voirilean.plugin.compression.installCompression
import dev.voirilyn.voirilean.plugin.contentNegotiation.installContentNegotiation
import dev.voirilyn.voirilean.plugin.cors.installCORS
import dev.voirilyn.voirilean.plugin.doubleReceive.installDoubleReceive
import dev.voirilyn.voirilean.plugin.koin.installCentralKoin
import dev.voirilyn.voirilean.plugin.koin.startWorkerKoin
import dev.voirilyn.voirilean.plugin.rateLimit.installRateLimit
import dev.voirilyn.voirilean.plugin.sse.installSSE
import dev.voirilyn.voirilean.plugin.statusPages.installStatusPages
import dev.voirilyn.voirilean.plugin.webSockets.installWebSockets
import dev.voirilyn.voirilean.route.router
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.storage.StorageJanitor
import dev.voirilyn.voirilean.utils.Power
import dev.voirilyn.voirilean.worker.WorkerRuntime
import io.ktor.server.application.*
import io.ktor.server.netty.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.koin.ktor.ext.inject
import java.io.File
import kotlin.properties.Delegates
import kotlin.system.exitProcess

enum class ServerMode {
    CENTRAL,
    WORKER,
}

lateinit var version: String
    private set
lateinit var workDir: File
    private set
lateinit var dataDir: File
    private set
var debug by Delegates.notNull<Boolean>()
    private set
var mode: ServerMode = ServerMode.CENTRAL
    private set

private data class CliOptions(
    val ktorArgs: Array<String>,
    val configFile: File,
    val migrateOnly: Boolean,
    val bootstrapAdmin: String?,
)

private const val CLI_USAGE =
    "Usage:\n" +
        "  java -jar voirilean.jar center [options...]\n" +
        "  java -jar voirilean.jar worker [options...]"

private fun parseCommandLineArgs(args: Array<String>): CliOptions {
    val argsMap = linkedMapOf<String, String>()
    val positionalArgs = mutableListOf<String>()
    var i = 0
    while (i < args.size) {
        val arg = args[i]
        when {
            arg == "-h" || arg == "--help" -> {
                println(CLI_USAGE)
                exitProcess(0)
            }
            arg.startsWith("--") -> {
                val eq = arg.indexOf('=')
                if (eq != -1) {
                    argsMap["-" + arg.substring(2, eq)] = arg.substring(eq + 1)
                } else {
                    val key = "-" + arg.substring(2)
                    val next = args.getOrNull(i + 1)
                    if (next != null && !next.startsWith("-")) {
                        argsMap[key] = next
                        i++
                    } else {
                        argsMap[key] = "true"
                    }
                }
            }
            arg.startsWith("-") && '=' in arg -> {
                val eq = arg.indexOf('=')
                argsMap[arg.take(eq)] = arg.drop(eq + 1)
            }
            arg.startsWith("-") -> {
                val next = args.getOrNull(i + 1)
                if (next != null && !next.startsWith("-")) {
                    argsMap[arg] = next
                    i++
                } else {
                    argsMap[arg] = "true"
                }
            }
            else -> positionalArgs.add(arg)
        }
        i++
    }

    val rawMode = positionalArgs.firstOrNull()?.lowercase()
        ?: throw IllegalArgumentException("Missing server mode ('center' or 'worker').\n$CLI_USAGE")
    mode = when (rawMode) {
        "center" -> ServerMode.CENTRAL
        "worker" -> ServerMode.WORKER
        else -> throw IllegalArgumentException("Unknown server mode '$rawMode', expected 'center' or 'worker'.\n$CLI_USAGE")
    }
    val extraArgs = positionalArgs.drop(1)

    val explicitConfig = argsMap["-config"]?.let { File(it) }
    workDir = (argsMap["-workDir"] ?: argsMap["-work-dir"])?.let { File(it) }
        ?: explicitConfig?.absoluteFile?.parentFile
        ?: File(".")
    workDir.mkdirs()

    dataDir = (argsMap["-dataDir"] ?: argsMap["-data-dir"])?.let { File(it) } ?: File(workDir, "data")
    dataDir.mkdirs()

    debug = argsMap["-debug"].toBoolean()
    System.setProperty("io.ktor.development", "$debug")

    val ignoredKeys = setOf("-config", "-workDir", "-work-dir", "-dataDir", "-data-dir", "-debug", "-mode", "-migrate", "-bootstrapAdmin", "-bootstrap-admin")
    val resArgs = (argsMap.entries.filterNot { it.key in ignoredKeys }.map { (k, v) -> "$k=$v" } + extraArgs).toTypedArray()
    val configFile = explicitConfig ?: File(workDir, "config.yaml")
    val migrateOnly = argsMap["-migrate"].toBoolean()
    val bootstrapAdmin = argsMap["-bootstrapAdmin"] ?: argsMap["-bootstrap-admin"]

    return CliOptions(resArgs, configFile, migrateOnly, bootstrapAdmin)
}

fun main(args: Array<String>) {
    val javaVersion = System.getProperty("java.specification.version")
    if (javaVersion != "17") {
        System.err.println("Java version is $javaVersion, but Voirilean requires Java 17.")
        exitProcess(1)
    }

    val options = runCatching { parseCommandLineArgs(args) }.getOrElse {
        System.err.println(it.message)
        exitProcess(1)
    }

    Power.init()
    version = "0.1.0"

    Loader.getResource(Loader.VOIRILEAN_LOGO)
        ?.bufferedReader()
        ?.forEachLine { println("${SimpleAnsiColor.CYAN}${AnsiEffect.BOLD}$it${dev.voirilyn.voirilean.console.AnsiStyle.RESET}") }

    if (mode == ServerMode.WORKER) {
        Power.acquireInstanceLock(File(dataDir, ".worker.lock"))
        val firstInit = !ConfigLoader.getConfigFile("worker.yml").exists()
        ConfigLoader.initWorker()
        if (firstInit) {
            VoirileanLogger.getLogger().warning(
                "Worker configs initialized under ${File(workDir, ConfigLoader.CONFIG_DIR).absolutePath}. Please review worker.yml/runtime.yml/capacity.yml and restart."
            )
            Power.releaseInstanceLock()
            return
        }
        val koinApp = startWorkerKoin()
        val runtime = koinApp.koin.get<WorkerRuntime>()
        Power.registerShutdownCallback { runtime.stop() }
        Console.startConsoleCommandHandler()
        runBlocking { runtime.run() }
        Power.shutdown(0, "Worker exited")
    }

    Power.acquireInstanceLock(File(dataDir, ".central.lock"))
    val configJustCreated = !options.configFile.exists()
    if (configJustCreated) {
        options.configFile.parentFile?.mkdirs()
        options.configFile.createNewFile()
        Loader.getResource("default_config.yaml")?.readAllBytes()?.let(options.configFile::writeBytes)
            ?: error("default_config.yaml not found")
        ConfigLoader.initCentral()
        VoirileanLogger.getLogger().severe(
            "config.yaml not found, default central configs created under ${workDir.absolutePath}. Modify them and restart."
        )
        Power.releaseInstanceLock()
        return
    }
    ConfigLoader.initCentral()

    val defaultConfig = Loader.getResource("application.yaml") ?: error("application.yaml not found")
    val customConfig = options.configFile.inputStream()
    val resConfig = Loader.mergeConfigs(defaultConfig, customConfig)

    if (options.migrateOnly || options.bootstrapAdmin != null) {
        val yamlText = Yaml.default.encodeToString(resConfig)
        val koinApp = org.koin.core.context.startKoin { }
        SqlDatabase.initStandalone(yamlText, koinApp.koin)
        if (options.bootstrapAdmin != null) {
            val password = System.getenv("VOIRILEAN_ADMIN_PASSWORD")
                ?.takeIf { it.isNotBlank() }
                ?: error("VOIRILEAN_ADMIN_PASSWORD env var is required for -bootstrapAdmin")
            val users = koinApp.koin.get<Users>()
            runBlocking {
                val existing = users.findByUsername(options.bootstrapAdmin)
                if (existing == null) {
                    val created = users.createUser(
                        username = options.bootstrapAdmin,
                        displayName = options.bootstrapAdmin,
                        email = null,
                        password = password,
                        permission = Permission.ADMIN,
                    )
                    VoirileanLogger.getLogger().info("Bootstrapped ADMIN user '${created.username}' (id=${created.id}, workUuid=${created.workUuid})")
                } else {
                    users.updatePermission(existing.id, Permission.ADMIN)
                    users.changePassword(existing.id, password)
                    VoirileanLogger.getLogger().info("Updated existing user '${existing.username}' to ADMIN")
                }
            }
        }
        VoirileanLogger.getLogger().info("Database migration complete.")
        Power.releaseInstanceLock()
        return
    }

    val tempFile = File.createTempFile("voirilean-resConfig", ".yaml").apply { deleteOnExit() }
    tempFile.writeText(Yaml.default.encodeToString(resConfig))
    val resArgs = options.ktorArgs + "-config=${tempFile.absolutePath}"
    EngineMain.main(resArgs)
    Power.shutdown(0, "Central server stopped")
}

@Suppress("unused")
fun Application.init() {
    version = environment.config.propertyOrNull("version")?.getString() ?: "0.1.0"
    if (debug) VoirileanLogger.globalLogger.warning("Debug mode is enabled")

    installCentralKoin()
    Console.startConsoleCommandHandler()

    with(JwtAuth) { initJwtAuth() }

    installAuthentication()
    installAutoHead()
    installCompression()
    installContentNegotiation()
    installCORS()
    installDoubleReceive()
    installRateLimit()
    installSSE()
    installStatusPages()
    installWebSockets()

    SqlDatabase.apply { this@init.init() }

    val sourceStore by inject<SourceStore>()
    val sessionLifecycle by inject<SessionLifecycleService>()
    val acceptanceService by inject<AcceptanceService>()
    val jobDispatcher by inject<JobDispatcher>()
    val centralLocalExecutor by inject<CentralLocalExecutor>()
    val telemetryStore by inject<TelemetryStore>()
    val storageJanitor by inject<StorageJanitor>()

    sourceStore.ensureBaseDirs()
    jobDispatcher.attachAcceptanceService(acceptanceService)
    runBlocking { jobDispatcher.recoverOrphanedJobsOnStartup() }
    sessionLifecycle.start(this)
    jobDispatcher.start(this)
    runBlocking { centralLocalExecutor.start() }
    telemetryStore.start(this)
    storageJanitor.start(this)

    Power.registerShutdownCallback {
        centralLocalExecutor.stop()
        jobDispatcher.stop()
        sessionLifecycle.stop()
        telemetryStore.stop()
        storageJanitor.stop()
    }

    router()
}
