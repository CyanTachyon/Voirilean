package dev.voirilyn.voirilean.utils

import com.charleskorn.kaml.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import dev.voirilyn.voirilean.plugin.contentNegotiation.contentNegotiationJson
import org.koin.mp.KoinPlatformTools
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.util.*

@Suppress("unused")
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
            arrayOutputStream.write(b)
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

fun YamlNode.toJsonElement(): JsonElement = when (this) {
    is YamlMap -> {
        val map = mutableMapOf<String, JsonElement>()
        for ((key, value) in this.entries) {
            val keyStr = key.toJsonElement().jsonPrimitive.content
            map[keyStr] = value.toJsonElement()
        }
        JsonObject(map)
    }
    is YamlList -> JsonArray(this.items.map { it.toJsonElement() })
    is YamlNull -> JsonNull
    is YamlScalar -> {
        runCatching { return JsonPrimitive(this.toBoolean()) }
        runCatching { return JsonPrimitive(this.toLong()) }
        runCatching { return JsonPrimitive(this.toDouble()) }
        JsonPrimitive(this.content)
    }
    is YamlTaggedNode -> this.innerNode.toJsonElement()
}

fun JsonElement.toYamlNode(): YamlNode =
    Yaml.default.parseToYamlNode(this.toString())

@Suppress("UNCHECKED_CAST")
fun <T> suspendLazy(initializer: suspend () -> T): suspend () -> T {
    val mutex = Mutex()
    var value: Any? = mutex
    return suspend {
        if (value !== mutex) value as T
        else mutex.withLock {
            if (value !== mutex) value as T
            else {
                value = initializer()
                value as T
            }
        }
    }
}
