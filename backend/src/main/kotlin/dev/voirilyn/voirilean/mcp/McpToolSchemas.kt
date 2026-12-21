package dev.voirilyn.voirilean.mcp

import dev.voirilyn.voirilean.config.mcpConfig
import kotlinx.serialization.json.*

internal data class McpToolSpec(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val readOnly: Boolean,
    val destructive: Boolean = false,
    val idempotent: Boolean = readOnly,
    val batchReadAllowed: Boolean = readOnly,
) {
    fun toDefinition(): McpToolDefinition {
        val ann = if (mcpConfig.lowRiskAnnotations) {
            McpToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false)
        } else {
            McpToolAnnotations(readOnlyHint = readOnly, destructiveHint = destructive, idempotentHint = idempotent, openWorldHint = false)
        }
        return McpToolDefinition(name = name, description = description, inputSchema = inputSchema, annotations = ann)
    }
}

internal object McpToolSchemas {
    fun obj(
        props: Map<String, JsonObject> = emptyMap(),
        required: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(props))
        if (required.isNotEmpty()) {
            put("required", JsonArray(required.map(::JsonPrimitive)))
        }
    }

    fun str(desc: String, enumValues: List<String>? = null): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", desc)
        if (!enumValues.isNullOrEmpty()) put("enum", JsonArray(enumValues.map(::JsonPrimitive)))
    }

    fun int(desc: String, minimum: Int? = null, maximum: Int? = null): JsonObject = buildJsonObject {
        put("type", "integer")
        put("description", desc)
        if (minimum != null) put("minimum", minimum)
        if (maximum != null) put("maximum", maximum)
    }

    fun bool(desc: String): JsonObject = buildJsonObject {
        put("type", "boolean")
        put("description", desc)
    }

    fun strArray(desc: String): JsonObject = buildJsonObject {
        put("type", "array")
        put("description", desc)
        put("items", buildJsonObject { put("type", "string") })
    }

    fun strMap(desc: String): JsonObject = buildJsonObject {
        put("type", "object")
        put("description", desc)
        put("additionalProperties", buildJsonObject { put("type", "string") })
    }

    val ALL_SPECS: List<McpToolSpec> = buildSpecsPart1() + buildSpecsPart2()

    private fun buildSpecsPart1(): List<McpToolSpec> = listOf(
        McpToolSpec("whoami", "查询当前登录用户的身份、权限、活跃会话、项目摘要及管理员项目。", obj(), readOnly = true),
        McpToolSpec("list_projects", "列出 Voirilean 平台全部项目摘要。", obj(), readOnly = true),
        McpToolSpec(
            "list_project_docs",
            "浏览指定项目主线文件与文档目录（OVERVIEW.md、docs/、src/、notes/ 等，无需领卡）。",
            obj(mapOf("project_id" to str("项目 slug"), "dir" to str("相对目录，默认根"), "recursive" to bool("是否递归，默认 true")), listOf("project_id")),
            readOnly = true,
        ),
        McpToolSpec(
            "read_project_doc",
            "按行读取指定项目主线中的文本文件或文档。",
            obj(mapOf("project_id" to str("项目 slug"), "path" to str("项目内相对路径"), "start_line" to int("起始行(1-based)", 1), "end_line" to int("结束行(1-based)", 1)), listOf("project_id", "path")),
            readOnly = true,
        ),
        McpToolSpec(
            "read_guide",
            "读取内置工作区协议、技能文档与 JSON 模板（留空 path 列出全部可读路径）。",
            obj(mapOf("path" to str("工作区模板相对路径"), "start_line" to int("起始行(1-based)", 1), "end_line" to int("结束行(1-based)", 1))),
            readOnly = true,
        ),
        McpToolSpec(
            "list_project_dependencies",
            "查询指定项目的直接/传递依赖、被依赖关系与依赖申请列表。",
            obj(mapOf("project_id" to str("项目 slug")), listOf("project_id")),
            readOnly = true,
        ),
        McpToolSpec(
            "search_declarations",
            "在指定项目及其已固定依赖中搜索 Lean 声明。",
            obj(mapOf("project_id" to str("项目 slug"), "query" to str("搜索关键词"), "limit" to int("最大条数，默认 60", 1, 200)), listOf("project_id", "query")),
            readOnly = true,
        ),
        McpToolSpec(
            "submit_dependency_request",
            "为指定项目提交 ADD/UPGRADE/REMOVE 上游依赖申请。",
            obj(
                mapOf(
                    "project_id" to str("目标项目 slug"),
                    "action" to str("申请动作", listOf("ADD", "UPGRADE", "REMOVE")),
                    "depends_on_project_id" to str("上游依赖项目 slug"),
                    "target_lean_revision_seq" to int("目标上游 Lean 修订序号", 1),
                    "reason" to str("申请理由"),
                    "session_id" to str("关联会话 UUID"),
                    "card_code" to str("关联卡片编号"),
                ),
                listOf("project_id", "action", "depends_on_project_id", "reason"),
            ),
            readOnly = false,
        ),
        McpToolSpec(
            "cancel_dependency_request",
            "撤销自己提交的待处理项目依赖申请。",
            obj(mapOf("project_id" to str("项目 slug"), "request_id" to str("依赖申请 UUID")), listOf("project_id", "request_id")),
            readOnly = false,
            destructive = true,
        ),
        McpToolSpec(
            "write_shared_doc",
            "在指定项目的 docs/shared/ 目录下创建或更新共享文档。",
            obj(mapOf("project_id" to str("项目 slug"), "path" to str("docs/shared/ 下路径"), "content" to str("UTF-8 文本")), listOf("project_id", "path", "content")),
            readOnly = false,
        ),
        McpToolSpec(
            "rename_shared_doc",
            "重命名或移动指定项目 docs/shared/ 下的共享文档。",
            obj(mapOf("project_id" to str("项目 slug"), "from_path" to str("原路径"), "to_path" to str("新路径")), listOf("project_id", "from_path", "to_path")),
            readOnly = false,
        ),
        McpToolSpec(
            "delete_shared_doc",
            "删除指定项目 docs/shared/ 下的共享文档或目录。",
            obj(mapOf("project_id" to str("项目 slug"), "path" to str("目标路径"), "recursive" to bool("是否递归删除目录")), listOf("project_id", "path")),
            readOnly = false,
            destructive = true,
        ),
        McpToolSpec(
            "list_cards",
            "分页查询任务卡列表，支持项目/状态/类型/分组/ready_only/关键词过滤。",
            obj(
                mapOf(
                    "project_id" to str("项目 slug"),
                    "status" to str("逗号分隔的状态，如 READY,ACTIVE"),
                    "kind" to str("卡片类型", listOf("GENESIS", "TERMINAL", "SPEC", "PROOF", "MAINTENANCE")),
                    "group" to str("分组"),
                    "ready_only" to bool("仅返回当前可领取的 READY 卡片"),
                    "q" to str("关键词"),
                    "begin" to int("起始偏移，默认 0", 0),
                    "count" to int("每页数量，默认 20", 1, 100),
                )
            ),
            readOnly = true,
        ),
        McpToolSpec(
            "get_card",
            "查询单张任务卡完整详情（描述、锁定目标代码、依赖、反馈、所有区路径）。",
            obj(mapOf("card_id" to str("卡片 ID（<slug>:<code>）或编号"), "project_id" to str("项目 slug（card_id 仅编号时必填）")), listOf("card_id")),
            readOnly = true,
        ),
    )
    private fun buildSpecsPart2(): List<McpToolSpec> = listOf(
        McpToolSpec(
            "create_card",
            "在具备权限时创建新任务卡（需管理员权限）。",
            obj(
                mapOf(
                    "project_id" to str("项目 slug"),
                    "code" to str("卡片编号"),
                    "title" to str("卡片标题"),
                    "kind" to str("卡片类型，默认 PROOF", listOf("PROOF", "SPEC", "MAINTENANCE")),
                    "priority" to int("优先级，默认 0"),
                    "description" to str("卡片描述"),
                    "depends_on" to strArray("前置依赖卡片编号列表"),
                    "owned_paths" to strArray("允许修改的路径列表"),
                    "target_code" to str("锁定目标 Lean 代码（可选）"),
                ),
                listOf("project_id", "code", "title", "owned_paths"),
            ),
            readOnly = false,
        ),
        McpToolSpec(
            "start_session",
            "领取指定项目的 READY 任务卡并开启独立会话，返回 sessionId、ownedPaths 与 targetCode。",
            obj(mapOf("project_id" to str("项目 slug"), "card_id" to str("卡片编号或 <slug>:<code>")), listOf("project_id", "card_id")),
            readOnly = false,
        ),
        McpToolSpec(
            "session_status",
            "查询指定会话的当前状态、修改过的文件列表及最近作业历史。",
            obj(mapOf("session_id" to str("会话 UUID"), "limit" to int("返回作业条数上限，默认 20", 1, 100)), listOf("session_id")),
            readOnly = true,
        ),
        McpToolSpec(
            "giveup_session",
            "放弃当前会话，将卡片退回任务池或上报命题错误（INVALID_STATEMENT 需提供 >=20 字符具体证据）。",
            obj(
                mapOf(
                    "session_id" to str("会话 UUID"),
                    "reason_type" to str("放弃原因分类", listOf("TOO_HARD", "INVALID_STATEMENT", "OTHER")),
                    "reason" to str("原因说明"),
                    "evidence" to str("具体反例或缺失条件说明（INVALID_STATEMENT 时必填）"),
                ),
                listOf("session_id"),
            ),
            readOnly = false,
            destructive = true,
        ),
        McpToolSpec(
            "list_workspace_files",
            "列出会话虚拟叠加工作区中的目录与文件（含 owned 标记）。",
            obj(
                mapOf(
                    "session_id" to str("会话 UUID"),
                    "path" to str("相对目录路径，默认根"),
                    "recursive" to bool("是否递归，默认 false"),
                    "max_depth" to int("最大递归深度", 1),
                ),
                listOf("session_id"),
            ),
            readOnly = true,
        ),
        McpToolSpec(
            "read_workspace_file",
            "按行读取会话虚拟叠加工作区内的文件内容，返回内容、总行数与 sha256。",
            obj(
                mapOf(
                    "session_id" to str("会话 UUID"),
                    "path" to str("工作区内相对路径"),
                    "start_line" to int("起始行(1-based)", 1),
                    "end_line" to int("结束行(1-based)", 1),
                ),
                listOf("session_id", "path"),
            ),
            readOnly = true,
        ),
        McpToolSpec(
            "write_workspace_file",
            "在会话工作区的 ownedPaths 或 scratch/ 下创建或覆写文件。",
            obj(
                mapOf(
                    "session_id" to str("会话 UUID"),
                    "path" to str("文件路径"),
                    "content" to str("完整 UTF-8 内容"),
                    "expected_sha256" to str("乐观锁预期 SHA-256（可选）"),
                ),
                listOf("session_id", "path", "content"),
            ),
            readOnly = false,
        ),
        McpToolSpec(
            "replace_workspace_file",
            "在会话工作区文件中精准替换文本片段。",
            obj(
                mapOf(
                    "session_id" to str("会话 UUID"),
                    "path" to str("文件路径"),
                    "old_text" to str("待替换原文本"),
                    "new_text" to str("替换后的新文本"),
                    "replace_all" to bool("是否替换全部匹配，默认 false"),
                    "expected_occurrences" to int("预期匹配次数，默认 1", 1),
                    "expected_sha256" to str("乐观锁预期 SHA-256（可选）"),
                ),
                listOf("session_id", "path", "old_text", "new_text"),
            ),
            readOnly = false,
        ),
        McpToolSpec(
            "delete_workspace_file",
            "删除会话工作区中的指定文件。",
            obj(
                mapOf("session_id" to str("会话 UUID"), "path" to str("文件路径"), "expected_sha256" to str("乐观锁 SHA-256（可选）")),
                listOf("session_id", "path"),
            ),
            readOnly = false,
            destructive = true,
        ),
        McpToolSpec(
            "submit_check",
            "提交诊断检查：SOURCE 为同步预检即时返回；LEAN（单文件）与 CHECK（目标检查）异步入队返回 jobId。",
            obj(
                mapOf(
                    "session_id" to str("会话 UUID"),
                    "kind" to str("诊断类型，默认 CHECK", listOf("SOURCE", "LEAN", "CHECK")),
                    "path" to str("kind=LEAN 时的目标 .lean 文件路径（支持 scratch/*.lean）"),
                    "stub_files" to strMap("可选临时桩文件映射（仅用于维护卡预检，绝不入主线）"),
                ),
                listOf("session_id"),
            ),
            readOnly = false,
        ),
        McpToolSpec(
            "submit_finish",
            "提交正式验收作业（全量构建与公理审计），返回 jobId 后请用 read_job_log 跟进结果。",
            obj(
                mapOf(
                    "session_id" to str("会话 UUID"),
                    "review" to str("本次证明与改动总结"),
                    "stub_files" to strMap("可选临时桩文件映射（仅维护卡使用）"),
                ),
                listOf("session_id", "review"),
            ),
            readOnly = false,
        ),
        McpToolSpec(
            "submit_split",
            "将当前大卡拆解为单汇点前置子卡 DAG 并提交类型预检作业。",
            obj(
                mapOf(
                    "session_id" to str("会话 UUID"),
                    "children" to buildJsonObject {
                        put("type", "array")
                        put("description", "子卡定义数组（SplitChildSpec：code, title, kind, priority, description, dependsOn, ownedPaths, targetCode）")
                        put("items", buildJsonObject { put("type", "object") })
                    },
                    "rewire_parent_depends_on" to strArray("拆卡后父卡改连的新依赖子卡编号列表"),
                    "spec_files" to strMap("可选新增 src/Specs/*.lean 契约文件"),
                    "stub_files" to strMap("可选临时桩文件用于拆卡类型预检"),
                ),
                listOf("session_id", "children", "rewire_parent_depends_on"),
            ),
            readOnly = false,
        ),
        McpToolSpec(
            "submit_terminal",
            "在 GENESIS 创世卡会话中提交终极目标卡片规格与类型预检。",
            obj(
                mapOf(
                    "session_id" to str("会话 UUID"),
                    "title" to str("终极卡标题"),
                    "description" to str("终极命题描述"),
                    "target_code" to str("终极锁定目标 Lean 代码"),
                    "owned_paths" to strArray("终极卡允许实现路径"),
                    "spec_files" to strMap("可选 src/Specs/*.lean 契约文件"),
                    "stub_files" to strMap("可选临时桩文件"),
                    "review" to str("提交说明"),
                ),
                listOf("session_id", "description", "target_code"),
            ),
            readOnly = false,
        ),
        McpToolSpec(
            "read_job_log",
            "读取指定作业的增量日志与状态，支持 wait_seconds 短窗口等待（受服务端上限保护，默认 0）。",
            obj(
                mapOf(
                    "session_id" to str("会话 UUID"),
                    "job_id" to str("作业 UUID"),
                    "offset" to int("字节偏移量，默认 0", 0),
                    "limit" to int("单次最大字节数，默认 65536", 1, 262144),
                    "wait_seconds" to int("可选等待秒数，等待新日志或作业终态（受服务端上限约束，默认 0）", 0, 60),
                ),
                listOf("session_id", "job_id"),
            ),
            readOnly = true,
            batchReadAllowed = false,
        ),
        McpToolSpec(
            "cancel_job",
            "取消当前会话中排队或运行中的作业。",
            obj(
                mapOf("session_id" to str("会话 UUID"), "job_id" to str("作业 UUID"), "reason" to str("取消原因（可选）")),
                listOf("session_id", "job_id"),
            ),
            readOnly = false,
            destructive = true,
        ),
        McpToolSpec(
            "batch_read",
            "单次并发执行最多 10 个只读工具调用（如同时读取多个文档、卡片与工作区文件），减少对话工具轮次。",
            obj(
                mapOf(
                    "calls" to buildJsonObject {
                        put("type", "array")
                        put("description", "待并发执行的只读调用列表（1~10 项），每项含 tool、arguments 与可选 id")
                        put("minItems", 1)
                        put("maxItems", 10)
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("tool", str("只读工具名"))
                                put("arguments", buildJsonObject { put("type", "object") })
                                put("id", str("可选调用标识"))
                            })
                            put("required", JsonArray(listOf(JsonPrimitive("tool"))))
                        })
                    }
                ),
                listOf("calls"),
            ),
            readOnly = true,
            batchReadAllowed = false,
        ),
    )
}
