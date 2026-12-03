package dev.voirilyn.voirilean.console.command

import org.jline.reader.Candidate
import java.util.*

abstract class TreeCommand() : Command {
    companion object {
        fun parseName(name: String): String =
            name.toCharArray().filterNot(Char::isWhitespace).joinToString("").lowercase()
    }

    constructor(vararg command: Command) : this() {
        command.forEach { addCommand(it) }
    }

    private val map = HashMap<String, Command>()

    @Suppress("MemberVisibilityCanBePrivate")
    fun addCommand(command: Command) {
        map[parseName(command.name)] = command
        command.aliases.forEach { map[parseName(it)] = command }
    }

    fun getCommand(name: String): Command? = map[parseName(name)]

    fun allCommands(): Set<Command> = Collections.unmodifiableSet(HashSet(map.values))

    override val args: String
        get() {
            val sb = StringBuilder()
            for (cmd in allCommands()) {
                sb.append(parseName(cmd.name))
                if (cmd.aliases.isNotEmpty()) {
                    sb.append("|")
                    sb.append(cmd.aliases.joinToString("|"))
                }
                val s = cmd.args.split("\n")
                if (s.size > 1) {
                    sb.append(":\n")
                    s.forEach { sb.append("  $it\n") }
                } else sb.append(": ${s[0]}\n")
            }
            return sb.removeSuffix("\n").toString()
        }

    final override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
        if (args.isEmpty()) return false
        val command = map[args[0]]
        return if (command == null) {
            sender.err("Unknown argument: ${args[0]}")
            true
        } else command.execute(sender, args.drop(1))
    }

    final override suspend fun tabComplete(args: List<String>): List<Candidate> {
        if (args.isEmpty() || args.size == 1) return map.entries.map {
            Candidate(it.key, it.key, null, null, null, parseName(it.value.name), true, 0)
        }
        val command = map[args[0]] ?: return emptyList()
        return command.tabComplete(args.drop(1))
    }
}
