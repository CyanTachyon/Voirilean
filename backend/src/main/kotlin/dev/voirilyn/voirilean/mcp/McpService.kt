package dev.voirilyn.voirilean.mcp

import dev.voirilyn.voirilean.config.authConfig
import dev.voirilyn.voirilean.config.systemConfig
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
import dev.voirilyn.voirilean.utils.toUUIDOrNull
import dev.voirilyn.voirilean.workspace.WorkspaceZipBuilder
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest

@Serializable
private data class McpJobLogResult(
    val jobId: String,
    val state: String,
    val phase: String? = null,
    val offset: Long,
    val nextOffset: Long,
    val eof: Boolean,
    val content: String,
    val activeStep: JobAttemptProgressTracker.ActiveStepBrief? = null,
    val failureReason: String? = null,
)

class McpService(
    private val users: Users,
    private val cards: Cards,
    private val jobs: Jobs,
    private val workspaceManager: WorkspaceManager,
    private val projectService: ProjectService,
    private val projectDependencyService: ProjectDependencyService,
    private val projectDocsService: ProjectDocsService,
    private val cardService: CardService,
    private val sessionLifecycle: SessionLifecycleService,
    private val jobService: JobService,
    private val jobLogStore: JobLogStore,
    private val progressTracker: JobAttemptProgressTracker,
    private val cardSplitService: CardSplitService,
    private val jobDispatcher: JobDispatcher,
    private val zipBuilder: WorkspaceZipBuilder,
) {
    private val specByName: Map<String, McpToolSpec> = McpToolSchemas.ALL_SPECS.associateBy { it.name }

    companion object {
        const val MAX_WAIT_JOB_SECONDS = 25
        private const val GUIDE_URI_PREFIX = "voirilean://guide/"
        private val SECRET_TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{32,64}$")
        private val FILE_LIST_KEYS = setOf("spec_files", "stub_files", "reduction_files")

        internal fun parseFileEntries(key: String, el: JsonElement?): Map<String, String> {
            if (el == null || el is JsonNull) return emptyMap()
            val arr = el as? JsonArray ?: throw IllegalArgumentException("$key 必须为 [{path, content}] 数组")
            return buildMap(arr.size) {
                for (item in arr) {
                    val o = item as? JsonObject ?: throw IllegalArgumentException("$key 元素必须为 {path, content} 对象")
                    val p = (o["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalArgumentException("$key 元素缺少非空字符串 path")
                    val c = (o["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: throw IllegalArgumentException("$key[$p] 缺少字符串 content")
                    if (put(p, c) != null) throw IllegalArgumentException("$key 存在重复路径: $p")
                }
            }
        }

        internal fun normalizeFileLists(args: JsonObject): JsonObject =
            if (FILE_LIST_KEYS.none { it in args }) args
            else JsonObject(args.mapValues { (k, v) -> if (k in FILE_LIST_KEYS) JsonObject(parseFileEntries(k, v).mapValues { JsonPrimitive(it.value) }) else v })

        @OptIn(ExperimentalSerializationApi::class)
        val snakeMcpJson = Json(mcpJson) {
            namingStrategy = JsonNamingStrategy.SnakeCase
            decodeEnumsCaseInsensitive = true
        }

        private fun isAllowedGuidePath(relPath: String): Boolean =
            (relPath.endsWith(".md") || relPath.endsWith(".json")) && !relPath.startsWith(".")

        private fun resolveGuideFile(templateDir: File, rawPath: String): Pair<String, File> {
            val norm = FileUtils.normalizeRelativePath(rawPath.trim(), allowEmpty = false)
            if (!isAllowedGuidePath(norm)) throw IllegalArgumentException("仅允许读取内置 .md/.json 指南文件: $norm")
            val base = templateDir.canonicalFile.toPath()
            val target = File(templateDir, norm).canonicalFile
            if (!target.toPath().startsWith(base) || !target.isFile) throw IllegalArgumentException("指南文件不存在: $norm")
            return norm to target
        }

        fun listGuideFilesInDir(templateDir: File): List<String> {
            val base = templateDir.canonicalFile.toPath()
            return templateDir.walkTopDown()
                .filter { it.isFile && !it.name.startsWith(".") }
                .map { base.relativize(it.canonicalFile.toPath()).toString().replace('\\', '/') }
                .filter(::isAllowedGuidePath)
                .sorted()
                .toList()
        }

        fun readGuideFileInDir(templateDir: File, rawPath: String, startLine: Int?, endLine: Int?): JsonObject {
            val (norm, target) = resolveGuideFile(templateDir, rawPath)
            val slice = FileUtils.sliceTextLines(target.readText(Charsets.UTF_8), startLine, endLine, maxLines = 1000)
            return buildJsonObject {
                put("path", norm); put("content", slice.content)
                put("startLine", slice.startLine); put("endLine", slice.endLine)
                put("totalLines", slice.totalLines); put("truncated", slice.truncated)
            }
        }

        fun buildDocDownloadUrl(baseUrl: String, projectId: String, path: String, mcpToken: String?): String {
            val base = baseUrl.trim().trimEnd('/')
            val q = "projectId=${URLEncoder.encode(projectId, Charsets.UTF_8).replace("+", "%20")}&path=${URLEncoder.encode(path, Charsets.UTF_8).replace("+", "%20")}"
            return if (mcpToken == null) "$base/api/project/doc/raw?$q" else "$base/api/mcp/$mcpToken/raw?$q"
        }
    }

    suspend fun authenticateSecretToken(rawSecret: String): AuthUser? {
        val candidate = rawSecret.trim()
        if (!SECRET_TOKEN_REGEX.matches(candidate)) return null
        val user = users.findByMcpToken(candidate) ?: return null
        if (user.disabled || !MessageDigest.isEqual(user.mcpToken.toByteArray(Charsets.UTF_8), candidate.toByteArray(Charsets.UTF_8))) return null
        return user.toAuthUser()
    }

    suspend fun authenticateWorkHeader(call: ApplicationCall): AuthUser? {
        val raw = call.request.header("X-User-UUID")?.trim()?.takeIf { it.isNotEmpty() }
            ?: call.request.header(HttpHeaders.Authorization)?.trim()?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
            ?: return null
        val parsed = raw.toUUIDOrNull() ?: return null
        val user = users.findByWorkUuid(parsed.toString()) ?: return null
        return if (user.disabled) null else user.toAuthUser()
    }

    fun serverInstructions(): String = """
        Voirilean MCP 直连中央服务器 Lean 4 自主协作形式化验证平台；所有读写、编译诊断、拆卡预检与正式验收均在中央与远程算力节点执行，严禁假定本地存在 Lean/Lake/Git 环境。
        1. 先调 `whoami` 了解账号权限、活跃会话与项目；规划证明、拆卡或提交终极卡前先用 `read_guide`（或读 `voirilean://guide/...` 资源）查阅 `AGENTS.md` 与 `skills/literature-aligned-planning/SKILL.md`。
        2. 多个只读探查优先合并为一次 `batch_read`（1~10 并发）以减少轮次。
        3. One Session = One Card：严禁擅自接管 `whoami` 中其他 `activeSessions`，通过 `start_session` 领新卡并在后续调用显式传 `session_id`；大卡优先 `submit_split` 拆单汇点 DAG；到达终态（`PASSED` 或 `giveup_session`）立即汇报并停止。
        4. `submit_check(kind="SOURCE")` 同步返回；异步作业返回 `jobId` 后调用 `read_job_log(session_id, job_id, offset, wait_seconds=25)` 等待终态或实时步骤进度直到 `eof=true`。
        5. 方案 B 布局（`src/<ModuleRoot>/{Specs,Impl}/`、`src/Targets/<Code>.lean`）：严禁 `Specs`/`Impl`（含临时 `stub_files`）反向 `import Targets`，正式代码禁 `sorry`/`admit`/`axiom`/`native_decide`/`implemented_by`/`unsafe`/`sorryAx`；创建 `MAINTENANCE` 维护卡前必须征得用户同意。
    """.trimIndent()

    fun listTools(): List<McpToolDefinition> = McpToolSchemas.ALL_SPECS.map { it.toDefinition() }

    fun listResources(): List<McpResourceDefinition> =
        listGuideFilesInDir(zipBuilder.ensureDefaultTemplateInitialized()).map { rel ->
            McpResourceDefinition(
                uri = "$GUIDE_URI_PREFIX$rel",
                name = rel,
                description = "Voirilean 内置协议/技能/模板: $rel",
                mimeType = if (rel.endsWith(".json")) "application/json" else "text/markdown",
            )
        }

    fun readResource(uri: String): McpReadResourceResult {
        if (!uri.startsWith(GUIDE_URI_PREFIX)) throw IllegalArgumentException("不支持的资源 URI: $uri")
        val (norm, target) = resolveGuideFile(zipBuilder.ensureDefaultTemplateInitialized(), uri.removePrefix(GUIDE_URI_PREFIX))
        val mime = if (norm.endsWith(".json")) "application/json" else "text/markdown"
        return McpReadResourceResult(listOf(McpResourceContents("$GUIDE_URI_PREFIX$norm", mime, target.readText(Charsets.UTF_8))))
    }

    suspend fun callTool(user: AuthUser, name: String, args: JsonObject): McpCallToolResult {
        if (name !in specByName) return errorResult("Unknown tool: $name")
        return try {
            val payload = executeTool(user, name, args)
            McpCallToolResult(listOf(McpContentBlock(text = mcpJson.encodeToString(JsonElement.serializer(), payload))), payload, isError = false)
        } catch (e: CallFinish) {
            errorResult(e.message ?: "Request rejected")
        } catch (e: Exception) {
            errorResult(e.message ?: e::class.simpleName ?: "Internal error")
        }
    }

    private fun errorResult(msg: String) =
        McpCallToolResult(listOf(McpContentBlock(text = msg)), buildJsonObject { put("error", msg) }, isError = true)

    private inline fun <reified T> decodeSnake(args: JsonObject): T = snakeMcpJson.decodeFromJsonElement(normalizeFileLists(args))

    private suspend fun executeTool(user: AuthUser, name: String, args: JsonObject): JsonElement = when (name) {
        "whoami" -> mcpJson.encodeToJsonElement(
            sessionLifecycle.buildAgentWhoAmI(
                user,
                includeAllProjects = args.optBool("all_projects") ?: false,
                includeSessions = args.optBool("include_sessions") ?: false,
            )
        )

        "read_guide" -> {
            val dir = zipBuilder.ensureDefaultTemplateInitialized()
            val rawPath = args.optStr("path")?.trim()
            if (rawPath.isNullOrEmpty()) buildJsonObject { put("availableGuides", JsonArray(listGuideFilesInDir(dir).map(::JsonPrimitive))) }
            else readGuideFileInDir(dir, rawPath, args.optInt("start_line"), args.optInt("end_line"))
        }

        "project_read" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            when (args.reqStr("action").uppercase()) {
                "LIST_DOCS" -> mcpJson.encodeToJsonElement(projectDocsService.listFilesInProject(project.id, args.optStr("dir") ?: "", args.optBool("recursive") ?: true))
                "READ_DOC" -> readDocOrLink(user, project.id, args.reqStr("path"), args.optInt("start_line"), args.optInt("end_line"))
                "DEPS" -> mcpJson.encodeToJsonElement(projectDependencyService.listProjectDependencies(project.id))
                "SEARCH" -> mcpJson.encodeToJsonElement(projectDependencyService.searchDeclarations(project.id, args.reqStr("query"), (args.optInt("limit") ?: 60).coerceIn(1, 200)))
                else -> throw IllegalArgumentException("无效 action，应为 LIST_DOCS / READ_DOC / DEPS / SEARCH")
            }
        }

        "card_read" -> when (args.reqStr("action").uppercase()) {
            "LIST" -> {
                val statuses = args.optStr("status")?.split(',')?.mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toEnumOrNull<CardStatus>() }?.toSet()
                mcpJson.encodeToJsonElement(
                    cardService.listCardsForWork(
                        projectIdParam = args.optStr("project_id"), statuses = statuses, kind = args.optStr("kind")?.toEnumOrNull<CardKind>(),
                        group = args.optStr("group"), readyOnly = args.optBool("ready_only") ?: false, search = args.optStr("q")?.take(100),
                        begin = (args.optLong("begin") ?: 0L).coerceAtLeast(0L), count = (args.optInt("count") ?: 20).coerceIn(1, 100),
                    )
                )
            }
            "GET" -> mcpJson.encodeToJsonElement(cardService.getCardDetail(args.reqStr("card_id"), args.optStr("project_id")))
            else -> throw IllegalArgumentException("无效 action，应为 LIST / GET")
        }

        "session_read" -> when (args.reqStr("action").uppercase()) {
            "STATUS" -> mcpJson.encodeToJsonElement(sessionLifecycle.getSessionStatus(user, args.reqSessionId(), (args.optInt("limit") ?: 20).coerceIn(1, 100)))
            "LIST_FILES" -> withSessionCard(user, args) { s, c ->
                mcpJson.encodeToJsonElement(workspaceManager.listFiles(s, c, decodeSnake<ListFilesRequest>(args)))
            }
            "READ_FILE" -> withSessionCard(user, args) { s, c ->
                val req = decodeSnake<ReadFileRequest>(args)
                if (FileUtils.normalizeRelativePath(req.path).startsWith("docs/")) {
                    readDocOrLink(user, s.projectId, req.path, req.startLine, req.endLine)
                } else {
                    mcpJson.encodeToJsonElement(workspaceManager.readFile(s, c, req))
                }
            }
            else -> throw IllegalArgumentException("无效 action，应为 STATUS / LIST_FILES / READ_FILE")
        }

        "batch_read" -> handleBatchRead(user, args)
        "read_job_log" -> handleReadJobLog(user, args)
        "start_session" -> mcpJson.encodeToJsonElement(sessionLifecycle.createSession(user, ProjectId(args.reqStr("project_id")), args.reqStr("card_id").trim()))

        "edit_workspace" -> withSessionCard(user, args) { s, c ->
            when (args.reqStr("action").uppercase()) {
                "WRITE" -> mcpJson.encodeToJsonElement(workspaceManager.writeFile(s, c, decodeSnake<WriteFileRequest>(args)))
                "REPLACE" -> mcpJson.encodeToJsonElement(workspaceManager.replaceFile(s, c, decodeSnake<ReplaceFileRequest>(args)))
                "DELETE" -> mcpJson.encodeToJsonElement(workspaceManager.deleteFile(s, c, decodeSnake<DeleteFileRequest>(args)))
                else -> throw IllegalArgumentException("无效 action，应为 WRITE / REPLACE / DELETE")
            }
        }

        "submit_check" -> withActiveSession(user, args) { s ->
            val res = jobService.submitCheck(s, decodeSnake<CheckRequest>(args))
            if (res.jobId != null) jobDispatcher.wake()
            mcpJson.encodeToJsonElement(res)
        }

        "submit_finish" -> withActiveSession(user, args, wake = true) { s ->
            mcpJson.encodeToJsonElement(jobService.submitAcceptance(s, decodeSnake<FinishRequest>(args)))
        }

        "submit_split" -> withActiveSession(user, args, wake = true) { s ->
            val childrenEl = args["children"] ?: throw IllegalArgumentException("缺少 children 参数")
            val req = SplitCardRequest(
                children = mcpJson.decodeFromJsonElement<List<SplitChildSpec>>(childrenEl),
                rewireParentDependsOn = args.reqStrList("rewire_parent_depends_on"),
                specFiles = parseFileEntries("spec_files", args["spec_files"]),
                stubFiles = parseFileEntries("stub_files", args["stub_files"]),
                reductionFiles = parseFileEntries("reduction_files", args["reduction_files"]),
            )
            mcpJson.encodeToJsonElement(cardSplitService.submitSplit(s, req))
        }

        "submit_terminal" -> withActiveSession(user, args, wake = true) { s ->
            mcpJson.encodeToJsonElement(cardSplitService.submitTerminal(s, decodeSnake<SubmitTerminalRequest>(args)))
        }

        "submit_refutation" -> withActiveSession(user, args, wake = true) { s ->
            mcpJson.encodeToJsonElement(cardSplitService.submitRefutation(s, decodeSnake<RefuteCardRequest>(args)))
        }

        "cancel_job" -> {
            val sid = args.reqSessionId()
            sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
            val jobId = args.reqStr("job_id").toJobIdOrNull() ?: throw IllegalArgumentException("无效 job_id UUID")
            val res = jobService.cancelJob(user, jobId, expectedSessionId = sid, reason = args.optStr("reason"))
            jobDispatcher.wake()
            mcpJson.encodeToJsonElement(res)
        }

        "giveup_session" -> mcpJson.encodeToJsonElement(sessionLifecycle.giveUp(user, args.reqSessionId(), decodeSnake<GiveUpRequest>(args)))

        "create_card" -> mcpJson.encodeToJsonElement(cardService.createCard(user, decodeSnake<AdminCreateCardRequest>(args), isAdmin = false))

        "manage_shared_docs" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            when (args.reqStr("action").uppercase()) {
                "WRITE" -> projectDocsService.uploadTextDoc(project.id, args.reqStr("path"), args.reqStr("content", allowEmpty = true), ProjectDocsService.AGENT_SHARED_DOCS_ROOT, actor = user)
                    .let { (p, r) -> mcpJson.encodeToJsonElement(DocMutationResponse(path = p, revisionSeq = r.seq)) }
                "RENAME" -> projectDocsService.renameDocs(project.id, args.reqStr("from_path"), args.reqStr("to_path"), ProjectDocsService.AGENT_SHARED_DOCS_ROOT, actor = user)
                    .let { (f, t, r) -> mcpJson.encodeToJsonElement(DocMutationResponse(fromPath = f, toPath = t, revisionSeq = r.seq)) }
                "DELETE" -> projectDocsService.deleteDocs(project.id, args.reqStr("path"), args.optBool("recursive") ?: false, ProjectDocsService.AGENT_SHARED_DOCS_ROOT, actor = user)
                    .let { (n, r) -> mcpJson.encodeToJsonElement(DocMutationResponse(deletedCount = n, revisionSeq = r.seq)) }
                else -> throw IllegalArgumentException("无效 action，应为 WRITE / RENAME / DELETE")
            }
        }

        "manage_dependencies" -> {
            val project = projectService.resolveProjectOrFail(args.reqStr("project_id"))
            when (args.reqStr("action").uppercase()) {
                "SUBMIT" -> {
                    val changeAction = args.reqStr("change_action").toEnumOrNull<DependencyRequestAction>() ?: throw IllegalArgumentException("无效 change_action")
                    val body = SubmitDependencyRequestBody(
                        action = changeAction, dependsOnProjectId = ProjectId(args.reqStr("depends_on_project_id")),
                        targetLeanRevisionSeq = args.optLong("target_lean_revision_seq"), reason = args.reqStr("reason"),
                        sessionId = args.optStr("session_id")?.let { it.toSessionIdOrNull() ?: throw IllegalArgumentException("无效 session_id") },
                        cardCode = args.optStr("card_code"),
                    )
                    mcpJson.encodeToJsonElement(projectDependencyService.submitDependencyRequest(user, project.id, body))
                }
                "CANCEL" -> {
                    val reqId = args.reqStr("request_id").toDependencyRequestIdOrNull() ?: throw IllegalArgumentException("无效 request_id UUID")
                    mcpJson.encodeToJsonElement(projectDependencyService.cancelDependencyRequest(user, project.id, reqId))
                }
                else -> throw IllegalArgumentException("无效 action，应为 SUBMIT / CANCEL")
            }
        }

        else -> throw IllegalArgumentException("Unknown tool: $name")
    }

    private suspend fun readDocOrLink(user: AuthUser, projectId: ProjectId, rawPath: String, startLine: Int?, endLine: Int?): JsonElement {
        val (text, bin) = projectDocsService.readProjectFileOrBinary(projectId, rawPath, startLine, endLine)
        if (text != null) return mcpJson.encodeToJsonElement(text)
        val meta = bin!!
        val mcpToken = if (authConfig.publicDashboardRead) null else users.findById(user.id)?.mcpToken ?: throw IllegalStateException("用户不存在")
        val url = buildDocDownloadUrl(systemConfig.publicBaseUrl, projectId.value, meta.path, mcpToken)
        return buildJsonObject {
            put("projectId", projectId.value); put("path", meta.path); put("binary", true)
            put("size", meta.size); put("sha256", meta.sha256); put("downloadUrl", url)
        }
    }

    private suspend fun <R> withActiveSession(user: AuthUser, args: JsonObject, wake: Boolean = false, block: suspend (SessionRecord) -> R): R {
        val sid = args.reqSessionId()
        val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
        return block(sess).also {
            sessionLifecycle.touchSession(sid)
            if (wake) jobDispatcher.wake()
        }
    }

    private suspend fun <R> withSessionCard(user: AuthUser, args: JsonObject, block: suspend (SessionRecord, CardRecord) -> R): R {
        val sid = args.reqSessionId()
        val sess = sessionLifecycle.requireOwnedSession(sid, user, requireActive = true)
        sessionLifecycle.touchSession(sid)
        val card = cards.findById(sess.cardId) ?: throw IllegalArgumentException("未找到会话关联卡片: ${sess.cardId}")
        return block(sess, card)
    }

    private suspend fun handleReadJobLog(user: AuthUser, args: JsonObject): JsonElement {
        val sid = args.reqSessionId()
        sessionLifecycle.requireOwnedSession(sid, user, requireActive = false)
        val jobId = args.reqStr("job_id").toJobIdOrNull() ?: throw IllegalArgumentException("无效 job_id UUID")
        val offset = (args.optLong("offset") ?: 0L).coerceAtLeast(0L)
        val limit = (args.optInt("limit") ?: 65536).coerceIn(1, 262144)
        val deadlineMs = System.currentTimeMillis() + (args.optInt("wait_seconds") ?: 0).coerceIn(0, MAX_WAIT_JOB_SECONDS) * 1000L

        while (true) {
            val job = jobs.findSummaryById(jobId) ?: throw IllegalArgumentException("未找到作业: $jobId")
            if (job.sessionId != sid) throw SecurityException("作业不属于指定会话")
            val slice = jobLogStore.readLogSlice(job, offset, limit, progressTracker.resolvePhase(job.id.value, job.state))
            val nowMs = System.currentTimeMillis()
            if (slice.eof || job.state.isTerminal() || slice.content.toByteArray(Charsets.UTF_8).size >= limit || nowMs >= deadlineMs) {
                return mcpJson.encodeToJsonElement(
                    McpJobLogResult(
                        jobId = slice.jobId,
                        state = slice.state,
                        phase = slice.phase?.name,
                        offset = slice.offset,
                        nextOffset = slice.nextOffset,
                        eof = slice.eof,
                        content = slice.content,
                        activeStep = if (!job.state.isTerminal()) progressTracker.getActiveStepBrief(job.id.value) else null,
                        failureReason = job.failureReason?.takeIf { job.state.isTerminal() && it.isNotBlank() },
                    )
                )
            }
            delay((deadlineMs - nowMs).coerceAtMost(1000L))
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
                        val spec = specByName[toolName]
                        if (spec == null || !spec.batchReadAllowed) {
                            buildJsonObject { put("index", idx); callId?.let { put("id", it) }; put("tool", toolName); put("ok", false); put("error", "工具 '$toolName' 不支持 batch_read") }
                        } else {
                            runCatching { executeTool(user, toolName, (item?.get("arguments") as? JsonObject) ?: JsonObject(emptyMap())) }.fold(
                                onSuccess = { data -> buildJsonObject { put("index", idx); callId?.let { put("id", it) }; put("tool", toolName); put("ok", true); put("result", data) } },
                                onFailure = { e -> buildJsonObject { put("index", idx); callId?.let { put("id", it) }; put("tool", toolName); put("ok", false); put("error", e.message ?: e::class.simpleName ?: "error") } },
                            )
                        }
                    }
                }
            }.awaitAll()
        }
        val okCount = results.count { it["ok"]?.jsonPrimitive?.booleanOrNull == true }
        return buildJsonObject {
            put("results", JsonArray(results))
            put("summary", buildJsonObject { put("total", results.size); put("succeeded", okCount); put("failed", results.size - okCount) })
        }
    }

    private fun JsonObject.reqStr(key: String, allowEmpty: Boolean = false): String {
        val prim = this[key] as? JsonPrimitive
        val s = if (prim != null && prim.isString) prim.content else null
        return if (s != null && (allowEmpty || s.isNotEmpty())) s
        else throw IllegalArgumentException("缺少必填字符串参数: $key")
    }
    private fun JsonObject.optStr(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString || it.content.isNotEmpty() }?.contentOrNull
    private fun JsonObject.optInt(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.optLong(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.optBool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.reqStrList(key: String): List<String> = ((this[key] as? JsonArray) ?: throw IllegalArgumentException("缺少必填数组参数: $key"))
        .map { (it as? JsonPrimitive)?.contentOrNull ?: throw IllegalArgumentException("$key 仅允许字符串元素") }
    private fun JsonObject.reqSessionId(): SessionId = reqStr("session_id").toSessionIdOrNull() ?: throw IllegalArgumentException("无效 session_id UUID")
}
