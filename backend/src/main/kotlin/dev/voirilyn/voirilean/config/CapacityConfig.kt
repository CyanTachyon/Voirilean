package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
data class CapacityConfig(
    @YamlComment("默认槽位数（0 表示按可用内存与 CPU 自动计算）")
    val defaultSlots: Int = 0,
    @YamlComment("本节点硬件允许的槽位上限")
    val hardwareMaxSlots: Int = 8,
    @YamlComment("可分配给作业的总内存比例")
    val memoryFraction: Double = 0.90,
    @YamlComment("为宿主机保留的最低内存（字节，默认 512 MiB）")
    val hostMemoryFloorBytes: Long = 512L * 1024 * 1024,
    @YamlComment("单作业最大 CPU 核数配额（0 表示按权重共享不限配额）")
    val maxCpuCores: Int = 0,
    @YamlComment("作业磁盘安全余量下限（字节，默认 3 GiB）")
    val minFreeDiskBytes: Long = 3L * 1024 * 1024 * 1024,
    @YamlComment("单个作业目录允许最大占用字节数（默认 20 GiB）")
    val maxJobDiskBytes: Long = 20L * 1024 * 1024 * 1024,
    @YamlComment("单作业默认最长执行秒数")
    val maxJobSeconds: Long = 7200,
    @YamlComment("诊断暖构建缓存保留条数")
    val diagnosticCacheEntries: Int = 3,
    @YamlComment("诊断暖构建缓存最大总字节数")
    val diagnosticCacheMaxBytes: Long = 4L * 1024 * 1024 * 1024,
    @YamlComment("正式验收 Verified Seed 保留条数")
    val verifiedSeedEntries: Int = 2,
    @YamlComment("正式验收 Verified Seed 最大总字节数")
    val verifiedSeedMaxBytes: Long = 4L * 1024 * 1024 * 1024,
    @YamlComment("本地内容寻址 Blob 缓存最大总字节数")
    val blobCacheMaxBytes: Long = 2L * 1024 * 1024 * 1024,
)

val capacityConfig: CapacityConfig by config(
    "capacity.yml",
    CapacityConfig()
)
