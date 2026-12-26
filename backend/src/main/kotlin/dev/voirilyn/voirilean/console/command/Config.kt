package dev.voirilyn.voirilean.console.command

import dev.voirilyn.voirilean.ServerMode
import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.plugin.contentNegotiation.showJson
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import org.jline.reader.Candidate

object Config : TreeCommand(Get, Reload) {
    override val description: String get() = "Get/Reload config."

    private fun rootJson(): JsonObject {
        val raw = if (ConfigLoader.activeMode == ServerMode.WORKER) {
            showJson.encodeToJsonElement(ConfigLoader.worker)
        } else {
            // Redact sensitive secrets in console output
            val c = ConfigLoader.central
            val mask = { s: String -> if (s.isBlank()) "" else "***" }
            val redacted = c.copy(
                jwt = c.jwt.copy(secret = mask(c.jwt.secret)),
                database = c.database.copy(sql = c.database.sql.copy(password = "***")),
                mail = c.mail.copy(password = mask(c.mail.password)),
                agent = c.agent.copy(
                    encryptionKey = mask(c.agent.encryptionKey),
                    webSearch = c.agent.webSearch.copy(apiKey = mask(c.agent.webSearch.apiKey)),
                    mcpServers = c.agent.mcpServers.map { s -> s.copy(headers = s.headers.mapValues { mask(it.value) }) },
                ),
            )
            showJson.encodeToJsonElement(redacted)
        }
        return raw as? JsonObject ?: JsonObject(emptyMap())
    }

    object Get : Command {
        override val description: String get() = "Get config."
        override val args: String get() = "[section] [path]..."

        override suspend fun tabComplete(args: List<String>): List<Candidate> {
            val root = rootJson()
            if (args.size <= 1) return root.keys.map(::Candidate)
            var res: JsonElement = root[args[0]] ?: return emptyList()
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
            val root = rootJson()
            if (args.isEmpty()) {
                sender.out(showJson.encodeToString(root))
                return true
            }
            var obj: JsonElement = root[args[0]] ?: return false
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
        override val description = "Reload config file."

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            runCatching {
                ConfigLoader.reloadAll()
            }.onFailure { e ->
                sender.err("Failed to reload config: ${e.message}")
                return true
            }
            sender.out("Reloaded ${ConfigLoader.activeConfigFile?.name ?: "config"}.")
            return true
        }

        override suspend fun tabComplete(args: List<String>): List<Candidate> = emptyList()
    }
}
