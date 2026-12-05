package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.dispatch.TelemetryStore
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getLoginUser
import dev.voirilyn.voirilean.route.utils.requireDashboardRead
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.auth.*
import io.ktor.server.routing.*

fun Route.monitorRoutes() = authenticate("auth-jwt", optional = true) {
    val telemetryStore = getKoin().get<TelemetryStore>()
    val workerNodes = getKoin().get<WorkerNodes>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val operationsQueryService = getKoin().get<OperationsQueryService>()

    get("api/monitor") {
        call.requireDashboardRead()
        val viewer = call.getLoginUser()
        val range = call.request.queryParameters["range"] ?: "1h"
        val workload = operationsQueryService.getMonitorWorkload(includePrivateUserInfo = viewer != null)
        val snap = telemetryStore.buildMonitorSnapshot(range, workerNodes, workerRegistry, workload, viewer)
        finishCall(HttpStatus.OK, snap)
    }
}
