package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.jobs.AcceptanceService
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.server.application.*
import io.ktor.server.routing.*

fun Application.router() {
    getKoin().get<JobDispatcher>().attachAcceptanceService(getKoin().get<AcceptanceService>())

    routing {
        authRoutes()
        userRoutes()
        workRoutes()
        workerRoutes()
        workerWsRoutes()
        adminRoutes()
        panelRoutes()
        monitorRoutes()
        staticRoutes()
    }
}
