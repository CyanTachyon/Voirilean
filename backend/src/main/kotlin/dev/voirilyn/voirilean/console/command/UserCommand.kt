package dev.voirilyn.voirilean.console.command

import dev.voirilyn.voirilean.ServerMode
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.Permission
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.mode
import dev.voirilyn.voirilean.utils.getKoin

object UserCommand : TreeCommand(Create, Promote, ResetUuid, ListCmd) {
    override val name = "user"
    override val description = "Manage users (central mode)."

    object Create : Command {
        override val description = "Create user."
        override val args = "<username> <password> [USER|ADMIN]"

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            if (mode != ServerMode.CENTRAL) {
                sender.err("user command is only available in central mode")
                return true
            }
            if (args.size < 2) return false
            val perm = args.getOrNull(2)?.let { runCatching { Permission.valueOf(it.uppercase()) }.getOrNull() } ?: Permission.USER
            val users = getKoin().get<Users>()
            val created = users.createUser(args[0], args[0], null, args[1], perm)
            sender.out("Created user id=${created.id}, username=${created.username}, permission=${created.permission}, workUuid=${created.workUuid}")
            return true
        }
    }

    object Promote : Command {
        override val description = "Change user permission."
        override val args = "<username> <USER|ADMIN>"

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            if (mode != ServerMode.CENTRAL) {
                sender.err("user command is only available in central mode")
                return true
            }
            if (args.size != 2) return false
            val perm = runCatching { Permission.valueOf(args[1].uppercase()) }.getOrNull() ?: return false
            val users = getKoin().get<Users>()
            val user = users.findByUsername(args[0]) ?: run {
                sender.err("User not found: ${args[0]}")
                return true
            }
            users.updatePermission(user.id, perm)
            sender.out("Updated ${user.username} permission to $perm")
            return true
        }
    }

    object ResetUuid : Command {
        override val name = "reset-uuid"
        override val description = "Reset user workUuid."
        override val args = "<username>"

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            if (mode != ServerMode.CENTRAL) {
                sender.err("user command is only available in central mode")
                return true
            }
            if (args.size != 1) return false
            val users = getKoin().get<Users>()
            val user = users.findByUsername(args[0]) ?: run {
                sender.err("User not found: ${args[0]}")
                return true
            }
            val uuid = users.resetWorkUuid(user.id)
            val workerRegistry = getKoin().get<WorkerRegistry>()
            val jobDispatcher = getKoin().get<JobDispatcher>()
            val disconnected = workerRegistry.disconnectByOwner(user.id, "Work UUID rotated via console")
            for (wid in disconnected) {
                jobDispatcher.handleWorkerDisconnected(wid, "Work UUID rotated via console")
            }
            if (disconnected.isNotEmpty()) {
                getKoin().get<PanelSnapshotService>().notifyWorkersChanged()
            }
            sender.out("New workUuid for ${user.username}: $uuid")
            return true
        }
    }

    object ListCmd : Command {
        override val name = "list"
        override val aliases = listOf("ls")
        override val description = "List users."

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            if (mode != ServerMode.CENTRAL) {
                sender.err("user command is only available in central mode")
                return true
            }
            val users = getKoin().get<Users>().listUsers(0, 50)
            sender.out("Total users: ${users.totalSize}")
            users.list.forEach {
                sender.out("- [${it.id}] ${it.username} (${it.permission}) uuid=${it.workUuid} disabled=${it.disabled}")
            }
            return true
        }
    }
}
