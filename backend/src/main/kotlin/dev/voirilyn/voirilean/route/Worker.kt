package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.WorkerNodeId.Companion.toWorkerNodeIdOrNull
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.RuntimeProvisionManager
import dev.voirilyn.voirilean.dispatch.TelemetryStore
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.ProjectService
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.loginUser
import dev.voirilyn.voirilean.route.utils.requireAdmin
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.ktor.websocket.close

fun Route.workerRoutes() = authenticate("auth-jwt") {
    val workerNodes = getKoin().get<WorkerNodes>()
    val projects = getKoin().get<Projects>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val telemetryStore = getKoin().get<TelemetryStore>()
    val runtimeProvisionManager = getKoin().get<RuntimeProvisionManager>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val users = getKoin().get<Users>()
    val sourceStore = getKoin().get<SourceStore>()
    val projectService = getKoin().get<ProjectService>()
    val snapshotService = getKoin().get<PanelSnapshotService>()

    fun buildRuntimeEntries(rec: WorkerNodeRecord, live: WorkerRegistry.LiveWorker?): List<WorkerRuntimeEntryView> {
        val readySet = live?.readyEnvs?.toSet() ?: rec.readyEnvs.toSet()
        val prepSet = live?.preparingEnvs?.toSet() ?: rec.preparingEnvs.toSet()
        val failedMap = live?.failedEnvs?.toMap() ?: rec.failedEnvs
        val versMap = live?.envVersions?.toMap() ?: rec.envVersions
        val allKeys = (readySet + prepSet + failedMap.keys).sorted()
        val ts = live?.lastHeartbeatAt ?: rec.updatedAt
        return allKeys.map { envHash ->
            val state = when {
                envHash in readySet -> "READY"
                envHash in prepSet -> "PREPARING"
                else -> "FAILED"
            }
            WorkerRuntimeEntryView(
                runtimeEnvHash = envHash,
                leanToolchain = versMap[envHash] ?: "unknown",
                state = state,
                errorMessage = failedMap[envHash],
                updatedAt = ts,
            )
        }
    }

    suspend fun toView(
        rec: WorkerNodeRecord,
        viewer: AuthUser,
        ownerMap: Map<UserId, UserRecord>,
        targetEnvHash: String?,
    ): WorkerNodeView {
        val ownerName = if (rec.isBuiltinCentral) {
            "系统内置 (Central)"
        } else {
            rec.ownerUserId?.let { ownerMap[it]?.username ?: "user#${it.value}" } ?: "系统内置"
        }
        val live = workerRegistry.getLive(rec.id)
        val online = WorkerRegistry.isOnline(rec, live)
        val readyList = live?.readyEnvs?.toList()?.sorted() ?: rec.readyEnvs
        val prepList = live?.preparingEnvs?.toList()?.sorted() ?: rec.preparingEnvs
        val failedMap = live?.failedEnvs?.toMap() ?: rec.failedEnvs
        val versMap = live?.envVersions?.toMap() ?: rec.envVersions
        val matched = targetEnvHash == null || targetEnvHash in readyList
        val primaryVersion = targetEnvHash?.let { versMap[it] } ?: versMap.values.firstOrNull()
        val canSeeNetInfo = WorkerRegistry.canSeeNetInfo(rec, viewer)
        return WorkerNodeView(
            id = rec.id,
            ownerUserId = rec.ownerUserId,
            ownerUsername = ownerName,
            nodeName = rec.nodeName,
            label = rec.label,
            isBuiltinCentral = rec.isBuiltinCentral,
            online = online,
            enabled = rec.enabled,
            configuredSlots = rec.configuredSlots,
            hardwareMaxSlots = rec.hardwareMaxSlots,
            busySlots = live?.busySlots?.size ?: 0,
            allowDiagnostic = rec.allowDiagnostic,
            allowAcceptance = rec.allowAcceptance,
            preferRemoteForDiagnostic = rec.preferRemoteForDiagnostic,
            runtimeMatched = matched,
            readyEnvs = readyList,
            preparingEnvs = prepList,
            failedEnvs = failedMap,
            envVersions = versMap,
            leanVersion = primaryVersion,
            hostname = if (canSeeNetInfo) rec.hostname else null,
            remoteAddress = if (canSeeNetInfo) rec.remoteAddress else null,
            sandboxed = rec.sandboxed,
            cpuCores = rec.cpuCores,
            memoryTotalBytes = rec.memoryTotalBytes,
            diskTotalBytes = rec.diskTotalBytes,
            canEditSlots = viewer.permission.isAdmin() || (!rec.isBuiltinCentral && rec.ownerUserId == viewer.id),
            canEditRoles = viewer.permission.isAdmin(),
            lastSeenAt = live?.lastHeartbeatAt ?: rec.lastSeenAt,
        )
    }

    route("api/workers") {
        get {
            val viewer = call.loginUser
            val scopeAll = call.request.queryParameters["scope"] == "all"
            val targetProject = projectService.resolveProject(call.request.queryParameters["projectId"])
            val targetEnv = targetProject?.runtimeEnvHash

            val records = if (viewer.permission.isAdmin() || scopeAll) {
                workerNodes.listAll()
            } else {
                workerNodes.listByOwner(viewer.id)
            }
            val ownerMap = users.findByIds(records.mapNotNull { it.ownerUserId }.distinct())
            val views = records.map { rec ->
                toView(rec, viewer, ownerMap, targetEnv)
            }
            finishCall(HttpStatus.OK, views)
        }

        get("/{id}/runtimes") {
            call.loginUser
            val id = call.parameters["id"]?.toWorkerNodeIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val rec = workerNodes.findById(id) ?: finishCall(HttpStatus.NotFound)
            finishCall(HttpStatus.OK, buildRuntimeEntries(rec, workerRegistry.getLive(id)))
        }

        post("/{id}/provision") {
            val viewer = call.loginUser
            val id = call.parameters["id"]?.toWorkerNodeIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val rec = workerNodes.findById(id) ?: finishCall(HttpStatus.NotFound)
            if (!viewer.permission.isAdmin() && (rec.isBuiltinCentral || rec.ownerUserId != viewer.id)) {
                finishCall(HttpStatus.NotOwner)
            }
            val req = runCatching { call.receive<WorkerProvisionRequest>() }.getOrElse { WorkerProvisionRequest() }
            if (req.projectId != null) {
                val p = projects.findById(req.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                if (!sourceStore.hasProjectMainline(p.id)) {
                    finishCall(HttpStatus.BadRequest.subStatus("项目尚未初始化主线，暂无法预热工具链"))
                }
                val spec = sourceStore.buildRuntimeSourceSpec(p.id)
                runtimeProvisionManager.broadcastSpec(spec, forceNodeId = id)
            } else {
                runtimeProvisionManager.provisionMissingForNode(id)
            }
            finishCall(HttpStatus.Accepted, mapOf("status" to "provision_requested"))
        }

        patch("/{id}/slots") {
            val viewer = call.loginUser
            val id = call.parameters["id"]?.toWorkerNodeIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val rec = workerNodes.findById(id) ?: finishCall(HttpStatus.NotFound)
            if (!viewer.permission.isAdmin() && (rec.isBuiltinCentral || rec.ownerUserId != viewer.id)) {
                finishCall(HttpStatus.NotOwner)
            }
            val req = call.receive<UpdateWorkerSlotsRequest>()
            if (req.configuredSlots !in 1..rec.hardwareMaxSlots) {
                finishCall(HttpStatus.BadRequest.subStatus("槽位数必须在 1..${rec.hardwareMaxSlots} 之间"))
            }
            val updated = workerNodes.updateSlots(id, req.configuredSlots) ?: finishCall(HttpStatus.NotFound)
            workerRegistry.pushConfigUpdate(updated)
            snapshotService.notifyWorkersChanged()
            val ownerMap = updated.ownerUserId?.let { users.findByIds(listOf(it)) } ?: emptyMap()
            val targetEnv = projectService.resolveProject(call.request.queryParameters["projectId"])?.runtimeEnvHash
            finishCall(HttpStatus.OK, toView(updated, viewer, ownerMap, targetEnv))
        }

        patch("/{id}/roles") {
            val admin = call.requireAdmin()
            val id = call.parameters["id"]?.toWorkerNodeIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<UpdateWorkerRolesRequest>()
            val updated = workerNodes.updateRoles(
                id = id,
                allowDiagnostic = req.allowDiagnostic,
                allowAcceptance = req.allowAcceptance,
                preferRemoteForDiagnostic = req.preferRemoteForDiagnostic,
                enabled = req.enabled,
                label = req.label,
            ) ?: finishCall(HttpStatus.NotFound)
            workerRegistry.pushConfigUpdate(updated)
            snapshotService.notifyWorkersChanged()
            val ownerMap = updated.ownerUserId?.let { users.findByIds(listOf(it)) } ?: emptyMap()
            val targetEnv = projectService.resolveProject(call.request.queryParameters["projectId"])?.runtimeEnvHash
            finishCall(HttpStatus.OK, toView(updated, admin, ownerMap, targetEnv))
        }

        delete("/{id}") {
            val viewer = call.loginUser
            val id = call.parameters["id"]?.toWorkerNodeIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val rec = workerNodes.findById(id) ?: finishCall(HttpStatus.NotFound)
            if (rec.isBuiltinCentral) {
                finishCall(HttpStatus.BadRequest.subStatus("内置中央节点不可删除，可通过取消「启用调度」关闭本地算力"))
            }
            if (!viewer.permission.isAdmin() && rec.ownerUserId != viewer.id) {
                finishCall(HttpStatus.NotOwner)
            }
            workerRegistry.getLive(id)?.let { live ->
                workerRegistry.unregister(id, live.session)
                runCatching { live.session?.close() }
            }
            jobDispatcher.handleWorkerDisconnected(id, "Worker deleted")
            val deleted = workerNodes.deleteById(id)
            telemetryStore.removeNode(id)
            snapshotService.notifyWorkersChanged()
            finishCall(HttpStatus.OK, WorkerDeleteResponse(id = id.value, deleted = deleted))
        }
    }
}
