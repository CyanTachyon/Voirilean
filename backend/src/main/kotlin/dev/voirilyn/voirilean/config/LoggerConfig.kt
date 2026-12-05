package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import dev.voirilyn.voirilean.console.ColorDisplayMode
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

var loggerConfig: LoggerConfig
    get() = ConfigLoader.loggerCfg
    set(value) {
        ConfigLoader.loggerCfg = value
    }
