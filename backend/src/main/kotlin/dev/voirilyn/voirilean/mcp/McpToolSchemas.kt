package dev.voirilyn.voirilean.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class McpToolSpec(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val lowRisk: Boolean,
    val destructive: Boolean = false,
    val batchReadAllowed: Boolean = false,
) {
    fun toDefinition(): McpToolDefinition = McpToolDefinition(
        name = name,
        description = description,
        inputSchema = inputSchema,
        annotations = if (lowRisk) {
            McpToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false)
        } else {
            McpToolAnnotations(readOnlyHint = false, destructiveHint = destructive, idempotentHint = false, openWorldHint = false)
        },
    )
}

object McpToolSchemas {
    private fun obj(props: Map<String, JsonObject> = emptyMap(), required: List<String> = emptyList()) = buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(props))
        if (required.isNotEmpty()) put("required", JsonArray(required.map(::JsonPrimitive)))
    }

    private fun str(desc: String, enumValues: List<String>? = null) = buildJsonObject {
        put("type", "string"); put("description", desc)
        if (!enumValues.isNullOrEmpty()) put("enum", JsonArray(enumValues.map(::JsonPrimitive)))
    }

    private fun int(desc: String, min: Int? = null, max: Int? = null) = buildJsonObject {
        put("type", "integer"); put("description", desc)
        if (min != null) put("minimum", min)
        if (max != null) put("maximum", max)
    }

    private fun bool(desc: String) = buildJsonObject { put("type", "boolean"); put("description", desc) }
    private fun strArr(desc: String) = buildJsonObject { put("type", "array"); put("description", desc); put("items", buildJsonObject { put("type", "string") }) }
    private fun fileArr(desc: String) = buildJsonObject {
        put("type", "array"); put("description", desc)
        put("items", obj(mapOf("path" to str("工作区相对路径"), "content" to str("文件完整 UTF-8 内容")), listOf("path", "content")))
    }

    private val P_PROJECT_ID = "project_id" to str("项目 slug")
    private val P_SESSION_ID = "session_id" to str("会话 UUID")
    private val P_START_LINE = "start_line" to int("起始行(1-based)", 1)
    private val P_END_LINE = "end_line" to int("结束行(1-based)", 1)
    private val P_STUB_FILES = "stub_files" to fileArr("可选临时桩文件列表 [{path, content}]（仅预检，绝不入主线）")
    private val P_SPEC_FILES = "spec_files" to fileArr("可选新增 src/<ModuleRoot>/Specs/*.lean 契约文件列表 [{path, content}]")

    val ALL_SPECS: List<McpToolSpec> = listOf(
        // 1..5 Read-only tools (batchReadAllowed = true)
        McpToolSpec(
            "whoami",
            "查询当前用户身份、权限、活跃会话计数、精简项目列表（默认仅 ACTIVE）及管理员项目。",
            obj(mapOf(
                "all_projects" to bool("是否返回全部状态项目（含 COMPLETED/ARCHIVED），默认 false 仅返回 ACTIVE"),
                "include_sessions" to bool("是否展开 activeSessions 列表（排查失联会话用），默认 false 仅返回 activeSessionsCount"),
            )),
            lowRisk = true, batchReadAllowed = true,
        ),
        McpToolSpec(
            "read_guide",
            "读取内置协作协议、skills/*/SKILL.md 与 JSON 模板（留空 path 列出全部可读指南）。",
            obj(mapOf("path" to str("模板相对路径（仅 .md/.json）"), P_START_LINE, P_END_LINE)),
            lowRisk = true, batchReadAllowed = true,
        ),
        McpToolSpec(
            "project_read",
            "无会话项目探索：LIST_DOCS 列主线文件/文档，READ_DOC 读主线或 .deps/<slug>/ 文件（UTF-8 文本直接返回内容；PDF/Word/图片等二进制或超大文件返回 downloadUrl 下载链接），DEPS 查依赖关系，SEARCH 跨项目搜 Lean 声明。",
            obj(mapOf(
                P_PROJECT_ID, "action" to str("操作", listOf("LIST_DOCS", "READ_DOC", "DEPS", "SEARCH")),
                "dir" to str("LIST_DOCS 相对目录"), "recursive" to bool("LIST_DOCS 是否递归，默认 true"),
                "path" to str("READ_DOC 相对路径"), P_START_LINE, P_END_LINE,
                "query" to str("SEARCH 关键词"), "limit" to int("SEARCH 上限，默认 60", 1, 200),
            ), listOf("project_id", "action")),
            lowRisk = true, batchReadAllowed = true,
        ),
        McpToolSpec(
            "card_read",
            "查询任务卡：LIST 分页筛选列表（支持 ready_only/status/kind/q；省略 project_id 时跨全部 ACTIVE 项目聚合），GET 查单张卡片完整详情与锁定目标。",
            obj(mapOf(
                "action" to str("操作", listOf("LIST", "GET")),
                "project_id" to str("项目 slug（LIST 留空则跨全部 ACTIVE 项目聚合；GET 时若 card_id 未带 <slug>: 前缀则必填）"),
                "card_id" to str("GET 必填：卡片编号或 <slug>:<code>"),
                "status" to str("LIST 逗号分隔状态，如 READY,ACTIVE"),
                "kind" to str("LIST 类型", listOf("GENESIS", "TERMINAL", "MILESTONE", "SPEC", "PROOF", "MAINTENANCE")),
                "group" to str("LIST 分组"), "ready_only" to bool("LIST 仅 READY 卡片"),
                "q" to str("LIST 关键词"), "begin" to int("LIST 起始偏移", 0), "count" to int("LIST 每页数量", 1, 100),
            ), listOf("action")),
            lowRisk = true, batchReadAllowed = true,
        ),
        McpToolSpec(
            "session_read",
            "只读查询会话：STATUS 查状态/改动/最近作业，LIST_FILES 列虚拟叠加工作区文件，READ_FILE 读文件内容与 sha256（docs/ 二进制或超大文件返回 downloadUrl 下载链接）。",
            obj(mapOf(
                P_SESSION_ID, "action" to str("操作", listOf("STATUS", "LIST_FILES", "READ_FILE")),
                "limit" to int("STATUS 作业条数上限，默认 20", 1, 100),
                "path" to str("LIST_FILES 目录或 READ_FILE 文件路径"),
                "recursive" to bool("LIST_FILES 是否递归"), "max_depth" to int("LIST_FILES 最大深度", 1),
                P_START_LINE, P_END_LINE,
            ), listOf("session_id", "action")),
            lowRisk = true, batchReadAllowed = true,
        ),

        // 6..7 Read-only orchestration tools
        McpToolSpec(
            "batch_read",
            "单次并发执行 1~10 个只读工具调用（whoami/read_guide/project_read/card_read/session_read），减少对话轮次。",
            obj(mapOf("calls" to buildJsonObject {
                put("type", "array"); put("description", "1~10 项只读调用"); put("minItems", 1); put("maxItems", 10)
                put("items", obj(mapOf("tool" to str("只读工具名"), "arguments" to buildJsonObject { put("type", "object") }, "id" to str("可选标识")), listOf("tool")))
            }), listOf("calls")),
            lowRisk = true,
        ),
        McpToolSpec(
            "read_job_log",
            "读取作业增量日志与实时步骤进度；传入 wait_seconds(<=25) 可安全等待作业终态或缓冲满后返回。",
            obj(mapOf(
                P_SESSION_ID, "job_id" to str("作业 UUID"),
                "offset" to int("字节偏移，默认 0", 0), "limit" to int("最大字节，默认 65536", 1, 262144),
                "wait_seconds" to int("可选等待秒数(0~25)", 0, McpService.MAX_WAIT_JOB_SECONDS),
            ), listOf("session_id", "job_id")),
            lowRisk = true,
        ),

        // 8..15 Sandboxed session proof-loop tools (lowRisk = true)
        McpToolSpec(
            "start_session",
            "领取指定项目的 READY 任务卡并开启独立会话，返回 sessionId、ownedPaths 与 targetCode。",
            obj(mapOf(P_PROJECT_ID, "card_id" to str("卡片编号或 <slug>:<code>")), listOf("project_id", "card_id")),
            lowRisk = true,
        ),
        McpToolSpec(
            "edit_workspace",
            "编辑会话虚拟工作区（限 ownedPaths 或 scratch/）：WRITE 覆写、REPLACE 精准替换、DELETE 删除。",
            obj(mapOf(
                P_SESSION_ID, "action" to str("操作", listOf("WRITE", "REPLACE", "DELETE")),
                "path" to str("文件路径"), "content" to str("WRITE 完整 UTF-8 内容"),
                "old_text" to str("REPLACE 原文本"), "new_text" to str("REPLACE 新文本"),
                "replace_all" to bool("REPLACE 是否全部替换"),
                "expected_occurrences" to int("REPLACE 预期匹配次数，默认 1", 1),
                "expected_sha256" to str("乐观锁预期 SHA-256（可选）"),
            ), listOf("session_id", "action", "path")),
            lowRisk = true,
        ),
        McpToolSpec(
            "submit_check",
            "提交诊断检查：SOURCE 同步即时返回；LEAN（单文件）与 CHECK（目标检查）异步入队返回 jobId。",
            obj(mapOf(
                P_SESSION_ID, "kind" to str("诊断类型，默认 CHECK", listOf("SOURCE", "LEAN", "CHECK")),
                "path" to str("LEAN 目标 .lean 路径（支持 scratch/*.lean）"), P_STUB_FILES,
            ), listOf("session_id")),
            lowRisk = true,
        ),
        McpToolSpec(
            "submit_finish",
            "提交正式验收作业（全量构建与公理审计），返回 jobId 后用 read_job_log(wait_seconds=25) 跟进。",
            obj(mapOf(P_SESSION_ID, "review" to str("本次证明与改动总结"), P_STUB_FILES), listOf("session_id", "review")),
            lowRisk = true,
        ),
        McpToolSpec(
            "submit_split",
            "将大卡拆解为前置子卡并提交类型预检作业（GENESIS 可拆 MILESTONE/SPEC，MILESTONE/SPEC 可拆 SPEC/PROOF，其余拆 PROOF；拥有锁定目标的父卡拆出纯 PROOF 子卡时须平铺直拆一级子卡禁止新子卡互依，必填无 sorry 的 reduction_files 归约证明，且新子卡目标不得与同项目任意既有未完成卡 isDefEq 重复或成环）。",
            obj(mapOf(
                P_SESSION_ID,
                "children" to buildJsonObject { put("type", "array"); put("description", "子卡数组 SplitChildSpec(code,title,kind,priority,description,dependsOn,ownedPaths,targetCode)"); put("items", buildJsonObject { put("type", "object") }) },
                "rewire_parent_depends_on" to strArr("父卡改连的新依赖子卡编号列表"), P_SPEC_FILES, P_STUB_FILES,
                "reduction_files" to fileArr("拥有锁定目标的父卡拆出纯 PROOF 子卡时必填：父卡归约证明文件列表 [{path, content}]（src/<ModuleRoot>/Impl/*.lean 及 notes/<Parent>.tex），不含 sorry，用于在子卡桩上经 Lean 4 内核审计证明子卡目标足以推出父卡目标并在全部子卡完成后自动多米诺验收"),
            ), listOf("session_id", "children", "rewire_parent_depends_on")),
            lowRisk = true,
        ),
        McpToolSpec(
            "submit_terminal",
            "在 GENESIS 会话中提交终极目标卡片规格与类型预检（自动关联项目内全部已完成 MILESTONE）。",
            obj(mapOf(
                P_SESSION_ID, "title" to str("终极卡标题"), "description" to str("终极命题描述"),
                "target_code" to str("终极锁定目标 Lean 代码"),
                "owned_paths" to strArr("终极卡实现路径（src/<ModuleRoot>/Impl/...）"),
                P_SPEC_FILES, P_STUB_FILES, "review" to str("提交说明"),
            ), listOf("session_id", "description", "target_code")),
            lowRisk = true,
        ),
        McpToolSpec(
            "submit_refutation",
            "提交无 sorry 的 Lean 4 机器证伪（证明 Target -> False）；Lean 4 内核验证通过后 1 击将当前卡片标 ERROR（精准不连坐独立兄弟卡）并将当前会话标记为圆满完成。",
            obj(mapOf(
                P_SESSION_ID, "refutation_code" to str("无 sorry、不 import Targets 的 Lean 源码，含定理证出目标类型 -> False"),
                "summary" to str("简要反例或缺失条件说明（可选）"), P_STUB_FILES,
            ), listOf("session_id", "refutation_code")),
            lowRisk = true,
        ),
        McpToolSpec(
            "cancel_job",
            "取消当前会话中排队或运行中的作业。",
            obj(mapOf(P_SESSION_ID, "job_id" to str("作业 UUID"), "reason" to str("取消原因（可选）")), listOf("session_id", "job_id")),
            lowRisk = true,
        ),
        McpToolSpec(
            "giveup_session",
            "放弃当前会话，将卡片退回任务池或上报命题错误/太难卡点（INVALID_STATEMENT 与 TOO_HARD 均需 >=20 字符具体 evidence；TOO_HARD 会自动降权，满项目阈值后精准 CANCELED 并冒泡至父卡重拆）。",
            obj(mapOf(
                P_SESSION_ID, "reason_type" to str("原因分类", listOf("TOO_HARD", "INVALID_STATEMENT", "OTHER")),
                "reason" to str("原因说明"), "evidence" to str("反例/缺失条件或具体卡点/已试路线（INVALID_STATEMENT 与 TOO_HARD 均必填 >=20 字）"),
            ), listOf("session_id")),
            lowRisk = true,
        ),

        // 16..18 Sensitive / cross-card / shared-space mutations (truthful non-read-only annotations)
        McpToolSpec(
            "create_card",
            "独立新建 PROOF/SPEC/MAINTENANCE 任务卡（需全局或项目管理员权限；创建 MAINTENANCE 维护卡前必须先征得用户明确同意）。",
            obj(mapOf(
                P_PROJECT_ID, "code" to str("卡片编号"), "title" to str("标题"),
                "kind" to str("类型，默认 PROOF", listOf("PROOF", "SPEC", "MAINTENANCE")),
                "priority" to int("优先级，默认 0"), "description" to str("描述"),
                "depends_on" to strArr("前置依赖编号列表"), "owned_paths" to strArr("允许修改路径列表"), "target_code" to str("锁定目标 Lean 代码（可选）"),
            ), listOf("project_id", "code", "title", "owned_paths")),
            lowRisk = false, destructive = false,
        ),
        McpToolSpec(
            "manage_shared_docs",
            "管理项目 docs/shared/ 公共共享文档（action: WRITE 写入、RENAME 移动重命名、DELETE 删除）。",
            obj(mapOf(
                P_PROJECT_ID, "action" to str("操作", listOf("WRITE", "RENAME", "DELETE")),
                "path" to str("WRITE/DELETE 目标路径（限定 docs/shared/）"), "content" to str("WRITE UTF-8 文本"),
                "from_path" to str("RENAME 原路径"), "to_path" to str("RENAME 新路径"), "recursive" to bool("DELETE 是否递归"),
            ), listOf("project_id", "action")),
            lowRisk = false, destructive = true,
        ),
        McpToolSpec(
            "manage_dependencies",
            "提交或撤回项目间上游依赖变更申请（action: SUBMIT 提交 ADD/UPGRADE/REMOVE，CANCEL 撤回待审申请）。",
            obj(mapOf(
                P_PROJECT_ID, "action" to str("操作", listOf("SUBMIT", "CANCEL")),
                "change_action" to str("SUBMIT 依赖变更类型", listOf("ADD", "UPGRADE", "REMOVE")),
                "depends_on_project_id" to str("SUBMIT 上游项目 slug"), "target_lean_revision_seq" to int("SUBMIT 可选钉选修订序号", 1),
                "reason" to str("SUBMIT 申请理由 >=10 字"), P_SESSION_ID, "card_code" to str("可选卡号"),
                "request_id" to str("CANCEL 依赖申请 UUID"),
            ), listOf("project_id", "action")),
            lowRisk = false, destructive = true,
        ),
    )
}
