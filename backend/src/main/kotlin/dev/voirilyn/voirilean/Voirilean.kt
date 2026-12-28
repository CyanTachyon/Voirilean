package dev.voirilyn.voirilean

import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.console.AnsiEffect
import dev.voirilyn.voirilean.console.Console
import dev.voirilyn.voirilean.console.SimpleAnsiColor
import dev.voirilyn.voirilean.dataClass.Permission
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.database.SqlDatabase
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.dispatch.CentralLocalExecutor
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.TelemetryStore
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.authentication.installAuthentication
import dev.voirilyn.voirilean.plugin.autoHead.installAutoHead
import dev.voirilyn.voirilean.plugin.compression.installCompression
import dev.voirilyn.voirilean.plugin.contentNegotiation.installContentNegotiation
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import dev.voirilyn.voirilean.plugin.cors.installCORS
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
import dev.voirilyn.voirilean.worker.BlobCache
import dev.voirilyn.voirilean.worker.WorkerEngine
import dev.voirilyn.voirilean.worker.WorkerSelfUpdate
import dev.voirilyn.voirilean.worker.WorkerWsClient
import dev.voirilyn.voirilean.workspace.WorkerBundleService
import dev.voirilyn.voirilean.workspace.WorkspaceZipBuilder
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.ktor.ext.inject
import java.io.File
import kotlin.system.exitProcess

enum class ServerMode {
    CENTRAL,
    WORKER,
}

const val version: String = "0.1.0"

inline fun printLogo(out: (String) -> Unit) {
    ServerMode::class.java.getResourceAsStream("/logo/Voirilean.logo.txt")
        ?.bufferedReader()
        ?.useLines { lines -> lines.forEach { out("${SimpleAnsiColor.CYAN}${AnsiEffect.BOLD}$it") } }
}
lateinit var workDir: File
    private set
lateinit var dataDir: File
    private set
var debug: Boolean = false
    private set
var mode: ServerMode = ServerMode.CENTRAL
    private set

private data class CliOptions(
    val configFile: File,
    val migrateOnly: Boolean,
    val bootstrapAdmin: String?,
)

private const val CLI_USAGE =
    "Usage:\n" +
        "  java -jar voirilean.jar center [options...]\n" +
        "  ./start.sh | start.cmd | .\\start.ps1 [options...]  (worker mode must be started via launcher script)"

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
            arg.startsWith("-") -> {
                val body = if (arg.startsWith("--")) arg.substring(2) else arg.substring(1)
                val eq = body.indexOf('=')
                if (eq != -1) {
                    argsMap["-" + body.take(eq)] = body.drop(eq + 1)
                } else {
                    val key = "-$body"
                    val next = args.getOrNull(i + 1)
                    if (next != null && !next.startsWith("-")) {
                        argsMap[key] = next
                        i++
                    } else {
                        argsMap[key] = "true"
                    }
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

    val explicitConfig = argsMap["-config"]?.let { File(it) }
    workDir = (argsMap["-workDir"] ?: argsMap["-work-dir"])?.let { File(it) }
        ?: explicitConfig?.absoluteFile?.parentFile
        ?: File(".")
    workDir.mkdirs()

    dataDir = (argsMap["-dataDir"] ?: argsMap["-data-dir"])?.let { File(it) } ?: File(workDir, "data")
    dataDir.mkdirs()

    debug = argsMap["-debug"].toBoolean()
    System.setProperty("io.ktor.development", "$debug")

    val defaultName = if (mode == ServerMode.WORKER) "worker.yaml" else "central.yaml"
    val configFile = explicitConfig ?: File(workDir, defaultName)
    val migrateOnly = argsMap["-migrate"].toBoolean()
    val bootstrapAdmin = argsMap["-bootstrapAdmin"] ?: argsMap["-bootstrap-admin"]

    return CliOptions(configFile, migrateOnly, bootstrapAdmin)
}

fun main(args: Array<String>) {
    val javaVersion = System.getProperty("java.specification.version")
    if (javaVersion != "17") {
        System.err.println("Java version is $javaVersion, but Voirilean requires Java 17.")
        exitProcess(1)
    }

    if (args.any { it == WorkerSelfUpdate.VERIFY_JAR_FLAG || it == "--verify-jar" }) {
        val probe = wsJson.encodeToString(WorkerFrame.serializer(), WorkerFrame.CentralJobCancel("probe"))
        check(probe.isNotEmpty()) { "Serializer self-check failed" }
        println("${WorkerSelfUpdate.VERIFY_JAR_OK_TOKEN} configVersion=${ConfigLoader.CURRENT_CONFIG_VERSION}")
        exitProcess(0)
    }

    val options = runCatching { parseCommandLineArgs(args) }.getOrElse {
        System.err.println(it.message)
        exitProcess(1)
    }

    if (mode == ServerMode.WORKER && !WorkerSelfUpdate.isLaunchedByWrapperScript()) {
        System.err.println(
            "[Voirilean] 错误：算力节点（worker 模式）必须通过启动脚本（start.sh / start.cmd / start.ps1）启动以支持自动更新" +
                "（未检测到环境变量 ${WorkerSelfUpdate.WORKER_LAUNCHER_ENV}=1），拒绝直接通过 java -jar 启动。"
        )
        exitProcess(1)
    }

    Power.init()
    printLogo { println("$it${dev.voirilyn.voirilean.console.AnsiStyle.RESET}") }

    if (mode == ServerMode.WORKER) {
        Power.acquireInstanceLock(File(dataDir, ".worker.lock"))
        val firstInit = ConfigLoader.initWorker(options.configFile)
        if (firstInit) {
            VoirileanLogger.getLogger().warning(
                "Worker config initialized at ${options.configFile.absolutePath}. Please review worker.yaml and restart."
            )
            Power.releaseInstanceLock()
            return
        }
        val koinApp = startWorkerKoin()
        val wsClient = koinApp.koin.get<WorkerWsClient>()
        val workerEngine = koinApp.koin.get<WorkerEngine>()
        val blobCache = koinApp.koin.get<BlobCache>()
        val workerSupervisor = SupervisorJob()
        val workerScope = CoroutineScope(workerSupervisor + Dispatchers.IO)
        val workerJob = workerScope.async { wsClient.connectLoop(workerScope) }
        Power.registerShutdownCallback {
            workerEngine.cancelAllActiveJobs()
            workerEngine.closeAllSandboxes("worker_shutdown")
            workerScope.cancel()
            runCatching { runBlocking { withTimeoutOrNull(2000L) { workerSupervisor.join() } } }
            wsClient.close()
        }
        Console.startConsoleCommandHandler()
        blobCache.pruneIfNeeded()
        val exitCode = runCatching { runBlocking { workerJob.await() } }.getOrDefault(0)
        val reason = if (exitCode == WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE) {
            "Worker self-update restart (exit ${WorkerSelfUpdate.SELF_UPDATE_EXIT_CODE})"
        } else {
            "Worker exited"
        }
        Power.shutdown(exitCode, reason)
    }

    Power.acquireInstanceLock(File(dataDir, ".central.lock"))
    val configJustCreated = ConfigLoader.initCentral(options.configFile)
    if (configJustCreated) {
        VoirileanLogger.getLogger().severe(
            "central.yaml not found, default central config created at ${options.configFile.absolutePath}. Modify it and restart."
        )
        Power.releaseInstanceLock()
        return
    }

    if (options.migrateOnly || options.bootstrapAdmin != null) {
        val koinApp = org.koin.core.context.startKoin { }
        try {
            SqlDatabase.init(koinApp.koin)
            if (options.bootstrapAdmin != null) {
                val password = System.getenv("VOIRILEAN_ADMIN_PASSWORD")
                    ?.takeIf { it.isNotBlank() }
                    ?: error("VOIRILEAN_ADMIN_PASSWORD env var is required for -bootstrapAdmin")
                val email = dev.voirilyn.voirilean.mail.EmailService.normalizeEmail(
                    System.getenv("VOIRILEAN_ADMIN_EMAIL")?.takeIf { it.isNotBlank() }
                        ?: "${options.bootstrapAdmin.trim().lowercase()}@voirilean.local"
                ) ?: error("Invalid VOIRILEAN_ADMIN_EMAIL for -bootstrapAdmin")
                val users = koinApp.koin.get<Users>()
                runBlocking {
                    val existing = users.findByUsername(options.bootstrapAdmin)
                    if (existing == null) {
                        val created = users.createUser(
                            username = options.bootstrapAdmin,
                            displayName = options.bootstrapAdmin,
                            email = email,
                            password = password,
                            permission = Permission.ADMIN,
                        )
                        VoirileanLogger.getLogger().info("Bootstrapped ADMIN user '${created.username}' (id=${created.id}, email=${created.email}, workUuid=${created.workUuid})")
                    } else {
                        users.updateUserAdmin(existing.id, permission = Permission.ADMIN)
                        users.changePassword(existing.id, password)
                        VoirileanLogger.getLogger().info("Updated existing user '${existing.username}' to ADMIN")
                    }
                }
            }
            VoirileanLogger.getLogger().info("Database migration complete.")
        } finally {
            SqlDatabase.close()
            org.koin.core.context.stopKoin()
            Power.releaseInstanceLock()
        }
        return
    }

    val dep = ConfigLoader.central.ktor.deployment
    embeddedServer(
        Netty,
        serverConfig {
            rootPath = dep.rootPath
            module(Application::init)
        },
    ) {
        connector {
            host = dep.host
            port = dep.port
        }
        responseWriteTimeoutSeconds = 0
        tcpKeepAlive = true
    }.start(wait = true)
    Power.shutdown(0, "Central server stopped")
}

fun Application.init() {
    if (debug) VoirileanLogger.globalLogger.warning("Debug mode is enabled")

    installCentralKoin()
    Console.startConsoleCommandHandler()

    JwtAuth.initJwtAuth()

    installAuthentication()
    installAutoHead()
    installCompression()
    installContentNegotiation()
    installCORS()
    installRateLimit()
    installSSE()
    installStatusPages()
    installWebSockets()

    SqlDatabase.apply { this@init.init() }

    val sourceStore by inject<SourceStore>()
    val gitMirrorService by inject<dev.voirilyn.voirilean.source.GitMirrorService>()
    val sessionLifecycle by inject<SessionLifecycleService>()
    val jobService by inject<dev.voirilyn.voirilean.jobs.JobService>()
    val jobDispatcher by inject<JobDispatcher>()
    val centralLocalExecutor by inject<CentralLocalExecutor>()
    val telemetryStore by inject<TelemetryStore>()
    val storageJanitor by inject<StorageJanitor>()
    val workerBundleService by inject<WorkerBundleService>()
    val workspaceZipBuilder by inject<WorkspaceZipBuilder>()
    val agentRunService by inject<dev.voirilyn.voirilean.agent.AgentRunService>()

    val cardSplitService by inject<dev.voirilyn.voirilean.jobs.CardSplitService>()
    cardSplitService.onTryTriggerDominoesInTx = { proj, out -> jobService.tryTriggerPendingDominoesInTx(proj, out) }
    cardSplitService.onFinalizeDominoJobs = { pid, ids -> jobService.finalizeDominoJobs(pid, ids) }
    jobService.onDominoEnqueued = { jobDispatcher.wake() }
    storageJanitor.activeInFlightBlobsProvider = { jobDispatcher.activeReferencedBlobs() }
    jobDispatcher.onSandboxFrame = { node, frame -> agentRunService.onWorkerFrame(node, frame) }
    jobDispatcher.hasActiveSandboxHook = { nodeId -> agentRunService.hasActiveSandboxOnWorker(nodeId) }
    jobDispatcher.onWorkerLostHook = { nodeId -> agentRunService.onWorkerLost(nodeId) }

    sourceStore.ensureBaseDirs()
    workspaceZipBuilder.ensureDefaultTemplateInitialized()
    runBlocking { jobDispatcher.recoverOrphanedJobsOnStartup() }
    runBlocking { agentRunService.recoverOrphanedRunsOnStartup() }
    sessionLifecycle.start(this)
    jobDispatcher.start(this)
    telemetryStore.start(this)
    runBlocking { centralLocalExecutor.start() }
    storageJanitor.start(this)
    workerBundleService.start(this)
    gitMirrorService.start(this)
    agentRunService.start()
    monitor.subscribe(ApplicationStopPreparing) { agentRunService.stop() }
    monitor.subscribe(ApplicationStopping) { agentRunService.stop() }

    Power.registerShutdownCallback {
        agentRunService.stop()
        gitMirrorService.stop()
        workerBundleService.stop()
        centralLocalExecutor.stop()
        telemetryStore.stopAndFlush()
        jobDispatcher.stop()
        sessionLifecycle.stop()
        storageJanitor.stop()
        SqlDatabase.close()
    }

    router()
}
