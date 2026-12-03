package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
enum class IsolationMode {
    SYSTEMD_CGROUP,
    SUBPROCESS,
}

@Serializable
data class RuntimeConfig(
    @YamlComment("与中央 dataDir/runtime.lock 一致的工具链锁定文件路径")
    val toolchainFile: String = "./runtime.lock",
    @YamlComment("固定版本 lake 可执行文件路径")
    val lakePath: String = "lake",
    @YamlComment("固定版本 lean 可执行文件路径")
    val leanPath: String = "lean",
    @YamlComment("本机只读共享 .lake/packages 目录")
    val packagesDir: String = "./runtime/packages",
    @YamlComment("执行隔离模式: SYSTEMD_CGROUP 或 SUBPROCESS")
    val isolationMode: IsolationMode = IsolationMode.SUBPROCESS,
    @YamlComment("是否额外套用 bubblewrap 隔离网络与挂载")
    val useBubblewrap: Boolean = false,
    @YamlComment("bwrap 可执行文件路径")
    val bwrapPath: String = "/usr/bin/bwrap",
)

val runtimeConfig: RuntimeConfig by config(
    "runtime.yml",
    RuntimeConfig()
)
