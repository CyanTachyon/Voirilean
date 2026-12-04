package dev.voirilyn.voirilean.config

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
data class FileConfig(
    @YamlComment("单次写入文件最大字节数（默认 2 MiB）")
    val maxWriteBytes: Long = 2L * 1024 * 1024,
    @YamlComment("参考文档（docs/，含 PDF 等二进制文件）单文件最大上传/下载字节数（默认 32 MiB）")
    val maxDocUploadBytes: Long = 32L * 1024 * 1024,
    @YamlComment("单次读取文件最大字节数（默认 1 MiB）")
    val maxReadBytes: Long = 1L * 1024 * 1024,
    @YamlComment("单次 read_file 默认/最大返回行数")
    val maxReadLines: Int = 2000,
    @YamlComment("单次 list_files 最大返回条目数")
    val maxListEntries: Int = 2000,
    @YamlComment("受保护路径（普通任务永远不允许修改或删除）")
    val protectedPaths: List<String> = listOf(
        "lean-toolchain",
        "lakefile.toml",
        "lakefile.lean",
        "lake-manifest.json",
        "project.toml",
        "src/Main.lean",
        "test/Test.lean",
        "test/Test/AxiomAudit.lean",
    ),
    @YamlComment("允许自由读写的实验目录前缀")
    val scratchPrefix: String = "scratch/",
)

val fileConfig: FileConfig by config(
    "files.yml",
    FileConfig()
)
