package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.respond
import dev.voirilyn.voirilean.workDir
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.io.File

fun Route.staticRoutes() {
    fun resolveFrontendDir(): File? {
        val raw = systemConfig.frontendDir
        val f = File(raw).let { if (it.isAbsolute) it else File(workDir, raw) }
        return if (f.isDirectory) f.canonicalFile else null
    }

    get("{...}") {
        val path = call.request.local.uri.substringBefore('?')
        if (path.startsWith("/api/") || path.startsWith("/work/") || path == "/ws/worker") {
            call.respond(HttpStatus.NotFound)
            return@get
        }
        val root = resolveFrontendDir()
        if (root == null) {
            call.respond(HttpStatus.OK, mapOf("message" to "Voirilean 中央服务器已启动（未配置前端 dist 目录）"))
            return@get
        }
        val cleanRel = path.trimStart('/')
        val candidate = when {
            cleanRel.isEmpty() -> File(root, "index.html")
            cleanRel == "monitor" -> File(root, "monitor/index.html")
            else -> File(root, cleanRel)
        }
        val target = if (candidate.isFile && candidate.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) {
            candidate
        } else if (!cleanRel.contains('.')) {
            File(root, "index.html")
        } else {
            call.respond(HttpStatus.NotFound)
            return@get
        }
        if (!target.isFile) {
            call.respond(HttpStatus.NotFound)
            return@get
        }
        val contentType = ContentType.defaultForFile(target)
        call.respondBytes(target.readBytes(), contentType, HttpStatusCode.OK)
    }
}
