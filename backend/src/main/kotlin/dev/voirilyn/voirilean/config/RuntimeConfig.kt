package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
enum class IsolationMode {
    AUTO,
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
    @YamlComment("Worker 按环境哈希隔离的 Lake 包缓存根目录")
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
    @YamlComment("触发自动下发工具链前要求的最小可用磁盘空间（字节，默认 2 GiB）")
    val minFreeDiskBytesForProvision: Long = 2L * 1024 * 1024 * 1024,
    @YamlComment(
        "Worker 执行 Lean 构建的隔离模式（默认 AUTO；Linux 下 fail-closed，绝不静默降级为无隔离）：",
        "  - AUTO: 默认模式；在 Linux 上自动启用 BUBBLEWRAP（若可用并自动叠加 systemd-run --user cgroup 硬限制），若无 bwrap 则自动回退至 SYSTEMD_CGROUP，若两者均不可用则直接报错（需安装 bubblewrap 或显式设为 SUBPROCESS）；在 Windows / macOS 上自动使用 SUBPROCESS",
        "  - SUBPROCESS: 跨平台普通子进程模式（无内核内存/网络/文件系统隔离，仅靠进程树超时清理）",
        "  - SYSTEMD_CGROUP: Linux 专用；通过 systemd-run --user 施加 cgroup 硬限制（MemoryMax/MemorySwapMax=0/TasksMax/CPUQuota/RuntimeMaxSec/KillMode=control-group），共享宿主机文件系统与网络；systemd-run 不可用时直接报错",
        "  - BUBBLEWRAP: Linux 强隔离模式；使用 bwrap 只读挂载根文件系统、--tmpfs 遮蔽工作目录/数据目录/宿主 HOME 与 /root、仅按需只读挂载 Lean 工具链与包缓存并读写挂载当前作业目录，同时 --unshare-net 断网、--die-with-parent 防孤儿；若宿主机支持 systemd-run --user 则自动在外层叠加 cgroup 资源硬限制；bwrap 不可用时直接报错",
    )
    val isolationMode: IsolationMode = IsolationMode.AUTO,
    @YamlComment("bwrap 可执行文件路径（仅 Linux 且 isolationMode=AUTO/BUBBLEWRAP 生效）")
    val bwrapPath: String = "/usr/bin/bwrap",
)

val runtimeConfig: RuntimeConfig get() = ConfigLoader.runtime
