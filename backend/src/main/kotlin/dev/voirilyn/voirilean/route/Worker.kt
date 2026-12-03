package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.WorkerNodeId.Companion.toWorkerNodeIdOrNull
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.database.WorkerNodes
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

fun Route.workerRoutes() = authenticate("auth-jwt") {
    val workerNodes = getKoin().get<WorkerNodes>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val users = getKoin().get<Users>()
    val sourceStore = getKoin().get<SourceStore>()

    suspend fun toView(rec: WorkerNodeRecord, viewer: AuthUser, ownerName: String): WorkerNodeView {
        val live = workerRegistry.getLive(rec.id)
        val expectedLock = sourceStore.runtimeLockSha256()
        val matched = expectedLock == null || rec.runtimeLockSha256 == expectedLock
        return WorkerNodeView(
            id = rec.id,
            ownerUserId = rec.ownerUserId,
            ownerUsername = ownerName,
            nodeName = rec.nodeName,
            label = rec.label,
            online = live != null,
            enabled = rec.enabled,
            configuredSlots = rec.configuredSlots,
            hardwareMaxSlots = rec.hardwareMaxSlots,
            busySlots = live?.busySlots?.size ?: 0,
            allowDiagnostic = rec.allowDiagnostic,
            allowAcceptance = rec.allowAcceptance,
            runtimeMatched = matched,
            leanVersion = rec.leanVersion,
            hostname = rec.hostname,
            remoteAddress = rec.remoteAddress,
            sandboxed = rec.sandboxed,
            cpuCores = rec.cpuCores,
            memoryTotalBytes = rec.memoryTotalBytes,
            diskTotalBytes = rec.diskTotalBytes,
            canEditSlots = viewer.permission.isAdmin() || rec.ownerUserId == viewer.id,
            canEditRoles = viewer.permission.isAdmin(),
            lastSeenAt = live?.lastHeartbeatAt ?: rec.lastSeenAt,
        )
    }

    route("api/workers") {
        get {
            val viewer = call.loginUser
            val scopeAll = call.request.queryParameters["scope"] == "all"
            val records = if (viewer.permission.isAdmin() || scopeAll) {
                workerNodes.listAll()
            } else {
                workerNodes.listByOwner(viewer.id)
            }
            val ownerMap = users.findByIds(records.map { it.ownerUserId }.distinct())
            val views = records.map { rec ->
                toView(rec, viewer, ownerMap[rec.ownerUserId]?.username ?: "user#${rec.ownerUserId}")
            }
            finishCall(HttpStatus.OK, views)
        }

        patch("/{id}/slots") {
            val viewer = call.loginUser
            val id = call.parameters["id"]?.toWorkerNodeIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val rec = workerNodes.findById(id) ?: finishCall(HttpStatus.NotFound)
            if (!viewer.permission.isAdmin() && rec.ownerUserId != viewer.id) {
                finishCall(HttpStatus.NotOwner)
            }
            val req = call.receive<UpdateWorkerSlotsRequest>()
            if (req.configuredSlots !in 1..rec.hardwareMaxSlots) {
                finishCall(HttpStatus.BadRequest.subStatus("槽位数必须在 1..${rec.hardwareMaxSlots} 之间"))
            }
            val updated = workerNodes.updateSlots(id, req.configuredSlots) ?: finishCall(HttpStatus.NotFound)
            workerRegistry.pushConfigUpdate(updated)
            val ownerName = users.findById(updated.ownerUserId)?.username ?: "user#${updated.ownerUserId}"
            finishCall(HttpStatus.OK, toView(updated, viewer, ownerName))
        }

        patch("/{id}/roles") {
            val admin = call.requireAdmin()
            val id = call.parameters["id"]?.toWorkerNodeIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = call.receive<UpdateWorkerRolesRequest>()
            val updated = workerNodes.updateRoles(id, req) ?: finishCall(HttpStatus.NotFound)
            workerRegistry.pushConfigUpdate(updated)
            val ownerName = users.findById(updated.ownerUserId)?.username ?: "user#${updated.ownerUserId}"
            finishCall(HttpStatus.OK, toView(updated, admin, ownerName))
        }

        delete("/{id}") {
            val viewer = call.loginUser
            val id = call.parameters["id"]?.toWorkerNodeIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val rec = workerNodes.findById(id) ?: finishCall(HttpStatus.NotFound)
            if (!viewer.permission.isAdmin() && rec.ownerUserId != viewer.id) {
                finishCall(HttpStatus.NotOwner)
            }
            if (workerRegistry.getLive(id) != null) {
                finishCall(HttpStatus.Conflict.subStatus("无法删除在线节点，请先停机断开"))
            }
            val deleted = workerNodes.deleteById(id)
            finishCall(HttpStatus.OK, WorkerDeleteResponse(id = id.value, deleted = deleted))
        }
    }
}
