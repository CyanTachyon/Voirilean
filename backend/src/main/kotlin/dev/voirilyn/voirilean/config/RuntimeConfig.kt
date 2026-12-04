package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
enum class IsolationMode {
    SUBPROCESS,
    SYSTEMD_CGROUP,
    BUBBLEWRAP,
}

@Serializable
data class LocalToolchainSpec(
    val toolchainDir: String = "",
    val lakePath: String = "lake",
    val leanPath: String = "lean",
)

@Serializable
data class RuntimeConfig(
    @YamlComment("Worker 多版本隔离工具链缓存目录")
    val toolchainsDir: String = "./runtime/toolchains",
    @YamlComment("Worker 按 runtimeLockSha256 隔离的 Lake 包缓存根目录")
    val packagesDir: String = "./runtime/packages",
    @YamlComment("是否允许从中央按需自动下载并准备缺失的 Lean 工具链与依赖")
    val autoProvision: Boolean = true,
    @YamlComment("官方 Lean release / 镜像站前缀列表")
    val toolchainDownloadMirrors: List<String> = listOf(
        "https://releases.lean-lang.org/lean4",
        "https://github.com/leanprover/lean4/releases/download",
    ),
    @YamlComment("单次工具链下载、lake update 与 Mathlib cache 拉取超时（秒，默认 1800）")
    val packageDownloadTimeoutSeconds: Long = 1800,
    @YamlComment("离线/预装本地工具链映射，键为 leanVersion（如 leanprover/lean4:v4.16.0）")
    val offlineLocalToolchains: Map<String, LocalToolchainSpec> = emptyMap(),
    @YamlComment("是否强制要求 worker 的 runtimeLockSha256 与目标项目精确匹配")
    val requireExactRuntimeLock: Boolean = true,
    @YamlComment("触发自动下发工具链前要求的最小可用磁盘空间（字节，默认 2 GiB）")
    val minFreeDiskBytesForProvision: Long = 2L * 1024 * 1024 * 1024,
    @YamlComment("Worker 执行 Lean 构建的隔离模式: SUBPROCESS / SYSTEMD_CGROUP / BUBBLEWRAP")
    val isolationMode: IsolationMode = IsolationMode.SUBPROCESS,
    @YamlComment("是否启用 Linux bubblewrap 沙箱（仅 Linux 且 isolationMode=BUBBLEWRAP 生效）")
    val useBubblewrap: Boolean = false,
    @YamlComment("bwrap 可执行文件路径")
    val bwrapPath: String = "/usr/bin/bwrap",
)

val runtimeConfig: RuntimeConfig by config(
    "runtime.yml",
    RuntimeConfig()
)
