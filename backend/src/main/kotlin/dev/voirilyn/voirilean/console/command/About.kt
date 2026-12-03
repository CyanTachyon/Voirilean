package dev.voirilyn.voirilean.console.command

import dev.voirilyn.voirilean.Loader
import dev.voirilyn.voirilean.console.AnsiEffect
import dev.voirilyn.voirilean.console.SimpleAnsiColor
import dev.voirilyn.voirilean.mode
import dev.voirilyn.voirilean.version

object About : Command {
    override val description = "Show about."
    override val aliases = listOf("version", "ver")

    override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
        Loader.getResource(Loader.VOIRILEAN_LOGO)
            ?.bufferedReader()
            ?.lines()
            ?.toList()
            ?.forEach { sender.out("${SimpleAnsiColor.CYAN}${AnsiEffect.BOLD}$it") }
        sender.out("|> Project: Voirilean")
        sender.out("|> Mode: $mode")
        sender.out("|> Version: $version")
        return true
    }
}
