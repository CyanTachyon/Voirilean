package dev.voirilyn.voirilean.utils

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import kotlinx.serialization.Serializable

@Suppress("unused")
data class HttpStatus(val code: HttpStatusCode, val message: String, val subStatus: Int = 0) {
    companion object {
        val OK = HttpStatus(HttpStatusCode.OK, "操作成功")
        val Created = HttpStatus(HttpStatusCode.Created, "创建成功")
        val Accepted = HttpStatus(HttpStatusCode.Accepted, "已受理入队")

        val BadRequest = HttpStatus(HttpStatusCode.BadRequest, "不合法的请求")
        val Unauthorized = HttpStatus(HttpStatusCode.Unauthorized, "未授权")
        val InvalidToken = HttpStatus(HttpStatusCode.Unauthorized, "Token 无效或已过期", 1001)
        val InvalidUserUuid = HttpStatus(HttpStatusCode.Unauthorized, "X-User-UUID 无效或已禁用", 1002)
        val PasswordError = HttpStatus(HttpStatusCode.Unauthorized, "用户名或密码错误", 1003)

        val Forbidden = HttpStatus(HttpStatusCode.Forbidden, "权限不足")
        val AdminRequired = HttpStatus(HttpStatusCode.Forbidden, "需要管理员权限", 2001)
        val NotOwner = HttpStatus(HttpStatusCode.Forbidden, "无权操作他人资源", 2002)
        val PathNotOwned = HttpStatus(HttpStatusCode.Forbidden, "文件路径不在任务拥有范围内", 2003)
        val InviteCodeInvalid = HttpStatus(HttpStatusCode.Forbidden, "邀请码无效或未开放注册", 2004)

        val NotFound = HttpStatus(HttpStatusCode.NotFound, "目标不存在或已失效")
        val Conflict = HttpStatus(HttpStatusCode.Conflict, "状态或数据冲突")
        val DuplicateAccount = HttpStatus(HttpStatusCode.Conflict, "用户名或邮箱已存在", 3001)
        val CardUnavailable = HttpStatus(HttpStatusCode.Conflict, "任务卡已被占用或已完成", 3002)
        val DependencyOrPathConflict = HttpStatus(HttpStatusCode.Conflict, "前置依赖未完成或路径与活跃会话重叠", 3003)
        val InvalidSessionState = HttpStatus(HttpStatusCode.Conflict, "当前会话状态不允许此操作", 3004)
        val JobInFlight = HttpStatus(HttpStatusCode.Conflict, "当前会话已有未结束的诊断或验收作业", 3005)
        val PreconditionConflict = HttpStatus(HttpStatusCode.Conflict, "文件版本或匹配次数不满足预期", 3006)
        val MergeConflict = HttpStatus(HttpStatusCode.Conflict, "主线与会话修改存在合并冲突", 3007)
        val SessionLimitReached = HttpStatus(HttpStatusCode.Conflict, "已达到活跃会话并发上限", 3008)

        val PayloadTooLarge = HttpStatus(HttpStatusCode.PayloadTooLarge, "请求体或文件过大")
        val UnsupportedMediaType = HttpStatus(HttpStatusCode.UnsupportedMediaType, "不支持的媒体类型")
        val VersionTooOld = HttpStatus(HttpStatusCode.UpgradeRequired, "工作区协议版本过旧，请重新下载工作区")
        val TooManyRequests = HttpStatus(HttpStatusCode.TooManyRequests, "请求过于频繁")
        val InternalServerError = HttpStatus(HttpStatusCode.InternalServerError, "服务器内部错误")
        val ServiceUnavailable = HttpStatus(HttpStatusCode.ServiceUnavailable, "暂无可用计算节点或资源不足")
    }

    fun subStatus(message: String? = null, code: Int = this.subStatus): HttpStatus =
        if (message != null) HttpStatus(this.code, "${this.message}: $message", code)
        else HttpStatus(this.code, this.message, code)
}

@Serializable
data class Response<T>(val code: Int, val subStatus: Int, val message: String, val data: T) {
    constructor(status: HttpStatus, data: T) : this(status.code.value, status.subStatus, status.message, data)
}

suspend inline fun ApplicationCall.respond(status: HttpStatus) =
    this.respond(status.code, Response(status, null))

suspend inline fun <reified T> ApplicationCall.respond(status: HttpStatus, t: T) =
    this.respond(status.code, Response(status, t))
