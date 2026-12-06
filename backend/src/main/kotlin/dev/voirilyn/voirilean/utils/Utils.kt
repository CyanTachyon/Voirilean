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

open class LineOutputStream(private val line: (String) -> Unit) : OutputStream() {
    private val arrayOutputStream = ByteArrayOutputStream()
    override fun write(b: Int) {
        if (b == '\n'.code) {
            val str: String
            synchronized(arrayOutputStream) {
                str = arrayOutputStream.toString(Charsets.UTF_8)
                arrayOutputStream.reset()
            }
            runCatching { line(str) }
        } else {
            synchronized(arrayOutputStream) {
                arrayOutputStream.write(b)
            }
        }
    }
}

open class LinePrintStream(private val line: (String) -> Unit) : PrintStream(LineOutputStream(line)) {
    override fun println(x: Any?) = x.toString().split('\n').forEach(line)
    override fun println() = println("" as Any?)
    override fun println(x: Boolean) = println(x as Any?)
    override fun println(x: Char) = println(x as Any?)
    override fun println(x: Int) = println(x as Any?)
    override fun println(x: Long) = println(x as Any?)
    override fun println(x: Float) = println(x as Any?)
    override fun println(x: Double) = println(x as Any?)
    override fun println(x: CharArray) = println(x.joinToString("") as Any?)
    override fun println(x: String?) = println(x as Any?)
}
