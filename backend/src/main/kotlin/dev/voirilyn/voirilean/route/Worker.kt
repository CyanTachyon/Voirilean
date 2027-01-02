package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.TelemetryStore
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.route.utils.*
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.ktor.websocket.CloseReason
import org.jetbrains.exposed.exceptions.ExposedSQLException

fun Route.workerRoutes() {
    val workerNodes = getKoin().get<WorkerNodes>()
    val projects = getKoin().get<Projects>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val telemetryStore = getKoin().get<TelemetryStore>()
    val operationsQueryService = getKoin().get<OperationsQueryService>()
    val jobDispatcher = getKoin().get<JobDispatcher>()
    val snapshotService = getKoin().get<PanelSnapshotService>()

    authenticate("auth-jwt", optional = true) {
        get("api/monitor") {
            call.requireDashboardRead()
            val viewer = call.getLoginUser()
            val range = call.request.queryParameters["range"] ?: "1h"
            val targetEnv = projects.resolve(call.request.queryParameters["projectId"], allowDefaultFallback = false)?.runtimeEnvHash
            val workload = operationsQueryService.getMonitorWorkload()
            finishCall(HttpStatus.OK, telemetryStore.buildMonitorSnapshot(range, workerRegistry, workload, viewer, targetEnv))
        }
    }

    authenticate("auth-jwt") {
        route("api/workers/{id}") {
            fun RoutingContext.workerIdParam(): WorkerNodeId = call.reqId("id", String::toWorkerNodeIdOrNull)

            suspend fun RoutingContext.requireManagedWorker(): WorkerNodeRecord {
                val viewer = call.loginUser
                val rec = workerNodes.findById(workerIdParam()) ?: finishCall(HttpStatus.NotFound)
                if (!viewer.permission.isAdmin() && (rec.isBuiltinCentral || rec.ownerUserId != viewer.id)) {
                    finishCall(HttpStatus.NotOwner)
                }
                return rec
            }

            post("/provision") {
                val rec = requireManagedWorker()
                val req = runCatching { call.receive<WorkerProvisionRequest>() }.getOrElse { WorkerProvisionRequest() }
                if (workerRegistry.getLive(rec.id) == null) {
                    finishCall(HttpStatus.Conflict.subStatus("节点当前不在线，无法下发预热指令"))
                }
                if (req.projectId != null) {
                    val p = projects.findById(req.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                    if (p.headRevisionSeq <= 0L) finishCall(HttpStatus.BadRequest.subStatus("项目尚未初始化主线，暂无法预热工具链"))
                }
                jobDispatcher.provisionNode(rec.id, targetProjectId = req.projectId, force = true)
                finishCall(HttpStatus.Accepted, mapOf("status" to "provision_requested"))
            }

            patch {
                val rawReq = call.receive<UpdateWorkerConfigRequest>()
                val editingRoles = rawReq.trusted != null || rawReq.allowDiagnostic != null ||
                    rawReq.allowTypecheck != null || rawReq.allowAcceptance != null ||
                    rawReq.preferRemoteForDiagnostic != null || rawReq.enabled != null ||
                    rawReq.allowAgentSandbox != null || rawReq.agentSandboxSlots != null ||
                    rawReq.agentSandboxMemoryMb != null || rawReq.agentSandboxCpuCores != null ||
                    rawReq.agentSandboxPidsLimit != null
                val rec = if (editingRoles) {
                    call.requireAdmin()
                    workerNodes.findById(workerIdParam()) ?: finishCall(HttpStatus.NotFound)
                } else {
                    requireManagedWorker()
                }
                val trimmedNodeName = rawReq.nodeName?.trim()
                val renaming = trimmedNodeName != null && trimmedNodeName != rec.nodeName
                if (trimmedNodeName != null) {
                    if (rec.isBuiltinCentral) {
                        finishCall(HttpStatus.BadRequest.subStatus("内置中央节点不可修改节点名称"))
                    }
                    if (!NODE_NAME_REGEX.matches(trimmedNodeName)) {
                        finishCall(HttpStatus.BadRequest.subStatus("节点名称仅支持 1~64 位字母、数字、下划线、点或连字符"))
                    }
                    if (renaming) {
                        val ownerId = rec.ownerUserId
                        if (ownerId != null && workerNodes.findByOwnerAndName(ownerId, trimmedNodeName)?.let { it.id != rec.id } == true) {
                            finishCall(HttpStatus.Conflict.subStatus("该账号下已存在名为 $trimmedNodeName 的节点"))
                        }
                    }
                }
                val effectiveTrusted = rawReq.trusted ?: rec.trusted
                if (!effectiveTrusted && (rawReq.allowTypecheck == true || rawReq.allowAcceptance == true)) {
                    finishCall(HttpStatus.BadRequest.subStatus("非受信任节点不能开启拆卡预检或正式验收授权"))
                }
                val req = rawReq.copy(
                    nodeName = trimmedNodeName?.takeIf { renaming },
                    allowTypecheck = if (rawReq.trusted == false) false else rawReq.allowTypecheck,
                    allowAcceptance = if (rawReq.trusted == false) false else rawReq.allowAcceptance,
                )
                req.configuredSlots?.let { slots ->
                    if (slots < 1) {
                        finishCall(HttpStatus.BadRequest.subStatus("槽位数必须 >= 1"))
                    }
                }
                req.capacity?.let { cap ->
                    runCatching { cap.validate() }.getOrElse { e ->
                        finishCall(HttpStatus.BadRequest.subStatus(e.message ?: "节点容量配置不合法"))
                    }
                }
                req.agentSandboxSlots?.let { if (it !in 1..32) finishCall(HttpStatus.BadRequest.subStatus("沙箱槽位数必须在 1..32 之间")) }
                req.agentSandboxMemoryMb?.let { if (it !in 256..32768) finishCall(HttpStatus.BadRequest.subStatus("沙箱内存上限必须在 256..32768 MiB 之间")) }
                req.agentSandboxCpuCores?.let { if (!it.isFinite() || it < 0.25 || it > 32.0) finishCall(HttpStatus.BadRequest.subStatus("沙箱 CPU 上限必须在 0.25..32 核之间")) }
                req.agentSandboxPidsLimit?.let { if (it !in 64..4096) finishCall(HttpStatus.BadRequest.subStatus("沙箱进程上限必须在 64..4096 之间")) }
                val updated = try {
                    workerNodes.updateConfig(rec.id, req)
                } catch (e: ExposedSQLException) {
                    if (e.sqlState == "23505") finishCall(HttpStatus.Conflict.subStatus("该账号下已存在名为 $trimmedNodeName 的节点"))
                    throw e
                } ?: finishCall(HttpStatus.NotFound)
                workerRegistry.pushConfigUpdate(updated)
                if (!rec.enabled && updated.enabled && workerRegistry.getLive(rec.id) != null) {
                    jobDispatcher.provisionNode(rec.id, force = false)
                    jobDispatcher.wake()
                }
                snapshotService.notifyWorkersChanged()
                finishCall(HttpStatus.OK)
            }

            delete {
                val rec = requireManagedWorker()
                if (rec.isBuiltinCentral) {
                    finishCall(HttpStatus.BadRequest.subStatus("内置中央节点不可删除，可通过取消「启用调度」关闭本地算力"))
                }
                workerRegistry.getLive(rec.id)?.let { live ->
                    workerRegistry.unregister(rec.id, live)
                    live.transport.close(CloseReason(CloseReason.Codes.NORMAL, "Worker deleted"))
                }
                jobDispatcher.handleWorkerDisconnected(rec.id, "Worker deleted", immediate = true)
                workerNodes.deleteById(rec.id)
                telemetryStore.removeNode(rec.id)
                snapshotService.notifyWorkersChanged()
                finishCall(HttpStatus.OK)
            }
        }
    }
}
