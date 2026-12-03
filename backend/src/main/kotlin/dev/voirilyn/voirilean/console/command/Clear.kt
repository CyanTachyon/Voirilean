package dev.voirilyn.voirilean.console.command

object Clear : Command {
    override val description = "Clear screen"
    override val log = false
    override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
        sender.clear()
        return true
    }
}
