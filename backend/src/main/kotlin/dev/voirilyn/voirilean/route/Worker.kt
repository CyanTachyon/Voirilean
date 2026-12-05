package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.WorkerNodeId.Companion.toWorkerNodeIdOrNull
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.database.WorkerRuntimes
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.RuntimeProvisionManager
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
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
    val workerRuntimes = getKoin().get<WorkerRuntimes>()
    val projects = getKoin().get<Projects>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val runtimeProvisionManager = getKoin().get<RuntimeProvisionManager>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val users = getKoin().get<Users>()
    val sourceStore = getKoin().get<SourceStore>()

    suspend fun toView(
        rec: WorkerNodeRecord,
        viewer: AuthUser,
        ownerMap: Map<UserId, UserRecord>,
        targetLockSha: String?,
    ): WorkerNodeView {
        val ownerName = if (rec.isBuiltinCentral) {
            "系统内置 (Central)"
        } else {
            rec.ownerUserId?.let { ownerMap[it]?.username ?: "user#${it.value}" } ?: "系统内置"
        }
        val live = workerRegistry.getLive(rec.id)
        val readyList = live?.readyLocks?.toList()?.sorted() ?: rec.readyLocks
        val prepList = live?.preparingLocks?.toList()?.sorted() ?: rec.preparingLocks
        val failedMap = live?.failedLocks?.toMap() ?: rec.failedLocks
        val versMap = live?.lockVersions?.toMap() ?: rec.lockVersions
        val matched = targetLockSha == null || targetLockSha in readyList
        val primaryVersion = targetLockSha?.let { versMap[it] } ?: versMap.values.firstOrNull()
        val canSeeNetInfo = viewer.permission.isAdmin() || rec.isBuiltinCentral || rec.ownerUserId == viewer.id
        return WorkerNodeView(
            id = rec.id,
            ownerUserId = rec.ownerUserId,
            ownerUsername = ownerName,
            nodeName = rec.nodeName,
            label = rec.label,
            isBuiltinCentral = rec.isBuiltinCentral,
            online = live != null,
            enabled = rec.enabled,
            configuredSlots = rec.configuredSlots,
            hardwareMaxSlots = rec.hardwareMaxSlots,
            busySlots = live?.busySlots?.size ?: 0,
            allowDiagnostic = rec.allowDiagnostic,
            allowAcceptance = rec.allowAcceptance,
            preferRemoteForDiagnostic = rec.preferRemoteForDiagnostic,
            runtimeMatched = matched,
            readyLocks = readyList,
            preparingLocks = prepList,
            failedLocks = failedMap,
            lockVersions = versMap,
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
            val projectId = call.request.queryParameters["projectId"]?.toProjectIdOrNull()
            val targetProject = projectId?.let { projects.findById(it) } ?: projects.listAll().firstOrNull()
            val targetLock = targetProject?.runtimeLockSha256

            val records = if (viewer.permission.isAdmin() || scopeAll) {
                workerNodes.listAll()
            } else {
                workerNodes.listByOwner(viewer.id)
            }
            val ownerMap = users.findByIds(records.mapNotNull { it.ownerUserId }.distinct())
            val views = records.map { rec ->
                toView(rec, viewer, ownerMap, targetLock)
            }
            finishCall(HttpStatus.OK, views)
        }

        get("/{id}/runtimes") {
            call.loginUser
            val id = call.parameters["id"]?.toWorkerNodeIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            finishCall(HttpStatus.OK, workerRuntimes.listByNode(id))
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
            val ownerMap = updated.ownerUserId?.let { users.findByIds(listOf(it)) } ?: emptyMap()
            val reqProjId = call.request.queryParameters["projectId"]?.toProjectIdOrNull()
            val targetLock = (reqProjId?.let { projects.findById(it) } ?: projects.listAll().firstOrNull())?.runtimeLockSha256
            finishCall(HttpStatus.OK, toView(updated, viewer, ownerMap, targetLock))
        }

        patch("/{id}/roles") {
            val admin = call.requireAdmin()
            val id = call.parameters["id"]?.toWorkerNodeIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<UpdateWorkerRolesRequest>()
            val updated = workerNodes.updateRoles(id, req) ?: finishCall(HttpStatus.NotFound)
            workerRegistry.pushConfigUpdate(updated)
            val ownerMap = updated.ownerUserId?.let { users.findByIds(listOf(it)) } ?: emptyMap()
            val reqProjId = call.request.queryParameters["projectId"]?.toProjectIdOrNull()
            val targetLock = (reqProjId?.let { projects.findById(it) } ?: projects.listAll().firstOrNull())?.runtimeLockSha256
            finishCall(HttpStatus.OK, toView(updated, admin, ownerMap, targetLock))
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
            jobDispatcher.handleWorkerDisconnected(id, "Worker deleted")
            workerRegistry.getLive(id)?.let { live ->
                workerRegistry.unregister(id, live.session)
                runCatching { live.session?.close() }
            }
            val deleted = workerNodes.deleteById(id)
            finishCall(HttpStatus.OK, WorkerDeleteResponse(id = id.value, deleted = deleted))
        }
    }
}
