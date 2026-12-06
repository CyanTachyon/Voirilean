package dev.voirilyn.voirilean.logger

import dev.voirilyn.voirilean.config.loggerConfig
import dev.voirilyn.voirilean.console.AnsiStyle.Companion.RESET
import dev.voirilyn.voirilean.console.Console
import dev.voirilyn.voirilean.console.SimpleAnsiColor
import dev.voirilyn.voirilean.console.SimpleAnsiColor.Companion.CYAN
import dev.voirilyn.voirilean.console.SimpleAnsiColor.Companion.PURPLE
import dev.voirilyn.voirilean.logger.VoirileanLogger.getLevelName
import dev.voirilyn.voirilean.logger.VoirileanLogger.parseLoggerName
import dev.voirilyn.voirilean.logger.VoirileanLogger.safe
import dev.voirilyn.voirilean.utils.LineOutputStream
import dev.voirilyn.voirilean.utils.LinePrintStream
import dev.voirilyn.voirilean.workDir
import kotlinx.datetime.Clock
import kotlinx.datetime.toKotlinInstant
import me.nullaqua.api.kotlin.reflect.KallerSensitive
import me.nullaqua.api.kotlin.reflect.getCallerClass
import me.nullaqua.api.kotlin.reflect.getCallerClasses
import me.nullaqua.api.kotlin.utils.LoggerUtil
import me.nullaqua.api.reflect.CallerSensitive
import java.io.*
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.*
import java.util.logging.*
import java.util.logging.Formatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.reflect.KClass
import kotlin.reflect.jvm.jvmName
import kotlin.time.Duration

@Suppress("MemberVisibilityCanBePrivate")
object VoirileanLogger {
    val globalLogger = LoggerUtil(Logger.getLogger(""))
    fun getLogger(name: String): LoggerUtil = LoggerUtil(Logger.getLogger(name))

    fun getLogger(clazz: Class<*>): LoggerUtil {
        var c = clazz
        while (c.declaringClass != null) c = c.declaringClass
        val name = c.kotlin.qualifiedName ?: c.kotlin.jvmName
        return getLogger(name)
    }

    fun getLogger(clazz: KClass<*>): LoggerUtil = getLogger(clazz.java)

    @JvmName("getLoggerInline")
    inline fun <reified T> getLogger(): LoggerUtil = getLogger(T::class)

    @CallerSensitive
    @OptIn(KallerSensitive::class)
    fun getLogger(): LoggerUtil = getCallerClass()?.let(VoirileanLogger::getLogger) ?: globalLogger

    internal val nativeOut: PrintStream = System.out
    internal val nativeErr: PrintStream = System.err

    val loggerDateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

    fun formatLogTime(epochMillis: Long): String = loggerDateFormat.format(Instant.ofEpochMilli(epochMillis))

    val out: PrintStream = LoggerPrintStream(Level.INFO)
    val err: PrintStream = LoggerPrintStream(Level.SEVERE)

    fun addFilter(pattern: String) {
        loggerConfig = loggerConfig.copy(matchers = loggerConfig.matchers + pattern)
    }

    fun removeFilter(pattern: String) {
        loggerConfig = loggerConfig.copy(matchers = loggerConfig.matchers.filter { it != pattern })
    }

    fun setWhiteList(whiteList: Boolean) {
        loggerConfig = loggerConfig.copy(whiteList = whiteList)
    }

    fun setLevel(level: Level) {
        if (level !in setOf(Level.OFF, Level.FINEST, Level.FINER, Level.FINE, Level.CONFIG, Level.INFO, Level.WARNING, Level.SEVERE, Level.ALL))
            throw IllegalArgumentException("Invalid level: $level")
        loggerConfig = loggerConfig.copy(levelName = level.name)
    }

    fun filters(): MutableList<String> = Collections.unmodifiableList(loggerConfig.matchers)

    internal inline fun safe(block: () -> Unit) {
        runCatching(block).onFailure { it.printStackTrace(nativeErr) }
    }

    init {
        System.setOut(out)
        System.setErr(err)
        globalLogger.logger.useParentHandlers = false
        globalLogger.logger.handlers.forEach(globalLogger.logger::removeHandler)
        globalLogger.logger.addHandler(ToConsoleHandler)
        globalLogger.logger.addHandler(ToFileHandler)
    }

    @OptIn(KallerSensitive::class)
    private class LoggerPrintStream(private val level: Level) : LinePrintStream({
        getCallerClasses()
            .asSequence()
            .filter { c ->
                !(c.packageName.startsWith("java") ||
                    c.packageName.startsWith("kotlin") ||
                    c.packageName.startsWith("jdk") ||
                    c.packageName.startsWith("sun") ||
                    c.name.startsWith(VoirileanLogger.javaClass.name) ||
                    c.name.startsWith(LinePrintStream::class.java.name) ||
                    c.name.startsWith(LineOutputStream::class.java.name))
            }
            .firstOrNull()
            ?.let(VoirileanLogger::getLogger)
            .let { l -> l ?: globalLogger }
            .logger
            .log(level, it)
    })

    fun getLevelName(level: Level): String {
        operator fun Level.compareTo(other: Level): Int = this.intValue() - other.intValue()
        return when {
            level >= Level.SEVERE -> "ERROR"
            level >= Level.WARNING -> "WARN"
            level >= Level.INFO -> "INFO"
            level >= Level.CONFIG -> "DEBUG"
            level >= Level.FINE -> "FINE"
            level >= Level.FINER -> "FINER"
            else -> "FINEST"
        }
    }

    fun String.parseLoggerName(): String =
        if (this.startsWith("dev.voirilyn.voirilean.")) "~." + this.substring("dev.voirilyn.voirilean.".length)
        else this
}

object ToConsoleHandler : Handler() {
    init {
        this.formatter = object : Formatter() {
            override fun format(record: LogRecord): String {
                val message = formatMessage(record)
                val messages = mutableListOf(message)
                if (record.thrown != null) {
                    record.thrown.stackTraceToString().split("\n").forEach { messages.add(it) }
                }
                val level = record.level
                val ansiStyle = if (level.intValue() >= Level.SEVERE.intValue()) SimpleAnsiColor.RED.bright()
                else if (level.intValue() >= Level.WARNING.intValue()) SimpleAnsiColor.YELLOW.bright()
                else if (level.intValue() >= Level.CONFIG.intValue()) SimpleAnsiColor.BLUE.bright()
                else SimpleAnsiColor.GREEN.bright()

                val head = if (loggerConfig.showLoggerName) String.format(
                    "%s[%s]%s[%s]%s[%s]%s",
                    PURPLE.bright(),
                    VoirileanLogger.formatLogTime(record.millis),
                    CYAN.bright(),
                    record.loggerName.parseLoggerName(),
                    ansiStyle,
                    getLevelName(level),
                    RESET,
                ) else String.format(
                    "%s[%s]%s[%s]%s",
                    PURPLE.bright(),
                    VoirileanLogger.formatLogTime(record.millis),
                    ansiStyle,
                    getLevelName(level),
                    RESET,
                )
                return messages.joinToString("\n") { "$head $it$RESET" }
            }
        }
    }

    override fun publish(record: LogRecord): Unit = safe {
        if (!loggerConfig.check(record)) return
        if (record.loggerName?.startsWith("org.jline") == true) return
        val message = formatter.format(record)
        Console.println(message)
    }

    override fun flush() = Unit
    override fun close() = Unit
}

object ToFileHandler : Handler() {
    private val fileDateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")
    private val logDir get() = File(workDir, "logs")
    private val logFile get() = File(logDir, "latest.log")
    private var cnt = 0

    init {
        this.formatter = object : Formatter() {
            override fun format(record: LogRecord): String {
                val message = formatMessage(record)
                val messages = mutableListOf(message)
                if (record.thrown != null) {
                    record.thrown.stackTraceToString().split("\n").forEach { messages.add(it) }
                }
                val level = record.level
                val head = if (loggerConfig.showLoggerName) String.format(
                    "[%s][%s][%s]",
                    VoirileanLogger.formatLogTime(record.millis),
                    record.loggerName.parseLoggerName(),
                    getLevelName(level)
                ) else String.format(
                    "[%s][%s]",
                    VoirileanLogger.formatLogTime(record.millis),
                    getLevelName(level)
                )
                return messages.joinToString("\n") { "$head $it" }
            }
        }
    }

    private fun new() {
        if (!logDir.exists()) logDir.mkdirs()
        if (logFile.exists()) {
            val stamp = fileDateFormat.format(Instant.now().atZone(ZoneId.systemDefault()))
            val zipFile = File(logDir, "$stamp.zip")
            zipFile(zipFile)
            logFile.delete()
        }
        logFile.createNewFile()
        cnt = 0
    }

    private fun zipFile(zipFile: File) {
        if (!logFile.exists()) return
        if (!zipFile.exists()) zipFile.createNewFile()
        FileOutputStream(zipFile).use { fos ->
            ZipOutputStream(fos).use { zipOut ->
                FileInputStream(logFile).use { fis ->
                    zipOut.putNextEntry(ZipEntry(logFile.name))
                    fis.copyTo(zipOut)
                }
            }
        }
    }

    fun clearOld(duration: Duration = loggerConfig.logFileSaveTime) {
        val files = logDir.listFiles() ?: return
        val zone = ZoneId.systemDefault()
        files.asSequence()
            .filter { it.name.endsWith(".zip") }
            .mapNotNull { file ->
                val dateStr = file.name.substringBeforeLast(".zip")
                runCatching {
                    val instant = LocalDateTime.parse(dateStr, fileDateFormat).atZone(zone).toInstant()
                    file to instant.toKotlinInstant()
                }.getOrNull()
            }
            .map { it.first to (Clock.System.now() - it.second) }
            .filter { it.second > duration }
            .forEach { it.first.delete() }
    }

    private fun check() {
        if ((cnt ushr 10) > 0) {
            new()
            clearOld()
        }
    }

    private fun append(lines: List<String>) = synchronized(this) {
        if (!logFile.exists()) new()
        FileWriter(logFile, true).use { writer ->
            lines.forEach {
                writer.appendLine(it)
                cnt++
            }
        }
        check()
    }

    private val colorMatcher = Regex("\u001B\\[[;\\d]*m")

    override fun publish(record: LogRecord): Unit = safe {
        if (runCatching { workDir }.isFailure) return
        if (!loggerConfig.check(record)) return
        val message = formatter.format(record)
        val clean = colorMatcher.replace(message, "")
        append(clean.split("\n"))
    }

    override fun flush() = Unit
    override fun close() = Unit
}
