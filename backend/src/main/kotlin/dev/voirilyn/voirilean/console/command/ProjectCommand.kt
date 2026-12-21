package dev.voirilyn.voirilean.console.command

import dev.voirilyn.voirilean.ServerMode
import dev.voirilyn.voirilean.dataClass.ProjectStatus
import dev.voirilyn.voirilean.dataClass.toProjectIdOrNull
import dev.voirilyn.voirilean.database.Jobs
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.jobs.JobService
import dev.voirilyn.voirilean.mode
import dev.voirilyn.voirilean.storage.BuildArtifactStore
import dev.voirilyn.voirilean.utils.getKoin

object ProjectCommand : TreeCommand(ListCmd, RebuildCmd) {
    override val name = "project"
    override val aliases = listOf("proj")
    override val description = "Inspect projects and trigger rebuild verification / central artifact pre-warming (central mode)."

    object ListCmd : Command {
        override val name = "list"
        override val aliases = listOf("ls")
        override val description = "List projects with module root, lean revision, and central build cache status."

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            if (mode != ServerMode.CENTRAL) {
                sender.err("project command is only available in central mode")
                return true
            }
            val projectsDao = getKoin().get<Projects>()
            val jobsDao = getKoin().get<Jobs>()
            val artifactStore = getKoin().get<BuildArtifactStore>()
            val all = projectsDao.listAll()
            val rebuildMap = jobsDao.findRebuildStatusByProjectMap()
            sender.out("Projects: ${all.size}")
            for (p in all) {
                val manifest = artifactStore.getActiveManifest(p.id)
                val cacheDesc = when {
                    manifest == null || manifest.modules.isEmpty() -> "COLD"
                    manifest.leanRevisionSeq == p.headLeanRevisionSeq -> "CACHED(#${manifest.leanRevisionSeq}, ${manifest.modules.size} mods)"
                    else -> "STALE(#${manifest.leanRevisionSeq}/${p.headLeanRevisionSeq}, ${manifest.modules.size} mods)"
                }
                val active = rebuildMap[p.id]?.first
                val activeDesc = active?.let { " activeRebuild=${it.id.value.take(8)}(${it.state}/${it.phase})" }.orEmpty()
                sender.out("- ${p.id.value} (${p.moduleRoot}) status=${p.status} leanRev=#${p.headLeanRevisionSeq} cache=$cacheDesc$activeDesc")
            }
            return true
        }
    }

    object RebuildCmd : Command {
        override val name = "rebuild"
        override val description = "Trigger read-only full Lean verification & central cache pre-warm: project rebuild <slug|--all> [--clean]"

        override suspend fun execute(sender: CommandSender, args: List<String>): Boolean {
            if (mode != ServerMode.CENTRAL) {
                sender.err("project command is only available in central mode")
                return true
            }
            if (args.isEmpty()) {
                sender.err("Usage: project rebuild <slug|--all> [--clean]")
                return true
            }
            val clean = args.any { it == "--clean" || it == "-clean" }
            val targets = args.filterNot { it.startsWith("-") }
            val targetArg = targets.firstOrNull() ?: if (args.any { it == "--all" }) "--all" else null
            if (targetArg == null) {
                sender.err("Usage: project rebuild <slug|--all> [--clean]")
                return true
            }

            val projectsDao = getKoin().get<Projects>()
            val jobService = getKoin().get<JobService>()
            val jobDispatcher = getKoin().get<JobDispatcher>()

            val projectList = if (targetArg == "--all" || targetArg == "all") {
                projectsDao.listAll().filter { it.status != ProjectStatus.ARCHIVED && it.headRevisionSeq > 0L }
            } else {
                val pid = targetArg.toProjectIdOrNull()
                if (pid == null) {
                    sender.err("Invalid project slug: $targetArg")
                    return true
                }
                val found = projectsDao.findById(pid)
                if (found == null) {
                    sender.err("Project not found: $targetArg")
                    return true
                }
                listOf(found)
            }

            if (projectList.isEmpty()) {
                sender.out("No eligible projects to rebuild.")
                return true
            }

            var queued = 0
            for (proj in projectList) {
                runCatching {
                    val res = jobService.submitProjectRebuild(actor = null, projectId = proj.id, clean = clean)
                    queued++
                    val warn = res.warning?.let { " [warn: $it]" }.orEmpty()
                    sender.out("Queued REBUILD for ${proj.id.value} (${proj.moduleRoot}) @#${res.targetLeanRevisionSeq}: jobId=${res.jobId.value} clean=$clean$warn")
                }.onFailure { err ->
                    sender.err("Skipped ${proj.id.value}: ${err.message ?: err.javaClass.simpleName}")
                }
            }
            if (queued > 0) {
                jobDispatcher.wake()
            }
            return true
        }
    }
}
