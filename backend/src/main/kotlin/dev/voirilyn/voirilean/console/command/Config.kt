package dev.voirilyn.voirilean.console.command

import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.plugin.contentNegotiation.showJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import org.jline.reader.Candidate

object Config : TreeCommand(Get, Reload) {
    override val description: String get() = "Get/Reload config."

    object Get : Command {
        override val description: String get() = "Get config."
        override val args: String get() = "[config] [path]..."

        override suspend fun tabComplete(args: List<String>): List<Candidate> {
            if (args.size <= 1) return ConfigLoader.configs().map(::Candidate)
            val config = ConfigLoader.getConfigLoader(args[0]) ?: return emptyList()
            var res = showJson.encodeToJsonElement(showJson.serializersModule.serializer(config.type), config.config)
            for (i in 1 until args.size - 1) res = when (res) {
                is JsonObject -> res[args[i]] ?: return emptyList()
                is JsonArray -> res.getOrNull(args[i].toIntOrNull() ?: return emptyList()) ?: return emptyList()
                else -> return emptyList()
            }
            return when (res) {
                is JsonObject -> res.keys.map(::Candidate)
                is JsonArray -> res.indices.map { it.toString() }.map(::Candidate)
                else -> emptyList()
            }
        }

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            if (args.isEmpty()) {
                val map = JsonObject(
                    ConfigLoader.configs().associateWith {
                        val c = ConfigLoader.getConfigLoader(it)!!
                        showJson.encodeToJsonElement(showJson.serializersModule.serializer(c.type), c.config)
                    }
                )
                sender.out(showJson.encodeToString(map))
                return true
            }
            val config = ConfigLoader.getConfigLoader(args[0]) ?: return false
            if (args.size == 1) {
                sender.out(showJson.encodeToString(showJson.serializersModule.serializer(config.type), config.config))
                return true
            }
            var obj = showJson.encodeToJsonElement(showJson.serializersModule.serializer(config.type), config.config)
            for (i in 1 until args.size) {
                obj = when (obj) {
                    is JsonObject -> obj[args[i]] ?: return false
                    is JsonArray -> obj.getOrNull(args[i].toIntOrNull() ?: return false) ?: return false
                    else -> return false
                }
            }
            sender.out(showJson.encodeToString(obj))
            return true
        }
    }

    object Reload : Command {
        override val description = "Reload configs."

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            runCatching {
                if (args.isEmpty()) ConfigLoader.reloadAll()
                else if (args.size == 1) ConfigLoader.reload(args[0])
                else return false
            }.onFailure { e ->
                sender.err("Failed to reload config: ${e.message}")
                return true
            }
            sender.out("Reloaded.")
            return true
        }

        override suspend fun tabComplete(args: List<String>): List<Candidate> = ConfigLoader.configs().map(::Candidate)
    }
}
