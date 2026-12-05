package dev.voirilyn.voirilean.route

import io.ktor.server.application.*
import io.ktor.server.routing.*

fun Application.router() {
    routing {
        authRoutes()
        userRoutes()
        workRoutes()
        workerRoutes()
        workerWsRoutes()
        cardApprovalRoutes()
        adminRoutes()
        panelRoutes()
        monitorRoutes()
        staticRoutes()
    }
}
