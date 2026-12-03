package dev.voirilyn.voirilean.console.command

import dev.voirilyn.voirilean.config.loggerConfig
import dev.voirilyn.voirilean.console.*
import dev.voirilyn.voirilean.console.AnsiStyle.Companion.ansi

object Color : TreeCommand(Test, Mode, Effect) {
    override val description = "Color settings"

    object Test : Command {
        override val description = "Test color display."
        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            val sb = StringBuilder()
                .append("Use ")
                .append(AnsiEffect.BOLD.ansi() + SimpleAnsiColor.CYAN.bright().ansi())
                .append("color mode [rgb | simple | none] ")
                .append(AnsiStyle.RESET)
                .append("and ")
                .append(AnsiEffect.BOLD.ansi() + SimpleAnsiColor.CYAN.bright().ansi())
                .append("color effect [on | off]")
                .append(AnsiStyle.RESET)
                .append("\n")
            for (effect in AnsiEffect.entries) sb.append("$effect${effect.name.lowercase()}${AnsiStyle.RESET} ")
            sb.append("\n")
            for (color in SimpleAnsiColor.entries) sb.append("${color.value}${color.key}${AnsiStyle.RESET} ")
            sb.toString().split("\n").forEach { sender.out(it) }
            return true
        }
    }

    object Mode : TreeCommand(RGB, Simple, None) {
        override val description = "Color display mode"

        object RGB : Command {
            override val description = "Use RGB and simple color"
            override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
                Console.ansiColorMode = ColorDisplayMode.RGB
                loggerConfig = loggerConfig.copy(color = ColorDisplayMode.RGB)
                sender.out("Color mode: RGB")
                return true
            }
        }

        object Simple : Command {
            override val description = "Use simple color"
            override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
                Console.ansiColorMode = ColorDisplayMode.SIMPLE
                loggerConfig = loggerConfig.copy(color = ColorDisplayMode.SIMPLE)
                sender.out("Color mode: Simple")
                return true
            }
        }

        object None : Command {
            override val description = "Disable color"
            override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
                Console.ansiColorMode = ColorDisplayMode.NONE
                loggerConfig = loggerConfig.copy(color = ColorDisplayMode.NONE)
                sender.out("Color mode: None")
                return true
            }
        }
    }

    object Effect : TreeCommand(On, Off) {
        override val description = "Color effect"

        object On : Command {
            override val description = "Enable color effect"
            override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
                Console.ansiEffectMode = EffectDisplayMode.ON
                loggerConfig = loggerConfig.copy(effect = true)
                sender.out("Color effect: On")
                return true
            }
        }

        object Off : Command {
            override val description = "Disable color effect"
            override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
                Console.ansiEffectMode = EffectDisplayMode.OFF
                loggerConfig = loggerConfig.copy(effect = false)
                sender.out("Color effect: Off")
                return true
            }
        }
    }
}
