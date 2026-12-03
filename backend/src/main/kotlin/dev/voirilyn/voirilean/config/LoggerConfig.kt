package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import dev.voirilyn.voirilean.console.ColorDisplayMode
import dev.voirilyn.voirilean.console.Console
import dev.voirilyn.voirilean.console.EffectDisplayMode
import dev.voirilyn.voirilean.logger.ToFileHandler
import dev.voirilyn.voirilean.logger.VoirileanLogger
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.regex.Pattern
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

@Serializable
data class LoggerConfig(
    @YamlComment("过滤器，根据 whiteList 决定符合哪些条件的 log 会被打印/过滤")
    val matchers: List<String>,
    @YamlComment("是否为白名单模式，true 表示仅打印匹配 matchers 的日志")
    val whiteList: Boolean,
    @YamlComment("日志等级 (OFF, SEVERE, WARNING, INFO, CONFIG, FINE, FINER, FINEST, ALL)")
    @SerialName("level")
    val levelName: String,
    @YamlComment("是否在日志中显示日志名称")
    val showLoggerName: Boolean,
    @YamlComment("日志颜色样式，可选值: RGB, SIMPLE, NONE")
    val color: ColorDisplayMode,
    @YamlComment("是否在日志中使用样式")
    val effect: Boolean,
    @YamlComment("日志文件保存时间，格式为 ISO8601")
    val logFileSaveTime: Duration
) {
    @Transient
    val level: Level = Level.parse(levelName)

    @Transient
    val pattern: Pattern = Pattern.compile(matchers.joinToString("|") { "($it)" })

    fun check(record: LogRecord): Boolean =
        matchers.isEmpty() || pattern.matcher(record.message ?: "").find() == whiteList
}

var loggerConfig: LoggerConfig by config(
    "logger.yml",
    LoggerConfig(emptyList(), true, "INFO", false, ColorDisplayMode.RGB, true, 7.days),
    false,
    { _, new ->
        VoirileanLogger.globalLogger.logger.level = new.level
        Console.ansiEffectMode = if (new.effect) EffectDisplayMode.ON else EffectDisplayMode.OFF
        Console.ansiColorMode = new.color
        ToFileHandler.clearOld(new.logFileSaveTime)
    }
)
