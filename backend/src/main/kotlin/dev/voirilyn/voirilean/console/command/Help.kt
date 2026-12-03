package dev.voirilyn.voirilean.console.command

import org.jline.reader.Candidate

object Help : Command {
    override val description = "Show help."
    override val args = "[command]"
    override val log = false
    override val aliases: List<String> get() = listOf("?")

    private fun getCommand(args: List<String>): Command? {
        var command: Command? = CommandSet
        for (str in args) {
            if (command == null) return null
            if (command is TreeCommand) command = command.getCommand(str)
            else return null
        }
        return command
    }

    override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
        if (args.isEmpty()) {
            sender.out("Commands:")
            for (command in CommandSet.allCommands().sortedBy { it.name }) {
                val sb = StringBuilder()
                sb.append("  ${TreeCommand.parseName(command.name)}")
                if (command.aliases.isNotEmpty()) {
                    sb.append("|")
                    sb.append(command.aliases.joinToString("|"))
                }
                sb.append(" - ${command.description}")
                sender.out(sb.toString())
            }
        } else {
            val command = getCommand(args)
            if (command == null) {
                sender.err("Unknown command: ${args.joinToString(" ")}")
                return true
            }
            val rawCmdName = args.dropLast(1) + command.name
            sender.out("Command: ${rawCmdName.joinToString(" ")}")
            sender.out("Description: ${command.description}")
            sender.out("Aliases: ${command.aliases.joinToString(", ")}")
            val cmdArgs = command.args.split("\n")
            if (cmdArgs.size > 1) {
                sender.out("Arguments:")
                cmdArgs.forEach { sender.out("  $it") }
            } else sender.out("Arguments: ${cmdArgs[0]}")
        }
        return true
    }

    override suspend fun tabComplete(args: List<String>): List<Candidate> =
        CommandSet.tabComplete(args)
}
