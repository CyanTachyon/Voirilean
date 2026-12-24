package dev.voirilyn.voirilean.utils

import org.koin.mp.KoinPlatformTools
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.util.UUID

fun String?.toUUIDOrNull(): UUID? = runCatching { this?.let(UUID::fromString) }.getOrNull()

inline fun <reified T : Enum<T>> String?.toEnumOrNull(): T? =
    this?.runCatching { enumValueOf<T>(this.trim().uppercase()) }?.getOrNull()

fun getKoin() = KoinPlatformTools.defaultContext().get()

object HostOs {
    val osName: String = System.getProperty("os.name").orEmpty()
    private val lower = osName.lowercase()
    val isLinux: Boolean = lower.contains("linux")
    val isMac: Boolean = lower.contains("mac") || lower.contains("darwin")
    val isWindows: Boolean = lower.contains("win")
}

open class LineOutputStream(private val line: (String) -> Unit) : OutputStream() {
    private val arrayOutputStream = ByteArrayOutputStream()
    override fun write(b: Int) {
        if (b == '\n'.code) {
            val str = synchronized(arrayOutputStream) {
                val raw = arrayOutputStream.toString(Charsets.UTF_8)
                arrayOutputStream.reset()
                raw.removeSuffix("\r")
            }
            runCatching { line(str) }
        } else {
            synchronized(arrayOutputStream) {
                arrayOutputStream.write(b)
            }
        }
    }
}

open class LinePrintStream(line: (String) -> Unit) : PrintStream(LineOutputStream(line), true, Charsets.UTF_8)
