package dev.voirilyn.voirilean.mcp

import dev.voirilyn.voirilean.config.mcpConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.jobs.*
import dev.voirilyn.voirilean.route.utils.CallFinish
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.toEnumOrNull
import dev.voirilyn.voirilean.workspace.WorkspaceZipBuilder
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File

class McpToolRegistry(
    private val cards: Cards,
    private val projectAdmins: ProjectAdmins,
    private val sessions: Sessions,
    private val jobs: Jobs,
    private val workspaceManager: WorkspaceManager,
    private val projectService: ProjectService,
    private val projectDependencyService: ProjectDependencyService,
    private val projectDocsService: ProjectDocsService,
    private val cardService: CardService,
    private val sessionLifecycle: SessionLifecycleService,
    private val jobService: JobService,
    private val jobLogStore: JobLogStore,
    private val cardSplitService: CardSplitService,
    private val jobDispatcher: JobDispatcher,
    private val zipBuilder: WorkspaceZipBuilder,
) {
    private val specByName: Map<String, McpToolSpec> = McpToolSchemas.ALL_SPECS.associateBy { it.name }

    fun serverInstructions(): String = """
        Voirilean MCP 直接连接中央服务器的 Lean 4 多项目自主协作形式化验证平台。
        所有源码浏览、卡片领取、虚拟叠加工作区读写、编译诊断、拆卡预检与正式验收均在中央服务器与远程算力节点执行，严禁假定本地存在 Lean/Lake/Git 环境。
        核心协作规则：
        1. 开始任务前先调用 `whoami` 了解当前账号权限、活跃会话与项目列表；需要详细协议或 JSON 模板时调用 `read_guide`（不传 path 可列出全部内置指南与技能文档）。
        2. 单轮有 2 个及以上只读探查（如同时读多个文档、卡片详情、会话状态）时，优先合并到一次 `batch_read` 并发执行以减少轮次。
        3. 严格遵守 One Session = One Card 铁律：严禁擅自接管 `whoami` 返回的其他 `activeSessions`，每次新任务应通过 `start_session` 领取 `READY` 卡片并在后续工具中显式传入 `session_id`；大卡优先调用 `submit_split` 拆为单汇点 DAG；卡片到达终态（`PASSED` 或 `giveup_session` 完成）后立刻向用户汇报并停止。
        4. `submit_check(kind="SOURCE")` 同步即时返回；远程 `LEAN` / `CHECK` / `submit_finish` / `submit_split` / `submit_terminal` 为异步作业，返回 `jobId` 后调用 `read_job_log(session_id, job_id, offset, wait_seconds=20)` 分段跟进日志与状态直到 `eof=true`。
        5. 证明红线：正式源码与目标签名严禁包含 `sorry`、`admit`、`axiom`、`native_decide`、`implemented_by`、`unsafe`、`sorryAx`。
    """.trimIndent()

    fun listTools(): List<McpToolDefinition> = McpToolSchemas.ALL_SPECS.map { it.toDefinition() }

    suspend fun callTool(user: AuthUser, name: String, args: JsonObject): McpCallToolResult {
        if (name !in specByName) {
            return errorResult("Unknown tool: $name")
        }
        return try {
            val payload = executeTool(user, name, args)
            val text = mcpJson.encodeToString(JsonElement.serializer(), payload)
            McpCallToolResult(
                content = listOf(McpContentBlock(text = text)),
                structuredContent = payload,
                isError = false,
            )
        } catch (e: CallFinish) {
            errorResult(e.message ?: "Request rejected")
        } catch (e: IllegalArgumentException) {
            errorResult(e.message ?: "Invalid argument")
        } catch (e: SecurityException) {
            errorResult(e.message ?: "Forbidden")
        } catch (e: Exception) {
            errorResult(e.message ?: e::class.simpleName ?: "Internal error")
        }
    }

    private fun errorResult(message: String): McpCallToolResult {
        val obj = buildJsonObject { put("error", message) }
        return McpCallToolResult(
            content = listOf(McpContentBlock(text = message)),
            structuredContent = obj,
            isError = true,
        )
    }

    private suspend fun executeTool(user: AuthUser, name: String, args: JsonObject): JsonElement = when (name) {
        "whoami" -> {
            val projectList = projectService.listProjectSummaries()
            val myActive = sessions.listActiveByUser(user.id).map { s ->
                AgentActiveSessionBrief(s.id, s.projectId, s.cardId, s.cardId.cardCode(), s.state, s.expiresAt)
            }
            val adminProjects = projectAdmins.listProjectIdsByUser(user.id)
            mcpJson.encodeToJsonElement(
                AgentWhoAmIResponse(
                    username = user.username,
                    displayName = user.displayName,
                    permission = user.permission,
                    canCreateProject = user.permission.isAdmin() || user.canCreateProject,
                    activeSessions = myActive,
                    projects = projectList,
                    adminProjectIds = adminProjects,
                )
            )
        }

        "list_projects" -> mcpJson.encodeToJsonElement(ProjectListResponse(projectService.listProjectSummaries()))

        "list_project_docs" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            val entries = projectDocsService.listFilesInProject(project.id, args.optStr("dir") ?: "", args.optBool("recursive") ?: true)
            mcpJson.encodeToJsonElement(entries)
        }

        "read_project_doc" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            val res = projectDocsService.readProjectFile(project.id, args.reqStr("path"), args.optInt("start_line"), args.optInt("end_line"))
            mcpJson.encodeToJsonElement(res)
        }

        "read_guide" -> handleReadGuide(args)

        "list_project_dependencies" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            mcpJson.encodeToJsonElement(projectDependencyService.listProjectDependencies(project.id))
        }

        "search_declarations" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            val limit = (args.optInt("limit") ?: 60).coerceIn(1, 200)
            mcpJson.encodeToJsonElement(projectDependencyService.searchDeclarations(project.id, args.reqStr("query"), limit))
        }

        "submit_dependency_request" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            val action = args.reqStr("action").toEnumOrNull<DependencyRequestAction>()
                ?: throw IllegalArgumentException("无效 action，应为 ADD / UPGRADE / REMOVE")
            val body = SubmitDependencyRequestBody(
                action = action,
                dependsOnProjectId = ProjectId(args.reqStr("depends_on_project_id")),
                targetLeanRevisionSeq = args.optLong("target_lean_revision_seq"),
                reason = args.reqStr("reason"),
                sessionId = args.optStr("session_id")?.let { it.toSessionIdOrNull() ?: throw IllegalArgumentException("无效 session_id") },
                cardCode = args.optStr("card_code"),
            )
            mcpJson.encodeToJsonElement(projectDependencyService.submitDependencyRequest(user, project.id, body))
        }

        "cancel_dependency_request" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            val reqId = args.reqStr("request_id").toDependencyRequestIdOrNull()
                ?: throw IllegalArgumentException("无效 request_id UUID")
            mcpJson.encodeToJsonElement(projectDependencyService.cancelDependencyRequest(user, project.id, reqId))
        }

        "write_shared_doc" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            if (project.status == ProjectStatus.ARCHIVED) throw IllegalArgumentException("项目已归档，禁止修改共享文档")
            val (docPath, rev) = projectDocsService.uploadTextDoc(project.id, args.reqStr("path"), args.reqStr("content"), ProjectDocsService.AGENT_SHARED_DOCS_ROOT)
            mcpJson.encodeToJsonElement(DocUploadResponse(path = docPath, revisionSeq = rev.seq))
        }

        "rename_shared_doc" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            if (project.status == ProjectStatus.ARCHIVED) throw IllegalArgumentException("项目已归档，禁止修改共享文档")
            val (fromNorm, toNorm, rev) = projectDocsService.renameDocs(project.id, args.reqStr("from_path"), args.reqStr("to_path"), ProjectDocsService.AGENT_SHARED_DOCS_ROOT)
            mcpJson.encodeToJsonElement(DocRenameResponse(fromPath = fromNorm, toPath = toNorm, revisionSeq = rev.seq))
        }

        "delete_shared_doc" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            if (project.status == ProjectStatus.ARCHIVED) throw IllegalArgumentException("项目已归档，禁止修改共享文档")
            val (deletedCount, rev) = projectDocsService.deleteDocs(project.id, args.reqStr("path"), args.optBool("recursive") ?: false, ProjectDocsService.AGENT_SHARED_DOCS_ROOT)
            mcpJson.encodeToJsonElement(DocDeleteResponse(deletedCount = deletedCount, revisionSeq = rev.seq))
        }

        "list_cards" -> {
            val statuses = args.optStr("status")?.split(',')
                ?.mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toEnumOrNull<CardStatus>() }?.toSet()
            val res = cardService.listCardsForWork(
                projectIdParam = args.optStr("project_id"),
                statuses = statuses,
                kind = args.optStr("kind")?.toEnumOrNull<CardKind>(),
                group = args.optStr("group"),
                readyOnly = args.optBool("ready_only") ?: false,
                search = args.optStr("q")?.take(100),
                begin = (args.optLong("begin") ?: 0L).coerceAtLeast(0L),
                count = (args.optInt("count") ?: 20).coerceIn(1, 100),
            )
            mcpJson.encodeToJsonElement(res)
        }

        "get_card" -> mcpJson.encodeToJsonElement(cardService.getCardDetail(args.reqStr("card_id"), args.optStr("project_id")))

        else -> executeToolPart2(user, name, args)
    }
    private suspend fun executeToolPart2(user: AuthUser, name: String, args: JsonObject): JsonElement = when (name) {
        "create_card" -> {
            val req = AdminCreateCardRequest(
                projectId = ProjectId(args.reqStr("project_id")),
                code = args.reqStr("code"),
                title = args.reqStr("title"),
                kind = args.optStr("kind")?.toEnumOrNull<CardKind>() ?: CardKind.PROOF,
                priority = args.optInt("priority") ?: 0,
                description = args.optStr("description") ?: "",
                dependsOn = args.optStrList("depends_on"),
                ownedPaths = args.reqStrList("owned_paths"),
                targetCode = args.optStr("target_code"),
            )
            mcpJson.encodeToJsonElement(cardService.createCardSummaryForWork(user, req))
        }

        "start_session" -> {
            val pid = ProjectId(args.reqStr("project_id"))
            val res = sessionLifecycle.createSession(user, pid, args.reqStr("card_id").trim())
            mcpJson.encodeToJsonElement(res)
        }

        "session_status" -> {
            val sid = args.reqSessionId()
            val limit = (args.optInt("limit") ?: 20).coerceIn(1, 100)
            mcpJson.encodeToJsonElement(sessionLifecycle.getSessionStatus(user, sid, limit))
        }

        "giveup_session" -> {
            val sid = args.reqSessionId()
            val reasonType = args.optStr("reason_type")?.toEnumOrNull<GiveUpReason>() ?: GiveUpReason.OTHER
            val req = GiveUpRequest(reasonType = reasonType, reason = args.optStr("reason"), evidence = args.optStr("evidence"))
            mcpJson.encodeToJsonElement(sessionLifecycle.giveUp(user, sid, req))
        }

        "list_workspace_files" -> withSessionCard(user, args, editable = false) { sess, card ->
            val req = ListFilesRequest(args.optStr("path") ?: "", args.optBool("recursive") ?: false, args.optInt("max_depth"))
            mcpJson.encodeToJsonElement(workspaceManager.listFiles(sess, card, req))
        }

        "read_workspace_file" -> withSessionCard(user, args, editable = false) { sess, card ->
            val req = ReadFileRequest(args.reqStr("path"), args.optInt("start_line"), args.optInt("end_line"))
            mcpJson.encodeToJsonElement(workspaceManager.readFile(sess, card, req))
        }

        "write_workspace_file" -> withSessionCard(user, args, editable = true) { sess, card ->
            val req = WriteFileRequest(args.reqStr("path"), args.reqStr("content"), args.optStr("expected_sha256"))
            mcpJson.encodeToJsonElement(workspaceManager.writeFile(sess, card, req))
        }

        "replace_workspace_file" -> withSessionCard(user, args, editable = true) { sess, card ->
            val req = ReplaceFileRequest(
                path = args.reqStr("path"),
                oldText = args.reqStr("old_text"),
                newText = args.reqStr("new_text"),
                replaceAll = args.optBool("replace_all") ?: false,
                expectedOccurrences = args.optInt("expected_occurrences") ?: 1,
                expectedSha256 = args.optStr("expected_sha256"),
            )
            mcpJson.encodeToJsonElement(workspaceManager.replaceFile(sess, card, req))
        }

        "delete_workspace_file" -> withSessionCard(user, args, editable = true) { sess, card ->
            val req = DeleteFileRequest(args.reqStr("path"), args.optStr("expected_sha256"))
            mcpJson.encodeToJsonElement(workspaceManager.deleteFile(sess, card, req))
        }

        "submit_check" -> {
            val sid = args.reqSessionId()
            val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
            val req = CheckRequest(args.optStr("kind"), args.optStr("path"), args.optStrMap("stub_files"))
            val res = jobService.submitCheck(sess, req)
            sessionLifecycle.touchSession(sid)
            if (res.jobId != null) jobDispatcher.wake()
            mcpJson.encodeToJsonElement(res)
        }

        "submit_finish" -> {
            val sid = args.reqSessionId()
            val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
            val req = FinishRequest(args.reqStr("review"), args.optStrMap("stub_files"))
            val res = jobService.submitAcceptance(sess, req)
            sessionLifecycle.touchSession(sid)
            jobDispatcher.wake()
            mcpJson.encodeToJsonElement(res)
        }

        "submit_split" -> {
            val sid = args.reqSessionId()
            val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
            val childrenEl = args["children"] ?: throw IllegalArgumentException("缺少 children 参数")
            val children = mcpJson.decodeFromJsonElement<List<SplitChildSpec>>(childrenEl)
            val req = SplitCardRequest(
                children = children,
                rewireParentDependsOn = args.reqStrList("rewire_parent_depends_on"),
                specFiles = args.optStrMap("spec_files"),
                stubFiles = args.optStrMap("stub_files"),
            )
            val res = cardSplitService.submitSplit(sess, req)
            sessionLifecycle.touchSession(sid)
            jobDispatcher.wake()
            mcpJson.encodeToJsonElement(res)
        }

        "submit_terminal" -> {
            val sid = args.reqSessionId()
            val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
            val req = SubmitTerminalRequest(
                title = args.optStr("title") ?: "Ultimate Formalization Target",
                description = args.reqStr("description"),
                targetCode = args.reqStr("target_code"),
                ownedPaths = args.optStrList("owned_paths").ifEmpty { listOf("src/Impl/MainTheorem.lean") },
                specFiles = args.optStrMap("spec_files"),
                stubFiles = args.optStrMap("stub_files"),
                review = args.optStr("review") ?: "Submit terminal target specification",
            )
            val res = cardSplitService.submitTerminal(sess, req)
            sessionLifecycle.touchSession(sid)
            jobDispatcher.wake()
            mcpJson.encodeToJsonElement(res)
        }

        "read_job_log" -> handleReadJobLog(user, args)

        "cancel_job" -> {
            val sid = args.reqSessionId()
            sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
            val jobId = args.reqStr("job_id").toJobIdOrNull() ?: throw IllegalArgumentException("无效 job_id UUID")
            val res = jobService.cancelJob(user, jobId, expectedSessionId = sid, reason = args.optStr("reason"))
            jobDispatcher.wake()
            mcpJson.encodeToJsonElement(res)
        }

        "batch_read" -> handleBatchRead(user, args)

        else -> throw IllegalArgumentException("Unknown tool: $name")
    }
    private suspend fun <R> withSessionCard(
        user: AuthUser,
        args: JsonObject,
        editable: Boolean,
        block: suspend (SessionRecord, CardRecord) -> R,
    ): R {
        val sid = args.reqSessionId()
        val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
        if (editable && !sess.state.isEditable()) {
            throw IllegalArgumentException("当前会话状态（${sess.state}）禁止修改文件")
        }
        sessionLifecycle.touchSession(sid)
        val card = cards.findById(sess.cardId) ?: throw IllegalArgumentException("未找到会话关联卡片: ${sess.cardId}")
        return block(sess, card)
    }

    private fun handleReadGuide(args: JsonObject): JsonElement {
        val templateDir = zipBuilder.ensureDefaultTemplateInitialized()
        val base = templateDir.canonicalFile.toPath()
        val rawPath = args.optStr("path")?.trim()
        if (rawPath.isNullOrEmpty()) {
            val files = templateDir.walkTopDown()
                .filter { it.isFile && !it.name.startsWith(".") }
                .map { base.relativize(it.canonicalFile.toPath()).toString().replace('\\', '/') }
                .filter { it.endsWith(".md") || it.endsWith(".json") }
                .sorted()
                .toList()
            return buildJsonObject { put("availableGuides", JsonArray(files.map(::JsonPrimitive))) }
        }
        val norm = FileUtils.normalizeRelativePath(rawPath, allowEmpty = false)
        val target = File(templateDir, norm).canonicalFile
        if (!target.toPath().startsWith(base) || !target.isFile) {
            throw IllegalArgumentException("指南文件不存在: $norm")
        }
        val slice = FileUtils.sliceTextLines(target.readText(Charsets.UTF_8), args.optInt("start_line"), args.optInt("end_line"), maxLines = 1000)
        return buildJsonObject {
            put("path", norm)
            put("content", slice.content)
            put("startLine", slice.startLine)
            put("endLine", slice.endLine)
            put("totalLines", slice.totalLines)
            put("truncated", slice.truncated)
        }
    }

    private suspend fun handleReadJobLog(user: AuthUser, args: JsonObject): JsonElement {
        val sid = args.reqSessionId()
        sessionLifecycle.requireOwnedSession(sid, user, requireActive = false)
        val jobId = args.reqStr("job_id").toJobIdOrNull() ?: throw IllegalArgumentException("无效 job_id UUID")
        val offset = (args.optLong("offset") ?: 0L).coerceAtLeast(0L)
        val limit = (args.optInt("limit") ?: 65536).coerceIn(1, 262144)
        val maxWait = mcpConfig.waitJobMaxSeconds.coerceIn(0, 45)
        val waitSec = (args.optInt("wait_seconds") ?: 0).coerceIn(0, maxWait)
        val deadlineMs = System.currentTimeMillis() + waitSec * 1000L

        while (true) {
            val job = jobs.findSummaryById(jobId) ?: throw IllegalArgumentException("未找到作业: $jobId")
            if (job.sessionId != sid) throw SecurityException("作业不属于指定会话")
            val slice = jobLogStore.readLogSlice(job, offset, limit)
            if (slice.content.isNotEmpty() || slice.nextOffset > offset || slice.eof || job.state.isTerminal() || System.currentTimeMillis() >= deadlineMs) {
                return mcpJson.encodeToJsonElement(slice)
            }
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0L) return mcpJson.encodeToJsonElement(slice)
            delay(remaining.coerceAtMost(1000L))
        }
    }

    private suspend fun handleBatchRead(user: AuthUser, args: JsonObject): JsonElement {
        val callsArr = (args["calls"] as? JsonArray) ?: throw IllegalArgumentException("缺少 calls 数组参数")
        if (callsArr.isEmpty() || callsArr.size > 10) throw IllegalArgumentException("calls 长度必须在 1..10 之间")
        val sem = Semaphore(4)
        val results = coroutineScope {
            callsArr.mapIndexed { idx, elem ->
                async {
                    sem.withPermit {
                        val item = elem as? JsonObject
                        val toolName = item?.optStr("tool") ?: ""
                        val callId = item?.optStr("id")
                        val callArgs = (item?.get("arguments") as? JsonObject) ?: JsonObject(emptyMap())
                        val spec = specByName[toolName]
                        if (spec == null || !spec.batchReadAllowed) {
                            buildJsonObject {
                                put("index", idx); if (callId != null) put("id", callId)
                                put("tool", toolName); put("ok", false); put("error", "工具 '$toolName' 不支持在 batch_read 中执行")
                            }
                        } else {
                            try {
                                val data = executeTool(user, toolName, callArgs)
                                buildJsonObject {
                                    put("index", idx); if (callId != null) put("id", callId)
                                    put("tool", toolName); put("ok", true); put("result", data)
                                }
                            } catch (e: Throwable) {
                                buildJsonObject {
                                    put("index", idx); if (callId != null) put("id", callId)
                                    put("tool", toolName); put("ok", false); put("error", e.message ?: e::class.simpleName ?: "error")
                                }
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        val succeeded = results.count { it["ok"]?.jsonPrimitive?.booleanOrNull == true }
        return buildJsonObject {
            put("results", JsonArray(results))
            put("summary", buildJsonObject { put("total", results.size); put("succeeded", succeeded); put("failed", results.size - succeeded) })
        }
    }

    private fun JsonObject.reqStr(key: String): String =
        optStr(key)?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("缺少必填字符串参数: $key")

    private fun JsonObject.optStr(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString || it.content.isNotEmpty() }?.contentOrNull

    private fun JsonObject.optInt(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.optLong(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.optBool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.optStrList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()

    private fun JsonObject.reqStrList(key: String): List<String> =
        ((this[key] as? JsonArray) ?: throw IllegalArgumentException("缺少必填数组参数: $key"))
            .map { (it as? JsonPrimitive)?.contentOrNull ?: throw IllegalArgumentException("$key 仅允许字符串元素") }

    private fun JsonObject.optStrMap(key: String): Map<String, String> =
        ((this[key] as? JsonObject) ?: return emptyMap()).mapValues { (_, v) ->
            (v as? JsonPrimitive)?.contentOrNull ?: throw IllegalArgumentException("$key 的值必须为字符串")
        }

    private fun JsonObject.reqSessionId(): SessionId =
        reqStr("session_id").toSessionIdOrNull() ?: throw IllegalArgumentException("无效 session_id UUID")
}
