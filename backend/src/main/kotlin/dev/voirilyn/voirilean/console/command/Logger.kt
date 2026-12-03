package dev.voirilyn.voirilean.console.command

import dev.voirilyn.voirilean.config.loggerConfig
import dev.voirilyn.voirilean.logger.VoirileanLogger
import org.jline.reader.Candidate

object Logger : TreeCommand(Level, Filter, ShowLoggerName) {
    override val description = "Logger control."

    object Level : Command {
        override val description = "Set/get logger level."
        override val args = "[level]"

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            if (args.isEmpty()) {
                sender.out("logger level: ${VoirileanLogger.globalLogger.logger.level?.name ?: loggerConfig.levelName}")
            } else try {
                val level = java.util.logging.Level.parse(args[0])
                VoirileanLogger.setLevel(level)
                sender.out("set logger level to ${level.name}")
            } catch (_: IllegalArgumentException) {
                sender.err("Unknown level: ${args[0]}")
            }
            return true
        }

        override suspend fun tabComplete(args: List<String>): List<Candidate> {
            if (args.size == 1) {
                return listOf("OFF", "SEVERE", "WARNING", "INFO", "CONFIG", "FINE", "FINER", "FINEST", "ALL").map { Candidate(it) }
            }
            return emptyList()
        }
    }

    object Filter : TreeCommand(Add, Remove, List, Mode) {
        override val description = "Filter control."

        object Add : Command {
            override val description = "Add a filter."
            override val args = "<pattern>"

            override suspend fun execute(sender: CommandSender, args: kotlin.collections.List<String>): Boolean {
                if (args.isEmpty()) {
                    sender.err("No filter specified.")
                    return true
                }
                VoirileanLogger.addFilter(args[0])
                sender.out("Added filter: ${args[0]}")
                return true
            }
        }

        object Remove : Command {
            override val description = "Remove a filter."
            override val args = "<pattern>"
            override val aliases = listOf("rm")

            override suspend fun execute(sender: CommandSender, args: kotlin.collections.List<String>): Boolean {
                if (args.isEmpty()) {
                    sender.err("No filter specified.")
                    return true
                }
                VoirileanLogger.removeFilter(args[0])
                sender.out("Removed filter: ${args[0]}")
                return true
            }

            override suspend fun tabComplete(args: kotlin.collections.List<String>): kotlin.collections.List<Candidate> {
                if (args.size == 1) return VoirileanLogger.filters().map { Candidate(it) }
                return emptyList()
            }
        }

        object List : Command {
            override val description = "List all filters."
            override val aliases = listOf("ls")

            override suspend fun execute(sender: CommandSender, args: kotlin.collections.List<String>): Boolean {
                sender.out("Filters:")
                for (filter in VoirileanLogger.filters()) sender.out("- $filter")
                return true
            }
        }

        object Mode : Command {
            override val description = "Set/get filter mode."
            override val args = "[whitelist|blacklist]"

            override suspend fun execute(sender: CommandSender, args: kotlin.collections.List<String>): Boolean {
                if (args.isEmpty()) {
                    sender.out("filter mode: ${if (loggerConfig.whiteList) "whitelist" else "blacklist"}")
                } else when (args[0]) {
                    "whitelist" -> {
                        VoirileanLogger.setWhiteList(true)
                        sender.out("set filter mode to whitelist")
                    }
                    "blacklist" -> {
                        VoirileanLogger.setWhiteList(false)
                        sender.out("set filter mode to blacklist")
                    }
                    else -> sender.err("Unknown mode: ${args[0]}")
                }
                return true
            }

            override suspend fun tabComplete(args: kotlin.collections.List<String>): kotlin.collections.List<Candidate> {
                if (args.size == 1) return listOf("whitelist", "blacklist").map { Candidate(it) }
                return emptyList()
            }
        }
    }

    object ShowLoggerName : Command {
        override val description = "Set/get show logger name."
        override val args = "[true/false]"

        override suspend fun execute(sender: CommandSender, args: kotlin.collections.List<String>): Boolean {
            if (args.isEmpty()) {
                sender.out("show logger name: ${loggerConfig.showLoggerName}")
                return true
            }
            if (args.size != 1) return false
            val show = args[0].toBooleanStrictOrNull() ?: return false
            loggerConfig = loggerConfig.copy(showLoggerName = show)
            return true
        }

        override suspend fun tabComplete(args: kotlin.collections.List<String>): kotlin.collections.List<Candidate> =
            if (args.size == 1) listOf(Candidate("true"), Candidate("false")) else emptyList()
    }
}
