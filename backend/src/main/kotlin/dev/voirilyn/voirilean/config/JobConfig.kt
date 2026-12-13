package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
data class JobConfig(
    @YamlComment("诊断作业最大执行超时（秒）")
    val diagnosticTimeoutSeconds: Long = 3600,
    @YamlComment("SPLIT_TYPECHECK 预检最大执行超时（秒）")
    val splitTypecheckTimeoutSeconds: Long = 600,
    @YamlComment("正式验收最大执行超时（秒）")
    val acceptanceTimeoutSeconds: Long = 7200,
    @YamlComment("验收期间因主线 Lean 代码前进触发的自动重验最大次数")
    val maxRebaseAttempts: Int = 3,
    @YamlComment("节点资源失败时自动重新入队最大次数")
    val maxDiagnosticRetries: Int = 2,
    @YamlComment("从属节点心跳超时判定（秒）")
    val workerHeartbeatTimeoutSeconds: Long = 45,
    @YamlComment("中央已验收编译产物（.olean/.trace/.c）共享缓存最大总字节数（0 表示关闭中央编译产物共享缓存）")
    val artifactCacheMaxBytes: Long = 8L * 1024 * 1024 * 1024,
    @YamlComment("允许的 Lean 标准公理列表")
    val allowedAxioms: List<String> = listOf("propext", "Classical.choice", "Quot.sound"),
    @YamlComment("源码静态词法检查禁止出现的关键字")
    val forbiddenTokens: List<String> = listOf(
        "sorry",
        "sorryAx",
        "admit",
        "axiom",
        "native_decide",
        "implemented_by",
        "unsafe",
        "extern",
        "Lean.ofReduceBool",
        "Lean.trustCompiler",
    ),
)

val jobConfig: JobConfig get() = ConfigLoader.central.jobs
