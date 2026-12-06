package dev.voirilyn.voirilean.console.command

import dev.voirilyn.voirilean.ServerMode
import dev.voirilyn.voirilean.database.Cards
import dev.voirilyn.voirilean.mode
import dev.voirilyn.voirilean.utils.getKoin

object CardCommand : TreeCommand(ListCmd) {
    override val name = "card"
    override val description = "Inspect cards (central mode)."

    object ListCmd : Command {
        override val name = "list"
        override val aliases = listOf("ls")
        override val description = "List cards."

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            if (mode != ServerMode.CENTRAL) {
                sender.err("card command is only available in central mode")
                return true
            }
            val slice = getKoin().get<Cards>().listRecentForConsole(limit = 50)
            sender.out("Total cards: ${slice.totalSize}")
            slice.list.forEach {
                sender.out("- [${it.id}] ${it.title} status=${it.status} kind=${it.kind} priority=${it.priority}")
            }
            return true
        }
    }
}
