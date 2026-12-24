package dev.voirilyn.voirilean.utils

import dev.voirilyn.voirilean.console.AnsiStyle.Companion.RESET
import dev.voirilyn.voirilean.console.SimpleAnsiColor.Companion.CYAN
import dev.voirilyn.voirilean.console.SimpleAnsiColor.Companion.PURPLE
import dev.voirilyn.voirilean.logger.VoirileanLogger
import io.ktor.server.application.*
import io.ktor.utils.io.*
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.system.exitProcess

@Suppress("unused")
object Power : KoinComponent {
    @JvmField
    val logger = VoirileanLogger.getLogger()

    @Volatile
    private var isShutdown: Int? = null

    private val shutdownCallbacks = CopyOnWriteArrayList<() -> Unit>()
    private var instanceLockChannel: FileChannel? = null
    private var instanceLock: FileLock? = null

    init {
        // Ensure SIGTERM / SIGINT / Ctrl+C also runs shutdown callbacks (e.g. Docker sandbox cleanup)
        runCatching {
            Runtime.getRuntime().addShutdownHook(Thread({
                val shouldRun = synchronized(Power) {
                    if (isShutdown != null) false else { isShutdown = 0; true }
                }
                if (shouldRun) {
                    shutdownCallbacks.forEach { cb -> runCatching { cb() } }
                    releaseInstanceLock()
                }
            }, "voirilean-jvm-shutdown-hook"))
        }
    }

    fun registerShutdownCallback(callback: () -> Unit) {
        shutdownCallbacks.add(callback)
    }

    fun acquireInstanceLock(lockFile: File) {
        lockFile.parentFile?.mkdirs()
        val ch = FileChannel.open(
            lockFile.toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE
        )
        val lock = runCatching { ch.tryLock() }.getOrNull()
        if (lock == null) {
            ch.close()
            error("Another Voirilean instance already holds lock: ${lockFile.absolutePath}")
        }
        instanceLockChannel = ch
        instanceLock = lock
    }

    fun releaseInstanceLock() {
        runCatching { instanceLock?.release() }
        runCatching { instanceLockChannel?.close() }
        instanceLock = null
        instanceLockChannel = null
    }

    @JvmStatic
    fun shutdown(code: Int, cause: String = "unknown"): Nothing {
        val application = runCatching { getKoin().get<Application>() }.getOrNull()
        application.shutdown(code, cause)
    }

    @JvmStatic
    fun Application?.shutdown(code: Int, cause: String = "unknown"): Nothing {
        synchronized(Power) {
            if (isShutdown != null) exitProcess(isShutdown!!)
            isShutdown = code
        }
        logger.warning("${PURPLE}Server is shutting down: ${CYAN}$cause${RESET}")
        if (this != null) {
            runCatching {
                monitor.raise(ApplicationStopPreparing, environment)
                engine.stop()
                @OptIn(InternalAPI::class)
                runBlocking { this@shutdown.disposeAndJoin() }
                logger.info("Ktor is stopped.")
            }.onFailure { logger.warning("Failed to stop Ktor cleanly", it) }
        }
        shutdownCallbacks.forEach { cb ->
            runCatching { cb() }.onFailure { logger.warning("Shutdown callback failed", it) }
        }
        releaseInstanceLock()
        startForceExitHook(code)
        exitProcess(code)
    }

    private fun startForceExitHook(code: Int) {
        val hook = Thread {
            try {
                Thread.sleep(3000)
                logger.severe("检测到程序未退出，尝试强制终止")
                Runtime.getRuntime().halt(code)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        hook.isDaemon = true
        hook.start()
    }

    @JvmStatic
    fun init() = runCatching {
        val location = runCatching {
            File(this.javaClass.protectionDomain.codeSource.location.toURI())
        }.getOrNull()
        if (location != null && location.isFile && location.name.endsWith(".jar")) {
            val lst = location.lastModified()
            val thread = Thread {
                try {
                    while (true) {
                        Thread.sleep(2000)
                        val newLst = location.lastModified()
                        if (newLst != lst) {
                            logger.warning("检测到文件 ${location.name} 已被修改，程序将自动关闭")
                            shutdown(0, "File ${location.name} modified")
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            thread.isDaemon = true
            thread.start()
        }
    }.onFailure {
        logger.warning("Monitor initialization skipped", it)
    }
}
