package dev.voirilyn.voirilean.console.command

import dev.voirilyn.voirilean.mode
import dev.voirilyn.voirilean.printLogo
import dev.voirilyn.voirilean.version

object About : Command {
    override val description = "Show about."
    override val aliases = listOf("version", "ver")

    override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
        printLogo { sender.out(it) }
        sender.out("|> Project: Voirilean")
        sender.out("|> Mode: $mode")
        sender.out("|> Version: $version")
        return true
    }
}
