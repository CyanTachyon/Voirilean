package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.AnchorsAndAliases
import com.charleskorn.kaml.SequenceStyle
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.workDir
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.serializer
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KProperty
import kotlin.reflect.KType
import kotlin.reflect.typeOf

inline fun <reified T : Any> config(
    filename: String,
    default: T,
    readonly: Boolean = true,
    vararg listeners: (T, T) -> Unit
): ConfigLoader<T> = ConfigLoader.createLoader(filename, default, readonly, typeOf<T>(), *listeners)

class ConfigLoader<T : Any> private constructor(
    private val default: T,
    private val filename: String,
    private val readonly: Boolean,
    val type: KType,
    private val listeners: MutableSet<(T, T) -> Unit> = mutableSetOf()
) {
    var config: T = default
        private set

    private fun setValue0(value: T) {
        val old = config
        listeners.forEach {
            runCatching { it(old, value) }.onFailure { err ->
                logger.warning("Error in config listener for $filename", err)
            }
        }
        config = value
        logger.config("Config $filename changed to $value")
    }

    fun setValue(value: T) {
        if (readonly) error("Config $filename is readonly, cannot set value")
        if (value == config) return
        setValue0(value)
        saveConfig()
    }

    fun saveConfig() = saveConfig(filename, config, type)

    operator fun getValue(thisRef: Any?, property: KProperty<*>): T = config
    operator fun setValue(thisRef: Any?, property: KProperty<*>, value: T) = setValue(value)

    @Suppress("UNCHECKED_CAST")
    fun reload() {
        logger.config("Reloading config $filename")
        val file = getConfigFile(filename)
        if (!file.exists()) {
            setValue0(default)
            saveConfig()
            return
        }
        try {
            setValue0(getConfig(filename, type) as T)
        } catch (_: FileNotFoundException) {
            setValue0(default)
            saveConfig()
        }
    }

    @Suppress("unused", "MemberVisibilityCanBePrivate")
    companion object {
        private val logger by lazy { VoirileanLogger.getLogger<ConfigLoader<*>>() }
        val configSerializer = Yaml(
            configuration = YamlConfiguration(
                sequenceStyle = SequenceStyle.Flow,
                strictMode = false,
                anchorsAndAliases = AnchorsAndAliases.Permitted(null),
            )
        )

        private val configMap: MutableMap<String, ConfigLoader<*>> = ConcurrentHashMap()

        fun initCentral() {
            listOf(loggerConfig, systemConfig, runtimeConfig, capacityConfig, localExecutorConfig, authConfig, sessionConfig, jobConfig, fileConfig)
            reloadAll()
        }

        fun initWorker() {
            listOf(loggerConfig, workerConfig, runtimeConfig, capacityConfig)
            reloadAll()
        }

        fun configs(): Set<String> = configMap.keys
        fun reload(name: String) = getConfigLoader(name)?.reload()
        fun reloadAll() = configMap.values.forEach(ConfigLoader<*>::reload)
        fun getConfigLoader(name: String) = configMap[name]

        private fun addLoader(loader: ConfigLoader<*>) {
            if (configMap[loader.filename] != null) error("Loader already exists: ${loader.filename}")
            configMap[loader.filename] = loader
        }

        fun <T : Any> createLoader(
            filename: String,
            default: T,
            readonly: Boolean,
            type: KType,
            vararg listeners: (T, T) -> Unit
        ) = ConfigLoader(default, filename, readonly, type, listeners.toMutableSet()).also(Companion::addLoader)

        const val CONFIG_DIR = "configs"

        inline fun <reified T> getConfig(filename: String): T =
            configSerializer.decodeFromString(getConfigFile(filename).readText())

        fun getConfig(filename: String, type: KType): Any? =
            configSerializer.decodeFromString(configSerializer.serializersModule.serializer(type), getConfigFile(filename).readText())

        inline fun <reified T> getConfig(filename: String, default: T): T =
            runCatching { getConfig<T>(filename) }.getOrDefault(default)

        @Suppress("UNCHECKED_CAST")
        fun <T> getConfig(filename: String, default: T, type: KType): T =
            runCatching { getConfig(filename, type) }.getOrDefault(default) as T

        inline fun <reified T> getConfigOrNull(filename: String): T? = getConfig(filename, null)
        fun getConfigOrNull(filename: String, type: KType): Any? = getConfig(filename, null, type)

        inline fun <reified T> getConfigOrCreate(filename: String, default: T): T =
            getConfigOrNull<T>(filename) ?: default.also { saveConfig(filename, it) }

        fun saveConfig(filename: String, config: Any, type: KType) =
            createConfigFile(filename).writeText(
                configSerializer.encodeToString(configSerializer.serializersModule.serializer(type), config)
            )

        inline fun <reified T> saveConfig(filename: String, config: T) =
            createConfigFile(filename).writeText(
                configSerializer.encodeToString(configSerializer.serializersModule.serializer(), config)
            )

        fun getConfigFile(filename: String): File = File(File(workDir, CONFIG_DIR), filename)

        fun createConfigFile(filename: String): File =
            getConfigFile(filename).also {
                it.parentFile?.mkdirs()
                if (!it.exists()) it.createNewFile()
            }
    }
}
