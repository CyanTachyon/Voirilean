package dev.voirilyn.voirilean.console.command

import dev.voirilyn.voirilean.utils.Power

object Stop : Command {
    override val description = "Stop the server."
    override val aliases = listOf("exit", "quit")

    override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
        Power.shutdown(0, "stop command executed.")
    }
}
