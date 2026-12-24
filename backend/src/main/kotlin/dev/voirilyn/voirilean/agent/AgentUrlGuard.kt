package dev.voirilyn.voirilean.agent

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

object AgentUrlGuard {
    fun validateUrl(
        rawUrl: String,
        allowPrivate: Boolean = false,
        resolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
    ): String {
        val trimmed = rawUrl.trim()
        require(trimmed.length in 1..512 && trimmed.none { it.isWhitespace() || it.code < 0x20 }) { "URL 格式非法或长度超过 512" }
        val uri = runCatching { URI(trimmed) }.getOrElse { throw IllegalArgumentException("无效 URL: $trimmed") }
        val scheme = uri.scheme?.lowercase()
        require(scheme == "https" || (allowPrivate && scheme == "http")) {
            if (allowPrivate) "仅允许 http:// 或 https:// 协议" else "仅允许 https:// 协议（内网地址需管理员开启 allowPrivateBaseUrl）"
        }
        require(uri.userInfo == null) { "URL 禁止内嵌用户名/密码" }
        val host = uri.host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("URL 缺少有效主机名")
        if (!allowPrivate) {
            require(host != "localhost" && !host.endsWith(".localhost") && !host.endsWith(".local")) { "禁止访问本地主机地址: $host" }
            val addrs = runCatching { resolver(host) }.getOrElse { throw IllegalArgumentException("无法解析主机名 '$host': ${it.message}") }
            require(addrs.isNotEmpty()) { "主机名 '$host' 无可用 IP 解析结果" }
            addrs.forEach { require(!isRestrictedAddress(it)) { "SSRF 防护拦截：主机 '$host' 解析至受限地址 (${it.hostAddress})" } }
        }
        return trimmed
    }

    fun isRestrictedAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) return true
        val b = addr.address
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return when (addr) {
            is Inet4Address -> b0 == 0 || (b0 == 100 && b1 in 64..127) || (b0 == 198 && b1 in 18..19) || b0 >= 240
            is Inet6Address -> (b0 and 0xFE) == 0xFC ||
                (b.take(10).all { it == 0.toByte() } && b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte() &&
                    isRestrictedAddress(InetAddress.getByAddress(b.copyOfRange(12, 16))))
            else -> true
        }
    }
}
