package dev.voirilyn.voirilean.console.command

import dev.voirilyn.voirilean.ServerMode
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.mode
import dev.voirilyn.voirilean.utils.getKoin

object WorkerCommand : TreeCommand(ListCmd) {
    override val name = "worker"
    override val description = "Inspect worker nodes (central mode)."

    object ListCmd : Command {
        override val name = "list"
        override val aliases = listOf("ls")
        override val description = "List registered worker nodes."

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            if (mode != ServerMode.CENTRAL) {
                sender.err("worker command is only available in central mode")
                return true
            }
            val dao = getKoin().get<WorkerNodes>()
            val registry = getKoin().get<WorkerRegistry>()
            val nodes = dao.listAll()
            sender.out("Worker nodes: ${nodes.size}")
            nodes.forEach { n ->
                val live = registry.getLive(n.id)
                val online = WorkerRegistry.isOnline(n, live)
                sender.out(
                    "- ${n.nodeName} (${n.id}) online=$online enabled=${n.enabled} " +
                        "slots=${live?.busySlotsCount ?: 0}/${n.configuredSlots} " +
                        "trusted=${n.trusted} diag=${n.allowDiagnostic} typecheck=${n.allowTypecheck} accept=${n.allowAcceptance}"
                )
            }
            return true
        }
    }
}
