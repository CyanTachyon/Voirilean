package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.respond
import dev.voirilyn.voirilean.workDir
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.io.File

fun resolveFrontendRootDir(rawDir: String, baseWorkDir: File): File? {
    val raw = rawDir.trim()
    if (raw.isEmpty()) return null
    val f = File(raw).let { if (it.isAbsolute) it else File(baseWorkDir, raw) }
    val canonical = f.canonicalFile
    if (canonical == baseWorkDir.canonicalFile) return null
    return if (canonical.isDirectory) canonical else null
}

fun Route.staticRoutes() {
    fun resolveFrontendDir(): File? = resolveFrontendRootDir(systemConfig.frontendDir, workDir)

    get("{...}") {
        val path = call.request.local.uri.substringBefore('?')
        val cleanRel = path.trimStart('/')
        if (
            cleanRel == "api" || cleanRel.startsWith("api/") ||
            cleanRel == "work" || cleanRel.startsWith("work/") ||
            cleanRel == "ws/worker" || cleanRel.startsWith("ws/worker/")
        ) {
            call.respond(HttpStatus.NotFound)
            return@get
        }
        val root = resolveFrontendDir()
        if (root == null) {
            call.respond(HttpStatus.OK, mapOf("message" to "Voirilean 中央服务器已启动（未配置前端 dist 目录）"))
            return@get
        }
        val candidate = if (cleanRel.isEmpty()) File(root, "index.html") else File(root, cleanRel)
        val isSpaFallback: Boolean
        val target = if (candidate.isFile && candidate.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) {
            isSpaFallback = cleanRel.isEmpty() || cleanRel == "index.html"
            candidate
        } else if (!cleanRel.contains('.')) {
            isSpaFallback = true
            File(root, "index.html")
        } else {
            call.respond(HttpStatus.NotFound)
            return@get
        }
        if (!target.isFile) {
            call.respond(HttpStatus.NotFound)
            return@get
        }
        val isImmutableHashed = !isSpaFallback && (
            cleanRel.startsWith("chunks/") ||
                cleanRel.startsWith("assets/") ||
                cleanRel.startsWith("fonts/") ||
                (cleanRel.startsWith("style-") && cleanRel.endsWith(".css"))
            )
        call.response.header(
            HttpHeaders.CacheControl,
            if (isImmutableHashed) "public, max-age=31536000, immutable" else "no-cache"
        )
        call.respondFile(target)
    }
}
