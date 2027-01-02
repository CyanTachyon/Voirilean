# Voirilean 详细架构与接口设计方案（PLAN）

> 本文档是 **Voirilean** 平台的最新完整架构与接口设计规范，始终与实际代码、数据库 Schema、前端面板和 `test/` 隔离测试保持完全一致。
>
> **定位说明**：Voirilean 是一套独立、全新的 Lean 4 多项目自主协作形式化验证平台，吸收 `deformation-quantization` 在 **固定 Lean 工具链校验、只读依赖共享、暖构建种子缓存、显式全项目公理审计、Linux cgroup 资源隔离** 上的工程实践，并演进出 **PostgreSQL 事务权威 + 数据库虚拟叠加工作区（中央零进程内锁、零磁盘工作区副本）、单文件 `central.yaml`/`worker.yaml` 配置、零向后兼容的严格每项目单一命名空间模块布局（`src/<ModuleRoot>/{Specs,Impl}/` + `src/<ModuleRoot>.lean` + 私有不导出 `src/Targets/`）、可钉选修订版本（支持 `ACTIVE` 与 `COMPLETED` 上游）且支持 Agent 申请/管理员审批的跨项目传递依赖体系、仅含 Lean 编译文件的轻量化作业清单、中央协同多版本工具链自动供给、统一 `jobs` 作业管线与共享 `WorkerEngine`、`Targets/` 锁定签名与语义化 `Impl/` 解耦、独立 `notes/<CardCode>.tex` 数学笔记，以及 `GENESIS → TERMINAL → 单汇 DAG split → 连续命题错误回滚` 自治闭环**。

---

## 目录

1. [总体架构与仓库布局](#1-总体架构与仓库布局)
2. [参考项目共性复用与代码规范](#2-参考项目共性复用与代码规范)
3. [配置、磁盘布局与双模式启动](#3-配置磁盘布局与双模式启动)
4. [Kotlin 后端项目结构（全文件清单）](#4-kotlin-后端项目结构全文件清单)
5. [PostgreSQL 数据库设计](#5-postgresql-数据库设计)
6. [HTTP 与 WebSocket 接口完整规范](#6-http-与-websocket-接口完整规范)
7. [核心子系统设计细则](#7-核心子系统设计细则)
8. [面板前端复用与适配方案](#8-面板前端复用与适配方案)
9. [本地隔离测试体系与端到端验证方案](#9-本地隔离测试体系与端到端验证方案)

---

## 1. 总体架构与仓库布局

### 1.1 系统组成

Voirilean 在运行时由四个核心逻辑组件协作完成（后端单一 FatJar `voirilean.jar` 通过必填首位置参数 `center` / `worker` 切换中央与从属两种启动模式）：

1. **中央服务器（Central Mode，Kotlin + Ktor）**
   - 唯一状态与源码权威：连接 PostgreSQL，以 PostgreSQL ACID 事务（`SqlDatabase.tx` + `projects` 行级 `FOR UPDATE` + `sessions` 行级 `FOR UPDATE` + `pg_advisory_xact_lock`）彻底取代进程内互斥锁与三方磁盘合并，统一管理用户角色与项目创建权限（`permission`、`canCreateProject`、`project_admins`）、多项目定义（含全局唯一不可变 Lean 根模块名 `moduleRoot`）、项目修订快照（`project_revision_snapshots`）、项目间依赖关系（`project_dependencies`）与 Agent 依赖申请审批队列（`project_dependency_requests`）、任务卡、会话、虚拟叠加文件（`session_files`）、统一作业队列（`jobs`）、拆卡谱系/反馈、从属节点配置与每项目单行当前主线清单（`project_manifests.manifest_json`）。
   - 在 `dataDir/source-store/objects/` 下维护全局去重内容寻址对象库，在 `dataDir/jobs/` 下仅存放流式构建日志（**中央磁盘不落地 `mainline/`、`workspaces/`、`CURRENT.json`、`runtime.lock` 或 `revisions/*.json`**）；每个项目采用**严格 2 库隔离命名空间布局（方案 B，无任何旧 4 库兼容）**：`OVERVIEW.md` + `docs/` + `notes/<CardCode>.tex` + `src/<ModuleRoot>.lean`（自动生成聚合伞模块） + `src/<ModuleRoot>/{Specs,Impl}/` + `src/Targets/<CardCode>.lean`（私有验收靶区，绝不导出且严格禁止被 `Specs`/`Impl` 反向导入） + `test/Test/AxiomAudit.lean`。
   - 暴露四类网络入口：
     - `/work/**`：供 Agent 调用的 HTTP 工作接口（`X-User-UUID` 鉴权，含无会话项目级探索、跨依赖 `.deps/<depSlug>/` 只读浏览与声明搜索、依赖申请提交/撤回、自主建卡、单汇 DAG `split`、`submit_terminal`、同步进程内 `SOURCE` 预检与结构化 `giveup`）。
     - `/api/mcp` 与 `/api/mcp/{token}`：内置零 OAuth、零外部 SDK 依赖的无状态 Streamable HTTP（JSON-RPC 2.0）MCP 服务器，分别支持 Coding Agent 请求头鉴权（`X-User-UUID` / `Authorization: Bearer <workUuid>`）与 Gemini Web / Mobile App 256 位个人私密路径直连，直接复用现有内部 Service、工作区指南模板（`read_guide` + `voirilean://guide/*` 资源）与 `JobAttemptProgressTracker` 实时步骤进度。
     - `/api/**` 与 `/`：供面板前端使用的统一 `camelCase` REST / 类型化 SSE 接口（JWT 鉴权）以及静态 SPA 托管。
     - `/ws/worker`：供从属计算节点接入的双向 WebSocket 信道（独立节点令牌 `X-Worker-Token` 鉴权，与用户 `workUuid` 与可变节点名完全解耦，支持多版本 `readyEnvs` 增量差量同步与 `central.prepare_runtime` 自动供给指令）。
2. **从属服务器（Worker Mode，Kotlin + Ktor Client）**
   - 无数据库依赖，仅凭单文件 `worker.yaml` 中的中央服务器地址与节点独立令牌 `worker.token`，通过 WebSocket 主动连接中央服务器，并与中央内置执行器共用同一套 **`WorkerEngine`** 槽位/取消/供给/执行引擎。
   - 通过 `ToolchainManager` 与 `ProjectDependencyCache` 在本地隔离 `toolchainsDir`、`packagesDir` 与 `dataDir/project-deps/` 中维护按 `leanToolchain` / `runtimeEnvHash` 隔离的多版本 Lean/Lake 工具链、只读 `.lake/packages`、按上游钉选修订内容寻址的本地项目依赖构建缓存（支持拉取中央钉选已验收便携产物与 `bwrap` `--ro-bind` 只读挂载）、内容寻址 Blob 缓存与引用计数防竞态的暖构建种子缓存（`BuildSeedCache`），不触碰宿主机 `~/.elan`。
   - 按槽位与项目环境命中（`runtimeEnvHash in readyEnvs`）并发执行中央派发的统一作业（`LEAN` / `CHECK` / `SPLIT_TYPECHECK` / `TERMINAL_TYPECHECK` / `ACCEPTANCE`；派发清单经 `SourceStore.filterLeanBuildFiles` 过滤，绝不向 Worker 传输 `docs/` PDF 或 `notes/`），通过 Linux `systemd-run --user` + cgroup v2 / `bwrap` 实施内存/进程/超时与文件系统硬隔离，以 `(jobId, attempt)` 代际校验防陈旧回执，并持续上报主机 CPU/内存/磁盘指标与增量日志。
3. **数据库（PostgreSQL）**
   - 使用 Exposed + HikariCP 管理 **18 张表**：`users`、`email_verification_codes`、`projects`、`project_admins`、`project_revision_snapshots`、`project_dependencies`、`project_dependency_requests`、`cards`、`card_splits`、`card_feedbacks`、`worker_nodes`、`sessions`、`session_files`、`jobs`、`project_manifests`、`user_llm_profiles`、`agent_runs`、`agent_usage_hourly`（统一作业队列 `jobs`、邮箱验证码防刷表 `email_verification_codes`、每项目 1 行的主线清单 `project_manifests`、不可变修订快照 `project_revision_snapshots`、钉选项目间依赖 `project_dependencies`、Agent 依赖变更申请 `project_dependency_requests`、虚拟叠加表 `session_files`，以及内置托管 Agent 加密 LLM 配置 `user_llm_profiles`、运行记录 `agent_runs` 与小时级用量聚合表 `agent_usage_hourly`）。
4. **面板前端（React + Bun）、内置托管 Agent Sidecar（`agent-sidecar/`）与云电脑沙箱（`agent-sandbox/`）**
   - 适配并扩展 React 面板前端（移除原 Bun 服务端，统一接入 Kotlin 中央 `/api/**`），支持多项目切换、`OVERVIEW.md`「全项目计划」预览、SPA 无刷新跨页跳转、类型化 SSE 实时更新、登录/注册、个人工作区 ZIP 下载、内置托管 Agent 配置/一键派单/连续托管/实时轨迹与插话引导、`GENESIS`/`TERMINAL` 审批与回滚历史展示、多环境算力节点监控与工具链/沙箱治理控制。
   - 中央节点按需托管本地回环 Bun Sidecar（`agent-sidecar/` 由 Gradle 在构建期通过 `bun build --target=bun --minify` 打包进 `voirilean.jar` 内 `/agent-sidecar/server.js`，启动时按 SHA-256 自动释放并自动探测或按 `bunDownloadUrls` 便携下载 Bun，无需额外拷贝目录或预装 Bun；基于 `@earendil-works/pi-agent-core` + `@earendil-works/pi-ai` + `@earendil-works/pi-schema` + `@earendil-works/pi-mcp`），LLM API Key 与 OAuth 凭证严格留在中央侧加密存储与本地 Sidecar 内、永不进入算力节点或沙箱；Worker 侧云电脑沙箱完全通过网页「算力网 → 节点配置」弹窗配置并持久化于数据库 `worker_nodes.{allow_agent_sandbox,agent_sandbox_slots,agent_sandbox_memory_mb,agent_sandbox_cpu_cores,agent_sandbox_pids_limit}`（不再存在于 YAML 配置文件），启用后 Worker 通过 `AgentSandboxManager` 自动释放 `voirilean.jar` 内嵌的 `/agent-sandbox/Dockerfile` 并在后台 `docker build` 构建只读云电脑镜像（`--read-only`、`--cap-drop=ALL`、`--security-opt=no-new-privileges`），直接复用标准 `/work/workspace.zip` 与 `voirilean.py`（仅将 `.voirilean/credentials.json` 的 `userUuid` 替换为单次运行、单项目作用域、结束即吊销的临时 `agt_...` 令牌）并配 6 层防 Docker 泄露治理。
   - 用户也可从面板下载预配置好个人 `workUuid` 与服务器地址的工作区 ZIP 包，解压后本地无需维护 Git 副本，外部 Agent 直接通过随包脚本调用中央 `/work/**` 接口完成探索、证明、拆卡与验收全流程。

### 1.2 系统拓扑

```mermaid
flowchart LR
    subgraph Client["协作者本地 / Agent 环境"]
        Browser["浏览器（React 面板）"]
        Agent["AI Agent + 个人工作区 ZIP\n(AGENTS.md + voirilean.py + credentials.json)"]
    end

    subgraph Central["中央服务器 (voirilean.jar center · central.yaml)"]
        KtorHTTP["Ktor Netty\n/api/** · /work/** · /"]
        KtorWS["Ktor WebSocket Hub\n/ws/worker"]
        SourceStore["Content-Addressed SourceStore\n(仅 dataDir/source-store/objects/ + DB project_manifests.manifest_json)"]
        AutoEngine["Autonomy Engine\n(JobService · CardSplitService [含树形回滚])"]
        Dispatcher["JobDispatcher & CentralLocalExecutor\n(按 project.runtimeEnvHash 匹配 readyEnvs · 运行环境自动供给 · HTTP Blob 授权 · 共享 WorkerEngine)"]
    end

    PG[("PostgreSQL (14 Tables · ACID TX)\nusers · projects · project_admins · project_revision_snapshots · project_dependencies · project_dependency_requests\ncards · card_splits · card_feedbacks · sessions · session_files · jobs · project_manifests · worker_nodes")]

    subgraph Workers["从属执行节点群 (voirilean.jar worker · worker.yaml)"]
        W1["Worker A (诊断 / 拆卡预检)\n共享 WorkerEngine · toolchains/ + packages/ · cgroup v2"]
        W2["Worker B (正式验收节点)\nVerified Seed (RefCount) · 全量构建 + 公理审计 · (jobId, attempt)"]
    end

    Browser -->|"HTTPS / JWT + Typed SSE"| KtorHTTP
    Agent -->|"HTTPS / X-User-UUID"| KtorHTTP
    KtorHTTP --> PG
    KtorHTTP --> SourceStore
    KtorHTTP --> AutoEngine
    AutoEngine --> Dispatcher
    Dispatcher --> PG
    Dispatcher <--> KtorWS
    W1 <-->|"WSS 控制帧 + HTTPS 授权 Blob Pull\nLean-only 清单·prepare_runtime·日志"| KtorWS
    W2 <-->|"WSS 控制帧 + HTTPS 授权 Blob Pull\n候选树·全量验收·审计回执"| KtorWS
```

### 1.3 顶层 Git 仓库结构

在 `/Users/cyan/me/Projects/Voirilean` 下建立全新 Git 仓库，按企划要求设立 3 个顶层功能目录（`test/` 仅跟踪 E2E 编排与脚本，所有运行态产物写入 `.gitignore` 忽略）：

```text
Voirilean/
├── .github/workflows/build.yml # GitHub Actions CI：推送 main / 手动触发时并行编译并执行后端/前端单元测试，上传双工件
├── .gitignore                 # 忽略 test/* 运行态目录（仅放行 docker-compose.yml 与 scripts/）、build/、.gradle/、dist/、node_modules/、*.jar 等
├── AGENT.md                   # 开发与测试核心规范（代码与 PLAN.md 强制同步、三层测试架构与 test/ 运行态隔离原则）
├── AGENTS.md                  # AGENT.md 摘要入口
├── README.md                  # 项目总览与快速部署说明
├── PLAN.md                    # 本文档
├── 企划.md                     # 原始需求企划
├── backend/                   # Kotlin + Ktor Gradle 后端（中央 + 从属一体化构建，src/test/ 含标准 Gradle 单元测试）
├── frontend/                  # 复用并适配的 React + Bun 面板前端（test/ 含前端单元测试）
├── agent-sidecar/             # 中央侧本地回环 Bun 内置 Agent 引擎（@earendil-works/pi-agent-core + pi-ai，含独立 typecheck 与 bun test）
├── agent-sandbox/             # Worker 侧离线云电脑沙箱镜像构建定义（Dockerfile，含 bash/curl/jq/ripgrep/git/poppler-utils/python3/pymupdf/pillow/sympy）
└── test/                      # 隔离 E2E 测试目录（docker-compose.yml 与 scripts/ 纳入 Git，pgdata/toolchain/logs 等运行态产物由 Git 忽略）
```

`.gitignore` 核心条目：

```gitignore
test/*
!test/docker-compose.yml
!test/scripts/
test/scripts/__pycache__/
*.pyc
backend/.gradle/
backend/.kotlin/
backend/build/
frontend/node_modules/
frontend/dist/
agent-sidecar/node_modules/
*.jar
!backend/gradle/wrapper/gradle-wrapper.jar
.DS_Store
.idea/
.plan/
.visual_revs/
*.log
*.tmp
```

GitHub Actions 自动构建与测试工作流（`.github/workflows/build.yml`）：在推送至 `main` 分支（及手动 `workflow_dispatch`）时自动并行执行两个作业——`build-backend`（Temurin JDK 17 + Bun `1.3.10` + `gradle/actions/setup-gradle@v4`，先对 `agent-sidecar` 运行 `bun install --frozen-lockfile && bun run typecheck && bun test`，再运行 `./gradlew buildFatJar test` 自动将 `agent-sidecar/server.js` 与 `agent-sandbox/Dockerfile` 打包进单一 `voirilean.jar` 并通过全部 `UnitChecksTest` 单元测试后上传 `voirilean-backend` 工件）与 `build-frontend`（Bun `1.3.10` + 缓存 `~/.bun/install/cache`，依次运行 `bun install --frozen-lockfile`、`bun run typecheck`、`bun run build` 与 `bun run test`，通过全部前端渲染与构建产物门禁测试后上传 `voirilean-frontend` 工件含 `frontend/dist/` 全部构建产物）。

---

## 2. 参考项目共性复用与代码规范

为保持与 `/Users/cyan/me/Projects/SSubitOBackend` 和 `/Users/cyan/me/Projects/SubQuiz` 完全一致的工程组织与编码手感，后端严格复用以下共性架构，并落实企划中的两项明确变更：

| 维度 | 参考项目共性规范（优先沿用较新的 `SubQuiz` 体系） | Voirilean 中的具体落地 |
| --- | --- | --- |
| **包名与坐标** | `cn.org.subit` / `moe.tachyon.quiz` | **统一改为 `dev.voirilyn.voirilean`**（企划要求） |
| **API 文档** | `ktor-swagger-ui` + `schema-kenerator` + `plugin/ApiDocs.kt` | **完全移除 Swagger/OpenAPI 相关依赖、插件、配置与路由 DSL**，使用原生 Ktor `Routing`（企划要求） |
| **技术栈版本** | Kotlin `2.3.10`、Ktor `3.4.0`、JDK `17`、Exposed `0.61.0`、HikariCP `5.1.0`、PostgreSQL `42.7.8`、Koin `3.5.6`、`kaml 0.80.0`、`bcrypt 0.10.2`、Logback `1.5.13`、JLine `3.30.3`、Jansi `2.4.1`、`BluestarAPI-kotlin 4.3.7` | 完全沿用；移除邮件/腾讯 COS/PDFBox/Selenium/POI/MCP 等无关依赖，新增 `ktor-client-websockets` 与 `ktor-server-compression-jvm` |
| **配置系统** | `Loader.mergeConfigs` 合并 `application.yaml` 与外部 `config.yaml`；`ConfigLoader` 托管 `configs/*.yml` | **单文件直读启动 + 结构版本自动升级**：中央模式直接由 `ConfigLoader.initCentral` 解析 `central.yaml` 并以 Ktor `embeddedServer(Netty, serverConfig { ... })` 启动（彻底移除 `application.yaml`、`EngineMain`、`/tmp/voirilean-resConfig*.yaml` 临时文件与三重 YAML 序列化）；从属模式仅读写 `worker.yaml`（`ConfigLoader.initWorker`），保留控制台 `config reload` 热重载；两者顶层均内置 `configVersion`（代码常量 `ConfigLoader.CURRENT_CONFIG_VERSION = 5`），读取时若文件中版本号低于当前代码常量，则在保留用户全部配置值的前提下仅更新 `configVersion` 并重新原子序列化写回磁盘，从而自动同步新增/删除的配置项 |
| **数据库访问** | `SqlDao<T : Table>` 基类 + `newSuspendedTransaction(Dispatchers.IO, database)` + `SqlDatabase` 自动 Koin 注册与 `SchemaUtils.createMissingTablesAndColumns` + `WrapColumnType` + `Query.asSlice(begin, count)` | 升级为 `TRANSACTION_READ_COMMITTED` 与可组合多 DAO 事务 `SqlDatabase.tx { ... }`（通过协程上下文 `ActiveTxElement` 自动复用外层活跃事务）；所有主键/外键封装为 `@JvmInline value class`（`UserId`、`CardId`、`SessionId`、`JobId` 等） |
| **统一响应格式** | `HttpStatus(code, message, subStatus)` + `Response<T>(code, subStatus, message, data)` + `finishCall(...)` 抛 `CallFinish` 由 `StatusPages` 捕获写出 | 所有 JSON HTTP 接口（`/api/**`、`/work/**`）统一使用 `camelCase` 字段与 `Response<T>`；分页接口统一使用 `Slice<T>(totalSize, begin, count, list)` |
| **认证与密码** | `JwtAuth`（HMAC512 + BCrypt 2B cost=12 + `lastPasswordChange` 失效校验）+ `plugin/Authentication.kt` | 保留 JWT Bearer（面板 `/api/**`），新增 `auth-agent`（`X-User-UUID` 请求头，用于 `/work/**`） |
| **日志与终端** | `VoirileanLogger` + `LogbackAppender` + `ToConsoleHandler` + `ToFileHandler`（`logs/latest.log` 自动轮转压缩 `.zip` 与过期清理）+ JLine `Console` 交互命令树 | 完全沿用；保留 `about/clear/color/config/help/logger/stop`，补充 `user/worker/card` 管理命令 |
| **并发与停机** | `Locks<K>` + `ReentrantLock`（协程可重入锁）+ `Power.shutdown` 优雅停机钩子 | **彻底移除 `Locks.kt` 进程内并发锁与 `MergeEngine`**：所有写临界区改由 PostgreSQL 事务（`SELECT ... FOR UPDATE` + `pg_advisory_xact_lock` + 部分唯一索引）串行化；保留文件实例锁（`.central.lock`/`.worker.lock`）与 `Power.shutdown` 优雅停机 |
| **路由根路径** | `SubQuiz` 默认 `ktor.deployment.rootPath: '/api'` | **Voirilean 默认 `ktor.deployment.rootPath: ''`**，使 `/work/**` 精准对齐企划路径、`/ws/worker` 供节点接入、`/api/**` 供面板使用、`/` 托管静态前端 SPA |

---

## 3. 配置、磁盘布局与双模式启动

### 3.1 命令行参数

单 JAR 支持两种启动模式，必须在首位置参数显式传入 `center` 或 `worker`（未传或传错则打印用法并退出 `exit 1`），其余参数同时兼容 `-key=value`、`-key value` 与 POSIX `--key value`：

```sh
# 中央服务器模式
java -jar voirilean.jar center -workDir=./central -dataDir=./central/data -debug=false

# 从属服务器模式（必须经由启动脚本运行，注入 VOIRILEAN_WORKER_LAUNCHER=1 并托管 exit 75 自动更新循环）
./start.sh                 # Linux / macOS
start.cmd  # 或 .\start.ps1 # Windows

# 仅执行建表/迁移检查后退出（中央模式）
java -jar voirilean.jar center -workDir=./central -migrate=true

# 首次引导创建管理员账号（密码从环境变量 VOIRILEAN_ADMIN_PASSWORD 读取）
VOIRILEAN_ADMIN_PASSWORD='StrongPassword!' \
  java -jar voirilean.jar center -workDir=./central -bootstrapAdmin=admin

# 内部预检自测（Worker 自动更新下载新 JAR 后由子进程调用，不碰锁与配置，验证通过打印 VOIRILEAN_JAR_OK 并 exit 0）
java -jar voirilean.jar.new -verifyJar
```

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| 位置参数 `<center\|worker>` | **必填** | 运行模式：`center`（中央）或 `worker`（从属）；缺失或非法则报错退出 `exit 1`。**`worker` 模式强制校验环境变量 `VOIRILEAN_WORKER_LAUNCHER=1`**（由 `start.sh` / `start.cmd` / `start.ps1` 自动注入），未设置时拒绝裸跑并立刻退出 `exit 1` |
| `-verifyJar` / `--verify-jar` | `false` | 内部预检模式：在 Java 17 校验后验证序列化与核心类可正常加载，打印 `VOIRILEAN_JAR_OK` 后立刻 `exit 0`（不触碰 `.worker.lock` 与配置文件），供 Worker 自动更新停机前防变砖自检 |
| `-workDir` / `--work-dir` | `.` | 工作目录，存放 `central.yaml`（或 `worker.yaml`）与 `logs/` |
| `-dataDir` / `--data-dir` | `<workDir>/data` | 数据目录（中央仅存内容寻址对象库与作业日志，从属存 Blob 缓存、工具链/依赖、暖构建种子与临时作业目录） |
| `-config` / `--config` | `<workDir>/central.yaml` 或 `<workDir>/worker.yaml` | 单文件完整配置文件（可通过此参数覆盖默认路径） |
| `-debug` / `--debug` | `false` | 开发调试模式（开启 pretty JSON、放宽 CORS `anyHost()` 等） |
| `-migrate` / `--migrate` | `false` | 仅中央模式：连接 PostgreSQL 初始化表结构后退出 |
| `-bootstrapAdmin` / `--bootstrap-admin` | 无 | 仅中央模式：引导创建或提升初始 `ADMIN` 账号后退出 |

### 3.2 中央模式单文件配置：`central.yaml`

首次运行自动在 `<workDir>/central.yaml` 生成完整配置模板；每次启动或 `config reload` 读取时，若 `configVersion < ConfigLoader.CURRENT_CONFIG_VERSION`（旧版文件未包含 `configVersion` 时反序列化默认为 `0`），则利用 `kaml`（`strictMode = false`）反序列化保留现有字段、补齐新增字段默认值、自动剔除已删除字段，并将 `configVersion` 置为 `CURRENT_CONFIG_VERSION` 后通过 `FileUtils.atomicWriteText` 重新序列化写回：

| 顶层配置节 | 对应配置类 | 核心字段与默认值 |
| --- | --- | --- |
| `configVersion` | `CentralYamlConfig` / `ConfigLoader.CURRENT_CONFIG_VERSION` | 配置文件结构版本号（当前常量 `14`，缺省反序列化为 `0`；低于当前常量时自动升级回写） |
| `ktor` / `serverHost` / `jwt` / `database` | `CentralYamlConfig`（直接由 `Voirilean.kt`、`CORS.kt`、`JwtAuth.kt`、`SqlDatabase.kt` 读取，无 `/tmp` 临时配置） | `ktor.deployment.{host: "0.0.0.0", port: 8080, rootPath: ""}`、`serverHost`（CORS 域名白名单）、`jwt.secret`（留空自动生成临时高熵 32 字节密钥并告警；缓存线程安全 `JWTVerifier`）、`database.sql.{url, user, password, driver, poolSize}` |
| `system` | `SystemConfig` | `frontendDir: "../frontend/dist"`、`workspaceTemplateDir: "data/workspaceTemplate"`（非空，相对 `workDir` 或绝对路径；不存在或为空时自动释放 JAR 内置默认工作区模板，打包始终从此目录读取）、`workspaceVersion: 1`（当前 Agent 工作区版本号；下载新工作区时原样写入 `.voirilean/credentials.json`，与该值不一致的工作区请求 `/work/**` 无论高于或低于均返回 `426` 提示重新下载）、`publicBaseUrl: "http://127.0.0.1:8080"`、`workerBundle: WorkerBundleConfig(enabled=true, autoDownloadJreOnStartup=true, platforms=["linux-x64","linux-arm64","macos-arm64","macos-x64","windows-x64"], jreCacheDir="./data/worker-jres", workerJarPath=null, jreDownloadUrls=[Adoptium OpenJDK 17 LTS JRE], localJreOverrides={}, downloadTimeoutSeconds=600)` |
| `auth` | `AuthConfig` | `inviteCodeEnabled: true`、`inviteCode: "CHANGE_ME_INVITE"`、`inviteCodes: []`、`tokenValidityDays: 30`、`publicDashboardRead: true`、`allowSelfRegister: true` |
| `mail` | `MailConfig` | 系统 SMTP 发信配置（强制启用，无 `enabled` 开关）：`host: ""`、`port: 465`、`security: SSL`（`SSL`/`STARTTLS`/`NONE`）、`username: ""`、`password: ""`、`fromAddress: ""`、`fromName: "Voirilean"`、`timeoutSeconds: 15` |
| `sessions` | `SessionConfig` | `inactivityTimeoutSeconds: 7200`、`sweepIntervalSeconds: 30`、`maxActiveSessionsGlobal: 32`、`maxActiveSessionsPerUser: 4`、`allowConcurrentJobsPerSession: false` |
| `jobs` | `JobConfig` | `diagnosticTimeoutSeconds: 3600`、`splitTypecheckTimeoutSeconds: 600`、`acceptanceTimeoutSeconds: 7200`、`maxDiagnosticRetries: 2`、`workerHeartbeatTimeoutSeconds: 45`、`artifactCacheMaxBytes: 8589934592`（8 GiB，中央跨节点已验收编译产物缓存上限）、`allowedAxioms: ["propext", "Classical.choice", "Quot.sound"]`、`forbiddenTokens: ["sorry", "sorryAx", "admit", "axiom", "native_decide", "implemented_by", "unsafe", "extern", "Lean.ofReduceBool", "Lean.trustCompiler"]` |
| `files` | `FileConfig` | `maxWriteBytes: 2097152`（2 MiB）、`maxDocUploadBytes: 33554432`（32 MiB）、`maxReadBytes: 1048576`、`maxReadLines: 2000`、`maxListEntries: 2000`、`protectedPaths`、`scratchPrefix: "scratch/"` |
| `localExecutor` | `LocalExecutorConfig` | `enabled: true`、`allowDiagnostic: true`、`allowTypecheck: true`、`allowAcceptance: true`、`preferRemoteForDiagnostic: true` |
| `runtime` | `RuntimeConfig` | 中央内置执行器与从属节点共用的工具链/隔离配置（见 3.3；原 `capacity` 配额配置已迁入数据库 `worker_nodes.capacity_json` 由网站「算力网 → 节点配置」集中下发） |
| `agent` | `AgentCentralConfig` | 中央侧内置托管 Agent 配置：`enabled: false`、`encryptionKey: ""`（32 字节 Base64 AES-256-GCM 主密钥）、`sidecarUrl: ""`（留空则自动释放 `voirilean.jar` 内嵌 `/agent-sidecar/server.js` 并自动探测/便携下载 Bun 拉起本地回环子进程）、`sidecarBindPort: 0`（0 自动分配空闲端口）、`bunDownloadUrls`（Linux/macOS/Windows 官方 Bun 压缩包下载镜像列表）、`allowPrivateBaseUrl: false`（SSRF 防护默认拒绝内网/明文 HTTP baseUrl，同步约束外接 MCP 连接）、`autoResumeOnRestart: true`（服务端重启后等待节点重连自动接续重启前处于运行中的托管 Agent）、`proxyUrl: ""`（可选，仅注入给本地 `agent-sidecar` 子进程的 HTTP/HTTPS 出站代理，如 `http://127.0.0.1:8888`，空闲保存配置后自动重启 sidecar 立即生效）、`noProxy: [".deepseek.com", ".kimi.com", ".moonshot.cn", ".bigmodel.cn", ".aliyuncs.com", ".minimaxi.com"]`（免代理直连域名列表，注入时始终自动追加 `127.0.0.1,localhost,::1` 保障回环回调直连）、`maxConcurrentRunsPerUser: 2`、`maxGlobalRuns: 8`、`maxDurationMinutes: 1440`（单次运行允许设置的最大墙钟时长硬上限，超过返回 `400`；步数与 Token 上限取消硬夹断、`< 0` 返回 `400`、`0` 不限）、`webSearch: WebSearchConfig(provider="NONE", apiKey="", baseUrl="")`（支持 `NONE`/`DEEPSEEK`/`TAVILY`/`BRAVE`/`SEARXNG`，Sidecar 按所选搜索引擎动态生成专属 `web_search` 参数 Schema、语法说明与格式化输出，其中 `DEEPSEEK` 完整暴露 `query`/`count`/`ori_question`/`need_content`/`type`/`localization` 与搜索运算符并优先返回模型长摘要 `summary`）、`mcpServers: List<McpServerConfig>`（平台统一外接远程 Streamable HTTP MCP 服务器列表：`name`/`enabled`/`url`/`headers`/`allowedTools`/`timeoutSeconds`，由 `agent-sidecar/src/mcpTools.ts` 基于 `@earendil-works/pi-mcp` 并行挂载为 `mcp__<name>__<tool>`，支持 SSRF 防护、单服故障隔离与 Header 密钥脱敏） |
| `logger` | `LoggerConfig` | `matchers`、`whiteList`、`level`、`showLoggerName`、`color`、`effect`、`logFileSaveTime` |

### 3.3 从属模式单文件配置：`worker.yaml`

从属模式 **不读取** 数据库配置，首次运行自动生成单个 `<workDir>/worker.yaml`（由 `WorkerBundleService` 打包分发的 `worker.yaml` 同样写入当前 `configVersion`），加载时执行与 `central.yaml` 一致的 `configVersion < CURRENT_CONFIG_VERSION` 自动重新序列化升级，包含 `configVersion` 及 3 个配置节（算力配额/本地缓存上限 `capacity_json` 与云电脑沙箱配置统一持久化于中央数据库 `worker_nodes`，通过 WebSocket `CentralWelcome` / `CentralConfigUpdate` 实时下发，不再写入 `worker.yaml`）：

| 顶层配置节 | 对应配置类 | 核心字段与默认值 |
| --- | --- | --- |
| `configVersion` | `WorkerYamlConfig` / `ConfigLoader.CURRENT_CONFIG_VERSION` | 配置文件结构版本号（当前常量 `14`，缺省反序列化为 `0`；低于当前常量时自动升级回写） |
| `worker` | `WorkerConfig` | `serverUrl: "ws://127.0.0.1:8080/ws/worker"`（单一接入 URL，支持 `ws://`/`wss://` 亦可宽容转换 `http://`/`https://` 并保留反向代理子路径前缀、自动推导 HTTP Blob 拉取基址）、`token: ""`（本节点独立高熵鉴权令牌 `vlw_...`，由中央打包下载时自动生成/复用，与用户 `workUuid` 和节点展示名完全解耦）、`reconnectInitialMs: 1000`、`reconnectMaxMs: 30000`（心跳周期由中央在 `central.welcome` 下发） |
| `runtime` | `RuntimeConfig` | `toolchainsDir: "./runtime/toolchains"`、`packagesDir: "./runtime/packages"`、`autoProvision: true`、`toolchainDownloadMirrors: ["https://releases.lean-lang.org/lean4", "https://github.com/leanprover/lean4/releases/download"]`、`packageDownloadTimeoutSeconds: 1800`、`offlineLocalToolchains: {}`、`minFreeDiskBytesForProvision: 2 GiB`、`isolationMode: "AUTO"`（默认 `AUTO`：Linux 上自动优先使用 `BUBBLEWRAP` 并在支持时叠加 `systemd-run --user` cgroup 硬限制，缺少 `bwrap` 时自动回退 `SYSTEMD_CGROUP`，两者皆不可用则 fail-closed 报错拒绝无隔离执行；Windows / macOS 上自动使用 `SUBPROCESS`。同时保留显式 `SUBPROCESS` / `SYSTEMD_CGROUP` / `BUBBLEWRAP` 选项，显式 Linux 隔离模式同样 fail-closed）、`bwrapPath: "/usr/bin/bwrap"` |
| `logger` | `LoggerConfig` | 同上 |

### 3.4 磁盘数据目录布局与固定多项目源码结构

中央服务器磁盘彻底轻量化，**仅保存不可变内容对象与作业流式日志**；主线清单驻留 PostgreSQL `project_manifests.manifest_json`，活跃会话工作区完全由 PostgreSQL `session_files` 虚拟叠加层提供，**不产生任何 `mainline/`、`workspaces/`、`CURRENT.json`、`runtime.lock` 或 `revisions/*.json` 目录/文件**：

```text
# 中央服务器 workDir/ 与 dataDir/（零磁盘工作区、零磁盘主线副本）
central/
├── central.yaml                            # 单文件完整配置
├── logs/                                   # 运行日志与历史压缩归档
├── runtime/                                # [ToolchainManager] 内置本地执行器按版本隔离的工具链与包目录
│   ├── toolchains/<sanitizedToolchain>/
│   └── packages/<runtimeEnvHash>/
└── data/
    ├── .central.lock                       # 文件排他锁，防止同目录重复启动中央实例
    ├── source-store/objects/<ab>/<sha256>  # [全局共享] 内容寻址不可变文件对象（多项目去重只读存储）
    ├── build-artifacts/{objects,projects}/ # [BuildArtifactStore] 跨节点增量同步的已验收便携 Lean 编译产物缓存（物理隔离于 source-store）
    ├── jobs/<jobId>.log                    # 统一作业流式构建/审计日志（StorageJanitor 定期清理过期日志）
    ├── agent-runs/<runId>.jsonl            # [AgentRunService] 内置托管 Agent 运行轨迹 JSONL 事件日志（按字节偏移分页切片读取）
    ├── worker-jres/<platform>.{zip,ready.json} # [WorkerBundleService] 中央启动自动预下载并标准化缓存的各平台 OpenJDK 17 JRE
    ├── workspaceTemplate/                  # [WorkspaceZipBuilder] Agent 工作区模板目录（默认 data/workspaceTemplate；缺失/为空时自动释放 JAR 内置模板，管理员可直接修改并实时生效）
    ├── cache/{diagnostic,verified}/        # 内置本地执行器暖构建缓存与 Verified Seed
    └── executor-jobs/<jobId>/              # 内置本地执行器临时构建目录（作业结束 finally 自动删除）

# 逻辑多项目固定布局（方案 B：严格单命名空间 2 库架构，零旧布局兼容；存储于 project_manifests.manifest_json + objects/，Worker 仅物化 Lean 编译必需子集）
<virtual-project-tree>/
├── OVERVIEW.md                             # [受保护] 项目总纲 Markdown（直连“全项目计划”，修改不触发 Lean 重验）
├── docs/                                   # [受保护] 管理员参考 PDF 与辅助文档（绝不随作业下发至 Worker，修改不推进 head_lean_revision_seq）
│   └── shared/                             # [Agent 共享资料区] 允许所有认证 Agent 经 /work/project/{id}/shared-docs* 读写/上传论文与共享笔记（非 Lean 变更）
├── notes/<CardCode>.tex                    # [卡所有区] 每张卡独立 LaTeX 数学笔记
├── lean-toolchain                          # [受保护 · Lean 编译集] 例如 leanprover/lean4:v4.16.0（存在入向/出向项目间依赖时锁定不可改）
├── lakefile.toml                           # [受保护 · Lean 编译集] 固定 2 库：<ModuleRoot>（导出库，defaultTargets）+ Targets（私有验收库）；由平台在 `# BEGIN VOIRILEAN INTERNAL DEPS (managed by platform - do not edit)` / `# END VOIRILEAN INTERNAL DEPS` 块内自动维护上游本地 [[require]]（.voirilean-deps/<depSlug>）
├── lake-manifest.json                      # [受保护 · Lean 编译集] 外部依赖锁定清单（仅含外部包；Worker 执行前动态合并内部 local path 依赖）
├── .deps/<depSlug>/                        # [虚拟只读挂载 · 不落主线] 由 ProjectDependencyService 按当前项目钉选依赖动态合成（包含上游 OVERVIEW.md + src/<DepModuleRoot>.lean + src/<DepModuleRoot>/{Specs,Impl}/，隐藏上游私有 Targets/ 与 docs/）
├── src/
│   ├── <ModuleRoot>.lean                   # [自动生成 · 受保护 · Lean 编译集] 聚合导入 <ModuleRoot>.Specs.* 与 <ModuleRoot>.Impl.*（空项目生成带命名空间锚点 namespace <ModuleRoot> / def voirileanModuleAnchor）；为下游项目 `import <ModuleRoot>` 的唯一根入口
│   ├── <ModuleRoot>/
│   │   ├── Specs/                          # [契约锁定 · Lean 编译集 · 对下游可见] 语义化命名共享定义（严禁导入 Targets.*）
│   │   └── Impl/                           # [卡所有区 · Lean 编译集 · 对下游可见] 人类可读语义化路径实现代码（严禁导入 Targets.*）
│   └── Targets/<CardCode>.lean             # [DB 权威只读注入 · 私有验收区 · 绝不导出] 直接从 cards.target_code 注入，验收核对目标 SHA；仅用于校验本卡完成，严禁被本项目的 Specs/Impl（含临时 stubFiles）或任何下游项目导入
└── test/
    └── Test/AxiomAudit.lean                # [自动生成 · Lean 编译集] 仅 `import Lean`，在独立 `importModules ... (trustLevel := 0)` 环境中对 <ModuleRoot> + Targets.* 全部安全声明（含 `private`）执行 `CollectAxioms.collect`（精准跳过 Lean 编译器内部 `unsafe` IR 桩并拒绝用户 `unsafe` 声明）

# 从属服务器 workDir/ 与 workerDataDir/
worker/
├── worker.yaml                             # 单文件配置（无 DB 配置）
├── logs/                                   # 运行日志
├── runtime/                                # [ToolchainManager] 相对 workDir 的工具链与共享包目录
│   ├── toolchains/<sanitizedToolchain>/    # 按工具链版本隔离解压目录
│   └── packages/<runtimeEnvHash>/          # 按项目外部环境哈希隔离的共享 .lake/packages + .ready.json
└── data/
    ├── .worker.lock                        # 文件排他锁
    ├── blobs/<ab>/<sha256>                 # 本地内容寻址源码缓存（增量同步用）
    ├── artifact-blobs/<ab>/<sha256>        # 本地跨节点便携编译产物缓存
    ├── project-deps/<depCacheKey>/         # [ProjectDependencyCache] 上游项目按 (projectId, pinnedLeanRevisionSeq, runtimeEnvHash, depsFingerprint, exportedManifest) 内容寻址的预编译包目录（含 .ready.json 与引用计数防驱逐）
    ├── cache/
    │   ├── diagnostic/<seedId>/            # 诊断暖构建缓存（meta.json + build/；activeRestores 引用计数防竞态）
    │   └── verified/<seedId>/              # 已通过正式验收的构建种子（meta.json + build/；activeRestores 引用计数）
    └── executor-jobs/<jobId>/              # 执行期间临时目录，作业结束 finally 自动删除（启动时自动清理残留目录）
        ├── work/                           # 仅物化 Lean 编译集（.lake/packages 只读软链；.voirilean-deps/<depSlug> 只读软链至 project-deps/<depCacheKey>；.lake/build 独立拷贝）
        └── tmp/                            # 隔离 TMPDIR
```

---

## 4. Kotlin 后端项目结构（全文件清单）

后端目录 `backend/` 严格延续 `SSubitOBackend` / `SubQuiz` 的包结构，采用 `dev.voirilyn.voirilean` 包名，**不包含任何 Swagger 文件**。

### 4.1 完整目录树

```text
backend/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradlew
├── gradlew.bat
├── gradle/
│   └── wrapper/
│       ├── gradle-wrapper.jar
│       └── gradle-wrapper.properties
└── src/
    ├── main/
    │   ├── resources/
    │   │   ├── logback.xml                     # 将 SLF4J/Logback 桥接到 VoirileanLogger
    │   │   ├── logo/
    │   │   │   └── Voirilean.logo.txt          # 启动 ASCII Banner
    │   │   ├── worker-bundle/                  # 算力节点启动脚本模板（保留独立 start.cmd，打包时替换常量占位符）
    │   │   │   ├── start.sh                    # Linux / macOS 启动与 exit 75 自更新循环
    │   │   │   ├── start.ps1                   # Windows PowerShell 启动与 exit 75 自更新循环（UTF-8 BOM + CRLF）
    │   │   │   └── start.cmd                   # Windows 独立命令提示符启动与 exit 75 自更新循环（CRLF）
    │   │   └── agent-workspace/                # 个人工作区 ZIP 静态模板目录
    │   │       ├── AGENTS.md                   # Agent 协作总协议（严禁本地运行 Lean/Lake/Git + 技能路由）
    │   │       ├── CLAUDE.md                   # 指向 AGENTS.md 与铁律的精简入口
    │   │       ├── GEMINI.md                   # 指向 AGENTS.md 与铁律的精简入口
    │   │       ├── README.md                   # 用户快速上手与目录说明
    │   │       ├── gitignore.template          # ZIP 中输出为 .gitignore（忽略 .voirilean/、downloads/ 与 sessions/；.voirilean/credentials.json 下载时动态生成）
    │   │       ├── skills/
    │   │       │   ├── voirilean-workflow/SKILL.md          # 通用远程工作流、PDF 下载与共享上传、超时 124 恢复
    │   │       │   ├── literature-aligned-planning/SKILL.md # 文献对齐铁律（严禁自创冲突路线/过强引理）与 docs/shared/ 搜集上传规程
    │   │       │   ├── genesis-formalization/SKILL.md       # GENESIS 创世形式化、MILESTONE 纵向切片与 submit-terminal 规范
    │   │       │   ├── card-splitting-dag/SKILL.md          # 单汇 DAG split、路径互斥与 stubFiles 指南
    │   │       │   └── lean-proof-and-notes/SKILL.md        # 远程证明迭代、notes/<Code>.tex 与验收/纠错
    │   │       ├── templates/
    │   │       │   ├── submit-terminal.example.json      # submit-terminal 标准 JSON 模板
    │   │       │   ├── genesis-split-milestone.example.json # GENESIS -> MILESTONE 纵向切片拆卡 JSON 模板
    │   │       │   ├── genesis-split-spec.example.json   # GENESIS -> SPEC 拆卡 JSON 模板
    │   │       │   ├── split.example.json                # split 标准 JSON 模板
    │   │       │   ├── create-card.example.json          # create-card 独立证明卡 JSON 模板
    │   │       │   └── create-maintenance-card.example.json # create-card 维护/修复卡 JSON 模板（含用户同意提醒）
    │   │       └── scripts/
    │   │           ├── voirilean.py            # 零依赖 Python 3 CLI，封装全部 /work/** 与下载自检接口
    │   │           ├── vl.sh                   # Linux / macOS 快捷脚本（统一通过 bash scripts/vl.sh 调用）
    │   │           └── vl.ps1                  # Windows PowerShell 快捷脚本
    │   └── kotlin/dev/voirilyn/voirilean/
    │       ├── Voirilean.kt                    # main() 命令行解析、双模式分发、embeddedServer(Netty) + Application.init()
    │       ├── JwtAuth.kt                      # JWT HS512 签发/缓存 JWTVerifier + BCrypt 2B 密码哈希
    │       │
    │       ├── config/
    │       │   └── Config.kt                   # CentralYamlConfig / WorkerYamlConfig 单文件配置（含 logger/system/auth/sessions/jobs/files/worker/runtime/localExecutor/capacity 全部配置节）加载、configVersion 自动升级与热重载
    │       │
    │       ├── console/
    │       │   ├── AnsiStyle.kt                # ANSI 颜色与终端样式
    │       │   ├── Console.kt                  # JLine 终端读写与交互命令循环
    │       │   └── command/
    │       │       ├── Command.kt              # 命令基类
    │       │       ├── TreeCommand.kt          # 树形子命令基类
    │       │       ├── CommandSet.kt           # 命令注册与调度中心
    │       │       ├── About.kt                # 版本与模式信息
    │       │       ├── Clear.kt                # 清屏
    │       │       ├── Color.kt                # 颜色模式切换
    │       │       ├── Config.kt               # 运行时 reload/查看单文件 YAML
    │       │       ├── Help.kt                 # 帮助信息
    │       │       ├── Logger.kt               # 日志级别与过滤器调整
    │       │       ├── Stop.kt                 # 优雅停机
    │       │       ├── UserCommand.kt          # 控制台用户管理（create/promote/reset-uuid）
    │       │       ├── WorkerCommand.kt        # 控制台查看/配置从属节点
    │       │       └── CardCommand.kt          # 控制台查看任务卡列表（card list）
    │       │
    │       ├── logger/
    │       │   ├── VoirileanLogger.kt          # 全局日志系统（终端 + 自动压缩归档文件）
    │       │   └── LogbackAppender.kt          # 接管 Ktor/Netty/Hikari/Exposed 日志
    │       │
    │       ├── plugin/
    │       │   ├── Authentication.kt           # bearer("auth-jwt") + 自定义 "auth-agent"(X-User-UUID)
    │       │   ├── AutoHead.kt                 # 自动 HEAD 响应
    │       │   ├── CORS.kt                     # 跨域配置
    │       │   ├── Compression.kt              # Gzip/Deflate 压缩（加速快照与静态资源）
    │       │   ├── ContentNegotiation.kt       # contentNegotiationJson / dataJson / showJson / wsJson
    │       │   ├── Koin.kt                     # 中央与从属各自对应的 Koin 依赖注入模块
    │       │   ├── RateLimit.kt                # 登录/注册/提交检查/写文件限流规则
    │       │   ├── SSE.kt                      # Server-Sent Events 支持
    │       │   ├── StatusPages.kt              # CallFinish、异常兜底与标准错误状态码映射
    │       │   └── WebSockets.kt               # Ktor Server WebSockets（心跳、32 MiB 帧上限以容纳传递项目间依赖清单）
    │       │
    │       ├── dataClass/
    │       │   ├── Ids.kt                      # UserId、ProjectId、CardId、SplitId、SessionId、JobId、WorkerNodeId、DependencyRequestId
    │       │   ├── Project.kt                  # ProjectId/ProjectRecord/ProjectStatus/ProjectPolicyConfig/ProjectSummary DTO（统一使用 id，含 moduleRoot、runtimeEnvHash、headLeanRevisionSeq、stateVersion、createdAt）与项目间依赖/申请请求响应 DTO
    │       │   ├── Permission.kt               # enum Permission { USER, ADMIN }
    │       │   ├── Slice.kt                    # 统一分页容器 Slice<T>
    │       │   ├── User.kt                     # UserRecord、AuthUser（合并原 UserProfile，含可选 activeSessionsCount/workerNodesCount）、注册/登录/改密 DTO
    │       │   ├── Card.kt                     # CardStatus（8 态：含 ERROR/CANCELED）、CardKind（GENESIS/TERMINAL/MILESTONE/SPEC/PROOF/MAINTENANCE）、SplitStatus（APPLIED/ROLLED_BACK）、精简 Pending*Payload 与审批/回滚/反馈 DTO
    │       │   ├── Session.kt                  # SessionState（6 态，移除 VALIDATION_FAILED）、GiveUpReason（3 态）、ReasonRequest、SessionRecord、统一 SessionView（合并原 CreateSessionResponse 与 SessionStatusView）
    │       │   ├── Job.kt                      # 统一 JobKind、JobState、JobPhase、JobSummary、JobRecord、Check/Finish/JobView/JobLogSlice
    │       │   ├── WorkerNode.kt               # WorkerNodeRecord（readyEnvs/failedEnvs/envVersions）、UpdateWorkerConfigRequest、WorkerProvisionRequest
    │       │   ├── Revision.kt                 # MainlineCommit、FileEntry
    │       │   ├── WorkApi.kt                  # list_files/read_file（统一 ReadFileResponse，兼容项目主线与会话读取）/write_file/delete_file/replace_file 请求与响应 DTO
    │       │   ├── Panel.kt                    # 统一 camelCase Snapshot（含 moduleRoot）、ProjectCardItem、OpsJobRow、PanelJobDetailResponse（内嵌 job: OpsJobRow）、OperationsSnapshot、MonitorSnapshot（含 allowAgentSandbox/agentSandboxSlots/sandbox）、QueueMetricsResponse（SlowJobEntry 含 sessionId）、LeaderboardResponse（个人任务列表直返 Slice<LeaderboardTaskItem>）与 UsageStatsResponse（全平台总览 + 窗口时间序列 + 模型/用户/项目明细）
    │       │   ├── Agent.kt                    # 内置托管 Agent DTO：LlmAuthType、AgentRunStatus、UserLlmProfileRecord/View、Upsert/TestLlmProfileRequest/Response、AgentRunSummary、Start/Stop/SteerAgentRunRequest、AgentRunEventDto/Slice、AgentSandboxNodeView、AgentRunStepSseEvent
    │       │   └── WorkerProtocol.kt           # 中央↔从属 WebSocket sealed interface WorkerFrame（含 `JobStepUpdate` 结构化步骤上报、`AgentSandboxSnapshot`、`CentralWelcome.activeSandboxIds` 与 6 类云电脑沙箱帧 `CentralSandbox{Open,ToolReq,Close}` / `WorkerSandbox{OpenAck,ToolResp,Closed}`）、RuntimeEnvSnapshot 与 AssignedProjectDependency
    │       │
    │       ├── database/
    │       │   ├── SqlDatabase.kt              # SqlDao 基类、HikariCP、SqlDatabase.tx 事务复用、UuidIdColumnType/Table.uuidId、AdvisoryLockKey + Transaction.advisoryXactLock、Exposed 18 表与声明式部分索引自动建表
    │       │   ├── EmailVerificationCodes.kt   # email_verification_codes 表 DAO（HMAC-SHA256 验证码、60s 冷却/小时频控、行锁核销与失败计数）
    │       │   ├── UserLlmProfiles.kt          # user_llm_profiles 表 DAO（用户级 AES-256-GCM 加密 LLM API Key 配置）
    │       │   ├── AgentRuns.kt                # agent_runs 表 DAO（内置托管 Agent 运行记录、实时步数/Token/sessionId 统计、全平台累计聚合与启动孤儿恢复）
    │       │   ├── AgentUsageHourly.kt         # agent_usage_hourly 表 DAO（按 (bucket_hour, user_id, project_id, model) 原子 UPSERT 累加小时级步数与 4 分类 Token 增量及时间范围查询）
    │       │   ├── Users.kt                    # users 表 DAO（含全局管理员列表与项目管理员候选用户搜索）
    │       │   ├── Projects.kt                 # projects 表 DAO（含 module_root 唯一约束与查询、lockForUpdate、lockGlobalClaim、lockDependencyGraph、bumpStateVersion、advanceRevision）
    │       │   ├── ProjectAdmins.kt            # project_admins 表 DAO（分项目管理员授权关系，(project_id, user_id) 联合主键 + ix_project_admins_user）
    │       │   ├── ProjectRevisionSnapshots.kt # project_revision_snapshots 表 DAO（按 (project_id, lean_revision_seq) 存储不可变主线快照，供跨项目钉选依赖回放与 GC 保护）
    │       │   ├── ProjectDependencies.kt      # project_dependencies 表 DAO（记录项目间直接依赖与 pinned_lean_revision_seq）
    │       │   ├── ProjectDependencyRequests.kt # project_dependency_requests 表 DAO（Agent 提交的 ADD/UPGRADE/REMOVE 依赖变更申请与管理员审批记录，含部分唯一索引 ux_dep_requests_pending）
    │       │   ├── Cards.kt                    # cards 表 DAO（复合 <slug>:<code> 主键 + 纯 Exposed DSL 目标字节统计、排行榜聚合与分页查询）
    │       │   ├── CardSplits.kt               # card_splits 表 DAO（单汇 DAG 已应用拆卡谱系）
    │       │   ├── CardFeedbacks.kt            # card_feedbacks 表 DAO（持久放弃/命题错误/回滚反馈）
    │       │   ├── Sessions.kt                 # sessions 表 DAO
    │       │   ├── SessionFiles.kt             # session_files 表 DAO（实时主线虚拟叠加层，FK CASCADE）
    │       │   ├── Jobs.kt                     # 统一 jobs 表 DAO（Exposed DSL 活跃作业 Blob 引用扫描 + 窗口 PERCENTILE_CONT 与节点吞吐聚合）
    │       │   ├── WorkerNodes.kt              # worker_nodes 表 DAO（ready_envs/failed_envs/env_versions JSONB）
    │       │   ├── ProjectManifests.kt         # project_manifests 表 DAO（每项目 1 行当前主线清单：project_id PK / manifest_json，Exposed DSL `jsonb_extract_path_text` 单/多键查找与 PG `jsonb_each` Blob 引用扫描）
    │       │   └── utils/
    │       │       └── Utils.kt                # Query.asSlice、single/singleOrNull
    │       │
    │       ├── source/
    │       │   ├── ContentAddressedStore.kt    # 共享内容寻址对象存储（<root>/<2hex>/<sha256>），供中央 SourceStore 与从属 BlobCache 复用
    │       │   ├── LakefileToml.kt             # 共享 `lakefile.toml` 解析器（解析 `[[require]]`、`[[lean_lib]]`、`name`/`defaultTargets` 与平台受管依赖块，供 SourceStore/LeanImportsGenerator/LeanExecutor 复用）
    │       │   ├── SourceChecks.kt             # 词法级注释剥离、禁用词扫描（原始串/去注释串前置快筛跳过无命中文件，按 `(path, sha256, exempt, tokens)` 16,384 条 LRU 缓存供中枢与 Worker 共用跳过未变更 Blob 重读）、Specs/Impl 反向导入 Targets 硬禁令（含临时桩）、模块引用扫描及 Target 只读保护校验
    │       │   ├── SourceStore.kt              # 全局去重 objects/、isLeanBuildPath/filterLeanBuildFiles/filterExportedUpstreamLeanFiles、剥离内部 .voirilean-deps/ 后的外部环境规范哈希与 PG 事务主线发布
    │       │   ├── WorkspaceManager.kt         # 实时主线叠加工作区（session_files 叠加在最新主线之上 + .deps/<depSlug>/ 虚拟只读挂载，零磁盘副本）
    │       │   ├── ProjectDocsService.kt       # 主线文件与 .deps/<depSlug>/ 虚拟只读文件浏览、权威 Targets 优先解析、文本/二进制读取与 docs/ CRUD（含共享路径碰撞/UTF-8 校验）
    │       │   └── LeanImportsGenerator.kt     # 固定 2 库模板（<ModuleRoot> + Targets）、平台受管 [[require]] 块同步/剥离、导出用上游 lakefile 生成、src/<ModuleRoot>.lean 与 AUDIT_SCRIPT_PATHS（AxiomAudit/SplitReductionAudit/RefutationAudit）统一由 generatedPaths(moduleRoot) 导出
    │       │
    │       ├── jobs/
    │       │   ├── ProjectService.kt           # 项目原子创建（单事务校验 moduleRoot/lakePackageName 唯一性、建项目+初始依赖+Revision#1 快照+GENESIS）、配置与 OVERVIEW 更新（含存在项目依赖时锁定 leanToolchain）、严格项目解析与单项目摘要
    │       │   ├── ProjectDependencyService.kt # 项目间依赖核心引擎：修订快照创建、传递依赖拓扑闭环解析（成环/菱形版本冲突/环境不匹配校验）、全局依赖图咨询锁 + 有序项目锁增改删依赖（含仅升级修订时强制推进 headLeanRevisionSeq 与删除前静态 import 防护）、.deps/ 虚拟只读树、跨依赖声明搜索与 Agent 依赖申请/撤回/审批工作流（撤回与审批统一 `DEPENDENCY_GRAPH` 咨询锁 → 申请行锁 → 项目行锁避免死锁）
    │       │   ├── CardService.kt              # 卡片列表/详情（SQL 精准统计未消化报错计数）、统一可领取判定（含归档项目拦截）、建卡、重开/回滚与 TERMINAL 审批（状态变更与回滚统一复用 CardSplitService.runProjectMutationTx）
    │       │   ├── CardGraphValidator.kt       # 单汇点诱导子图 DAG 校验、环检测、并发 src/<ModuleRoot>/{Impl,Specs} 路径互斥与 Target 词法检验
    │       │   ├── CardSplitService.kt         # 单汇 DAG split、GENESIS submit_terminal、jobs.payload_json 暂存、统一 enqueueSessionJob（涵盖 CHECK/LEAN/ACCEPTANCE 与无条件串行互斥的 SPLIT/TERMINAL/REFUTATION 入队）、落库与连续 INVALID_STATEMENT 树形回滚；提供共享 cancelJobsInTx/dispatchCancelEffects（含进度追踪与暂存产物清理）、closeSessionInTx 与 runProjectMutationTx（联动触发待处理自动多米诺验收）
    │       │   ├── SessionLifecycleService.kt  # 会话创建/续期/状态聚合/普通与强制放弃（收口与阈值回滚委托 CardSplitService）与超时回收
    │       │   └── JobService.kt               # 统一作业提交、同步进程内 SOURCE 预检、(jobId, attempt) 代际核验、Lean-only 重验、目标 SHA 核验、发布后写入 project_revision_snapshots 与钉选产物、原子发布
    │       │
    │       ├── dispatch/
    │       │   ├── WorkerRegistry.kt           # 维护在线从属节点 WS 会话与内置中央直连通道、活跃槽位、readyEnvs、心跳差量检测与可见性判定
    │       │   ├── CentralLocalExecutor.kt     # 中央进程内置 Lean 执行器：通过异步 Channel 队列 WorkerTransport 复用共享 WorkerEngine（无重入）与本地项目依赖产物直读
    │       │   ├── JobDispatcher.kt            # 中央统一调度循环（priority DESC, createdAt ASC，按 pickLeastLoadedWorkerId 比例负载均衡）、派单前解析传递项目间依赖闭包与 depsFingerprint、多版本运行环境按需供给（central.prepare_runtime）、在途作业 HTTP Blob/上游钉选产物授权白名单，以及统一覆盖 Lean 作业与云电脑沙箱的唯一 30s 断连宽限计时器（含停用/删节点立即清理）
    │       │   └── TelemetryStore.kt           # 环形缓冲 + `dataDir/telemetry.json.gz` 单文件持久化存储各节点 4 天内 CPU/内存/磁盘/网络历史曲线（启动加载、60s 定期刷脏、停机同步刷盘，实名 WorkerNodeId）
    │       │
    │       ├── worker/
    │       │   ├── WorkerEngine.kt             # 中央内置执行器与远程 Worker 共享的传输无关槽位、取消、供给、执行与云电脑沙箱调度核心引擎（数据面拉取委托 WorkerSyncCoordinator）
    │       │   ├── WorkerSyncCoordinator.kt    # 节点级统一数据面同步调度器（`BlobFetchHub` 按 SHA-256 跨作业去重合并 + 3 并发 ZIP 批量拉取 + 取消隔离，统一承载源码与产物 Blob；`fetchArtifactManifest` 单飞 + 10s 短 TTL 缓存）
    │       │   ├── AgentSandboxManager.kt      # Worker 侧隔离 Docker 云电脑沙箱管理器（6 层防 Docker 泄露体系、`rootDir/workspace` 与 `rootDir/tmp` 分别读写挂载至 `/workspace` 与 `/tmp`、EXEC/READ/WRITE/EDIT 支持相对与 `/workspace`/`/tmp` 绝对路径并经规范化与 symlink 防逃逸校验，含跨 UID POSIX `0666`/`0777` 权限同步确保容器 `sandbox` 用户可读写、纯 JDK ImageIO 图片压缩，直接复用标准 workspace + 临时 agt_ 运行令牌）
    │       │   ├── ProcessRunner.kt            # 共享子进程流式执行、超时、`LeanCommandRunner` 受隔离命令执行/roBind 组装、Windows 环境变量大小写不敏感去重合并（规避 `Path`/`PATH` 双键遮蔽）与进程树强杀工具（LeanExecutor/ToolchainManager/ProjectDependencyCache/CgroupGuard/WorkerSelfUpdate 复用）
    │       │   ├── ToolchainManager.kt         # 隔离多版本 toolchains/ + packages/<runtimeEnvHash>/ 下载/镜像解压/离线绑定
    │       │   ├── ProjectDependencyCache.kt   # Worker 侧上游项目依赖内容寻址构建缓存（dataDir/project-deps/<depCacheKey>/）：按 key 互斥锁、activeUses 引用计数、.ready.json 校验、拉取中央钉选便携产物、lake build <dep.moduleRoot>、.voirilean-deps/<slug> 软链、Lake v1.1.0 lake-manifest.json local path 合并、bwrap 只读绑定列表与 LRU 容量驱逐
    │       │   ├── WorkerWsClient.kt           # 轻量化 Ktor Client WebSocket 控制面 + 统一 `workerHttpRequest` 授权 HTTP Blob/上游钉选产物拉取（委托 WorkerEngine）、握手 SHA-256 自更新触发与断线指数退避重连
    │       │   ├── WorkerSelfUpdate.kt         # 强制脚本启动门禁（VOIRILEAN_WORKER_LAUNCHER=1）、JAR SHA-256 流式下载校验、-verifyJar 子进程防变砖预检、60 秒防死循环熔断与 exit 75 重启约定
    │       │   ├── BlobCache.kt                # 基于 ContentAddressedStore 的从属本地内容寻址缓存与 SHA-256 校验落盘（putVerified）
    │       │   ├── BuildSeedCache.kt           # 基于 manifest 哈希 + depsFingerprint 直算 compatibilityKey、按 slotKey（验收=每项目 1 份 / 诊断=每会话 1 份）去重覆盖、真实 `.olean` 记账与损坏 `meta.json` 拦截、跨池按匹配度+时间择优恢复、命中刷新的纯空间上限 LRU 淘汰及引用计数防删除竞态的暖种子缓存
    │       │   ├── BuildArtifactLayout.kt      # 跨平台便携产物白名单收集（含 depsFingerprint 参与 portableCompatibilityKey 与共享 `.olean`/产物后缀定义）
    │       │   ├── BuildArtifactSync.kt        # 标准 ZIP 压缩分批编解码（`ArtifactBatchCodec` 含防压缩炸弹解压上限）、中央↔节点便携产物增量拉取/回传、单依赖钉选产物拉取与共享 `ManagedDirCacheSupport` 缓存目录管理
    │       │   ├── LeanExecutor.kt             # 注入选中版本 bin PATH、只读 packages 软链与 ProjectDependencyCache 上游只读软链（合并 lake-manifest.json）、防编译期篡改校验、执行 Lean/Lake 编译（<ModuleRoot> + Targets.*）与公理审计解析
    │       │   ├── CgroupGuard.kt              # Linux systemd-run --user + cgroup v2 / bubblewrap 隔离（支持 extraReadOnlyBinds 只读挂载 project-deps）与 OOM 检测
    │       │   └── SystemSampler.kt            # 采集本机 CPU/内存/磁盘/网络指标（Linux 读 `/proc/meminfo` `MemAvailable` 并兼容容器 cgroup v2/v1 扣减 `inactive_file`、读 `/proc/net/dev` 计算入站/出站字节速率与增量；macOS 通过 `vm_stat` 按 `btop` 口径计算 `(Pages active + Pages wired down) * pageSize` 内存占用并通过 `netstat -ibn` 采集网络；其余回退 `OperatingSystemMXBean`）供心跳上报与硬件槽位推算
    │       │
    │       ├── workspace/
    │       │   ├── WorkspaceZipBuilder.kt      # 两阶段打包：初始化默认 workspaceTemplateDir（缺失/为空时释放 JAR 模板）并始终从该目录打包 ZIP（过滤本地运行态目录 + 动态写入 .voirilean/credentials.json）
    │       │   └── WorkerBundleService.kt      # 启动后台自动下载并标准化缓存各平台 OpenJDK 17 JRE（保留 POSIX 权限/符号链接并校检 Java 17），按需流式组装算力节点 ZIP（当前运行 voirilean.jar + worker.yaml + 来自 resources/worker-bundle/ 的独立启动脚本 + 零重压 raw-copy JRE）
    │       │
    │       ├── dashboard/
    │       │   ├── LeanSourceIndexer.kt        # 索引主线 .lean 模块与声明签名（按 path:sha256 12,000 格 LRU 缓存，覆盖大项目防搜索雪崩）
    │       │   ├── ProjectCodeStatsService.kt  # 分项目代码与形式化规模统计（按 sha256 16,384 格与 (projectId, headRevisionSeq) 双层缓存 + per-project 单飞互斥锁 + `dataDir/code-stats.json` 原子持久化防重启冷扫，自动剔除生成胶水文件）
    │       │   ├── PanelSnapshotService.kt     # stateVersion ETag 前置短路、单飞 LRU 快照缓存、轻量项目卡片接口与类型化 SSE 广播
    │       │   ├── OperationsQueryService.kt   # 组装 OperationsSnapshot 与 MonitorWorkloadBundle
    │       │   ├── QueueMetricsService.kt      # 组装窗口排队/耗时分位数、最慢作业与节点吞吐量统计
    │       │   ├── LeaderboardService.kt       # 实时 SQL 贡献者排行榜与个人已完成任务分页查询
    │       │   └── UsageStatsService.kt        # 全平台历史总览（含归档项目代码资产与累计 Token/作业）与按小时/日/周补零聚合的多维统计看板服务（PG SQL 分桶 GROUP BY + 单事务读取 + 随 `PanelSnapshotService.revisionSeq` 即时失效的 15s 响应 LRU 缓存）
    │       │
    │       ├── storage/
    │       │   ├── BuildArtifactStore.kt       # 跨节点已验收便携编译产物仓库 + 按 (projectId, leanRevisionSeq) 钉选快照产物存储与保护式 GC
    │       │   ├── JobLogStore.kt              # 作业日志落盘、UTF-8 多字节边界对齐尾读/分片读取与 7 天过期日志回收
    │       │   └── StorageJanitor.kt           # 定期在单个 REPEATABLE READ READ ONLY 事务快照下清理未被引用的 objects/ Blob（受 project_manifests + project_revision_snapshots + session_files + card_splits(APPLIED reduction_files_json) + active jobs 保护）、受 project_dependencies 保护执行 BuildArtifactStore GC 与调用 JobLogStore 回收日志
    │       │
    │       ├── agent/
    │       │   ├── AgentCrypto.kt              # AES-256-GCM 加解密、API Key 脱敏、日志密钥打码与常量时间比对
    │       │   ├── AgentUrlGuard.kt            # 严格 SSRF 防护（拦截非 HTTPS、内网/回环/元数据 IP、内嵌凭据 URL）
    │       │   ├── AgentSidecarClient.kt       # 本地 127.0.0.1 Bun agent-sidecar 子进程托管、环境变量注入共享密钥与 HTTP 通信
    │       │   └── AgentRunService.kt          # 内置托管 Agent 编排中心（Profile CRUD/联通测试、双轨云电脑节点选择、统一单协程 while 领卡循环、零凭据 /work/** 回环透明代理、JSONL 事件流与断连宽限止损）
    │       │
    │       ├── mail/
    │       │   └── EmailService.kt             # Jakarta Mail + Angus Mail SMTP 发信、邮箱严格归一化、HMAC-SHA256 6 位验证码（10m 有效/60s 冷却/10 次每小时/5 次输错作废）与测试发信
    │       │
    │       ├── mcp/
    │       │   ├── McpProtocol.kt              # 无状态 Streamable HTTP JSON-RPC 2.0 协议模型与版本协商（2025-06-18 / 2025-03-26 / 2024-11-05）
    │       │   ├── McpToolSchemas.kt           # 18 个精简高内聚 MCP 工具 Schema 与分级注解（15 个只读与受控日常证明工具标记低风险，仅 `create_card`/`manage_shared_docs`/`manage_dependencies` 保留非只读注解）
    │       │   └── McpService.kt               # 内置 MCP 服务分发器（`X-User-UUID`/`Bearer <workUuid>` 与 256 位 `mcp_token` 常量时间鉴权、`read_guide` + `voirilean://guide/*` 资源、`batch_read` 1~10 并发只读与接入 `JobAttemptProgressTracker` 的 `read_job_log` 短窗口等待）
    │       │
    │       ├── route/
    │       │   ├── Router.kt                   # 总路由装配（/work、/ws/worker、/api（含 /api/mcp）、/ 静态前端）
    │       │   ├── Auth.kt                     # /api/auth/**（配置查询、发注册/找回验证码、强验邮注册、用户名/邮箱双通道登录、邮箱重置密码）
    │       │   ├── User.kt                     # /api/user/**（整体 auth-jwt 鉴权：个人资料含 MCP 接入信息、改显示名、发码换绑邮箱、改密、重置 UUID、独立重置 MCP 密钥 `/mcp-token/reset`、算力节点包状态/预热/流式下载 worker-bundle.zip）
    │       │   ├── Work.kt                     # /work/**（整体 auth-agent `X-User-UUID` 鉴权：含豁免版本检查的 GET /work/workspace.zip 两用下载/自更新，以及薄路由层委托 Project/ProjectDocs/Card/Session/Job/Workspace 服务）
    │       │   ├── Panel.kt                    # /api/projects、/api/projects/{id}/cards、/api/cards/{id}/{detail,approval-context,approve}、/api/snapshot、module/document、operations、queue-metrics、leaderboard、typed SSE /api/events
    │       │   ├── Worker.kt                   # /api/monitor（统一算力网遥测与节点视图）与 /api/workers/{id}（槽位/角色/启停统一 PATCH、预热、删除）
    │       │   ├── WorkerWs.kt                 # /ws/worker（控制面 WebSocket，含握手 JAR SHA-256 比对、central.update_required 与 `WorkerJobResult` 异步协程卸载防心跳队头阻塞）、GET /api/worker/jar（认证流式 JAR 下载）与授权 HTTP Blob/产物同步接口
    │       │   ├── Admin.kt                    # /api/admin/**（按全局操作 requireAdmin 与项目级操作 requireProjectAdmin 细粒度鉴权，委托 Project/ProjectDocs/Card/Session/CardSplit 服务与事务化用户管理）
    │       │   ├── Mcp.kt                      # `/api/mcp` 与 `/api/mcp/{token}`（挂 `RateLimit.WorkWrite`，含 `GET`/`HEAD` 探活 `200 ready`、SSE `405` 与 JSON-RPC 2.0 分发）
    │       │   ├── Agent.kt                    # `/internal/agent-callback/{runId}/{sandbox-tool,event,complete}`（仅回环+共享密钥）与 `/api/agent/{profiles,sandboxes,runs}/**`（auth-jwt 鉴权）
    │       │   ├── Static.kt                   # 托管 frontend/dist 静态文件与 SPA index.html 回退
    │       │   └── utils/
    │       │       └── Utils.kt                # CallFinish/finishCall、getPage()、loginUser、agentUser、requireAdmin、requireProjectAdmin、registerProjectDocMutationRoutes
    │       │
    │       └── utils/
    │           ├── HttpStatus.kt               # HttpStatus 常量、Response<T>、respond 扩展函数
    │           ├── Power.kt                    # 优雅停机钩子 + JVM Runtime.addShutdownHook（覆盖 SIGTERM/SIGINT/Ctrl+C 清理沙箱容器）、JAR 变更检测保护、实例锁释放（Java 17 校验位于 Voirilean.kt）
    │           ├── FileUtils.kt                # SHA-256（含文件流式 `sha256File`）、原子写/移动文件（`moveAtomically`）、安全相对路径规范化、CoW 优先目录克隆（`copyDirectory` 在 macOS 优先 `/bin/cp -cRp` 走 APFS `clonefile`、Linux 优先 `cp -R -P --preserve=mode,timestamps --reflink=auto`，失败或目标非空自动回退 JVM 拷贝）、NOFOLLOW_LINKS 安全递归删除、行计数/行切片
    │           ├── ArchiveDownloader.kt        # 共享 HTTP 流式归档下载与多镜像重试（供 ToolchainManager 与 WorkerBundleService 复用）
    │           ├── LruCache.kt                 # 共享轻量有界 LRU 缓存（供 LeanSourceIndexer/ProjectCodeStatsService/PanelSnapshotService 复用）
    │           └── Utils.kt                    # UUID/Enum 解析、getKoin()、LinePrintStream
```

> **三层测试资产位置说明**：纯后端单元测试位于标准 `backend/src/test/kotlin/dev/voirilyn/voirilean/UnitChecksTest.kt`（通过 `./gradlew test` 运行，不依赖外部 Docker/PG）；前端单元测试位于 `frontend/test/rendering.ts`（通过 `bun run test` 运行）；依赖独立 PostgreSQL 容器与独立 Lean 4 工具链的跨栈 E2E 自动化测试编排与脚本位于 `Voirilean/test/`（仅 `docker-compose.yml` 与 `scripts/` 纳入 Git，全部运行态目录被 `.gitignore` 忽略，见 [第 9 节](#9-本地隔离测试体系与端到端验证方案)）。

### 4.2 关键包职责补充说明

- **`dev.voirilyn.voirilean` 根包**：`Voirilean.kt` 解析命令行并分流：`center` 通过 `ConfigLoader.initCentral` 直接加载单文件 `central.yaml`，以 `embeddedServer(Netty, serverConfig { ... })` 启动 `Application.init()`（无 `application.yaml` 与 `/tmp` 临时配置）；`worker` 通过 `ConfigLoader.initWorker` 加载 `worker.yaml` 直接在 `Voirilean.kt` 内运行从属主循环（启动 `workerKoinModule` 与 `WorkerWsClient.connectLoop`，不加载 `SqlDatabase`、不监听 HTTP 端口）。停机与 `-migrate`/`-bootstrapAdmin` 退出时自动调用 `SqlDatabase.close()` 回收 HikariCP 连接池。
- **`config/`**：通过 `ConfigLoader` 读写单一 `central.yaml` 或 `worker.yaml`，修改后可在控制台执行 `config reload` 热生效，无需重启。
- **`source/` 与 `jobs/`（零进程内并发锁，全 PostgreSQL 事务串行化）**：
  - 所有跨表状态转换与主线发布均在 `SqlDatabase.tx { ... }` 内使用 `projects.lockForUpdate(projectId)`（以及创建会话时的 `projects.lockGlobalClaim()` 咨询锁 `pg_advisory_xact_lock`）保证 ACID 串行一致性；耗时的 Lean 编译与公理审计完全在事务外由 `WorkerEngine` 异步执行。
  - **两哈希极简原则**：系统内部仅保留两个功能性 SHA-256 哈希——(1) **单文件 Blob 内容寻址 `sha256`**（用于全局 `objects/` 去重、Worker 增量同步与 `BuildSeedCache` 兼容性键）；(2) **`runtimeEnvHash`**（由 `lean-toolchain` + `[[require]]` + manifest `"packages"` 规范计算，用于 Worker 多环境隔离与匹配）。

---

## 5. PostgreSQL 数据库设计

### 5.1 表总览

PostgreSQL 共创建 **18 张表**（由 `SqlDatabase` 启动时统一以 `SchemaUtils.createMissingTablesAndColumns` 自动建表，时间列通过 Exposed `timestamp(...)` 映射为存储 UTC 时间的 `TIMESTAMP`；全部部分索引与组合索引均直接在各 `Table.init {}` 中以 Exposed DSL `index`/`uniqueIndex` + `filterCondition` 声明）：

- **核心业务表**：`users`、`email_verification_codes`、`projects`、`project_admins`、`project_dependencies`、`project_dependency_requests`、`cards`、`card_splits`、`card_feedbacks`、`sessions`、`session_files`、`jobs`
- **内置托管 Agent 表**：`user_llm_profiles`、`agent_runs`、`agent_usage_hourly`
- **运行与清单支撑表**：`worker_nodes`、`project_manifests`、`project_revision_snapshots`

### 5.2 各表详细结构

#### 1) `users` — 用户表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `SERIAL` | `PRIMARY KEY` | 自增整数，对应 `UserId` |
| `username` | `VARCHAR(64)` | `NOT NULL UNIQUE` | 登录用户名（正则 `[A-Za-z0-9_.-]{3,64}`） |
| `display_name` | `VARCHAR(128)` | `NOT NULL` | 面板/榜单显示名（默认同 `username`） |
| `email` | `VARCHAR(255)` | `NOT NULL UNIQUE` | 已验证邮箱（统一小写归一化存储；注册强制验码，支持邮箱登录与找回密码） |
| `password_hash` | `TEXT` | `NOT NULL` | BCrypt 2B（cost=12）密码哈希 |
| `permission` | `VARCHAR(16)` | `NOT NULL DEFAULT 'USER'` | `USER` 或 `ADMIN` |
| `can_create_project` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否允许新建形式化项目（`ADMIN` 默认允许；非全局管理员建项目时自动写入 `project_admins` 成为该项目管理员） |
| `work_uuid` | `UUID` | `NOT NULL UNIQUE` | 用户专属工作凭据 UUID（Agent 请求头与 Worker 配置使用） |
| `mcp_token` | `VARCHAR(64)` | `NOT NULL UNIQUE` | 用户专属 256 位 Base64URL MCP 私密路径密钥（与 `work_uuid` 隔离，创建用户时自动生成并支持独立重置） |
| `disabled` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否被管理员禁用 |
| `last_password_change` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 修改密码时更新，早于此时间签发的 JWT 自动失效 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |

索引：唯一索引 `username`、`email`、`work_uuid`、`mcp_token`。

#### 1a) `email_verification_codes` — 邮箱验证码表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `BIGSERIAL` | `PRIMARY KEY` | 自增主键 |
| `email` | `VARCHAR(255)` | `NOT NULL` | 归一化小写邮箱 |
| `purpose` | `VARCHAR(24)` | `NOT NULL` | `REGISTER` / `RESET_PASSWORD` / `CHANGE_EMAIL` |
| `user_id` | `INTEGER` | `NULL REFERENCES users(id) ON DELETE CASCADE` | 关联用户（`RESET_PASSWORD`/`CHANGE_EMAIL` 绑定目标用户） |
| `code_hash` | `VARCHAR(64)` | `NOT NULL` | 6 位数字验证码的 HMAC-SHA256 十六进制摘要 |
| `attempts` | `INTEGER` | `NOT NULL DEFAULT 0` | 校验失败次数（达 5 次自动作废） |
| `consumed` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否已消费或作废 |
| `expires_at` | `TIMESTAMPTZ` | `NOT NULL` | 过期时间（默认签发后 10 分钟） |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 签发时间（由 `StorageJanitor` 每小时清理 2 小时前旧记录） |

索引：`ix_email_codes_lookup (email, purpose, created_at)`、`ix_email_codes_expires (expires_at)`。

#### 2) `projects` — 形式化项目表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | `PRIMARY KEY` | 项目唯一标识符（正则 `[a-z0-9][a-z0-9_-]{1,47}`；DTO 全链统一使用 `id`/`projectId`，其 Lake 包名 `lakePackageName = id.replace('-', '_')` 全平台唯一不碰撞） |
| `module_root` | `VARCHAR(64)` | `NOT NULL UNIQUE` | 全局唯一不可变 Lean 根模块名（正则 `^[A-Z][A-Za-z0-9_]{1,47}$`，排除 `Specs`/`Impl`/`Targets`/`Main`/`Test`/`Lean`/`Init`/`Std`/`Lake`/`Mathlib`/`Batteries`/`Aesop`/`Qq`/`ProofWidgets`/`ImportGraph`/`Cli`/`Plausible`/`Archive`/`Counterexamples`；默认由 `slug` 自动派生 PascalCase） |
| `title` | `VARCHAR(256)` | `NOT NULL` | 项目标题 |
| `goal` | `TEXT` | `NOT NULL` | 项目总目标描述 |
| `status` | `VARCHAR(24)` | `NOT NULL DEFAULT 'ACTIVE'` | `ACTIVE` / `COMPLETED` / `ARCHIVED` |
| `lean_toolchain` | `VARCHAR(128)` | `NOT NULL` | 项目固定 `lean-toolchain` 内容（如 `leanprover/lean4:v4.16.0`） |
| `runtime_env_hash` | `CHAR(64)` | `NOT NULL` | 该项目依赖与工具链环境规范 SHA-256 |
| `config` | `JSONB` | `NOT NULL` | `ProjectPolicyConfig`（默认 `maxChildrenPerSplit=32`、`maxSplitDepth=128`、`invalidStatementThreshold=3`、`tooHardThreshold=5`、`deduplicateInvalidBySameUser=false`、`requireTerminalApproval=true`、`autoRollbackGenesis=true`、`requireCardNotes=true`） |
| `head_revision_seq` | `BIGINT` | `NOT NULL DEFAULT 0` | 当前主线按项目单调递增修订序号（`genesisCardId` 动态派生为 `<slug>:GENESIS`，活跃 `TERMINAL` 卡由 `Cards.findActiveTerminal` 实时查询） |
| `head_lean_revision_seq` | `BIGINT` | `NOT NULL DEFAULT 0` | 最近一次修改 Lean 编译集文件的修订序号（文档编辑不递增，避免无谓触发验收重验） |
| `state_version` | `BIGINT` | `NOT NULL DEFAULT 1` | 项目可见状态单调版本号（供 `/api/snapshot` ETag 前置 304 短路） |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 项目创建时间（用于全局项目列表与默认项目解析：按 `ACTIVE → COMPLETED → ARCHIVED`、同状态按 `created_at ASC`、`id ASC` 排序） |
| `git_config` | `JSONB` | `NOT NULL DEFAULT '{}'::jsonb` | `ProjectGitConfig`（单向 Git 镜像开关、默认分支、系统提交用户名/邮箱及多 HTTPS Remote 配置，含仅存库不外泄的 PAT `token`） |
| `git_state` | `JSONB` | `NOT NULL DEFAULT '{}'::jsonb` | `ProjectGitState`（与 `git_config` 分列存储避免竞态：记录 `lastCommittedRevisionSeq`/`lastCommitSha`/`lastCommittedAt`/`lastCommitError` 及各 Remote 独立推送状态 `remoteStates`） |

#### 3) `cards` — 任务表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | `PRIMARY KEY` | 复合主键 `<projectId>:<code>`（对应 `CardId`） |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID（由 `ux_cards_project_code` 最左前缀索引覆盖） |
| `code` | `VARCHAR(64)` | `NOT NULL` | 项目内卡片代号（`GENESIS`、`TERMINAL`、`C01` 等），唯一索引 `(project_id, code)` |
| `title` | `VARCHAR(256)` | `NOT NULL` | 任务标题 |
| `kind` | `VARCHAR(24)` | `NOT NULL DEFAULT 'PROOF'` | `GENESIS` / `TERMINAL` / `MILESTONE`（纵向里程碑切片，仅由 `GENESIS` 通过 `split` 创建，归入 `MS` 组）/ `SPEC` / `PROOF` / `MAINTENANCE`（维护/修复卡，仅管理员可建；前端/筛选分组由 `(kind, code)` 动态派生，`MAINTENANCE` 归入 `M` 组） |
| `status` | `VARCHAR(24)` | `NOT NULL DEFAULT 'READY'` | `PENDING_APPROVAL` / `READY` / `BLOCKED` / `ACTIVE` / `COMPLETED` / `NEEDS_HUMAN_REVIEW` / `ERROR` / `CANCELED` |
| `priority` | `INTEGER` | `NOT NULL DEFAULT 0` | 优先级（越大越优先） |
| `description` | `TEXT` | `NOT NULL DEFAULT ''` | 唯一权威目标、范围与任务卡描述正文 |
| `depends_on` | `JSONB` | `NOT NULL DEFAULT '[]'` | 前置依赖卡片代号列表 `List<String>` |
| `owned_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 允许修改的源码/笔记相对路径列表（普通卡 `src/<ModuleRoot>/Impl/...`、`SPEC` 卡含独占 `src/<ModuleRoot>/Specs/*.lean`、`MAINTENANCE` 卡可由管理员自由指定已有卡 `src/Targets/<Code>.lean`、`src/<ModuleRoot>/Specs/...`、`src/<ModuleRoot>/Impl/...`、`OVERVIEW.md`；均自动附带 `notes/<Code>.tex`） |
| `target_code` | `TEXT` | `NULL` | 锁定目标 Lean 源码文本（权威数据源，验收与虚拟工作区直接从 DB 注入；`targetPath` 派生为 `src/Targets/<Code>.lean`，`notesPaths` 动态派生自 `kind`/`code`） |
| `split_depth` | `INTEGER` | `NOT NULL DEFAULT 0` | 拆卡层级深度（由 `card.splitDepth <= project.maxSplitDepth` 约束） |
| `created_by_split_id` | `UUID` | `NULL` | 若由拆卡产生，记录对应的 `card_splits.id`（拆卡回滚直接据此派生子卡集） |
| `review_summary` | `TEXT` | `NULL` | 最近一次通过验收的范围审查摘要 |
| `completed_by_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 验收完成该卡片的协作者用户 ID（供纯 Exposed DSL 实时排行榜单表聚合） |
| `completed_by_model` | `VARCHAR(128)` | `NULL` | 若完成该卡的会话由内置托管 Agent 驱动（含子卡全绿自动触发的 `AutoDomino` 验收），由 `sessions.agent_model` 快照回填模型 ID；外部 CLI/MCP 为 `NULL`；卡片重开/回滚清空完成信息时同步置 `NULL` |
| `completed_at` | `TIMESTAMPTZ` | `NULL` | 卡片正式完成时间 |
| `completion_duration_ms` | `BIGINT` | `NULL` | 领取会话创建至正式完成的耗时毫秒数 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

索引：`ux_cards_project_code (project_id, code)`、部分复合索引 `ix_cards_completed_by_user (completed_by_user_id, completed_at) WHERE status = 'COMPLETED'`、`ix_cards_completed_at_model (completed_at, completed_by_model) WHERE status = 'COMPLETED'`（`invalidStatementStreak` 由 `card_feedbacks` 按当前 `deduplicateInvalidBySameUser` 策略实时计算，永不漂移；列表查询默认采用轻投影不拉取 `target_code` 正文）。

> **状态计算约定**：`GENESIS` 提交 `TERMINAL` 后先进入 `PENDING_APPROVAL`（若 `requireTerminalApproval=true`）；**依赖满足规则**：任意前置依赖处于 `COMPLETED`、`ERROR` 或 `CANCELED` 即视作该依赖已结清（`CardStatus.isDependencySatisfied()`）。前置依赖存在未结清卡时呈现 `BLOCKED`；前置依赖全部结清且无活跃会话/自动验收占用时由 `refreshBlockedToReady` 自动转为 `READY`；存在活跃会话（`ACTIVE`）或正在执行 `AutoDomino` 自动多米诺验收时为 `ACTIVE`；`TERMINAL` 卡片进入 `COMPLETED` 时自动标记所属 `projects.status = COMPLETED`；不可实现的拆卡子卡标记为 `ERROR`，同次拆卡其他未完成子卡与被驳回/退回 `GENESIS` 的 `TERMINAL` 卡统一标记为 `CANCELED`（不删除、不改写父卡 `dependsOn`），原父卡自动重新可领取。

#### 4) `card_splits` — 拆卡谱系记录表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 拆卡记录 UUID，对应 `SplitId`（仅在 `SPLIT_TYPECHECK` 通过并真正应用时插入） |
| `parent_card_id` | `VARCHAR(128)` | `NOT NULL REFERENCES cards(id)` | 被拆分的父卡（也是该次拆卡子图的唯一汇点，带索引 `card_splits_parent_card_id`；所属项目经 `INNER JOIN cards` 关联，子卡由 `cards.created_by_split_id` 派生） |
| `session_id` | `UUID` | `NULL REFERENCES sessions(id)` | 发起该次拆卡的父卡会话（该会话已 `COMPLETED` 后终态不可变，拆卡回滚状态记录于本表 `status`） |
| `status` | `VARCHAR(24)` | `NOT NULL DEFAULT 'APPLIED'` | `APPLIED` / `ROLLED_BACK` |
| `reduction_files_json` | `JSONB` | `NULL` | Proof-Carrying Split 经内核审计通过后持久化的父卡归约证明内容寻址清单（`Map<String, FileEntry>`，含父卡 `Impl/*.lean` 与可选 `notes/<Parent>.tex`；纳入 `StorageJanitor` Blob GC 根；自动多米诺失败后仍保留供 `CardDetail.splitReductionDraft` 回显） |
| `domino_attempted` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 该次拆卡是否已尝试触发父卡自动多米诺验收（因路径冲突或维护卡互斥暂缓时保持 `FALSE` 以在冲突释放后自动重试；正式入队、子卡作废或候选构建失败后置 `TRUE` 避免死循环） |

#### 5) `card_feedbacks` — 卡片放弃原因、命题错误与回滚历史表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 反馈记录原生 UUID |
| `card_id` | `VARCHAR(128)` | `NOT NULL REFERENCES cards(id)` | 关联任务卡（所属项目通过 `INNER JOIN cards` 推导） |
| `session_id` | `UUID` | `NULL REFERENCES sessions(id) ON DELETE SET NULL` | 关联触发该反馈的会话（`giveup` 时写入，供 `PanelCardSessionItem` 直接返回 `feedbackId`/`feedbackKind`/`feedbackReason`） |
| `by_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 提交用户 |
| `kind` | `VARCHAR(32)` | `NOT NULL` | `GIVE_UP` / `INVALID_STATEMENT` / `ROLLBACK_NOTICE` / `HUMAN_NOTE` |
| `reason` | `VARCHAR(64)` | `NULL` | 枚举分类或简短原因（`INVALID_STATEMENT` / `TOO_HARD` / `OTHER` 等） |
| `message` | `TEXT` | `NOT NULL` | 详细说明与强制提交的命题错误证据 |
| `resolved_by_rollback` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 该条报错计数是否已被清零（仅在卡片验收 `COMPLETED`、`MAINTENANCE` 修复目标、管理员 `reopen` 或父卡 `SPLIT_TYPECHECK` 拆卡时置 `TRUE`；卡片因命题错误终结为 `ERROR`/`CANCELED` 时保持 `FALSE` 以完整保留 `3/3` 计数） |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 记录时间 |

索引：`ix_feedbacks_card_kind_resolved (card_id, kind, resolved_by_rollback)`（左前缀已覆盖 `card_id`；按项目查询通过 `INNER JOIN cards`）。

#### 6) `sessions` — 会话表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 会话 UUID，对应 `SessionId` |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `card_id` | `VARCHAR(128)` | `NOT NULL REFERENCES cards(id)` | 关联任务卡 |
| `user_id` | `INTEGER` | `NOT NULL REFERENCES users(id)` | 持有用户（通过 `X-User-UUID` 绑定） |
| `agent_model` | `VARCHAR(128)` | `NULL` | 若该会话由内置托管 Agent 领取或续跑接管，写入当前 `agent_runs.model`（多次换模型续跑覆盖为最后接管模型）；外部 CLI/MCP 为 `NULL` |
| `state` | `VARCHAR(24)` | `NOT NULL DEFAULT 'ACTIVE'` | `ACTIVE` / `COMPLETED` / `ABORTED`（极简 3 态：唯一活跃态 `ACTIVE`，进入 `COMPLETED` 或 `ABORTED` 后终态不可变） |
| `failure_reason` | `TEXT` | `NULL` | 中止原因（放弃/超时/回滚/管理员强关说明；结构化放弃与命题错误证据统一存于 `card_feedbacks`） |
| `ended_at` | `TIMESTAMPTZ` | `NULL` | 会话进入终态（`COMPLETED` / `ABORTED`）的真实结束时间戳（`ACTIVE` 为 `NULL`，终态一次性写入永不修改），用于计算会话持续时长 `durationMs` |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |

约束与索引（全部紧凑部分索引，绝不膨胀历史终态会话；活跃不活动超时截止时间由 `Sessions.expiresAtById` 纯内存 `ConcurrentHashMap` 维护，零高频写库、重启自动补满一轮宽限期、巡检自动清理）：
- **部分唯一索引**：`ux_sessions_active_card ON sessions (card_id) WHERE state = 'ACTIVE'` —— 数据库层兜底保证同一张任务卡同一时刻最多只有一个活跃会话。
- **部分活跃查询索引**：`ix_sessions_active_project ON sessions (project_id) WHERE state = 'ACTIVE'`、`ix_sessions_active_user ON sessions (user_id) WHERE state = 'ACTIVE'`。
- **按卡历史会话索引**：`ix_sessions_card_created ON sessions (card_id, created_at)` —— 支撑面板侧栏按需拉取单卡全部历史/活跃会话与放弃统计。

#### 7) `session_files` — 实时主线虚拟叠加文件表（零磁盘工作区）

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `UUID` | `PK 1/2 REFERENCES sessions(id) ON DELETE CASCADE` | 所属会话 ID |
| `path` | `VARCHAR(512)` | `PK 2/2` | 相对工作区路径（实时叠加于项目最新主线之上，仅存储与最新主线不同的修改/墓碑或 `scratch/` 文件；改回与主线一致或删除仅叠加文件时直接删行） |
| `blob_sha256` | `CHAR(64)` | `NULL` | 写入或替换后的内容寻址对象哈希（为 `NULL` 即表示覆盖主线同名文件的软删除墓碑，`SessionFileRecord.deleted` 计算派生） |
| `size` | `BIGINT` | `NOT NULL DEFAULT 0` | 文件字节大小 |

#### 8) `jobs` — 统一作业队列与执行表（合并原 `diagnostics` 与 `acceptances`）

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 作业 UUID，对应 `JobId` |
| `session_id` | `UUID` | `NULL REFERENCES sessions(id)` | 所属会话（卡片诊断/验收/预检必填，用户归属直接通过 `LEFT JOIN sessions` 推导；项目级只读重编译校验 `REBUILD` 为 `NULL`） |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id) ON DELETE CASCADE` | 所属项目（`Jobs` 查询以 `LEFT JOIN sessions` 兼容无会话的 `REBUILD` 作业） |
| `kind` | `VARCHAR(24)` | `NOT NULL` | `LEAN` / `CHECK` / `ACCEPTANCE` / `REBUILD` / `SPLIT_TYPECHECK` / `TERMINAL_TYPECHECK` / `REFUTATION_CHECK`（同步 `SOURCE` 预检不入表；调度优先级由 `JobKind.defaultPriority()` 纯函数派生：所有参与读写锁的正式作业 `ACCEPTANCE`/`REBUILD`/`SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK`/`REFUTATION_CHECK = 100`（同级严格按 `created_at` FIFO 防读/写饥饿）`> CHECK/LEAN = 10`；`REBUILD` 与 `ACCEPTANCE` 强制要求 `trusted=TRUE && allow_acceptance=TRUE` 并具备 `canPublishArtifacts()` 产物发布权限，3 类 typecheck 强制要求 `trusted=TRUE && allow_typecheck=TRUE`，并由 `JobDispatcher.runtimeLimitSeconds(...)` 统一在派发与 `reconcileZombieInFlightJobs` 僵尸硬超时（`+120s`）中采用 `acceptanceTimeoutSeconds`） |
| `state` | `VARCHAR(24)` | `NOT NULL DEFAULT 'QUEUED'` | `QUEUED` / `DISPATCHING` / `RUNNING` / `PASSED` / `FAILED` / `RESOURCE_FAILED` / `CANCELLED`（实时执行阶段 `phase` 仅在内存 `JobAttemptProgressTracker` 中维护，终态推导 `FINISHED`、排队推导 `QUEUED`，不落库） |
| `worker_node_id` | `UUID` | `NULL REFERENCES worker_nodes(id)` | 分配到的执行节点（由 `WorkerNodeRecord.allowsJobKind` 按 `trusted`/`allow_diagnostic`/`allow_typecheck`/`allow_acceptance` 强校验） |
| `target_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 需要编译检查的目标文件路径列表 `List<String>` |
| `published_revision_seq` | `BIGINT` | `NULL` | 发布成功后生成的新主线修订序号（`Rev #N`） |
| `payload_json` | `TEXT` | `NULL` | 极简增量载荷：`ACCEPTANCE`/`LEAN`/`CHECK` 为 `PendingSessionJobPayload(review, stagedStubs, dominoSplitId)`，3 类 typecheck 为含 `overlayFiles` 的增量载荷，`REBUILD` 为 `PendingRebuildPayload(clean)`；派发时统一由最新主线 + 增量现拼 Lean 清单，进入终态自动清空 |
| `auto_domino` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否为 Proof-Carrying Split 子卡全绿后自动触发的多米诺验收作业（前端显示紫色「多米诺」胶囊） |
| `attempt` | `INTEGER` | `NOT NULL DEFAULT 1` | 代际尝试计数（`(jobId, attempt)` 防过期/乱序 Worker 回执） |
| `exit_code` | `INTEGER` | `NULL` | 进程退出码 |
| `failure_reason` | `TEXT` | `NULL` | 失败、公理审计未通过或资源错误说明 |
| `duration_ms` / `prepare_ms` / `build_ms` / `audit_ms` | `BIGINT` | `NULL` | 实测总耗时与三阶段耗时（供 `/api/queue-metrics` 单扫窗口 SQL 聚合；完整日志仅存磁盘 `dataDir/jobs/<jobId>.log`） |
| `created_at` / `started_at` / `finished_at` | `TIMESTAMPTZ` | `created_at NOT NULL` | 入队、开始、结束时间 |
| `attempt_history_json` | `JSONB` | `NOT NULL DEFAULT '[]'` | 每次尝试的结构化历史 `List<JobAttemptRecord>`（记录每轮 `attempt`、执行节点、槽位、日志字节区间 `logStartOffset`/`logEndOffset`、起止与分段耗时、失败/重排原因及竖直多步骤进度 `steps: List<JobStepRecord>`；列表投影查询不读取此列以保持低延迟） |

热路径索引（均通过 Exposed 0.61 `JobTable.init {}` 声明）与轻量投影：`ix_jobs_active ON jobs (state, created_at) WHERE state IN ('QUEUED', 'DISPATCHING', 'RUNNING')`、`ix_jobs_active_session ON jobs (session_id) WHERE state IN ('QUEUED', 'DISPATCHING', 'RUNNING')`、`ix_jobs_session_created ON jobs (session_id, created_at)`、`ix_jobs_project_kind_created ON jobs (project_id, kind, created_at)`、`ix_jobs_history_state_kind_finished ON jobs (state, kind, finished_at, id) WHERE finished_at IS NOT NULL`、`ix_jobs_history_project_finished ON jobs (project_id, finished_at, id) WHERE finished_at IS NOT NULL`、`ix_jobs_stats_finished ON jobs (finished_at, state, kind, duration_ms, project_id, session_id) WHERE finished_at IS NOT NULL`、`ix_jobs_domino_passed ON jobs (finished_at, session_id) WHERE state = 'PASSED' AND kind = 'ACCEPTANCE' AND auto_domino = TRUE AND finished_at IS NOT NULL`、`worker_node_id`、`finished_at`；运营/监控/日志/队列/调度轮询统一先走轻量 `JobSummary` 投影查询，避免反序列化 `payload_json` 与 `attempt_history_json`。

#### 9) `worker_nodes` — 计算节点表（含系统内置中央节点与从属节点）

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 节点 UUID，对应 `WorkerNodeId` |
| `owner_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 节点所属用户（系统内置 `central` 为 `NULL`；远程从属节点由打包下载预创建时绑定当前用户） |
| `node_name` | `VARCHAR(64)` | `NOT NULL` | 节点名称（内置中央固定为 `"central"`；远程节点同一用户下未删除节点 `UNIQUE(owner_user_id, node_name) WHERE deleted_at IS NULL`，支持所有者/管理员随时在线或离线修改，不影响连接与运行中作业） |
| `auth_token` | `VARCHAR(64)` | `NULL` | 远程从属节点独立鉴权密钥（`vlw_` + 48 位随机十六进制，192-bit 熵；内置中央为 `NULL`；部分唯一索引 `ux_worker_auth_token ON worker_nodes(auth_token) WHERE auth_token IS NOT NULL AND deleted_at IS NULL`；仅写入下载的 `worker.yaml`，永不暴露于 `/api/monitor` 等只读接口，节点软删后自动吊销） |
| `is_builtin_central` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否为中央服务器内置系统算力节点（不可删除） |
| `enabled` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否启用 Lean 编译调度（远程节点首次连接默认 `FALSE`，上线不自动下载 Lean 工具链；内置中央节点按 `localExecutor.enabled` 初始化；管理员可启停，启用时自动触发工具链预热） |
| `configured_slots` | `INTEGER` | `NOT NULL DEFAULT 1` | 面板可调 Lean 并发槽位数（`>= 1`，首次注册取硬件推荐值） |
| `capacity_json` | `JSONB` | `NOT NULL DEFAULT '{}'` | `WorkerCapacityConfig`（内存比例、宿主机保留内存、CPU 核数/单作业秒数上限、各类暖缓存/Blob/依赖缓存上限与远程产物同步阈值 K），由节点所有者或管理员在线/离线配置并经 `CentralWelcome`/`CentralConfigUpdate` 热下发 |
| `trusted` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 受信任资格开关（内置节点默认 `TRUE`；远程节点默认 `FALSE`，`FALSE` 时禁止开启 `allow_typecheck` 与 `allow_acceptance`） |
| `allow_diagnostic` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | 是否承担普通诊断（`LEAN` / `CHECK`） |
| `allow_typecheck` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否承担拆卡/终检/证伪预检（`SPLIT_TYPECHECK` / `TERMINAL_TYPECHECK` / `REFUTATION_CHECK`，须 `trusted=TRUE`） |
| `allow_acceptance` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否承担正式验收与全量重编译（`ACCEPTANCE` / `REBUILD` 含上传中央缓存，须 `trusted=TRUE`） |
| `allow_agent_sandbox` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否在该节点启用云电脑 Docker 沙箱并向认证用户开放（网页「算力网」在线开关，经 `CentralWelcome`/`CentralConfigUpdate` 实时推送给节点，开启后若宿主机 Docker 可用则自动触发内嵌镜像构建） |
| `agent_sandbox_slots` | `INTEGER` | `NOT NULL DEFAULT 2` | 该节点云电脑沙箱最大并发槽位数（`1..32`，完全由网页「算力网 → 节点配置」弹窗配置并下发至节点） |
| `agent_sandbox_memory_mb` | `INTEGER` | `NOT NULL DEFAULT 1536` | 单云电脑沙箱容器内存上限（`256..32768` MiB，经 `CentralConfigUpdate` 即时下发） |
| `agent_sandbox_cpu_cores` | `DOUBLE PRECISION` | `NOT NULL DEFAULT 1.5` | 单云电脑沙箱容器 CPU 核数上限（`0.25..32.0`，经 `CentralConfigUpdate` 即时下发） |
| `agent_sandbox_pids_limit` | `INTEGER` | `NOT NULL DEFAULT 256` | 单云电脑沙箱容器进程数上限（`64..4096`，经 `CentralConfigUpdate` 即时下发） |
| `prefer_remote_for_diagnostic` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | 内置中央节点策略：存在空闲远程诊断节点时优先派给远程 |
| `ready_envs` | `JSONB` | `NOT NULL DEFAULT '[]'` | 已就绪的 `runtimeEnvHash` 列表（仅当环境集合变化时写库，消除 15s 心跳写风暴；瞬态 `preparingEnvs` 仅存内存 `WorkerRegistry.LiveWorker`） |
| `failed_envs` | `JSONB` | `NOT NULL DEFAULT '{}'` | 预热失败的环境哈希 -> 错误原因映射 |
| `env_versions` | `JSONB` | `NOT NULL DEFAULT '{}'` | 环境哈希 -> `leanToolchain` 版本字符串映射 |
| `remote_address` | `VARCHAR` | `NULL` | 最近连接来源 IP（仅用于监控页按权限脱敏展示） |
| `os_platform` | `VARCHAR(64)` | `NULL` | 节点操作系统与架构（简洁统一格式，如 `Linux x86_64`、`macOS arm64`、`Windows x86_64`） |
| `cpu_cores` / `memory_total_bytes` / `disk_total_bytes` | `INT/BIGINT` | `NULL` | 硬件资源规格 |
| `deleted_at` | `TIMESTAMPTZ` | `NULL` | 软删除时间戳（`DELETE /api/workers/{id}` 仅写入 `deleted_at` 并置 `enabled=false`，保留历史作业、会话与算力贡献归属，同时允许同用户复用同名节点） |

#### 10) `project_manifests` — 分项目当前主线清单表（每项目严格 1 行）

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `project_id` | `VARCHAR(64)` | `PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE` | 所属项目 ID |
| `manifest_json` | `JSONB` | `NOT NULL DEFAULT '{}'` | 当前主线全量文件清单 `Map<String, FileEntry>`（仅保留 HEAD，被替换/删除的旧 Blob 由 `StorageJanitor` 自动回收） |

#### 11) `project_admins` — 分项目管理员授权表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `project_id` | `VARCHAR(64)` | `PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE` | 所管理项目 ID |
| `user_id` | `INTEGER` | `PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE` | 被授予该项目管理权限的用户 ID |
| `granted_by_user_id` | `INTEGER` | `NULL REFERENCES users(id) ON DELETE SET NULL` | 授权人用户 ID |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT CURRENT_TIMESTAMP` | 授权时间 |

- **索引**：联合主键 `(project_id, user_id)` + `ix_project_admins_user ON project_admins (user_id)`，用于登录与鉴权时 $O(1)$ 查询用户管理的项目列表。全局 `Permission.ADMIN` 天然拥有全部项目的管理权限，无需写入本表。

#### 12) `project_revision_snapshots` — 项目不可变修订快照表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `project_id` | `VARCHAR(64)` | `PK 1/2 REFERENCES projects(id) ON DELETE CASCADE` | 所属项目 ID |
| `lean_revision_seq` | `BIGINT` | `PK 2/2` | Lean 修订序号（当上游项目被钉选为依赖或被 Agent 显式请求锁定某修订时通过 `ensureSnapshotInTx` 惰性冻结落库；不再被任何依赖或 `PENDING` 申请传递引用时由 `StorageJanitor` 回收） |
| `module_root` | `VARCHAR(64)` | `NOT NULL` | 该快照时刻的项目 Lean 根模块名 |
| `runtime_env_hash` | `CHAR(64)` | `NOT NULL` | 该快照时刻的外部运行环境哈希 |
| `exported_manifest_json` | `JSONB` | `NOT NULL DEFAULT '{}'` | 该修订时刻剔除 `src/Targets/**`、含导出 1 库 `lakefile.toml` 的不可变 Lean 导出文件清单 |
| `overview_entry_json` | `JSONB` | `NULL` | 该修订时刻的 `OVERVIEW.md` 文件条目（供 `.deps/<depSlug>/OVERVIEW.md` 只读展示） |
| `direct_dependencies_json` | `JSONB` | `NOT NULL DEFAULT '[]'` | 该修订时刻冻结的上游直接依赖钉选列表 `List<PinnedDependencyRef>`（支撑多级传递闭环解析） |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT CURRENT_TIMESTAMP` | 快照创建时间 |

#### 13) `project_dependencies` — 项目间直接依赖关系表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `project_id` | `VARCHAR(64)` | `PK 1/2 REFERENCES projects(id) ON DELETE CASCADE` | 下游依赖方项目 ID |
| `depends_on_project_id` | `VARCHAR(64)` | `PK 2/2 REFERENCES projects(id) ON DELETE RESTRICT` | 上游被依赖项目 ID（支持 `ACTIVE` 与 `COMPLETED`，禁止新增/升级至 `ARCHIVED`） |
| `pinned_lean_revision_seq` | `BIGINT` | `NOT NULL` | 显式钉选的上游 `head_lean_revision_seq`（关联 `project_revision_snapshots`） |
| `created_at` / `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT CURRENT_TIMESTAMP` | 创建与最近钉选升级时间 |

- **索引**：联合主键 `(project_id, depends_on_project_id)` + `ix_project_deps_upstream (depends_on_project_id)`（用于反向查询所有下游项目与 `leanToolchain` 修改锁定）。

#### 14) `project_dependency_requests` — Agent 项目间依赖变更申请表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 申请记录 UUID，对应 `DependencyRequestId` |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id) ON DELETE CASCADE` | 目标下游项目 ID |
| `depends_on_project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id) ON DELETE CASCADE` | 目标上游项目 ID |
| `action` | `VARCHAR(16)` | `NOT NULL` | `ADD` / `UPGRADE` / `REMOVE` |
| `requested_lean_revision_seq` | `BIGINT` | `NULL` | 期望钉选的上游修订序号（`ADD` 可选，缺省由审批时取上游最新；`UPGRADE` 自动解析并冻结目标修订快照；`REMOVE` 为 `NULL`） |
| `applied_lean_revision_seq` | `BIGINT` | `NULL` | 审批通过后实际生效的钉选修订序号 |
| `status` | `VARCHAR(16)` | `NOT NULL DEFAULT 'PENDING'` | `PENDING` / `APPROVED` / `REJECTED` / `CANCELED` |
| `reason` | `TEXT` | `NOT NULL` | Agent 提供的申请理由（至少 10 字符） |
| `requested_by_user_id` | `INTEGER` | `NULL REFERENCES users(id) ON DELETE SET NULL` | 申请发起者（任意认证 Agent 用户，无需活跃会话） |
| `session_id` | `UUID` | `NULL REFERENCES sessions(id) ON DELETE SET NULL` | 可选关联会话 UUID |
| `card_code` | `VARCHAR(64)` | `NULL` | 可选关联卡片代号 |
| `reviewed_by_user_id` | `INTEGER` | `NULL REFERENCES users(id) ON DELETE SET NULL` | 审批管理员用户 ID |
| `review_note` | `TEXT` | `NULL` | 管理员审批意见 |
| `created_at` / `reviewed_at` | `TIMESTAMPTZ` | `created_at NOT NULL` | 提交与审批时间 |

- **索引**：部分唯一索引 `ux_dep_requests_pending ON project_dependency_requests (project_id, depends_on_project_id, action) WHERE status = 'PENDING'`（防止重复提交同类待审申请）+ `ix_dep_requests_project_status (project_id, status, created_at)`。

#### 15) `user_llm_profiles` — 用户加密 LLM 厂商凭证表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `VARCHAR(36)` | `PRIMARY KEY` | 凭证 UUID |
| `user_id` | `INTEGER` | `NOT NULL REFERENCES users(id) ON DELETE CASCADE` | 所属用户（`ix_user_llm_profiles_user`） |
| `name` | `VARCHAR(64)` | `NOT NULL` | 展示名称 |
| `provider` | `VARCHAR(48)` | `NOT NULL` | `pi-ai` 内置 43+ 厂商 ID（如 `openai`、`openai-codex`、`anthropic`、`google`、`deepseek`、`openrouter`、`kimi-coding`、`github-copilot`、`xai` 等）或 4 种自定义中转协议（`custom-openai-responses`/`custom-openai-completions`/`custom-anthropic`/`custom-google`） |
| `auth_type` | `VARCHAR(16)` | `NOT NULL DEFAULT 'API_KEY'` | `API_KEY` 或 `OAUTH`（订阅 OAuth 令牌 JSON 同样加密存入 `api_key_enc`，刷新后经回环回调自动回写） |
| `base_url` | `VARCHAR(512)` | `NULL` | 可选自定义端点（经 `AgentUrlGuard` SSRF 校验） |
| `user_agent` | `VARCHAR(256)` | `NULL` | 可选自定义 HTTP `User-Agent`（经控制字符校验；留空沿用 `pi` 默认，设置后通过 `pi-ai` `ClientIdentity` 覆盖出站 UA 并关闭 `pi` 归属头，前端提供常见 harness 快捷预设） |
| `api_key_enc` | `TEXT` | `NOT NULL` | `v1:<base64(iv12 || ciphertext+tag16)>` AES-256-GCM 密文 |
| `key_hint` | `VARCHAR(32)` | `NOT NULL` | 脱敏前缀/后缀提示（如 `sk-12...abcd`） |
| `created_at` / `updated_at` | `TIMESTAMPTZ` | `NOT NULL` | 创建与更新时间 |

#### 16) `agent_runs` — 内置托管 Agent 运行记录表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `VARCHAR(36)` | `PRIMARY KEY` | 运行 UUID（事件轨迹落盘于 `dataDir/agent-runs/<id>.jsonl`） |
| `user_id` | `INTEGER` | `NOT NULL REFERENCES users(id)` | 发起用户（`ix_agent_runs_user_created`，另有全局分页索引 `ix_agent_runs_created (created_at, id)`） |
| `project_id` | `VARCHAR(64)` | `NULL REFERENCES projects(id)` | 作用域锁定项目（`NULL` 表示全项目全局自动选卡模式，`ix_agent_runs_project_status`） |
| `profile_id` | `VARCHAR(36)` | `NULL` | 使用的 `user_llm_profiles.id` |
| `model` | `VARCHAR(128)` | `NULL` | 本次运行启动时选定的模型 ID |
| `reasoning_effort` | `VARCHAR(16)` | `NULL` | 本次运行启动时选定的思考强度（按模型 `thinkingLevels` 动态联动，`off`/`minimal`/`low`/`medium`/`high`/`xhigh`/`max`） |
| `target_card_code` | `VARCHAR(64)` | `NULL` | 目标或当前执行的卡片代号 |
| `wait_when_idle` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 未指定目标卡/续跑会话时，无可领卡是否挂起进入 `WAITING` 等待新卡并自动恢复 |
| `auto_give_up_on_failure` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | 异常终止/超预算时是否自动放弃仍处于 `ACTIVE` 且无在途正式作业的会话并释放卡片锁（已提交在途验收/拆卡/终检作业的会话永不误伤） |
| `worker_node_id` | `UUID` | `NULL` | 承载云电脑沙箱的计算节点 UUID |
| `sandbox_id` | `VARCHAR(64)` | `NULL` | 沙箱实例标识 |
| `current_session_id` | `UUID` | `NULL` | 中央预领卡或临时 `agt_` 令牌直连 `POST /work/session` 绑定的当前活跃 Voirilean 会话 UUID |
| `status` | `VARCHAR(24)` | `NOT NULL DEFAULT 'QUEUED'` | `QUEUED` / `STARTING` / `RUNNING` / `WAITING` / `COMPLETED` / `STOPPED` / `FAILED` |
| `cards_completed` / `max_cards` | `INTEGER` | `0 / 1` | 已完成卡片数与连续托管上限 |
| `step_count` / `max_steps` | `INTEGER` | `0 / 0` | 累计推理步数与上限（`0` 表示不限） |
| `prompt_tokens` / `completion_tokens` / `cached_tokens` / `cache_write_tokens` / `max_total_tokens` | `BIGINT` | `0 / 0 / 0 / 0 / 0` | 累计未缓存输入 / 输出 / 缓存读取 / 缓存写入 Token（总消耗为四者之和）与总预算上限（`0` 表示不限） |
| `context_tokens` / `context_window` | `INTEGER` | `0 / NULL` | 最近一步瞬时上下文占用 Token 数与模型上下文窗口上限（来自 `pi-ai` 目录，自定义模型为 `NULL`） |
| `max_duration_minutes` / `elapsed_ms` | `INTEGER` / `BIGINT` | `360 / 0` | 累计墙钟时长上限（分钟）与已累计运行毫秒数（跨重启/手动暂停续跑仅扣除真实运行时长） |
| `extra_instruction` | `TEXT` | `NULL` | 启动时附加引导提示词（持久化以供重启/手动接续保留） |
| `rounds_json` | `JSONB` | `NOT NULL DEFAULT '[]'` | 各执行轮次元数据索引（每轮记录 `round`、`projectId`、`cardCode`、`sessionId`、`workerNodeId`、`status`（含中断未闭合态 `INTERRUPTED`）、`.jsonl` 精确字节区间 `[startOffset, endOffset]`、单轮 `stepCount` 与 `totalTokens`） |
| `stop_reason` | `TEXT` | `NULL` | 结束或失败原因（已自动脱敏） |
| `started_at` / `finished_at` / `created_at` | `TIMESTAMPTZ` | `created_at NOT NULL` | 起止与创建时间 |

#### 17) `agent_usage_hourly` — 内置托管 Agent 小时级用量聚合表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `bucket_hour` | `TIMESTAMPTZ` | `PK 1/4` | UTC 整点截断时间戳（`epochSec - epochSec % 3600`），按小时原位累加 |
| `user_id` | `INTEGER` | `PK 2/4 REFERENCES users(id)` | 发起内置托管 Agent 的用户 ID |
| `project_id` | `VARCHAR(64)` | `PK 3/4` | 增量发生时活跃轮次所属项目 ID（无归属项目兜底为空串 `""`） |
| `model` | `VARCHAR(128)` | `PK 4/4` | 模型 ID（无模型兜底为 `"unknown"`） |
| `step_count` | `INTEGER` | `NOT NULL DEFAULT 0` | 该小时内新增的 LLM 推理步数 |
| `prompt_tokens` / `cached_tokens` / `cache_write_tokens` / `completion_tokens` | `BIGINT` | `NOT NULL DEFAULT 0` | 该小时内新增的四分类 Token 增量（由 `AgentRunService.recordUsageDelta` 在步事件与轮次完成两处更新点以纯 Exposed `upsert(..., onUpdate = { ... })` 单调累加，绝不双计且异常静默降级不阻断主流程） |

索引：联合主键 `(bucket_hour, user_id, project_id, model)`、`ix_usage_hourly_user_hour (user_id, bucket_hour)`、`ix_usage_hourly_model_hour (model, bucket_hour)`。

索引与原生 SQL 边界：`worker_nodes` 通过 `WorkerNodeTable.init {}` 声明部分唯一索引 `ux_worker_owner_name (owner_user_id, node_name) WHERE deleted_at IS NULL` 与 `ux_worker_builtin_central`；`StorageJanitor` 在单个 `REPEATABLE READ READ ONLY` 事务中跨 `project_manifests`、`project_revision_snapshots`、`session_files`、`jobs` 读取 MVCC 一致引用快照，并结合 `project_dependencies` 保护被钉选的上游编译产物。原生 SQL 仅用于 PostgreSQL 专有语法（`pg_advisory_xact_lock`、`manifest_json -> ?` 单键/多键直查、`jsonb_each(manifest_json)` Blob 扫描、`PERCENTILE_CONT(0.9)` 窗口聚合与节点吞吐聚合）。

### 5.3 核心状态机

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: POST /work/session\n(PG 事务创建实时叠加会话)
    ACTIVE --> ACTIVE: status / 虚拟文件读写 / check / finish / split\n(在途作业期间由 jobs 表状态豁免超时并防并发作业)
    ACTIVE --> COMPLETED: ACCEPTANCE / SPLIT_TYPECHECK / TERMINAL_TYPECHECK / REFUTATION_CHECK 通过\n(清空 session_files, 更新 card 状态)
    ACTIVE --> ABORTED: giveup / 超时清理 / 上游拆卡或终极卡回滚 / 管理员强关\n(清空 session_files, 释放 card, 写入 failure_reason)
    COMPLETED --> [*]
    ABORTED --> [*]
```

---

## 6. HTTP 与 WebSocket 接口完整规范

### 6.1 通用协议约定

#### 1) 统一 JSON 响应体（复用 `SSubitOBackend` & `SubQuiz` 的 `Response<T>`）

除文件流下载（`application/zip`）与 SSE 事件流（`text/event-stream`）外，**所有 HTTP 接口均返回如下结构**：

```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {}
}
```

失败时 `data` 为 `null`（冲突等需要附加明细的错误可将明细对象放入 `data`，例如冲突文件路径列表），HTTP 状态码与 `code` 字段保持一致。

#### 2) 统一分页结构（复用 `Slice<T>`）

分页查询参数：`begin`（`Long`，默认 `0`，须 $\ge 0$）、`count`（`Int`，默认 `20`，范围 `1..100`）。

```json
{
  "totalSize": 128,
  "begin": 0,
  "count": 20,
  "list": []
}
```

#### 3) 认证方式

| 接口族 | 路由前缀 | 认证方式 | 说明 |
| --- | --- | --- | --- |
| 公开/认证入口 | `/api/auth/**` | 无需认证 | 获取配置、注册、登录 |
| 面板与管理接口 | `/api/user/**`, `/api/workers/**`, `/api/admin/**` | `Authorization: Bearer <jwt>` | 登录用户的 JWT（`/api/user/me` 与 `/api/auth/login` 返回 `canCreateProject` 与 `adminProjectIds`）；`/api/admin/**` 按**全局管理员（`ADMIN`）**、**新建项目权（`ADMIN` 或 `canCreateProject`）**与**项目管理员（`ADMIN` 或对应项目的 `project_admins`）**分权：全局用户管理/计算节点角色仅限全局 `ADMIN`，新建项目允许全局 `ADMIN` 或 `canCreateProject`（非全局管理员建项目自动成为该项目管理员），凡与具体项目相关的配置、文件、卡片、会话强关、作业取消及该项目管理员委派均严格校验全局 `ADMIN` 或本项目管理员；`POST /api/cards/{id}/approve` 仅限全局 `ADMIN` 或本项目管理员审批 |
| 面板观测接口 | `/api/projects`, `/api/projects/{id}/{cards,files,admins,dependencies}`, `/api/cards/{id}/{detail,approval-context}`, `/api/snapshot`, `/api/module`, `/api/module-search`, `/api/document`, `/api/project/doc/raw`, `/api/operations`, `/api/operations/history`, `/api/events`, `/api/monitor`, `/api/leaderboard`, `/api/stats/usage`, `/api/queue-metrics` | 可选 JWT（当 `auth.publicDashboardRead=false` 时强制 JWT；`?token=<jwt>` 仅限 `/api/events` SSE 端点；SSE 在升级前通过 route-scoped 插件拒绝未授权请求返回 `401`；未登录视图自动屏蔽用户 `email` 与节点 `ip`） | 多项目观测与只读项目配置接口（全 `camelCase` DTO；`/api/snapshot` 与 `/api/document` 支持轻量 ETag 预检；`/api/projects/{id}/{cards,files,admins,dependencies}` 与 `/api/cards/{id}/approval-context` 支持所有观测用户只读浏览项目配置、依赖拓扑与申请队列、文件树与待审代码，其中 `files` 仅向当前项目管理员标记 `docs/` `owned=true`，候选用户检索 `admin-candidates` 仍严格限管理员；`/api/cards/{id}/detail` 按需聚合单卡完整会话历史、按原因分类的放弃统计、拆卡血缘与反向下游依赖；`/api/document` 与 `/api/project/doc/raw` 优先解析 `cards.target_code` 权威目标） |
| Agent 工作接口 | `/work/**` | 请求头 `X-User-UUID: <uuid>` + 必填 `X-Voirilean-Workspace-Version: <version>`（`/work/workspace.zip` 豁免版本校验） | 校验用户存在且未禁用、工作区版本与 `system.workspaceVersion` 精确一致（缺省直接返回 `426`）；`/work/session/{id}/**` 额外校验 `session.userId == 当前用户` 并自动刷新会话活动时间 |
| 从属节点信道 | `/ws/worker` | 握手请求头 `X-User-UUID: <uuid>` + `X-Node-Name: <name>` | 校验所属用户存在且未禁用，首帧 `worker.hello` 完成注册 |

#### 4) 标准错误码与 `subStatus` 约定

| HTTP `code` | `subStatus` | 含义 | 典型场景 |
| --- | --- | --- | --- |
| `200` | `0` | 操作成功 | 查询、心跳、读写、状态更新、同步 `SOURCE` 词法预检 |
| `201` | `0` | 创建成功 | 注册、创建会话、创建任务卡 |
| `202` | `0` | 已受理入队 | 提交异步诊断 `check`（`LEAN`/`CHECK`）、提交正式验收 `finish`、提交 `split`/`submit_terminal` |
| `400` | `0` / 细分子码 | 请求参数非法 | 路径包含 `..`、无效枚举、空 `review`、非法 `begin/count` |
| `401` | `0` / `1002` / `1003` | 未认证或凭据无效 | 缺少/失效 JWT（0）、缺少/无效 `X-User-UUID`（1002）、账号密码错误或已禁用（1003） |
| `403` | `2001` / `2002` / `2003` / `2004` | 权限不足 | 非 ADMIN 访问管理接口（2001）、访问他人会话/他人节点（2002）、写入或删除 `ownedPaths` 之外的文件（2003）、邀请码错误或未开放注册（2004） |
| `404` | `0` | 资源不存在 | 任务卡/会话/文件/节点/作业不存在 |
| `409` | `3001`..`3006`, `3008` | 状态或并发冲突 | 用户名重复（3001）、任务卡已被占用或已完成（3002）、前置依赖未完成或文件路径与活跃会话重叠（3003）、会话已进入终态或非预期状态（3004）、同一会话存在未结束的活跃作业（3005）、`replace_file` 匹配次数不符或 `expectedSha256` 过期（3006）、达到并发会话上限（3008） |
| `413` | `0` | 请求体或文件过大 | 超过 `files.maxWriteBytes` |
| `426` | `0` | 工作区版本不一致 | 缺少 `X-Voirilean-Workspace-Version` 或其值 `!= system.workspaceVersion`（无论高于或低于），提示重新下载或自更新工作区 ZIP |
| `429` | `0` | 请求过于频繁 | 触发 `RateLimit` |

---

### 6.2 认证与用户接口（`/api/auth/**` & `/api/user/**`）

#### 1) `GET /api/auth/config` — 获取认证与站点公开配置
- **认证**：无
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "allowSelfRegister": true,
    "inviteCodeRequired": true
  }
}
```

#### 2) `POST /api/auth/email/send-code` — 发送注册或找回密码邮箱验证码
- **认证**：无（受 `RateLimit.EmailSend` 每分钟 6 次 + 同邮箱 60 秒冷却 + 1 小时最多 10 次保护）
- **Request Body**：`{ "email": "alice@example.com", "purpose": "REGISTER" | "RESET_PASSWORD", "inviteCode": "INVITE-2026" }`
  - `REGISTER`：校验开放注册、邀请码有效与邮箱未占用后同步发信（SMTP 失败时自动回滚本条记录不卡冷却）。
  - `RESET_PASSWORD`：检查 `mail` 已配置后，无论邮箱是否已注册均立刻返回统一 `200 OK`（已注册且未禁用账号在后台异步发信），消除时序与枚举泄露。
- **Response (`200`)**：`EmailCodeSentResponse(cooldownSeconds = 60, message)`。

#### 2a) `POST /api/auth/register` — 用户注册（强制邮箱验证码）
- **认证**：无（限流：同 IP 每分钟最多 10 次）
- **Request Body**：
```json
{
  "username": "alice",
  "password": "StrongPassword123",
  "displayName": "Alice",
  "email": "alice@example.com",
  "emailCode": "482913",
  "inviteCode": "INVITE-2026"
}
```
  - `email` 与 `emailCode` 均必填；`displayName` 可选；当 `central.yaml` 中 `auth.inviteCodeEnabled = true` 时 `inviteCode` 必填且须匹配配置的邀请码。消费验证码前先预检用户名与邮箱唯一性，避免冲突浪费有效验证码。
  - 注册成功后自动分配唯一 `workUuid`、`mcpToken` 与默认权限 `USER`。
- **Response (`201`)**：
```json
{
  "code": 201,
  "subStatus": 0,
  "message": "创建成功",
  "data": {
    "token": "eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...",
    "user": {
      "id": 2,
      "username": "alice",
      "displayName": "Alice",
      "email": "alice@example.com",
      "permission": "USER",
      "canCreateProject": false,
      "workUuid": "8d4c7a90-2b3f-4e1a-9f6b-1c8e7d6a5b4c"
    }
  }
}
```
- **典型错误**：`403/2004`（邀请码无效或关闭注册）、`409/3001`（用户名或邮箱已存在）、`400`（用户名/邮箱/验证码/密码不合规）。

#### 3) `POST /api/auth/login` — JWT 登录（支持用户名或邮箱）
- **认证**：无（限流）
- **Request Body**：
```json
{
  "username": "alice 或 alice@example.com",
  "password": "StrongPassword123"
}
```
- **Response (`200`)**：同注册响应 `data`（`token`, `user`）。
- **典型错误**：`401/1003`（用户名/邮箱或密码错误 / 账号已禁用）。

#### 3a) `POST /api/auth/password/reset` — 邮箱验证码重置密码
- **认证**：无（限流）
- **Request Body**：`{ "email": "alice@example.com", "code": "482913", "newPassword": "NewStrongPassword456" }`
- **说明**：核销 `RESET_PASSWORD` 验证码后调用 `users.changePassword` 更新 `last_password_change`，所有旧 JWT 立即全端失效。

#### 4) `GET /api/user/me` & `PATCH /api/user/profile` — 获取资料与修改显示名
- **认证**：JWT Bearer
- **`GET /api/user/me`**：`data` 为 `AuthUser`（含非空 `email`、`workUuid`、`permission`、`activeSessionsCount`、`workerNodesCount`、`adminProjectIds` 与 `mcp: UserMcpProfile(mcpUrl, secretUrl)`）。
- **`PATCH /api/user/profile`**：提交 `{ "displayName": "New Name" }`（1–64 字符），更新展示名称并返回 `AuthUser`。

#### 4a) `POST /api/user/email/send-code` & `POST /api/user/email` — 校验密码并换绑邮箱
- **认证**：JWT Bearer（发码接口挂 `RateLimit.EmailSend`）
- **说明**：均须校验当前登录密码、新邮箱格式与未被他人占用；通过新邮箱 `CHANGE_EMAIL` 验证码核销后原子更新 `users.email`。

#### 5) `POST /api/user/password` — 修改密码
- **认证**：JWT Bearer
- **Request Body**：
```json
{
  "oldPassword": "StrongPassword123",
  "newPassword": "NewStrongPassword456"
}
```
- **Response (`200`)**：更新 `lastPasswordChange` 使旧 Token 失效，并签发并返回新 `token`。

#### 6) `POST /api/user/uuid/reset` — 重置个人工作 UUID
- **认证**：JWT Bearer
- **Request Body**：空或 `{}`
- **说明**：生成新的 `workUuid` 写回数据库；旧 UUID 立即失效，旧 CLI 工作区与使用 `X-User-UUID` 请求头的 MCP 客户端需更新凭据（**不影响算力节点连接与作业**，因算力节点使用独立 `worker_nodes.auth_token`）。
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "workUuid": "c1f39b21-7a4e-4d19-8b11-0f2e3d4c5b6a"
  }
}
```

#### 6a) `POST /api/user/mcp-token/reset` — 独立重置个人 MCP 私密网址密钥
- **认证**：JWT Bearer
- **说明**：重新生成当前用户独立的 256 位 `mcp_token`（不影响 `workUuid`、CLI 工作区与算力节点），旧 `/api/mcp/{token}` 立即返回 `404`，返回 `ResetMcpTokenResponse(mcpToken, secretUrl)`。

#### 7) `GET /api/user/worker-bundle/status` / `POST /api/user/worker-bundle/prepare` / `GET /api/user/worker-bundle.zip` — 算力节点一键打包下载
- **认证**：JWT Bearer（面板右上角「参与协作」弹窗与「从属计算节点」页快捷入口调用）
- **`GET /api/user/worker-bundle/status`**：返回 `WorkerBundleStatusResponse`（`enabled`, `jarAvailable`, `jarSizeBytes`, 自动转换好的 `serverUrl`, 自动去重的 `suggestedNodeName` 及各目标平台 `linux-x64` / `linux-arm64` / `macos-arm64` / `macos-x64` / `windows-x64` / `jar-only` 的 OpenJDK 17 JRE 缓存状态、版本号与估算体积）。
- **`POST /api/user/worker-bundle/prepare?platform=<id>`**：对失败或待准备的平台立即触发后台 OpenJDK 17 JRE 预缓存并返回 `202 Accepted` 及最新状态。
- **`GET /api/user/worker-bundle.zip?platform=<id>&nodeName=<name>`**：先在数据库按 `(ownerUserId, nodeName, deleted_at IS NULL)` 查重并**预创建或复用**节点记录及其独立高熵令牌 `auth_token`（并广播 `workers_changed`），再流式返回统一 `.zip` 归档（`Compression` 插件已排除 `application/zip` 二次压缩；`voirilean.jar` 以 `STORED` 零重压写入；标准化 JRE 通过 `commons-compress` `addRawArchiveEntry` 零重压原样拷贝并保留 POSIX `+x` 权限与符号链接），并在响应头附带 `X-Estimated-Content-Length`（由 `WorkerBundleService.estimateBundleBytes` 预估，且由 `CORS.kt` `exposeHeader` 暴露 `Content-Length` / `Content-Disposition` / `X-Estimated-Content-Length`）；前端 `AccountView` 通过 `ReadableStream` 读取 `/work/workspace.zip` 与 `/api/user/worker-bundle.zip` 响应流，实时渲染下载进度条（已下载/总字节、实时速率、预计剩余时间与取消下载按钮）：
  - **必含**：当前正在运行的服务端 `voirilean.jar`、预填好 `worker.serverUrl`（由 `system.publicBaseUrl` 自动 `https→wss` / `http→ws` 转换并补全 `/ws/worker`）与 `worker.token`（独立 `vlw_...` 节点令牌，不含 `userUuid` 与 `nodeName`）的 `worker.yaml`，以及对应平台的 `README.txt`；
  - **分平台启动脚本（含 `exit 75` 自动更新循环）与内置 OpenJDK 17 JRE**：Windows 平台包仅含 `start.ps1`（UTF-8 BOM，`-workDir (Join-Path $ScriptDir ".")` 兼容盘符根目录）与 `start.cmd`（`chcp 65001`，`-workDir "%SCRIPT_DIR%."` 规避 `%~dp0` 末尾反斜杠转义双引号）及 `jre/`；Linux / macOS 平台包仅含 `start.sh`（POSIX `0755` 权限，同时探测 `jre/bin/java` 与 macOS `jre/Contents/Home/bin/java` 并自动兜底 `chmod +x`）及 `jre/`；`jar-only` 通用精简版不含 `jre/` 并同时打包三套启动脚本。三套脚本统一注入 `VOIRILEAN_WORKER_LAUNCHER=1` 与 `VOIRILEAN_WORKER_JAR`，并在启动循环中监听退出码 `75`：当 Worker 校验并暂存好 `voirilean.jar.new` 后以 `exit 75` 优雅退出，脚本在旧 JVM 彻底释放文件锁与 `.worker.lock` 后备份旧包为 `voirilean.jar.bak`、原子覆盖 `voirilean.jar.new -> voirilean.jar`（Windows 内置防杀软占用重试）并自动重新拉起新版 Worker（非 `75` 退出码则原样退出）。若所选平台 JRE 仍在下载中，返回 `409 Conflict` 并自动续传准备。

---

### 6.3 Agent 工作接口（`/work/**`）

> 所有 `/work/**` 接口必须在请求头携带 `X-User-UUID: <uuid>`；除 `GET /work/workspace.zip` 外，均受 `CheckWorkspaceVersion` 校验，须携带与服务端 `system.workspaceVersion` 一致的 `X-Voirilean-Workspace-Version: <version>`（由工作区 `credentials.json` 自动写入）。
> 所有 `/work/session/{id}/**` 活跃写/查询操作（不含 `GET /job/{jobId}/log`）及异步作业结束时，自动以纯内存 O(1) 方式刷新 `Sessions.expiresAtById[id] = NOW() + inactivityTimeout`（零数据库写入；服务重启后存活 `ACTIVE` 会话自动获得一轮完整宽限窗口）。

#### 0) 工作区下载/原地自更新、环境自检、无会话项目探索与自主建卡接口
- **`GET /work/workspace.zip` — 下载个人工作区 ZIP 包 / 工作区原地自更新（两用接口，豁免 `CheckWorkspaceVersion`）**：
  - **认证**：`X-User-UUID`（`auth-agent`，在 `workRoutes()` 内但显式豁免 `CheckWorkspaceVersion` 版本检查，以便前端「参与协作」弹窗直接使用个人 `workUuid` 无 JWT 下载，且旧版工作区遇到 `426` 时可直接拉包自更新；`401/1002` 不会触发 Web 登录态登出；`userRoutes()` 保持整体 `auth-jwt` 鉴权）。
  - **响应格式**：二进制流 `Content-Type: application/zip`、`Content-Disposition: attachment; filename="voirilean-workspace-<username>.zip"`、`Cache-Control: no-store`。
  - **内容**：始终从 `system.workspaceTemplateDir`（非空，默认 `data/workspaceTemplate`，相对 `workDir` 或绝对路径）读取并打包全部模板文件（自动剔除任何误入模板目录的 `sessions/**`、`downloads/**`、`.voirilean/managed-files.json`、`.voirilean/credentials.json`），动态实时写入个人凭据 `.voirilean/credentials.json`（含当前用户 `workUuid`、中央 `publicBaseUrl` 与跟随 `system.workspaceVersion` 写入的 `workspaceVersion`）。中央启动及每次打包前，若目标模板目录不存在或为空，会自动将 JAR 内置的默认模板（`AGENTS.md`、`CLAUDE.md`、`GEMINI.md`、`README.md`、`.gitignore`、`skills/*/SKILL.md`、`templates/*.example.json`、`scripts/{voirilean.py,vl.sh,vl.ps1}`）原子写入该目录；目录非空时绝不覆盖，管理员可直接在该目录下修改或增删模板文件并立即生效（配合调高 `system.workspaceVersion` 即可提示旧工作区执行自更新）。
  - **工作区 CLI 原地自更新（`bash scripts/vl.sh update` / `.\scripts\vl.ps1 update`）**：
    - 使用 `.voirilean/credentials.json` 中的 `serverUrl` 与 `userUuid` 调用 `GET /work/workspace.zip`（仅携带 `X-User-UUID`）下载至 `.voirilean/` 临时 ZIP；
    - 落盘前执行完整性预检：`Content-Length` 核对、拒绝符号链接/路径穿越/受保护路径写入、校验必需脚本与入站 `.voirilean/credentials.json` 结构；
    - 跳过字节完全一致的未变更文件，对变更文件执行原子写入替换（POSIX 自动维护 `scripts/vl.sh`、`scripts/voirilean.py` 与 `scripts/*.sh` 的 `0755` 权限、普通模板 `0644`、`.voirilean/*` `0600`；Windows 内置 `PermissionError` 短暂重试），**严格保留本地 `sessions/`、`downloads/` 及个人文件**；最后才原子落盘新的 `.voirilean/credentials.json`；
    - 服务端 `426`（`HttpStatus.VersionTooOld`）与 CLI `print_http_error` 均明确引导运行 `bash scripts/vl.sh update`（Windows：`.\scripts\vl.ps1 update`）。
- `GET /work/me[?allProjects=true&includeSessions=true]` — 返回精简 `AgentWhoAmIResponse`（`username`, `displayName`, `permission`, `canCreateProject`, `adminProjectIds`, `activeSessionsCount` 与精简 6 字段 `projects: List<AgentProjectBrief>`（`id`, `moduleRoot`, `title`, `status`, `completedCards`, `totalCards`；默认仅返回 `ACTIVE` 项目且不展开 `activeSessions` 列表，传入 `?allProjects=true` / `?includeSessions=true` 按需展开），彻底避免每次 `doctor` / MCP `whoami` 触发全量 `codeStats`/`buildCache` 聚合与上下文 token 浪费）。
- `GET /work/projects` — 列出全部项目摘要（按 `ACTIVE` 进行中 → `COMPLETED` 完成 → `ARCHIVED` 存档、同状态按 `createdAt` 创建先后与 `id` 升序排列；`ProjectSummary`：`id`, `slug`, `moduleRoot`, `title`, `goal`, `status`, `leanToolchain`, `config`, `headRevisionSeq`, `headLeanRevisionSeq`, `completedCards`, `totalCards`, `activeSessions`, `readyWorkers`, `codeStats`, `createdAt`）。
- `GET /work/project/{projectId}/docs?dir=&recursive=true` — 无会话只读列出项目主线目录/文档（如 `OVERVIEW.md`、`docs/`、`docs/shared/`、`src/<ModuleRoot>/Specs/`、`src/<ModuleRoot>/Impl/`、`src/Targets/` 以及虚拟只读上游依赖目录 `.deps/<depSlug>/`；其中 `docs/shared/` 及内部条目返回 `owned=true`，管理员独占 `docs/` 与 `.deps/` 条目返回 `owned=false`）。
- `GET /work/project/{projectId}/doc?path=OVERVIEW.md&startLine=1&endLine=200` — 无会话只读读取项目 UTF-8 文本文件或上游依赖虚拟只读文件（如 `.deps/<depSlug>/src/<DepModuleRoot>/Specs/...`、`.deps/<depSlug>/OVERVIEW.md`，返回 `projectId`, `path`, `content`, `startLine`, `endLine`, `totalLines`, `truncated`, `sha256`, `size`；对 `src/Targets/<Code>.lean` 优先解析 `cards.target_code` 权威内容，未完成卡亦可直接读取；遇到 `.pdf`/图片等二进制文件拒绝并返回 `400` 指引下载接口）。
- `GET /work/project/{projectId}/dependencies` — 无会话查询当前项目的直接依赖（含 `pinnedLeanRevisionSeq`、`latestLeanRevisionSeq`、`outdated`）、解析后的传递依赖拓扑、被依赖的下游项目列表与待审/历史依赖变更申请队列。
- `POST /work/project/{projectId}/dependency-requests` / `DELETE /work/project/{projectId}/dependency-requests/{reqId}` — **Agent 项目间依赖变更申请接口**：任意已认证 Agent 可在**任意时刻（无需持有活跃会话）**提交 `ADD` / `UPGRADE` / `REMOVE` 申请（`reason` ≥ 10 字符；前置执行无环/菱形版本兼容/外部运行环境一致/非归档校验，重复 `PENDING` 由部分唯一索引拦截返回 `409`），申请人可自主撤回 `PENDING` 申请（查询申请列表直接复用 `GET /work/project/{projectId}/dependencies`）；实际生效须由全局 `ADMIN` 或该项目管理员在治理面板审批通过。
- `GET /work/project/{projectId}/search?q=<query>&limit=60` — 跨项目本地源码与全部已钉选上游依赖的 Lean 声明即时检索（返回 `projectId`, `moduleRoot`, `moduleId`, `path`（依赖项自动带 `.deps/<depSlug>/` 前缀）, `declarationName`, `shortName`, `kind`, `signature`, `line`, `isDependency`）。
- `GET /work/project/{projectId}/doc/download?path=docs/paper.pdf` — 无会话只读下载项目原始二进制或大文档（上限 `maxDocUploadBytes`，供 `vl.sh download` 下载到本地阅读）。
- `POST /work/project/{projectId}/shared-docs`、`POST /work/project/{projectId}/shared-docs/upload`、`POST /work/project/{projectId}/shared-docs/rename`、`DELETE /work/project/{projectId}/shared-docs?path=...&recursive=false` — **Agent 共享资料目录 `docs/shared/` 专用写接口**（受 `RateLimit.WorkWrite` 保护，任意已认证 Agent 可无需领卡随时写入/更新 UTF-8 文本、经 `multipart/form-data` 上传上限 `32 MiB` 的 PDF/二进制文献、重命名或删除 `docs/shared/` 下的文件与子目录；路径严格由 `ProjectDocsService` 锁定在 `docs/shared/` 内，越权操作管理员 `docs/` 返回 `403`，禁止删改 `docs/.keep`、`docs/shared/.keep` 与 `docs/shared` 根目录本身，`ARCHIVED` 项目返回 `409`；所有改动即时提交到项目主线并触发 SSE 刷新，**不推进 `head_lean_revision_seq`** 也不干扰 Lean 构建缓存）。
- `POST /work/cards` — 需全局 `ADMIN` 或目标项目的项目管理员（普通用户或跨项目管理员返回 `403`）：提交 `AdminCreateCardRequest`（支持创建 `PROOF` 证明卡与 `MAINTENANCE` 维护/修复卡，禁止 `GENESIS`/`TERMINAL`/`SPEC`；此外 `MILESTONE` 禁止任何调用方经独立建卡接口创建，统一由 `GENESIS` 通过 `split` 生成；`PROOF` 须提供非空 `targetCode` 与 `src/<ModuleRoot>/Impl/` 路径，`MAINTENANCE` 允许 `targetCode` 留空并走完整 `CardGraphValidator.validateOwnedPaths(..., MAINTENANCE)` 路径白名单与目标卡存在性校验；Agent 协议与 `vl.sh create-card` 明确要求创建 `MAINTENANCE` 卡前必须先行取得用户明确同意），经 `SourceChecks` 校验后原子建卡。

#### 1) `GET /work/card/list` — 分页获取任务列表（摘要）
- **认证**：`X-User-UUID`
- **Query 参数**：
  - `projectId`（可选）：按项目筛选（未传时跨平台全部 `ACTIVE` 项目聚合汇总，按 `priority DESC, projectId ASC, code ASC` 排序分页）
  - `status`（可选，可逗号分隔多值，如 `READY,ACTIVE`）：按任务状态过滤
  - `kind`（可选）：`GENESIS` / `TERMINAL` / `MILESTONE` / `SPEC` / `PROOF` / `MAINTENANCE`
  - `group`（可选）：按卡片派生分组（`ROOT`/`S`/首字母）过滤
  - `readyOnly`（可选，`Boolean`，默认 `false`）：仅返回可立即领取的任务（依赖全完成且无活跃会话且无 `src/<ModuleRoot>/Impl/` 路径冲突）
  - `q`（可选，最长 100 字符）：按 `code` / `title` 模糊搜索
  - `begin`（可选，`Long`，默认 `0`）、`count`（可选，`Int`，默认 `20`，最大 `100`）
- **Response (`200`)**（含 `id`=`<slug>:<code>`、`projectId`、`code`、`kind`、`status`、`targetPath`、`ownedPaths`、`claimable`）。

#### 2) `GET /work/card/{id}` — 获取指定任务的详细信息
- **认证**：`X-User-UUID`
- **Path / Query 参数**：`id`（可为完整 `<slug>:<code>` 或卡片 `code`）；传裸 `code` 时必填 `?projectId=<slug>`（缺失则返回 `400`）。
- **Response (`200`)**：包含 `targetPath`、`targetCode`、`splitDepth`、`createdBySplitId`、`invalidStatementStreak`、`dependsOn`（含状态）、`ownedPaths`、`notesPaths`、`feedbacks`（持久化放弃/命题错误/回滚记录列表）、`claimable`、`unclaimableReason`。
- **典型错误**：`404`（任务卡不存在）。

#### 3) `POST /work/session` — 创建新会话（实时主线虚拟叠加工作区）
- **认证**：`X-User-UUID`
- **Request Body**：
```json
{
  "projectId": "demo",
  "cardId": "C01"
}
```
- **执行流程**：
  1. 在单个 PostgreSQL 事务内加全局领取咨询锁并锁定项目行（`Projects.lockForUpdate`），校验 `X-User-UUID` 对应用户有效且未达 `maxActiveSessionsPerUser` / `maxActiveSessionsGlobal`。
  2. 检查项目为 `ACTIVE`（拒绝 `COMPLETED`/`ARCHIVED`）、任务存在且状态为 `READY`；全部 `dependsOn` 均为 `COMPLETED`；无其他活跃会话占用同一 `cardId` 或与 `ownedPaths` 中 `src/<ModuleRoot>/Impl/` / `src/<ModuleRoot>/Specs/` 文件重叠（辅以部分唯一索引 `ux_sessions_active_card` 兜底）。
  3. 插入 `sessions` 记录（`state = ACTIVE`），**零磁盘拷贝、无需固定 `base_revision_id`**——后续所有文件操作直接将 `session_files` 实时叠加于项目最新主线之上（并自动合成 `.deps/<depSlug>/` 只读上游视图），并更新 `cards.status = ACTIVE`。
- **Response (`201`)**：返回 `sessionId`, `projectId`, `projectModuleRoot`, `cardId`, `cardCode`, `cardTitle`, `cardKind`, `userId`, `username`, `state`, `runtimeEnvHash`, `leanToolchain`, `ownedPaths`, `targetPath`, `targetCode`, `notesPaths`, `feedbacks`, `inactivityTimeoutSeconds`, `expiresAt`, `createdAt`。
- **典型错误**：`404`（任务不存在）、`409/3002`（任务已占用/已完成/待审批 `PENDING_APPROVAL` 或项目已完结/归档）、`409/3003`（前置依赖未完成或实现路径重叠）、`409/3008`（超过并发上限）。

#### 4) `GET /work/session/{id}/status` — 获取会话状态与统一作业列表（兼作活跃续期）
- **认证**：`X-User-UUID`（须为会话持有者；已终态的会话仍允许原持有者只读查询最终结果）
- **Query 参数**：`limit`（可选，`Int`，默认 `20`，最多 `100`，限制返回的 `jobs` 最近条数）
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "sessionId": "550e8400-e29b-41d4-a716-446655440000",
    "projectId": "demo",
    "projectModuleRoot": "Demo",
    "cardId": "demo:C02a",
    "cardCode": "C02a",
    "cardTitle": "中心化法向球面闭包构造",
    "cardKind": "PROOF",
    "userId": 2,
    "username": "alice",
    "state": "ACTIVE",
    "ownedPaths": [
      "src/Demo/Impl/Config/NormalSphereClosure.lean",
      "notes/C02a.tex"
    ],
    "targetPath": "src/Targets/C02a.lean",
    "notesPaths": ["notes/C02a.tex"],
    "changedFiles": [
      "src/Demo/Impl/Config/NormalSphereClosure.lean"
    ],
    "feedbacks": [],
    "expiresAt": "2026-12-03T18:00:00Z",
    "remainingSeconds": 7200,
    "failureReason": null,
    "createdAt": "2026-12-03T15:30:00Z",
    "jobs": [
      {
        "id": "d1000000-0000-4000-8000-000000000001",
        "projectId": "demo",
        "kind": "LEAN",
        "targetPaths": ["src/Demo/Impl/Config/NormalSphereClosure.lean"],
        "state": "PASSED",
        "phase": "FINISHED",
        "workerNodeId": "w1000000-0000-4000-8000-000000000001",
        "workerNodeName": "pc-ubuntu-01",
        "publishedRevisionSeq": null,
        "autoDomino": false,
        "attempt": 1,
        "exitCode": 0,
        "failureReason": null,
        "durationMs": 14230,
        "prepareMs": 1200,
        "buildMs": 13030,
        "auditMs": null,
        "createdAt": "2026-12-03T15:40:00Z",
        "startedAt": "2026-12-03T15:40:02Z",
        "finishedAt": "2026-12-03T15:40:16Z"
      },
      {
        "id": "a1000000-0000-4000-8000-000000000001",
        "projectId": "demo",
        "kind": "ACCEPTANCE",
        "targetPaths": ["src/Targets/C02a.lean"],
        "state": "RUNNING",
        "phase": "FULL_BUILD",
        "workerNodeId": "w2000000-0000-4000-8000-000000000002",
        "workerNodeName": "central-verifier-01",
        "publishedRevisionSeq": null,
        "autoDomino": false,
        "attempt": 1,
        "exitCode": null,
        "failureReason": null,
        "durationMs": null,
        "prepareMs": null,
        "buildMs": null,
        "auditMs": null,
        "createdAt": "2026-12-03T15:55:00Z",
        "startedAt": "2026-12-03T15:55:03Z",
        "finishedAt": null
      }
    ]
  }
}
```

#### 5) `POST /work/session/{id}/giveup` — 结构化放弃会话与「命题错误」计数
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**（可选）：
```json
{
  "reasonType": "INVALID_STATEMENT",
  "reason": "Missing non-degeneracy hypothesis on the Poisson tensor",
  "evidence": "Counterexample with zero bracket contradicts the goal conclusion"
}
```
  - `reasonType`：`TOO_HARD` / `INVALID_STATEMENT` / `OTHER`（默认 `OTHER`）。当为 `INVALID_STATEMENT` 或 `TOO_HARD` 时必须提供 ≥20 字符 `evidence`（否则 `400`）。
- **执行流程**：在 PG 事务内取消该会话在途 `jobs`、更新 `sessions.state = ABORTED`、清空 `session_files`、持久化记录至 `card_feedbacks`；若为 `INVALID_STATEMENT` 则按当前项目 `deduplicateInvalidBySameUser` 策略实时统计未消化反馈计数，达到 `invalidStatementThreshold` 即触发错误回滚；若为 `TOO_HARD`，该卡在 `GET /work/cards` 与托管 Agent 自动选卡中按未消化 `TOO_HARD` 计数升序自动降权，且当 `tooHardThreshold > 0` 并累计达到阈值（默认 `5`，按独立会话计数不去重）时，复用统一回滚路径精准标记 `CANCELED`（不标 `ERROR`、不连坐独立兄弟卡）并向父卡写入含全部卡点依据的 `ROLLBACK_NOTICE` 解锁重拆（`TERMINAL`/根卡转 `NEEDS_HUMAN_REVIEW`），响应返回 `rollbackTriggered: Boolean`、`rolledBackSplitId`、`revertedCardIds` 与 `needsHumanReview`。

#### 5a) `POST /work/session/{id}/split` — 单汇点 DAG 自主拆卡（返回 `202`）
- **认证**：`X-User-UUID`（须为会话持有者；所有协作者均可对已领取卡片执行拆卡，无额外权限开关限制）
- **Request Body**：提交 `children`（每张含 `code`, `title`, `kind`, `priority`, `description`, `dependsOn`, `ownedPaths`, `targetCode`）、`rewireParentDependsOn`、`specFiles`（`src/<ModuleRoot>/Specs/*.lean` 词法禁含禁用词与反向 `import Targets`，且不可与新 `SPEC` 子卡 `ownedPaths` 重叠）与 `stubFiles`（临时桩代码：`src/<ModuleRoot>/Impl/*.lean` 或对应新建 `SPEC` 子卡专属 `src/<ModuleRoot>/Specs/*.lean`，同样严禁 `import Targets`）。
- **卡型与路径规则**：
  - `GENESIS` 允许拆卡，子卡 `kind` 可为 **`MILESTONE`**（纵向阶段里程碑，推荐）或 **`SPEC`**（前置定义卡），且要求尚未生成活跃 `TERMINAL` 卡；
  - `MILESTONE` 与 `SPEC` 父卡可继续拆出 `SPEC` / `PROOF` 子卡（禁止嵌套再拆 `MILESTONE`）；`TERMINAL` / `PROOF` 父卡只允许拆出 `PROOF` 子卡；`MAINTENANCE` 不可拆；
  - `MILESTONE` 使用 `src/<ModuleRoot>/Impl/...` 路径并自动附带 `notes/<Code>.tex`；`SPEC` 卡必须在 `ownedPaths` 声明至少一个 `src/<ModuleRoot>/Specs/*.lean`（可选搭配 `src/<ModuleRoot>/Impl/` 辅助良定义性模块）；任何 `src/<ModuleRoot>/Specs/*.lean` 路径在全项目及主线中严格唯一且不可覆写已存在文件。
- **执行流程**：由 `CardGraphValidator` 校验规模上限（`maxChildrenPerSplit=32`, `maxSplitDepth=10`）、`Specs/` 全局唯一性、并发实现路径互斥与诱导单汇 DAG 无环性后，构造仅含 Lean 编译集的临时清单写入 `jobs` 表（`kind = JobKind.SPLIT_TYPECHECK`，`payload_json` 仅存子卡规格与 `specPaths`/`stubPaths` 路径列表，不含源码全文；此时不提前插入 `card_splits` 行），`JobDispatcher` 在预检阶段对 `stubFiles` 中的 `src/<ModuleRoot>/Impl/` 与对应 `src/<ModuleRoot>/Specs/` 临时桩豁免 `sorry`（**但仍严格执行 `Specs`/`Impl` 禁止反向导入 `Targets` 检查**）。Worker 类型预检通过后在 PG 事务内直接从 `job.manifestFiles` 复用已落盘的 `specFiles` Blob 原子发布主线并写入 `project_revision_snapshots`、插入 `status = APPLIED` 的 `card_splits` 与子卡，将父卡更新为 `BLOCKED` 并完结原会话为 `COMPLETED`（**`stubFiles` 绝不入主线**）；待所有子卡完成后父卡（包括 `GENESIS`）自动恢复 `READY`；响应返回 `typecheckJobId`，无在线匹配 Worker 时附带 `warning`。

#### 5b) `POST /work/session/{id}/submit_terminal` — 完成创世 `GENESIS` 并提交终极卡（返回 `202`）
- **认证**：`X-User-UUID`（仅允许 `kind == GENESIS` 会话持有者调用；禁止对 `GENESIS` 调 `/finish`）
- **Request Body**：提交 `title`, `description`, `ownedPaths`（`src/<ModuleRoot>/Impl/...`）、`specFiles`、`stubFiles`、`targetCode`（锁定目标 `src/Targets/<TERMINAL[-N]>.lean`）与 `review`。
- **执行流程**：先分配目标卡号（`TERMINAL` / `TERMINAL-2` 等）并对实际目标路径做词法检查，提交 `JobKind.TERMINAL_TYPECHECK` 桩类型预检作业（`payload_json` 仅存路径与元数据，不重复存源码文本，响应返回 `typecheckJobId`）；预检通过后在 PG 事务内校验 `specPaths` 未被主线占用并复用 `job.manifestFiles` 原子发布 `src/<ModuleRoot>/Specs/` 并记录快照、创建 `kind = TERMINAL` 卡片（`requireTerminalApproval=true` 时初始为 `PENDING_APPROVAL`，否则为 `READY`）并标记 `GENESIS` 为 `COMPLETED`（记录 `completed_by_user_id`/`completed_at`/`completion_duration_ms`）；无在线匹配 Worker 时响应附带 `warning`。

#### 6) `POST /work/session/{id}/check` — 发起一次诊断
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "kind": "LEAN",
  "path": "src/Demo/Impl/FeatureA.lean"
}
```
  - `kind`：可选，默认当提供 `path` 时为 `LEAN`，不提供 `path` 时为 `CHECK`；`MAINTENANCE` 卡还可附带可选 `stubFiles: Map<String, String>`（仅允许尚不存在于主线和当前会话改动的 `src/<ModuleRoot>/Impl/*.lean` 临时编译桩，用于未完成目标卡 `src/Targets/<Code>.lean` 的类型预检，绝不入主线）；可选值：
    - `SOURCE`：**纯进程内同步执行**（零磁盘写、直接读取内存 `targetCode` 与内容库执行词法禁用词扫描及 `Specs`/`Impl` 反向导入 `Targets` 硬禁令检查），直接返回 HTTP **`200`**，`jobId = null`、`state = "PASSED" | "FAILED"`、`logExcerpt` 含详情（不写 `jobs` 表、不写日志文件、不进入派发队列）；
    - `LEAN`：单文件及导入闭包编译，仅打包 Lean 编译集清单落库 `jobs`（跳过 `regenerateImports`，返回 HTTP `202` 与 `jobId`）；当 `path` 位于 `scratch/*.lean` 时，仅附带该目标草稿文件参与本次单文件编译（仍严格执行 `SourceChecks`，不豁免 `sorry`，且不进入 `CHECK`/`ACCEPTANCE`/构建种子元数据/主线）；
    - `CHECK`：完整构建 + 公理审计诊断（不发布主线），重建 `src/<ModuleRoot>.lean` 与 `test/Test/AxiomAudit.lean` 后打包 Lean 编译集清单落库 `jobs`（返回 HTTP `202` 与 `jobId`）；对 `MAINTENANCE` 卡编辑未完成卡 `src/Targets/<X>.lean` 时采用两阶段验证（先在无桩主线上完成完整构建与公理审计，再叠加临时 `stubFiles` 对未完成目标执行 `lake env lean` 类型检查）。
- **Response (`200` for `SOURCE` / `202` for `LEAN`/`CHECK`)**：异步诊断在 PG 行锁事务内检查并发作业限制并在提交后初始化日志文件；若当前无匹配该项目 `runtimeEnvHash` 的在线诊断节点，依然安全落库 `QUEUED` 返回 `202`，并在 `CheckResponse.warning` 返回明确的排队告警提示。

#### 7) `POST /work/session/{id}/finish` — 发起中央正式验收
- **认证**：`X-User-UUID`（须为会话持有者；禁止对 `GENESIS` 卡调用）
- **Request Body**：`{ "review": "...", "stubFiles": { ... } }`（`stubFiles` 仅 `MAINTENANCE` 维护卡可选提供，用于未完成目标卡 `src/Targets/<Code>.lean` 的第二阶段 Lean 类型预检，绝不入主线）。
- **前置校验**：
  - 全部 `changedFiles` 必须位于 `card.ownedPaths` 内且不能修改 `protectedPaths`（含 `src/<ModuleRoot>.lean`、`.voirilean-deps/`、`.deps/`）；非 `MAINTENANCE` 卡不能修改 `src/Targets/**`、`src/<ModuleRoot>/Specs/**`（`SPEC` 卡除外）或 `OVERVIEW.md`；
  - 若项目启用 `requireCardNotes`（默认 `true`），检查虚拟工作区内 `notes/<Code>.tex` 存在且非空（`MAINTENANCE` 维护卡不强制要求笔记）；
  - 虚拟工作区中的 `src/Targets/<Code>.lean` 直接源于 DB `cards.target_code` 权威注入且禁止写入/删除，且发布前二次核对 `card.targetCode` SHA-256 与送验清单一致；
  - `SourceChecks` 词法检查通过（对本次会话变动文件、卡片目标文件与 `MAINTENANCE` 卡编辑的 `src/Targets/<X>.lean` 增量预检，避免中枢在项目行锁内重扫未改动主线；所有受检文件均严禁 `sorry`/`admit`/`axiom`/`native_decide`/`implemented_by`/`unsafe`，且所有 `src/<ModuleRoot>/{Specs,Impl}/` 文件严禁 `import Targets` / `import Targets.*`）。
- **Response (`202`)**：将当前 `session_files` 叠加至最新主线清单，重生成 `src/<ModuleRoot>.lean` 与 `test/Test/AxiomAudit.lean`，筛选出 **Lean-only 编译集清单** 落库 `jobs`（`kind = ACCEPTANCE`，记录 `targetMainlineRevisionSeq`，返回 `jobId`）并派发至满足 `trusted && allowAcceptance && runtimeEnvHash in readyEnvs` 的算力节点（无在线匹配验收节点时 `FinishResponse.warning` 明确提示）；当 `kind == TERMINAL` 的卡片通过正式验收并发布时，自动将所属项目置为 `COMPLETED`。当 `kind == MAINTENANCE` 卡片通过两阶段正式验收（第一阶段干净主线全量构建 + 公理审计 + 保存暖种子；第二阶段叠加临时 `stubFiles` 编译未完成 `stagedTargets`）时，在单 PG 事务内：主线改动与已完成目标卡的 `src/Targets/<X>.lean` 原子发布至 `project_manifests` 并写入 `project_revision_snapshots`，所有被编辑的 `src/Targets/<X>.lean` 同步写回对应卡片 `X` 的 `cards.target_code` 并记入 `TARGET_REPAIRED` 反馈（若 `X` 原处于 `NEEDS_HUMAN_REVIEW`，自动清理未解决 `INVALID_STATEMENT` 反馈并恢复为 `READY`/`BLOCKED`；未完成目标与临时桩绝不泄露入主线）。

#### 8) `POST /work/session/{id}/list_files` — 列出虚拟工作区指定目录文件
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "path": "src/Demo/Impl/Config",
  "recursive": false,
  "maxDepth": 2
}
```
  - `path`：可选，默认 `""`（工作区根目录）；禁止绝对路径、`..`、反斜杠与隐藏内部目录（`.git`、`.lake`、`.voirilean-deps`），允许只读浏览虚拟目录 `.deps/` 与 `.deps/<depSlug>/...`。数据由「实时最新主线清单 + `session_files` 增量叠加视图 + 内存注入的 `card.targetCode` + 虚拟只读 `.deps/<depSlug>/` 上游快照树（零磁盘写）」合并生成，且目录 `owned` 精准反映其下是否包含可写文件。
  - `recursive`：可选，默认 `false`；`maxDepth`：可选，默认 `1`（最大 `8`）。
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "path": "src/Demo/Impl/Config",
    "truncated": false,
    "entries": [
      {
        "path": "src/Demo/Impl/Config/Basic.lean",
        "name": "Basic.lean",
        "type": "FILE",
        "size": 4821,
        "owned": false
      },
      {
        "path": "src/Demo/Impl/Config/NormalSphereClosure.lean",
        "name": "NormalSphereClosure.lean",
        "type": "FILE",
        "size": 1204,
        "owned": true
      }
    ]
  }
}
```

#### 9) `POST /work/session/{id}/read_file` — 读取虚拟工作区文件内容
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "path": "src/Demo/Impl/Config/NormalSphereClosure.lean",
  "startLine": 1,
  "endLine": 200
}
```
  - 支持读取工作区本地文件与 `.deps/<depSlug>/...` 只读上游依赖文件（后者返回 `owned = false`）。
  - `startLine`（1-based，可选，默认 `1`）、`endLine`（1-based 含端点，可选，默认 `startLine + maxReadLines - 1`）。
- **Response (`200`)**：返回 `path`, `content`, `startLine`, `endLine`, `totalLines`, `truncated`, `size`, `sha256`（单文件 Blob 摘要，用于 `expectedSha256` 乐观锁）, `owned`。

#### 10) `POST /work/session/{id}/write_file` — 写入或创建虚拟工作区文件
- **认证**：`X-User-UUID`（须为会话持有者）
- **权限与状态检查**：
  - `path` 必须匹配当前任务 `ownedPaths` 或位于 `scratch/` 下，且不能命中 `protectedPaths` 或锁定目录 `src/Targets/`（否则返回 `403/2003`）。
  - 会话须处于 `ACTIVE` 状态（终态会话返回 `409/3004`）。
  - 若写入内容 SHA-256 与当前实时主线一致，直接删除对应 `session_files` 行；否则原子落盘 `dataDir/source-store/objects/<ab>/<sha256>` 并 upsert `session_files`。
- **Request Body**：`{ "path", "content", "expectedSha256": null }`（提供 `expectedSha256` 且与当前虚拟文件不符时返回 `409/3006`）。
- **Response (`200`)**：返回 `path`, `created`, `size`, `totalLines`, `sha256`。

#### 11) `POST /work/session/{id}/delete_file` — 删除虚拟工作区文件
- **认证**：`X-User-UUID`（须为会话持有者）
- **权限检查**：仅允许删除 `ownedPaths` 或 `scratch/` 下的文件；若该路径存在于实时主线则在 `session_files` 写入墓碑（`blob_sha256 = NULL`），若仅存在于叠加层则直接删行。
- **Request Body**：`{ "path", "expectedSha256": null }`。
- **Response (`200`)**：`{ "path", "deleted": true }`。

#### 12) `POST /work/session/{id}/replace_file` — 精确替换虚拟工作区文件内容
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：`{ "path", "oldText", "newText", "replaceAll": false, "expectedOccurrences": 1, "expectedSha256": "..." }`
  - `oldText` 不能为空字符串；当 `replaceAll = false` 时默认要求全文恰好出现 `expectedOccurrences`（默认 `1`）次，若实际匹配次数为 `0` 或多于预期则返回 `409/3006` 并在 `data` 中返回实际 `actualOccurrences`，避免静默误改；替换后与实时主线一致时自动删除 `session_files` 行。
- **Response (`200`)**：返回 `path`, `replacements`, `size`, `totalLines`, `sha256`。

#### 13) 作业日志流式读取与取消接口

| 接口 | 说明 | Request / Query | Response `data` |
| --- | --- | --- | --- |
| `GET /work/session/{id}/job/{jobId}/log` | 统一按字节偏移分页读取任意类型作业（`LEAN`/`CHECK`/`ACCEPTANCE`/`SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK`）完整日志（不触发 `touchSession`） | `?offset=0&limit=65536` | `{ "jobId", "state", "phase", "offset", "nextOffset", "eof", "content" }` |
| `POST /work/session/{id}/job/{jobId}/cancel` | 立即取消会话内进行中的作业（`QUEUED`/`DISPATCHING`/`RUNNING`，仅会话持有者或管理员可调）；已派发作业向 Worker 下发 `CentralJobCancel` 强制终止子进程树并释放槽位，并续期活跃会话过期时间、保留暂存修改；终态作业返回 `409` | `{ "reason": "..." }`（可选） | `CancelJobResponse` |

---

### 6.4 面板只读观测与监控接口（`/api/**`，全 `camelCase` 响应，支持 `?projectId=<slug>` 多项目上下文）

| Method & Path | 认证 | 说明 | Response `data` 结构 |
| --- | --- | --- | --- |
| `GET /api/projects` | 依 `publicDashboardRead` | 获取全部可用项目摘要列表（通过 SQL `GROUP BY` 一次性汇总 `completedCards`/`totalCards`/`activeSessions` 与就绪节点数，并统一按 `ACTIVE` 进行中 → `COMPLETED` 完成 → `ARCHIVED` 存档、同状态按 `createdAt` 创建先后排列；`ProjectAdmins` 与前端列表/下拉/命令面板/3D 星系群保持一致） | `{ "projects": List<ProjectSummary> }` |
| `GET /api/projects/{id}/cards?status=...` | 同上 | 轻量拉取指定项目任务卡元数据列表（SQL 仅投影 `code`/`title`/`kind`/`status`/`dependsOn`/`ownedPaths`/`targetPath`/`updatedAt`，剔除 `description`；支持可选 `?status=READY` 等状态过滤供运行台直拉可领取卡，不解析任何 Lean AST 或主线文档） | `List<ProjectCardItem>` |
| `GET /api/cards/{id}/detail?projectId=...` | 同上 | 按需在 `REPEATABLE READ` 只读事务内聚合单卡完整上下文（关系解析采用轻量 9 列 `listGraphNodesByProject` 投影，仅单卡读取完整 `CardRecord`）：全部活跃/历史会话（含 `endedAt`/`durationMs`、单次查询汇总的作业数、最近作业类型/状态与失败原因，未登录自动隐藏 `email`）、按原因拆分的放弃与会话统计（`INVALID_STATEMENT`/`TOO_HARD`/`OTHER`/`TIMED_OUT`/`ROLLED_BACK`/`COMPLETED`）、拆卡父卡与同次拆卡兄弟卡、前后置双向依赖、`ownedPaths` 及完成者/耗时归属 | `PanelCardDetailResponse` |
| `GET /api/sessions/{id}` | 同上 | 按需只读拉取单个会话的完整生命周期详情与按创建时间倒序（最新在上）排列的作业流水线 `jobs`（每条含 `waitMs`/`prepareMs`/`buildMs`/`auditMs`/`durationMs`/`totalMs`、`workerNodeName`/`buildSeedUsed`/`targetPaths`/`failureReason`）；未登录请求自动隐藏 `email` | `PanelSessionDetailResponse` |
| `GET /api/jobs/{id}/detail` | 同上 | 返回内嵌 `job: OpsJobRow` 的作业基本信息及按尝试编号倒序（最新在上）的 `attempts: List<JobAttemptRecord>` 与多步骤进度 `steps: List<JobStepRecord>`（对活跃作业实时合入内存 `JobAttemptProgressTracker` 由 Worker 结构化 `stepUpdates` 驱动的最新进度；仅对外部 `lake build` 输出保留单条 `[cur/tot] Built` 正则，在真实 `Built` 行累加 `builtCount` 并扣除缓存跳过数展示 `builtCount / (builtCount + max(0, tot - cur))`，全命中缓存时隐藏进度条并标注 `全部命中缓存（无需重新编译）`） | `PanelJobDetailResponse` (`job`, `projectTitle`, `targetPaths`, `targetMainlineRevisionSeq`, `attempts`) |
| `GET /api/jobs/{id}/log?offset=&limit=` | 同上 | 供前端「运行台」作业详情抽屉（支持全部或单次尝试区间）与卡片档案流式读取任意历史/进行中作业的完整非截断日志（复用 `JobLogStore.readLogSlice` UTF-8 安全边界对齐；若终态作业的磁盘 `.log` 已被 7 天 GC 清理，返回 `expired=true` 由前端显示「该作业日志已过期清理」） | `JobLogSlice` (`jobId`, `state`, `phase`, `offset`, `nextOffset`, `eof`, `content`, `expired`) |
| `GET /api/snapshot?projectId=...&view=overview\|full&omitModules=0\|1` | 同上（支持 `ETag` 预检 -> `304`） | 先调用轻量 `resolveSnapshotContext`（单次查库 + 与用户身份无关的统一版本号 ETag），`If-None-Match` 命中直接 `304`；`ProgressNode` 严格收敛为渲染 3D 星空/2D 拓扑/清单所需的 8 个最小字段（`id`/`title`/`cardKind`/`status`/`priority`/`splitDepth`/`parentCardCode`/`splitRolledBack`），依赖边仅通过 `edges` 单次下发，彻底移除 `description`/`review`/`feedbacks`/`notes`/`modules`/`dependsOn`/`sessionIds`/`targetPath`/`createdBySplitId`/`invalidStatementStreak`/`completedByUsername`/`completionDurationMs` 与顶层 `sessions`；`omitModules=1` 走独立 `cardGraphCache` 快路径（查 `projects`/`cards` 9 列图投影/`card_splits` 及项目依赖摘要 + O(1) 缓存 `codeStats`，零 manifest 读取、零 Lean 文件索引、零反馈/会话/用户查询）；`omitModules=0` 走独立 `fullSnapshotCache` 按需构建带 `taskIds` 与已发布 `notePaths` 的 `LeanModule` 列表并同步回填 `cardGraphCache` | `Snapshot` |
| `GET /api/module?projectId=...&id={moduleId}` | 同上 | 按需从内容缓存索引单个 Lean 模块的全部声明签名（不触发全量快照重建） | `LeanModule` |
| `GET /api/module-search?projectId=...&q={query}` | 同上 | 基于 `indexLeanCached` 缓存搜索该项目主线 Lean 声明名称与签名 | `{ "ids": [...] }` |
| `GET /api/document?projectId=...&path={relPath}` | 同上（支持前置 `ETag` -> `304`） | 只读阅读该项目主线源码中的 `.lean`/`.tex`/`.md`/`.json` 文件（含 `OVERVIEW.md` 与 `cards.target_code` 权威目标） | `{ "path", "kind", "content", "totalLines", "contentHash" }` |
| `GET /api/project/doc/raw?projectId=...&path=...&download=false` | 同上 | 按原始字节流读取或下载任意文件（含 `docs/` 二进制 PDF/图片与权威 `src/Targets/*.lean`） | Binary / Text Stream |
| `GET /api/operations?projectId=` | 同上 | 实时运行台快照（统一 `camelCase`，与历史作业彻底解耦，避免实时 SSE 刷新时重复扫描历史表）：返回全部排队/运行中作业 `activeJobs`（按 `createdAt ASC` 排序，每条附带 `waitMs`/`prepareMs`/`buildMs`/`auditMs`/`durationMs` 四段耗时与活跃托管 Agent 关联）、全局活跃领取任务 `claims`（精简 `ActiveClaimRow`，按 `createdAt ASC, id ASC` 即已工作时长降序排列，含 `createdAt` 领取时间戳、不含隐私邮箱）、全局非归档项目的可领取卡片 `readyCards: List<ReadyCardRow>`、已结束作业总数 `finishedJobsCount`、近 30s 终态映射 `recentSessionOutcomes` / `recentJobOutcomes`（供前端精准区分完成绿勾与失败/取消/筛选切换）、总槽位 `totalSlots` 及零算力告警 `warnings` | `OperationsSnapshot` |
| `GET /api/operations/history?begin=&count=&projectId=&lane=&state=&domino=&q=` | 同上 | 历史作业服务端筛选与分页接口（纯 Exposed DSL + `call.getPage(50, 200)` + `Query.asSlice` 按 `finishedAt DESC, id DESC` 排序，命中部分复合索引 `ix_jobs_history_state_kind_finished`/`ix_jobs_history_project_finished`）：支持按 `projectId`、`lane`（`all\|acceptance\|typecheck\|diagnostic`，分别对应 `ACCEPTANCE`/`REBUILD`、`SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK`/`REFUTATION_CHECK` 与 `CHECK`/`LEAN`）、`state`（`all\|succeeded\|failed\|cancelled`）、`domino`（`all\|true\|false`，按 `auto_domino` 过滤多米诺/非多米诺）与关键词 `q`（非空时按需 `LEFT JOIN` 卡片/节点/用户表模糊匹配）过滤，仅对本页命中的作业水合节点、用户与卡片摘要 | `Slice<OpsJobRow>` |
| `GET /api/events?projectId=...` | 同上（支持 `?token=<jwt>`） | 类型化 SSE 事件流：推送 4 类事件 + 25s keepalive——`project_changed`（按 `projectId` 过滤）、`jobs_changed`、`workers_changed`（含 `WorkerBundleService` OpenJDK 17 JRE 预热状态变更）与内存直推的 `job_progress`（携带 `jobId`/`attempt`/`phase`/`activeStep*`/`steps`/`hasNewLog`，阶段/步骤/进度变更立即推送，纯日志增量按单作业 300ms 节流 + 350ms 尾包兜底，0 数据库查询）；前端全局共享单条 `EventSource("/api/events")` 连接并按事件原地 patch 进度与触发日志增量拉取，除算力网 15s 遥测曲线刷新外全站零定时轮询 | `text/event-stream` |
| `GET /api/monitor?range=1h\|6h\|24h\|3d[&projectId=<slug>]` | 同上 | 统一算力网遥测与节点控制快照（合并原 `GET /api/workers`）：仅执行 3 次轻量查询（节点表、节点所属用户、活跃作业），返回集群 CPU/内存/磁盘/网络收发（含 `rxBytes`/`txBytes` 周期累计）4 维历史曲线、各节点系统平台 `osPlatform`、所属用户公开名 `ownerUsername`/`ownerDisplayName`（中央内置节点为 `null`）、工具链环境状态（`runtimeMatched`/`readyEnvs`/`preparingEnvs`/`failedEnvs`/`envVersions`）、槽位/容量配额/角色与操作权限（`capacityConfig`/`preferRemoteForDiagnostic`/`canEditSlots`/`canEditRoles`）及 5 字段轻量在途作业 `activeJobs: List<MonitorActiveJob>`（`id`/`projectId`/`cardCode`/`kind`/`phase`）；`ip` 仅向管理员或节点所有者返回 | `MonitorSnapshot` |
| `GET /api/leaderboard?scope=project\|all&projectId=...` | 同上 | 通过 `Cards` 单表纯 Exposed DSL 实时汇总处于 `COMPLETED` 状态的卡片及 `completed_by_user_id` 归属排名（支持按单项目或全平台聚合，不一次性下发任务明细） | `LeaderboardResponse` |
| `GET /api/leaderboard/compute` | 同上 | 全平台算力贡献榜（纯 Exposed DSL，不含内置中央节点，保留已软删节点的历史算力归属）：合并 `jobs INNER JOIN worker_nodes` 按所有者汇总的 Lean 编译次数与耗时，以及 `agent_runs` 按每轮 `workerNodeId` 与已闭合 `[startedAt, finishedAt]` 区间归属的沙箱轮次与时长（排除 `WAITING` 空等与进行中轮次，兼容无轮次时间戳的旧终态运行回退 `elapsedMs`），按总算力时长降序竞争排名 | `ComputeLeaderboardResponse` |
| `GET /api/leaderboard/{userId}/tasks?scope=...&projectId=...&begin=0&count=20` | 同上 | 通过 `Cards` 单表纯 Exposed DSL（`call.getPage` + `Query.asSlice`）懒加载分页查询指定协作者在当前项目或全平台下已完成的卡片清单与耗时明细 | `Slice<LeaderboardTaskItem>` (`totalSize`, `begin`, `count`, `list`) |
| `GET /api/stats/usage?granularity=hour\|day\|week&range=...&endAt=...&tzOffset=...&userId=...&model=...&projectId=...&tableScope=window\|all` | 同上 | 全平台数据统计与 AI 用量看板聚合接口（全纯 Exposed DSL，不返回用户 `email`）：一次性返回不受筛选影响的全平台历史总览 `overview`（含归档项目代码资产、卡片状态分布、`SUM(agent_runs)` 累计 Token/步数/Run、全平台终态作业数/耗时与活跃协作者数）、按客户端 `tzOffset` 对齐零填充的当前/上一等长窗口汇总 `summary`/`prevSummary` 与时间桶序列 `buckets`（涵盖按卡型/多米诺/外部产出、四分类 Token 与 Top 5 模型分桶、作业通过/失败/耗时及拆卡/证伪通过数），以及 `byModel`/`byUser`/`byProject` 明细表（支持 `tableScope=window` 当前窗口或 `tableScope=all` 全部历史，含老 `agent_runs` 跨项目轮次 Token 归属）与可用筛选选项 | `UsageStatsResponse` |
| `GET /api/queue-metrics` | 同上 | 单扫 CTE SQL 汇总 `jobs` 表的 `1h`/`24h`/`168h` 正式/普通排队与执行分位统计（`AVG`/`PERCENTILE_CONT(0.9)`）、实测落库的 `prepareMs`/`buildMs`/`auditMs` 分阶段耗时、单次 Exposed 查询分桶汇总的慢作业榜（`SlowJobEntry` 含 `sessionId` 供卡片档案精确直达单会话）、精简在途摘要（`ActiveJobBrief`）与节点吞吐表现 | `QueueMetricsResponse` |
| `GET /api/projects/{id}/files` / `GET /api/projects/{id}/admins` / `GET /api/projects/{id}/dependencies` / `GET /api/cards/{id}/approval-context` | 同上（遵循 `publicDashboardRead`） | 只读项目配置浏览接口：返回全项目文件树（仅向当前项目管理员标记 `docs/` `owned=true`）、项目管理员与全局管理员公开名单（无 `email`/`workUuid`）、项目间直接/传递/下游依赖与 Agent 变更申请队列、以及 `PENDING_APPROVAL` 终极卡只读审阅上下文 | `List<WorkspaceFileEntry>` / `ProjectAdminListResponse` / `ProjectDependenciesResponse` / `CardApprovalContextResponse` |
| `POST /api/cards/{id}/approve?projectId=...` | JWT（全局 `ADMIN` 或本项目管理员） | 审批或驳回 `PENDING_APPROVAL` 终极卡（驳回在单一 PG 事务内原子回滚至 `GENESIS`） | `CardDetail` |
| `POST /api/jobs/{id}/cancel` | JWT（作业持有者或 `ADMIN`） | 在前端「任务与计算」或「服务器监控」一键取消进行中作业（`QUEUED`/`DISPATCHING`/`RUNNING`），终止 Worker 子进程树释放槽位，取消 `ACCEPTANCE` 时自动将会话退回 `ACTIVE` 并保留暂存修改 | `CancelJobResponse` |

---

### 6.5 从属服务器管理接口（`/api/workers/**`）

> 算力节点列表与实时遥测已统一合并至 `GET /api/monitor?range=1h|6h|24h|3d[&projectId=<slug>]`。`/api/workers/{id}` 仅负责节点写操作：

#### 1) `POST /api/workers/{id}/provision` — 手动触发工具链供给
- `POST /api/workers/{id}/provision`（`ADMIN` 或节点所有者）：指定 `projectId`（或默认全部活跃项目），通过 `JobDispatcher.provisionNode(..., force = true)` 立即重试失败环境并下发 `central.prepare_runtime`（对内置 `central` 节点直接异步调用本地 `ToolchainManager`）。

#### 2) `PATCH /api/workers/{id}` — 统一修改算力节点名称、槽位、容量配额、角色与启停
- **认证**：JWT Bearer
- **权限**：
  - 修改 `nodeName`（节点名称，支持在线或离线修改，纯数据库更新且即时同步在线 `LiveWorker.record` 与面板 SSE，不影响 WS 连接与运行中作业；内置 `central` 不可改名）、`configuredSlots` 与 `capacity`（`WorkerCapacityConfig` 算力配额与本地缓存上限）：**节点所有者（`worker.ownerUserId == loginUser.id`）或 `ADMIN`**（其他人返回 `403/2002`；内置 `central` 仅限 `ADMIN`）。
  - 含 `trusted` / `allowDiagnostic` / `allowTypecheck` / `allowAcceptance` / `preferRemoteForDiagnostic` / `enabled` / `allowAgentSandbox` / `agentSandbox*` 任一角色、沙箱或启停字段：**仅 `ADMIN`**。
- **Request Body**（`UpdateWorkerConfigRequest`，所有字段可选，局部更新）：
```json
{
  "nodeName": "gpu-node-01",
  "configuredSlots": 3,
  "capacity": { "memoryFraction": 0.9, "remoteCacheSyncMinGapModules": 5 },
  "trusted": true,
  "allowDiagnostic": true,
  "allowTypecheck": true,
  "allowAcceptance": true,
  "preferRemoteForDiagnostic": true,
  "enabled": true
}
```
  - 校验：`nodeName` 须匹配 `[A-Za-z0-9_.-]{1,64}` 且同账号未删除节点下唯一（冲突返回 `409`）；`configuredSlots >= 1`、`capacity.validate()`（`memoryFraction` 在 `(0, 1]`，各上限/计数不小于允许最小值，无硬性小上限）；最终 `trusted=false` 时禁止将 `allowTypecheck` 或 `allowAcceptance` 置为 `true`（返回 `400`），显式将 `trusted` 置为 `false` 时自动联动清零 `allowTypecheck` 与 `allowAcceptance`。
  - 落库后若节点在线，中央立即推送 `central.config_update`（含最新 `capacity`，内置节点与远程 Worker 均即时热更新 `ConfigLoader.activeCapacity`；离线节点在下次重连 `central.welcome` 时自动下发）并广播 `workers_changed` SSE 事件；若节点从停用切为启用且在线则自动触发工具链预热。
- **Response (`200`)**：`HttpStatus.OK`。

#### 3) `DELETE /api/workers/{id}` — 删除从属节点记录
- **认证**：JWT Bearer（节点所有者或 `ADMIN`）
- **前置校验**：禁止删除系统内置 `central` 节点；若节点当前在线则先优雅断开 WebSocket 并由 `handleWorkerDisconnected` 回收在途作业，再删除数据库与遥测记录。
- **Response (`200`)**：`HttpStatus.OK`。

---

### 6.6 管理员与项目管理员控制接口（`/api/admin/**`）

> **分权边界**：平台级操作（`GET/PATCH /api/admin/users/**` 全局用户与角色管理、`PATCH /api/workers/{id}` 计算节点角色与启停配置）**仅限全局 `ADMIN`**；`POST /api/admin/projects` 新建项目允许**全局 `ADMIN` 或具备 `canCreateProject` 权限的用户**（非全局管理员新建后自动成为该项目管理员）；凡绑定具体项目的管理操作（以下标注「项目级」的接口，以及 `/api/cards/{id}/approve`、`/api/jobs/{id}/cancel`）均允许**全局 `ADMIN` 或该项目的项目管理员**操作。

| Method & Path | 权限范围 | 功能 | Request Body 示例 | Response `data` |
| --- | --- | --- | --- | --- |
| `POST /api/admin/projects` | 全局 `ADMIN` 或 `canCreateProject` | 初始化并创建新形式化项目（校验全局唯一不可变 `moduleRoot` 与无碰撞 `lakePackageName`；列表查询统一复用 `GET /api/projects`，含双层缓存的 `codeStats`；`OVERVIEW.md` 始终按 `title`/`goal`/`moduleRoot` 自动生成，创建后可通过 `POST /api/admin/projects/{id}/docs` 传入 `path: "OVERVIEW.md"` 编辑；通过结构化 `externalDependencies`（仅允许 `https://` Git 仓库与合法包名/`rev`/`subDir`，不接受自由文本 `lakefileToml` 或 `lakeManifestJson`）由平台确定性生成 2 库 `lakefile.toml`（统一附带 `allowNonModules = true` 与 `[leanOptions]`：`pp.unicode.fun = true`、`autoImplicit = false`）；支持传入初始 `dependencies` 列表并自动合并上游项目已有外部依赖、同时允许在相同 `leanToolchain` 下继续追加额外外部依赖（同名外部包版本须与上游一致），在同一事务内校验环/菱形/工具链与外部依赖超集兼容后自动写入受管 `[[require]]` 块与 `project_dependencies`、在 PG 写 `Revision #1` 快照并自动创建 `GENESIS` 初始卡；支持可选传入初始 `gitConfig` 启用单向 Git 同步镜像；非全局管理员创建项目时在同一事务内自动写入 `project_admins` 成为该项目管理员） | `{ "slug", "moduleRoot", "title", "goal", "leanToolchain", "externalDependencies": [{"name", "git", "rev", "subDir"}], "dependencies": [{"dependsOnProjectId", "pinnedLeanRevisionSeq"}], "docs", "seedFiles", "config": {...}, "gitConfig": {...} }` | `ProjectSummary` (`201`) |
| `PATCH /api/admin/projects/{id}/config` | 项目级 | 在行锁事务内修改项目标题、目标、状态、自治策略（7 项）与工具链（若该项目存在任何入向或出向项目间依赖，尝试修改 `leanToolchain` 将被拒绝返回 `409`） | `{ "requireTerminalApproval": true, ... }` | `ProjectSummary` |
| `POST /api/admin/projects/{id}/dependencies` / `DELETE /api/admin/projects/{id}/dependencies/{depId}?force=false` | 项目级 | 添加或升级钉选项目间依赖（校验上游为 `ACTIVE`/`COMPLETED`、禁止 `ARCHIVED`、外部运行环境哈希与工具链一致、全图无环与传递菱形版本一致；自动同步 `lakefile.toml` 受管 `[[require]]` 块并强制推进 `head_lean_revision_seq` 与记录快照；对上游当前修订执行钉选产物持久化）；移除依赖前扫描本项目中是否存在对 `<DepModuleRoot>` 的静态 `import`（存在且 `force=false` 时返回 `409` 及引用文件清单） | `{ "dependsOnProjectId": "base-lib", "pinnedLeanRevisionSeq": 4 }` | `ProjectDependenciesResponse` |
| `POST /api/admin/projects/{id}/dependency-requests/{reqId}/review` | 项目级 | 审批或驳回 Agent 提交的项目间依赖变更申请（`approved: true` 时在单事务内原子执行对应 `ADD`/`UPGRADE`/`REMOVE` 变更并更新申请为 `APPROVED`，失败则回滚；`approved: false` 标记为 `REJECTED`） | `{ "approved": true, "reviewNote": "...", "overrideLeanRevisionSeq": null, "force": false }` | `ProjectDependencyRequestView` |
| `POST /api/admin/projects/{id}/rebuild` | 项目级 | 一键触发项目级只读全量重编译校验与中央 `.olean` 缓存预热（`JobKind.REBUILD`，支持 `ACTIVE`/`COMPLETED`/`ARCHIVED` 任意项目状态且不改动状态/主线修订号，同项目并发限 1 个活跃重编译否则返回 `409`；在受信任 `trusted && allowAcceptance` 节点执行 `SourceChecks` + `lake build <ModuleRoot>` + 全部 `Targets` + `AxiomAudit.lean`，通过后写入本地已验证种子并回填中央 `build-artifacts/projects/<slug>.json`，若存在同版本依赖快照则自动回填 `pinned/<slug>@<rev>.json`；支持 `clean: true` 跳过本地与中央缓存从零重编；可通过 `POST /api/jobs/{id}/cancel` 取消与 `GET /api/jobs/{id}/log` 实时追踪；`GET /api/projects` 同步返回 `buildCache: ProjectBuildCacheStatus`，服务器控制台同步提供 `project list` 与 `project rebuild <slug\|--all> [--clean]` 命令） | `{ "clean": false }` | `RebuildProjectResponse` (`201`) |
| `POST/DELETE /api/admin/projects/{id}/docs` | 项目级 | 更新项目 `OVERVIEW.md` 或 `docs/` 文本写入/删除（列出全项目文件树统一走 `GET /api/projects/{id}/files`；纯文档变更**不推进 `head_lean_revision_seq`**） | `{ "path": "OVERVIEW.md", "content": "..." }` / `{ "path", "content" }` | `DocMutationResponse` |
| `POST /api/admin/projects/{id}/docs/{upload,rename}` | 项目级 | `multipart/form-data` 二进制/拖拽上传（最大 32 MiB）、文件或目录无损重命名移动；均不推进 `head_lean_revision_seq` | Multipart / `{ "fromPath", "toPath" }` | `DocsBatchUploadResponse` / `DocRenameResponse` |
| `GET/PUT /api/admin/projects/{id}/git` / `POST /api/admin/projects/{id}/git/sync` | 项目级 | 查看（PAT 永不回传明文，仅返 `hasToken`）、保存项目单向 Git 镜像配置（分支、系统用户名/邮箱、多 HTTPS Remote；`token` 留空保留原值、`clearToken=true` 清除；首次启用自动生成完整初始 commit 并异步推送）与手动触发补提交及多 Remote 异步推送 | `ProjectGitConfig` | `ProjectGitView` |
| `POST/DELETE /api/admin/projects/{id}/admins` & `GET /api/admin/projects/{id}/admin-candidates?q=...` | 项目级 | 搜索可授权的活跃普通用户候选（不暴露 `email`/`workUuid`）、按 `userId`/`username` 授予或移除某用户在该项目的项目管理员权限（禁止添加已禁用用户或已是全局 `ADMIN` 的账号；查看管理员列表统一走 `GET /api/projects/{id}/admins`） | `{ "username": "alice" }` / `{ "userId": 2 }` | `ProjectAdminListResponse` / `List<ProjectAdminCandidateView>` |
| `POST /api/admin/cards` | 项目级 | 在指定项目创建任务卡（含 `PROOF`/`SPEC`/`MAINTENANCE` 维护卡；校验调用者具备 `req.projectId` 管理权限） | `{ "projectId", "code", "title", "kind", "dependsOn", "ownedPaths", "targetCode" }` | `CardDetail` (`201`) |
| `POST /api/cards/{id}/approve` | 项目级（全局 `ADMIN` 或本项目管理员） | 审批或驳回 `PENDING_APPROVAL` 终极卡（统一注册于 `Panel.kt`，驳回在单一 PG 事务内回滚至 `GENESIS`；只读上下文 `GET /api/cards/{id}/approval-context` 对面板只读开放） | `{ "approved": true, "reason": "..." }` | `CardDetail` |
| `POST /api/admin/cards/{id}/rollback` | 项目级 | 按目标子卡手动触发树形拆卡回滚、退回 `GENESIS` 或重开（先解析真实所属项目并校验项目管理员权限） | `{ "action": "reopen|rollback_split|rollback_to_genesis", "reason": "..." }` | `AdminCardStateView` |
| `POST /api/admin/cards/{id}/status?projectId=...` | 项目级 | 在面板直接将未完成且非 `GENESIS`/`TERMINAL` 卡片标记为 `ERROR`（完整拆卡级联）或 `CANCELED`（单卡隔离），随后执行出边全作废不动点传播（`propagateDeadOutgoingEdgesInTx`）自动将下游全作废的未完成上游卡标为 `CANCELED` | `{ "status": "ERROR\|CANCELED", "reason": "..." }` | `AdminMarkCardStatusResponse` |
| `GET /api/admin/users?begin=0&count=20` | 全局 `ADMIN` | 分页查看全部用户（含 `email`、`canCreateProject` 与 `adminProjectIds`，**不下发他人 `workUuid`**） | Query | `Slice<AdminUserView>` |
| `PATCH /api/admin/users/{id}` | 全局 `ADMIN` | 修改用户全局角色、禁用/启用、新建项目权限开关，以及管理员兜底直接覆盖 `email` 与重置 `newPassword`（BCrypt 于事务外计算，改密自动刷新 `last_password_change` 吊销旧 JWT；禁止取消最后一个全局 `ADMIN`；禁用用户时断开其在线 Worker） | `{ "permission": "USER", "disabled": false, "canCreateProject": true, "email": "new@example.com", "newPassword": "..." }` | `AdminUserView` |
| `POST /api/admin/mail/test` | 全局 `ADMIN` | 同步发送系统 SMTP 连通性测试邮件，直接回传详细 SMTP 报错以便排查 `central.yaml` `mail` 配置（内嵌于治理页「系统设置 → 系统邮箱」） | `{ "to": "admin@example.com" }` | `null` |
| `GET/PUT /api/admin/settings` | 全局 `ADMIN` | 查看与热更新 `central.yaml` 运维白名单配置（`auth`、`mail`、`system`、`sessions`、`jobs`、`files`、`agent` 含 `webSearch` 与平台统一 `mcpServers`、`logger`；复用现有配置类直接抹除密码/密钥/MCP Header 值/宿主机路径字段并附 `has*`/`clear*` 标记，写入磁盘后即时内存热重载并刷新日志配置，变更 `publicBaseUrl`/`workerBundle` 时广播 `workers_changed`；`ktor`/`serverHost`/`jwt`/`database`/`runtime`/`capacity`/`localExecutor`/宿主机路径/`agent.encryptionKey` 不可读写） | `AdminSettingsView` | `AdminSettingsView` |
| `POST /api/admin/mcp/test` | 全局 `ADMIN` | 经本地 Sidecar (`POST /test-mcp`) 实时测试单个远程 Streamable HTTP MCP 服务器的连通性、延迟与暴露工具列表（未改动的已保存 Header 密钥自动从配置回填） | `McpServerConfig` | `TestMcpServerResponse` |
| `POST /api/admin/sessions/{id}/force_close` | 项目级 | 强制关闭所属管理项目内的异常会话、取消关联活跃作业、清空 `session_files` 并释放卡片 | `{ "reason": "管理员手动释放" }` | `GiveUpResponse` |

---

### 6.7 中央 ↔ 从属服务器 WebSocket 协议（`GET /ws/worker`）

#### 1) 连接与握手认证
- URL：`worker.serverUrl`（由 `WorkerServerUrls.resolveEndpoints` 规范化为 `ws(s)://<authority>[<basePath>]/ws/worker`，同时自动推导出 `http(s)://<authority>[<basePath>]` 供授权 HTTP Blob Pull 使用）
- 握手请求头：
  - `X-Worker-Token: <workerConfig.token>`（必填；由中央按 `worker_nodes.auth_token` 查库定位唯一未软删远程节点并校验其所属用户未被禁用）
- 鉴权失败在 WebSocket 升级后由服务端立即以 `CloseReason.Codes.VIOLATED_POLICY`（`1008`）关闭连接。
- 若同一 `worker_nodes.id` 已有旧活跃连接，先优雅踢下旧连接（Close `4001: Replaced by newer connection`），避免双连接分裂；旧连接 `finally` 清理时以 `WorkerRegistry.unregister(id, live): Boolean` 原子返回值判定，防止覆盖新连接在线状态，并记录对端 `closeReason` 便于排障。

#### 2) 文本帧信封格式（JSON）

所有控制与状态帧均为 UTF-8 JSON Text Frame，由 `sealed interface WorkerFrame` 配合 `wsJson` 自动多态序列化，包含统一判别字段 `type`（去除无消费方的 `ts` 字段）：

##### A. 注册与配置同步

**`worker.hello`（Worker -> Central，连接建立后必发）**：
上报 `protocolVersion`、当前运行 JAR 摘要 `jarSha256`（由 `WorkerSelfUpdate` 基于 `VOIRILEAN_WORKER_JAR` 或 `codeSource` 流式计算）、嵌套多环境就绪快照 `runtime: RuntimeEnvSnapshot`（`readyEnvs`、`preparingEnvs`、`failedEnvs`、`envVersions`）、`hardware`（含 `cpuCores`, `memoryTotalBytes`, `diskTotalBytes`, 可选 `diskFreeBytes`, `recommendedSlots`）、`runningJobIds` 与 `pendingResultJobIds`（断线期间已完工待回传结果 ID）。中央在正式注册前先以 `WorkerBundleService.resolveWorkerJarInfo()` 缓存的当前服务端 JAR SHA-256 比对 `hello.jarSha256`：若不一致，则**不注册进在线调度池**（同时即时对账清理该节点在 DB 中的残留 `DISPATCHING`/`RUNNING` 作业），立即下发 `central.update_required` 并正常关闭 WebSocket；一致时才经 `updateOnHelloById` 刷新节点硬件/环境快照、对账 `runningJobIds ∪ pendingResultJobIds` 并下发 `central.welcome` 唤醒 `JobDispatcher` 派单。

**`central.update_required`（Central -> Worker，握手发现 JAR 哈希不一致时下发）**：
携带 `expectedJarSha256` 与 `jarSizeBytes`。Worker 收到后关闭当前 WebSocket 会话，先经 `dataDir/.last-self-update.txt` 核验 60 秒内是否已对同一哈希退出过（防外层脚本异常导致的死循环重启），随后流式请求 `GET /api/worker/jar`（校验有效未删除节点且所属用户未禁用的 `X-Worker-Token`，不要求节点已在线注册；响应附 `Cache-Control: no-store`，中央 Netty 配置 `responseWriteTimeoutSeconds = 0` + `tcpKeepAlive = true` 且 `Compression` 排除 `application/java-archive` 与 `application/octet-stream`，Worker `KtorClient` 安装 `HttpTimeout`、置 `engine.requestTimeout = 0` 并对 JAR 下载启用 `INFINITE_TIMEOUT_MS` 总时长 + `120s` 静默读超时以兼容低速广域网）写入同目录临时文件、逐字节核验体积与 `SHA-256`，再用当前 Java 17 运行时拉起子进程执行 `java -jar <tmp> -verifyJar` 防变砖预检（必须 `exit 0` 且输出 `VOIRILEAN_JAR_OK`）；全部通过后原子重命名为 `voirilean.jar.new`、取消残留本地子进程，由主循环返回退出码 `75` 交由 `Power.shutdown(75)` 释放 `.worker.lock` 并通知外层启动脚本完成替换重启（任一校验失败则删除临时文件、保持旧 JAR 存活并按退避重试）。

**`central.welcome`（Central -> Worker）**：
下发 `nodeId`、`requiredEnvs: List<RuntimeSourceSpec>`（按 `hardware.diskFreeBytes` 磁盘余量过滤后的各活跃项目 `runtimeEnvHash` + `leanToolchain` + `lakefileToml` + `lakeManifestJson`；若发送失败立即回滚 `preparingEnvs`）、`enabled`、`configuredSlots`、`trusted`、`allowDiagnostic`、`allowTypecheck`、`allowAcceptance`、`heartbeatIntervalSeconds`；Worker 对 `requiredEnvs` 中缺失条目自动触发本地工具链检查/准备。

##### A2. 中央协同工具链自动供给帧
- **`central.prepare_runtime`（Central -> Worker）**：携带 `spec: RuntimeSourceSpec` 与 `force: Boolean = false`（手动 `/api/workers/{id}/provision` 置 `force=true` 绕过 Worker 侧 `autoProvision=false` 开关，且先校验节点在线否则返回 `409`；启用节点时自动下发预热），指示 Worker 在隔离目录 `toolchainsDir` + `packagesDir` 中下载/绑定 `leanToolchain` 并准备依赖包。
- **`worker.runtime_progress`（Worker -> Central）**：上报 `runtimeEnvHash`, `leanToolchain`, `stage`, `message`。
- **`worker.runtime_ready`（Worker -> Central）**：上报就绪环境哈希，中央更新 `worker_nodes.ready_envs` JSONB 并立刻唤醒 `JobDispatcher` 派单、广播 `workers_changed`。
- **`worker.runtime_failed`（Worker -> Central）**：上报 `reason`，中央记录至 `worker_nodes.failed_envs` 并防止频繁盲目重试。

**`central.config_update`（Central -> Worker，面板修改槽位/角色/启停时实时推送）**：
```json
{
  "type": "central.config_update",
  "enabled": true,
  "configuredSlots": 3,
  "trusted": true,
  "allowDiagnostic": true,
  "allowTypecheck": true,
  "allowAcceptance": true
}
```

##### B. 定时心跳与遥测上报

**`worker.heartbeat`（Worker -> Central，默认每 15 秒）**：
采集真实 CPU、内存（Linux 基于 `/proc/meminfo` `MemAvailable` / 容器 cgroup 工作集，不把可回收页缓存算作已用；macOS 基于 `vm_stat` 对齐 `btop` 的 `(Pages active + Pages wired down) * pageSize` 口径）、磁盘与网络流量（Linux 读 `/proc/net/dev`、macOS 读 `netstat -ibn`，剔除回环与虚拟桥接网卡后计算入站/出站字节速率与本周期增量，暂不支持平台回传 `null`）；中央收到心跳后仅更新内存遥测与活跃时间，**仅当 `readyEnvs`/`preparingEnvs`/`failedEnvs`/`envVersions` 与内存快照发生实质变化时才写 PostgreSQL**，消除周期性 DB 写风暴：
```json
{
  "type": "worker.heartbeat",
  "metrics": {
    "cpuPercent": 42.5,
    "memoryUsedBytes": 4037269258,
    "memoryTotalBytes": 15891378176,
    "diskUsedBytes": 214748364800,
    "diskFreeBytes": 322122547200,
    "diskTotalBytes": 536870912000,
    "netRxBytesPerSec": 18432.5,
    "netTxBytesPerSec": 6144.0,
    "netRxDeltaBytes": 276488,
    "netTxDeltaBytes": 92160
  },
  "runningJobIds": ["d1000000-0000-4000-8000-000000000001"],
  "readyEnvs": ["3f9a...c210"],
  "preparingEnvs": [],
  "failedEnvs": {},
  "envVersions": { "3f9a...c210": "leanprover/lean4:v4.16.0" }
}
```

##### C. 作业派发与增量文件同步

**`central.job_assign`（Central -> Worker）**：
仅携带轻量控制元数据（< 1 KiB，不含大体积文件清单，彻底避免大项目阻塞 WebSocket Ping/Pong 导致 `Ping timeout` 断线雪崩）：`jobId`, `attempt`（单调重试代次围栏）, `kind` (`LEAN`/`CHECK`/`ACCEPTANCE`/`SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK`), `projectId`, `moduleRoot`（当前项目固定导出根模块名）, `targetPaths`, `allowSorryPaths`（用于 `SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK` 允许 `stubFiles` 含 `sorry`）, `runtimeEnvHash`（Worker 侧直接经 `ToolchainManager.envVersion(runtimeEnvHash)` 查得工具链版本，不再重复传输 `leanToolchain`）, `forbiddenTokens`, `maxSeconds`, `auditTargetPaths`（`CHECK`/`ACCEPTANCE` 相对主线新增或修改的 `src/**/*.lean` 脏文件集，涉及构建配置变更或 `REBUILD` 时为空以自动回退全量 `AxiomAudit.lean`）, `allowedAxioms`, `depsFingerprint`（传递依赖拓扑的确定性内容指纹，参与本地暖种子与中央产物缓存键）, `forceClean` 及可选 `artifactCacheCompatibilityKey`（当中央 `BuildArtifactStore` 已持有该项目的匹配已验收跨平台编译产物索引时非空）。中央 `WorkerRegistry` 发送帧设 `10s` 超时且在 `sendFrame` 成功后刷新 `pendingAckAt`，避免单连接慢写拖死调度循环；Worker 接单回发 `worker.job_accepted` 后在后台协程经 `GET /api/worker/jobs/{jobId}/manifest`（HTTP gzip 压缩，内置中央节点进程内直读）拉取完整 `JobDispatchManifestDto`（含仅 Lean 编译集的 `manifest`、`stagedTargets`、`stagedStubs` 与拓扑序传递上游依赖 `dependencies: List<AssignedProjectDependency>`）。
  - 当执行任何多目标作业（`CHECK` / `ACCEPTANCE` / `REBUILD` / `SPLIT_TYPECHECK` / `TERMINAL_TYPECHECK` / `REFUTATION_CHECK` 及维护卡 Phase 2 `stagedTargets`）时，统一由 `LeanExecutor.buildWithTargets` 将本次涉及的 `src/Targets/*.lean` 写入临时聚合根 `src/Targets.lean`，与主库/临时桩合并为单次 `lake build <baseMods...> [Targets]`（`ACCEPTANCE`/`CHECK`/`REBUILD` 覆盖全量 `manifest` 目标，`REBUILD` 入队时同步生成最新 `NameHashSet` 版 `AxiomAudit.lean`，预检类仅含本次 `targetPaths` 目标），并统一在编译完成后执行包含 `src/Targets.lean` 及三类审计脚本在内的 SHA-256 完整性校验与对应内核审计：`CHECK`/`ACCEPTANCE` 在 `auditTargetPaths` 非空时走增量 `.olean` 公理审计（`LeanImportsGenerator.generateIncrementalAxiomAuditLean`，合并 `auditTargetPaths ∪ builtModNames`，通过 `Lean.readModuleData` + C++ `Expr.foldConsts` + `CompactedRegion.free` 逐文件扫描脏模块 `.olean`，拦截非内部 `isUnsafe`、未授权 `.axiomInfo` 及 6 个绕过公理/封装名 `sorryAx`/`ofReduceBool`/`ofReduceNat`/`trustCompiler`/`reduceBool`/`reduceNat`，耗时从分钟级降至 2–3 秒、内存 <100 MiB），构建配置变更与 `REBUILD` 保留全量 `AxiomAudit.lean`（`importModules (trustLevel := 0)` + 全图 DFS）作为独立黄金基准，预检类走 `SplitReductionAudit` / `RefutationAudit`；仅 `LEAN` 单文件诊断走 `lake lean`。

**`worker.job_accepted` / `worker.job_rejected`（Worker -> Central）**：
```json
{
  "type": "worker.job_accepted",
  "jobId": "d1000000-0000-4000-8000-000000000001",
  "attempt": 1
}
```
  - 两者均携带 `attempt` 代次围栏，中央严格核验 `ctx.attempt == frame.attempt`（防止迟到的旧 attempt ACK 被误认成新 attempt 已运行而浪费算力；过期 ACK 触发精准 `central.job_cancel`）。
  - 节点接单后在后台协程先拉取 `GET /api/worker/jobs/{jobId}/manifest`，再对比 `blobs/` 缓存仅对缺失 SHA-256 发起批量 HTTP Blob Pull。
  - 若节点因资源不足/槽满/环境不匹配/同作业仍在运行拒单，发送 `worker.job_rejected`（含 `jobId`, `attempt`, `reason`；若 `jobId` 仍在节点 `runningJobIds` 中则明确上报 `"Job already running on worker"` 而非误报 `"All slots are busy"`），中央在收到重复运行拒单时保留 `trackedJobs[jobId].cancelling=true` 并补发 `central.job_cancel`，避免 0ms 原地乒乓重派。

**节点级统一数据面同步与批量拉取（Worker -> Central，`WorkerSyncCoordinator` + `POST /api/worker/blobs/batch` & `POST /api/worker/artifacts/blobs/batch`）**：
所有控制面保持纯 JSON WebSocket 文本帧；源码与已验收编译产物的下载均通过节点级统一调度器 `WorkerSyncCoordinator` 经标准 HTTP POST 批量 ZIP 帧拉取：
- **统一原语 `BlobFetchHub`**：`WorkerEngine` 维护节点级唯一 `WorkerSyncCoordinator`，对源码（`blobCache`）与产物（`artifactBlobCache`）各实例化 1 份 `BlobFetchHub`。同节点多个并发作业或上游依赖水合请求重叠 SHA-256 时共享同一 `CompletableDeferred`（零重复下载），共享默认 3 并发的按需 ZIP 批下载协程池（每批 `<= 256` Blob / `<= 8 MiB` 原始字节）；单作业取消时仅移出自身 waiter，不影响仍在等待的兄弟作业，无剩余 waiter 的未发出条目直接跳过。
- **Manifest 单飞与短缓存**：`WorkerSyncCoordinator.fetchArtifactManifest` 按 `(projectId, depLeanRev)` 对 `GET /api/worker/jobs/{jobId}/artifacts/manifest` 实施单飞合并与 10s 短 TTL 缓存（正式发布前 `forceFresh=true` 绕过缓存），消除同节点多并发作业重复拉取大型产物清单。
- **节点级授权批量接口**：
  - `POST /api/worker/blobs/batch`（源码批量拉取）：携带 `X-Worker-Token`，中央经 `JobDispatcher.readAuthorizedSourceBlobs` 核验全部请求的 `sha256s`（≤512 个 / 响应 ≤64 MiB）均属于该节点当前所有在途作业 `allowedBlobs` 并集，以标准 ZIP（`ArtifactBatchCodec`）返回，Worker 侧逐项 `BlobCache.putVerified` 校验落盘。内置 `central` 节点直接通过进程内回退读 `SourceStore`，零网络传输。
  - `POST /api/worker/artifacts/blobs/batch`（编译产物批量拉取）：同样按节点级授权（`JobDispatcher.readAuthorizedArtifactBlobs` 核验每个 `sha256` 属于该节点在途作业所属项目或其授权上游钉选依赖，复用 `BuildArtifactStore` 15 分钟退役宽限表防晋升期 403 竞态），支持跨作业混批合并；解码侧采用严格受限解压流防压缩炸弹，任何拒绝分支均输出具体告警原因以便排障。

**跨节点已验收编译产物清单与发布（Worker ↔ Central，`BuildArtifactStore` + 标准 ZIP 批量帧）**：
- `GET /api/worker/jobs/{jobId}/artifacts/manifest`（及 `?depProjectId=<slug>&depLeanRev=<seq>`）：任意持有在途作业的节点拉取所属项目当前最新的已验收跨平台产物清单（`VerifiedArtifactManifestDto`）或经 `JobDispatcher` 核验属于 `dependencies` 闭包的上游钉选修订导出产物清单（剔除 `src/Targets/*`）。
- `POST /api/worker/jobs/{jobId}/artifacts/blobs/missing`（**仅限该在途 `ACCEPTANCE`/`REBUILD` 作业的所属在线节点**）：上传前预检接口（单次最多查询 4096 个 SHA-256），返回中央尚未落盘的缺失 Blob 列表以跳过重复传输；对中央已存在的 Blob 在 `touchIfExists` 刷新时间戳的同时先登记进该作业的 `inFlightUploadsByJob` 保护集，避免大项目跨小时上传期间被 `StorageJanitor` 误删。
- `POST /api/worker/jobs/{jobId}/artifacts/blobs`（**仅限该在途 `ACCEPTANCE`/`REBUILD` 作业的所属在线节点**）：按标准 ZIP 压缩帧分批上传与中央现有缓存相比缺失的新产物 Blob（中央逐 Blob 登记进 `inFlightUploadsByJob` 并执行 `putVerified` SHA-256 校验落盘至 `dataDir/build-artifacts/objects/`，与 `SourceStore` 严格物理隔离；上传期间定期向 `worker.job_progress` 输出批次与字节进度日志；`inFlightUploadsByJob` 具备 2 小时无活动自动过期 `IN_FLIGHT_UPLOAD_EXPIRE_MS`，并在 `stageJobArtifacts`/`promoteStagedArtifacts`/`discardStagedArtifacts` 时即时释放，确保 `StorageJanitor` 绝不在上传中途回收在途 Blob）。
- `POST /api/worker/jobs/{jobId}/artifacts/stage`（**仅限该在途 `ACCEPTANCE`/`REBUILD` 作业的所属在线节点**）：暂存本次验收/重编译模块产物清单（常规增量发布支持附带 `baseLeanRevisionSeq` 仅提交变化模块 delta，中央校验 `baseLeanRevisionSeq` 与活跃清单一致后零磁盘 IO 复用未变模块并叠加完整校验的变化模块，若版本失配由 Worker 自动回退全量暂存；全量/变化模块均核验 `attempt`、`portableCompatKey`、每模块 `srcPath`/`sourceSha256` 命中作业 manifest、路径白名单、全部 Blob 存在且尺寸一致并接管 `inFlightUploadsByJob` 引用），**仅在 `JobService.handleAcceptanceResult` / `handleRebuildResult` 正式事务提交 `JobState.PASSED` 后按单调 `leanRevisionSeq` 围栏原子晋升为项目活跃缓存**（若该修订被下游钉选或首次产生快照时同步固化为钉选修订产物；失败/取消立即丢弃暂存并释放 `inFlightUploadsByJob`）。拉取中央缓存时跳过本地暖种子 `seedRes.matchedPaths` 已命中模块，上传前 `BuildArtifactLayout.scanBuildDir` 对未在 `builtPaths` 且磁盘尺寸与 `mtime < buildStartMs - 1s` 匹配活跃清单的老模块直接复用哈希并对变化模块定向扫目录。内置 `central` 节点经 `CentralLocalExecutor` 进程内直调 `JobDispatcher` 同源鉴权方法，零 HTTP 与零冗余落盘。
- **Worker HTTP 瞬态网络重试与连接池治理（`KtorClient` + `WorkerWsClient`）**：`KtorClient` 将 CIO HTTP/1.1 空闲连接保活缩短至 `keepAliveTime = 5s`（不影响 WebSocket 心跳长连），大幅降低复用被反向代理/NAT 静默关闭的陈旧 TLS 套接字的概率；所有 GET JSON 接口自动附带 `Accept-Encoding: gzip` 并解压（覆盖 `GET /api/worker/jobs/{jobId}/manifest` 与 `artifacts/manifest`，压缩比 ~8–10x）；`WorkerWsClient.transport` 的全部幂等 HTTP 端点（`fetchJobManifest`、`fetchSourceBlobs`、`fetchArtifactManifest`、`fetchArtifactBlobs`、`filterMissingArtifactBlobs`、`uploadArtifactBlobs`、`stageVerifiedArtifacts`）统一包裹 3 次退避重试（`250ms` / `750ms`），仅对 `IOException`/`EOFException`、超时、`ClosedReceiveChannelException`/`ClosedSendChannelException`、`Content-Length mismatch` / `prematurely closed` / `Not enough data available` 及 HTTP `502`/`503`/`504` 自动重试，对 `4xx` 与 `CancellationException` 立即失败不重试。

##### D. 进度、日志、结果与取消

**`worker.job_progress`（Worker -> Central，节流每 1~2 秒或阶段变更时发送）**：
```json
{
  "type": "worker.job_progress",
  "jobId": "d1000000-0000-4000-8000-000000000001",
  "phase": "COMPILING",
  "logChunk": "Building Impl.Config.NormalSphereClosure\n"
}
```

**`worker.job_result`（Worker -> Central，终态回执）**：
以 `(jobId, attempt)` 围栏精确校验归属与防乱序覆盖；对于 `CHECK`/`ACCEPTANCE`，直接以 `exitCode == 0 && auditedDeclarations > 0` 判定显式公理审计通过（不再冗余传输 `auditPassed`）：
```json
{
  "type": "worker.job_result",
  "jobId": "d1000000-0000-4000-8000-000000000001",
  "attempt": 1,
  "state": "PASSED",
  "exitCode": 0,
  "runtimeEnvHash": "3f9a...c210",
  "auditedDeclarations": 1482,
  "buildSeedUsed": true,
  "retryable": false,
  "durationMs": 14230,
  "reason": null,
  "prepareMs": 1200,
  "buildMs": 10500,
  "auditMs": 2530
}
```

**`central.job_cancel`（Central -> Worker）与 `worker.cancel_ack`（Worker -> Central）**：
统一经 `WorkerRegistry.cancelJob(nodeId, jobId)` 清理 `JobDispatcher` 在途授权上下文、在 `live.trackedJobs[jobId]` 保留 `cancelling = true` 占位（`JobDispatcher.selectWorker` 自动跳过仍追踪或正在取消同一 `jobId` 的节点，直至收到 `worker.cancel_ack` 或心跳确认退出）并下发取消帧；`WorkerEngine` 收到 `central.job_cancel` 时除登记 `cancelledJobs` 外立即 `cancel()` 对应执行协程（即时打断挂起 HTTP 拉取/上传与子进程等待）并禁止在已取消态下继续写种子或回传陈旧 `worker.job_result`：
```json
{ "type": "central.job_cancel", "jobId": "..." }
{ "type": "worker.cancel_ack", "jobId": "..." }
```

#### 3) 断线恢复与幂等保证
- Worker 进程与执行中的 cgroup 子进程解耦：短暂网络抖动（如数秒闪断）**不会中止**节点正在编译的 Lean 作业；中央在 `handleWorkerDisconnected`（WebSocket 断连或心跳超时，节点删除与用户封禁仍立即重排）为持有在途作业的节点提供 **30 秒重连宽限期（`JobDispatcher.WORKER_DISCONNECT_GRACE_MS = 30_000L`）**（宽限期内 `reconcileZombieInFlightJobs` 不误杀在途作业），若节点在宽限期内重连并通过 `worker.hello.runningJobIds` / `pendingResultJobIds` 对账（`reconcileReconnectedWorker` 取消宽限计时器，且将已确认在跑的 `DISPATCHING` 作业就地晋升为 `RUNNING`），原 `attempt` 无缝继续运行并直接验收，零重排与零算力浪费。
- 仅当节点离线超过 `workerHeartbeatTimeoutSeconds`（默认 45 秒）由中央调用 `live.transport.close(CloseReason(4002, "Heartbeat timeout"))` 关闭僵尸连接（带 3s 优雅关闭上限与强制 `cancel()` 兜底；`WorkerWs` 收帧循环同时校验 `workerRegistry.getLive(record.id) === live`，一旦连接已失步即刻关闭退出），且在额外 30 秒断线宽限期内仍未重连时，中央才将该节点上的未完成作业按 `maxDiagnosticRetries` 自动重排至其他健康节点；客户端 `WorkerWsClient` 在收到服务端关闭/EOF、发送心跳失败或非停机引发的内部 `CancellationException` 时记录明确的 `[WARN]` 日志并按退避策略自动重连；若原节点随后重连并上报旧 `(jobId, attempt)`，中央直接丢弃陈旧结果并返回 `central.job_cancel` 清理孤儿任务，绝不重复发布。

### 6.8 内置 MCP 服务器协议（`/api/mcp` 与 `/api/mcp/{token}`，零 OAuth / 零新增配置）

中央服务器在既有 Ktor 进程内直接提供无状态 Streamable HTTP（JSON-RPC 2.0）MCP 服务端，**不引入第三方 MCP SDK、不新增数据库表、不改动 `central.yaml`（`configVersion` 保持 `2`）、不改动 `CORS.kt`/`Static.kt`**，统一挂接 `RateLimit.WorkWrite` 限流：

- **双入口认证**：
  - **`/api/mcp`**（面向 Claude Code / Cursor / Antigravity / Codex 等 Coding Agent）：通过请求头 `X-User-UUID: <workUuid>` 或 `Authorization: Bearer <workUuid>` 鉴权，缺失或无效返回 `401`（附 `WWW-Authenticate: Bearer realm="Voirilean MCP"`）；
  - **`/api/mcp/{token}`**（路径密钥直连）：使用 `users.mcp_token` 独立 256 位随机密钥做常量时间比对，同时提供 `GET /api/mcp/{token}/raw?projectId=...&path=...&download=false`（复用 `/api/project/doc/raw` 原始文件响应逻辑并附加 `Cache-Control: private, no-store`）；非法路径、裸 `/api/mcp/` 或多余子路径统一返回 `404` + `Cache-Control: no-store`。
- **探活与 JSON-RPC 2.0**：鉴权后 `HEAD` 与非 SSE `GET` 返回 `200 ready`（`Cache-Control: no-store`、`Vary: Accept`），SSE `GET` 返回 `405`，`DELETE` 返回 `204`；`POST` 支持 `initialize`（`2025-06-18`/`2025-03-26`/`2024-11-05` + Voirilean 规则 `instructions`）、`notifications/*`（`202`）、`ping`、`tools/{list,call}`、`resources/{list,read}`（直接暴露 `WorkspaceZipBuilder` 模板中的 `.md`/`.json` 指南为 `voirilean://guide/<path>`，拒绝 `scripts/` 与路径穿越）。
- **19 个精简工具与分级注解**：
  - **16 个低风险工具**（`readOnlyHint=true, destructiveHint=false, idempotentHint=true`，同时适用于 `/api/mcp` 与 `/api/mcp/{token}`，避免在受中央沙箱保护的证明循环中反复弹窗确认）：5 个支持 `batch_read`（1~10 并发、`Semaphore(4)`）的只读工具（`whoami`、`read_guide`、`project_read`、`card_read`、`session_read`，其中 `project_read(action="READ_DOC")` 与 `session_read(action="READ_FILE")` 读取 `docs/` 二进制或超大文件时返回 `{ projectId, path, binary: true, size, sha256, downloadUrl }`——`publicDashboardRead=true` 指向 `/api/project/doc/raw`，`false` 指向 `/api/mcp/{token}/raw`）、`batch_read`、`read_job_log`（支持 `wait_seconds <= 25` 等待终态/EOF/缓冲满并附带 `JobAttemptProgressTracker` 实时步骤进度与终态失败原因），以及 9 个受中央 `ownedPaths`/公理审计保护的日常证明工具（`start_session`、`edit_workspace`、`submit_check`、`submit_finish`、`submit_split`、`submit_terminal`、`submit_refutation`、`cancel_job`、`giveup_session`；其中 `spec_files` / `stub_files` / `reduction_files` 统一采用 `[{ "path": "...", "content": "..." }]` 数组 Schema，避免 `additionalProperties` 动态路径键在 Gemini/OpenAI Strict Mode 等跨模型工具调用解析中被误加引号或拒收）；
  - **3 个敏感/跨卡/公共区工具保留真实非只读注解（`readOnlyHint=false`）**：`create_card`（`destructiveHint=false`）、`manage_shared_docs`（`WRITE`/`RENAME`/`DELETE`，`destructiveHint=true`）与 `manage_dependencies`（`SUBMIT`/`CANCEL`，`destructiveHint=true`）。

### 6.9 内置托管 Agent 接口、临时 `agt_` 令牌直连与回环回调（`/api/agent/**`）

- **用户接口（`/api/agent/**`，运行列表/详情/轨迹遵循 `publicDashboardRead` 全局只读开放，账号配置与停止/插话/续跑严格 `auth-jwt` 仅本人可操作）**：
  - `GET /api/agent/providers`：返回 `pi-ai` 内置 43+ 厂商与 4 种自定义中转协议目录（含内置模型列表、按模型动态导出的 `thinkingLevels` 思考档位与 OAuth 能力标记，中央缓存 10 分钟）；
  - `GET/POST /api/agent/profiles`、`PUT/DELETE /api/agent/profiles/{id}`、`POST /api/agent/profiles/test`：管理加密**厂商账号凭据**（仅绑定厂商、鉴权类型、加密凭据与可选 Base URL，不绑死模型与思考强度）并经本地 Sidecar 测试联通性与延迟；
  - `POST /api/agent/oauth/start`、`GET /api/agent/oauth/{flowId}`、`POST /api/agent/oauth/{flowId}/{input,cancel}`：基于 `pi-ai` 原生 `AuthInteraction` 的统一 OAuth 登录（自动优先 Device Code 流程，兼容 OpenAI ChatGPT Plus/Pro `openai-codex`、GitHub Copilot、Kimi Code 等，同时支持手动粘贴回调码流程），完成后直接加密入库不向浏览器暴露令牌；
  - `GET /api/agent/sandboxes`：返回所有在线且已启用 `allowAgentSandbox=true` 且 Docker 后端就绪的云电脑节点及其剩余槽位（全员可用，由管理员在「算力网」统一开关与调整槽位）；
  - `GET /api/agent/runs?begin=&count=&onlyMine=&status=&sort=&projectId=&q=`、`GET /api/agent/runs/{id}`、`GET /api/agent/runs/{id}/events?offset=&before=&limit=&round=`：遵循 `publicDashboardRead` 面向全局只读开放（任意面板观众均可围观全部托管 Agent 运行与实时轨迹；列表端点返回 `AgentRunsPageResponse(runs: Slice<AgentRunSummary>, activeCount, totalCount)`，支持服务端 `begin`/`count`（默认 30、上限 100）滚动分页、`onlyMine`、`status`（`all|active|finished`）、`sort`（`finished` 默认按 `finished_at DESC NULLS LAST, created_at DESC` / `started` 按 `created_at DESC`）、`projectId` 筛选与关键词 `q` 模糊搜索，`status=all` 时自动将活跃运行置顶排序；轨迹尾部分页默认返回最新记录，支持 `?before=` 反向翻页加载更早记录、`?offset=` 增量追赶以及 `?round=` 按 `rounds_json` 字节区间 O(1) 隔离单轮轨迹）；
  - `POST /api/agent/runs`（提交运行并返回 `200 OK`，语义为托管任务提交成功；不再区分 `mode` 枚举，直接按是否传入 `targetCardCode`/`resumeSessionId` 决定目标：指定二者之一时强制要求指定项目、`maxCards == 1` 且 `waitWhenIdle == false`，否则返回 `400 BadRequest`；新建、重启自动恢复与手动接续统一收口至单一 `spawnLoop` → `runAgentLoop` 协程循环（`ActiveSandboxBinding.workerNodeId` 仅在实际抢占节点槽位时非空，等待节点期间置 `null` 并通过 `sandboxPickLock` 原子占位防并发超卖）：外层负责对齐未闭合旧轮/领卡/`WAITING` 挂起与预算控制，内层负责单轮沙箱选节点与自愈重试（最多 3 次）——遇到节点断连（30s 宽限后）、容器意外退出或重启初期节点尚未自更新重连时**不误触发 `autoGiveUpOnFailure` 释放会话**，而是轮换 `sandboxId` 与临时 `runToken`（防旧容器脑裂写入）、优先原节点并在不可用时自动故障转移至其他空闲 Docker 节点重建沙箱（若当时暂无可用空闲 Docker 节点，则事件驱动监听 `workers_changed`/`agent_runs_changed` 在每个 60s 窗口内实时唤醒抢槽，连续耗尽 3 次重试后才保留活跃会话挂起待手动恢复）、向同一 `.jsonl` 轮次追加一句 `system` 提示后以 `isResume=true` 原地续跑同一轮；中央优雅停机通过独立 `SupervisorJob` 并挂钩 Ktor `ApplicationStopPreparing`/`ApplicationStopping` 先置 `shuttingDown=true`、关闭远端沙箱并同步 `join` 落盘 `elapsed_ms` 同时清空 `started_at`（消除重启恢复重复累计时长），重启后若 `agent.autoResumeOnRestart=true` 则直接将所有活跃运行投递进同一 `spawnLoop` → `runAgentLoop` 路径接续；事件日志通过 `appendEvent` 强制写入非零时间戳且 `readLastEventSeqFromFile` 跨大图片行向前回扫 2 MB 防重启 `seq` 归零；Sidecar 识别单步思考触发 `stopReason="length"` 截断并自动引导精简思考继续调用工具（最多连续 4 次），中央 `nudgeCount` 在出现真实 `tool_start` 进展后自动清零）、`POST /api/agent/runs/{id}/resume`（接受可选 `{ workerNodeId }`，以原子 CAS 将未达目标上限的 `STOPPED`/`FAILED` 运行原地切回 `STARTING` 接续执行，延续原运行步数、Token、累计时长与剩余卡数配额，若原活跃会话仍在则直接接续当前轮次（若会话正存在在跑的正式验收/预检作业，则不占沙箱槽位并以 `WAITING` 监听 `jobs_changed`/`project_changed` 挂起等待作业结束，通过后自动结算轮次、失败后自动重建沙箱续修，不再强行停机），若在中断期间已结清则先结算 `cardsCompleted` 再领下一张卡）、`POST /api/agent/runs/{id}/stop`（支持 `giveUpSession`）、`POST /api/agent/runs/{id}/steer`（运行中插话引导）：严格校验 JWT 且仅限运行所属用户本人操作；
  - **全局实时 SSE 广播**：`GET /api/events` 向所有已通过 `requireDashboardRead` 的订阅者广播 `agent_runs_changed` 与 `agent_run_step`，所有用户均可在运行台与抽屉中零延迟围观进行中的托管 Agent。
- **Worker 云电脑沙箱帧与标准 Workspace 临时令牌直连**：
  - WebSocket `/ws/worker` 扩展 `CentralWelcome.activeSandboxIds`、`WorkerHello.sandbox`、`WorkerHeartbeat.sandbox`、`CentralConfigUpdate.{allowAgentSandbox,agentSandboxSlots,agentSandboxMemoryMb,agentSandboxCpuCores,agentSandboxPidsLimit,capacity}` 及 6 类帧：`central.sandbox_open`（含单次运行临时 `runToken = agt_...`） / `worker.sandbox_open_ack` / `central.sandbox_tool_req` / `worker.sandbox_tool_resp` / `central.sandbox_close` / `worker.sandbox_closed`；
  - Worker 直接以 `X-User-UUID: agt_...` 拉取标准 `GET /work/workspace.zip`（内置中央节点走内存直打），标准 `.voirilean/credentials.json` 中仅写入该临时 `agt_...` 令牌（永不含用户真 `workUuid`），容器内直接运行未修改的 `scripts/vl.sh` 与中央 `/work/**` 单跳通信；`auth-agent` 识别 `agt_...` 映射为带 `agentRunToken` 的 `AgentPrincipal`，除 `POST /work/session`（`vl.sh start`）对托管 Agent 返回 `403` 硬禁止手动领卡外，其余 `/work/**` 接口与本地 Workspace 完全等价（单项目/全局模式仅影响中央自动选卡范围），运行结束立刻吊销该令牌；
  - 回环内部回调 `POST /internal/agent-callback/oauth-refresh/{profileId}` 与 `POST /internal/agent-callback/{runId}/{sandbox-tool,event,before-complete,complete}`：校验来源 IP 为 `127.0.0.1`/`::1` 且 `X-Sidecar-Secret` 常量时间匹配子进程环境变量随机密钥。

---

## 7. 核心子系统设计细则

### 7.1 分项目内容寻址对象库、PG 虚拟叠加工作区与 Lean-Only 验收发布

1. **项目初始化与方案 B 严格模块隔离（`ProjectService.createProject` & `ProjectDependencyService`）**：管理员通过 `POST /api/admin/projects` 创建项目时，生成并严格校验全局唯一不可变 `moduleRoot`（`^[A-Z][A-Za-z0-9_]{1,47}$`，排除 Lean/Mathlib 保留根名）及无碰撞 `lakePackageName = slug.replace('-', '_')`，按**方案 B（无任何旧 4 库兼容）**初始化目录结构：`OVERVIEW.md`、`lean-toolchain`、`lakefile.toml`（固定 2 个库：`<ModuleRoot>` 导出库（`defaultTargets = ["<ModuleRoot>"]`）与 `Targets` 私有验收库（`srcDir="src"`），外加平台受管 `# BEGIN VOIRILEAN INTERNAL DEPS (managed by platform - do not edit)` / `# END VOIRILEAN INTERNAL DEPS` 上游依赖块）、`lake-manifest.json`、`docs/`、`src/<ModuleRoot>.lean`（自动生成聚合伞模块，空项目含 `namespace <ModuleRoot> / def voirileanModuleAnchor`）、`test/Test/AxiomAudit.lean`。全部文件内容经共享 `ContentAddressedStore` 按单文件 SHA-256 去重写入全局共享 `dataDir/source-store/objects/<ab>/<sha256>`，并在单 PostgreSQL 事务内写入 `project_manifests.manifest_json`、初始 `project_dependencies`（如指定，并惰性冻结对应上游 `project_revision_snapshots`）与唯一创世卡 `GENESIS`（**中央磁盘不落地任何 `mainline/`、`workspaces/` 或 `revisions/*.json` 目录**）。
2. **项目间依赖治理与修订钉选（`ProjectDependencyService`）**：
   - **允许依赖 `ACTIVE` 与 `COMPLETED` 项目（拒绝新增/升级至 `ARCHIVED`）**：每条依赖在 `project_dependencies` 显式记录 `(project_id, depends_on_project_id, pinned_lean_revision_seq)`，对应 `project_revision_snapshots` 中的不可变历史快照；上游继续演化不破坏下游既有构建，管理员可随时升级钉选修订或审批 Agent 提交的 `ADD`/`UPGRADE`/`REMOVE` 变更申请（任意认证 Agent 无需活跃会话即可提交，原因 ≥ 10 字符）。
   - **写临界区与一致性保证**：所有增删改依赖操作在单个 PG 事务内先获取全局依赖图咨询锁（`pg_advisory_xact_lock(701234569)`）再按升序锁定涉及项目行；前置强制校验 `leanToolchain` 一致、外部依赖满足超集兼容（`LakefileToml.isExternalEnvSuperset`：允许下游在相同工具链下追加额外外部包，同名外部包版本须一致且不得缺失）、实时图无环、传递闭包无菱形版本冲突（同上游不同钉选修订必须先对齐）；同步更新下游 `lakefile.toml` 受管 `[[require]]` 块，并**即便 `lakefile.toml` 字节未变（如仅升级钉选修订）也显式调用 `projects.advanceRevision(..., leanChanged = true)` 推进 `head_lean_revision_seq`**，确保并发在途验收/预检经内存基线断言安全拒收过期结果；移除依赖前扫描下游 `src/<ModuleRoot>/**` 与 `src/Targets/**` 静态 `import <DepModuleRoot>`（存在引用且 `force=false` 时返回 `409`）；存在任意入向或出向依赖的项目禁止修改 `leanToolchain`（返回 `409`）。
   - **虚拟只读 `.deps/<depSlug>/` 与跨依赖搜索**：在无会话探索（`ProjectDocsService`）与活跃会话工作区（`WorkspaceManager`）中动态挂载 `.deps/<depSlug>/` 虚拟只读树（仅暴露上游 `OVERVIEW.md` 与 `src/<DepModuleRoot>.lean`、`src/<DepModuleRoot>/{Specs,Impl}/`，严格隐藏上游私有 `Targets/` 与 `docs/`）；提供 `GET /work/project/{id}/search` 检索本地及所有上游导出声明。
3. **实时主线虚拟叠加工作区与写入边界（`WorkspaceManager` + `session_files`）**：
   - 创建会话时在 PG 事务（`Projects.lockGlobalClaim` + `Projects.lockForUpdate`）内完成唯一认领与路径互斥校验，**零全量文件拷贝、无需 `base_revision_id` 或 `/refresh`**。
   - 读写/列目录/替换/删除全部直接基于「实时最新主线 `manifest_json` + `session_files` 叠加层 + 权威 `cards.target_code` + 虚拟只读 `.deps/<depSlug>/`」合成；写入或替换内容与实时主线一致时直接删行，删除仅存在于叠加层的文件时直接删行，否则落盘不可变对象库 `dataDir/source-store/objects/<ab>/<sha256>` 并 upsert `session_files`；`SessionLifecycleService` 在完成/放弃/超时/回滚时只需删除对应 `session_files` 行，彻底消除磁盘空间泄露与符号链接逃逸风险。
   - **工作区写入边界、反向导入硬禁令与安全防护**：写/改/删强制校验路径命中 `card.ownedPaths` 或 `scratch/`（`src/<ModuleRoot>/Impl/`、`src/<ModuleRoot>/Specs/` 与维护卡的 `src/Targets/` 仅允许合法 `.lean` 模块路径，禁止控制字符、空白、引号及 `«`/`»`），严禁修改 `protectedPaths`（含 `src/<ModuleRoot>.lean`、`.voirilean-deps/`、`.deps/`）；非 `MAINTENANCE` 卡严禁修改 `src/Targets/`、`OVERVIEW.md` 及（除 `SPEC` 卡独占声明外的）`src/<ModuleRoot>/Specs/`；**仅管理员可在管理台创建 `MAINTENANCE`（维护/修复卡，不可拆分、自身 `targetCode` 可选，并在卡片列表提供「修复 Target」一键快捷创建）**，授权精确的已有卡 `src/Targets/<Code>.lean`（禁止修改自身 target 或删除目标文件）、`src/<ModuleRoot>/Specs/`、`src/<ModuleRoot>/Impl/` 或 `OVERVIEW.md`，并与目标卡执行双向活跃会话互斥锁（`C` 活跃时禁止领修复 `C` 的维护卡，维护卡活跃时禁止领 `C`）。`SourceChecks` 禁用词覆盖 `sorry`/`sorryAx`/`admit`/`axiom`/`native_decide`/`implemented_by`/`unsafe`/`extern`/`Lean.ofReduceBool`/`Lean.trustCompiler`，并在屏蔽 Lean 注释与字符串时正确区分标识符素号 `x'` 与单行字符字面量 `'a'`/`'\''`；**同时通过 `findForbiddenTargetImports` 强制禁止 `src/<ModuleRoot>/Specs/**` 与 `src/<ModuleRoot>/Impl/**`（含 `split`/`submit_terminal`/`MAINTENANCE` 的临时 `stubFiles`）反向 `import Targets` 或 `import Targets.*`，彻底保障私有验收区与导出库解耦**；`WorkWrite` 限流按已认证 `AgentPrincipal` 用户 ID 分桶；`SourceStore`/`BlobCache` 严格校验 64 位十六进制 SHA-256 并通过 `ContentAddressedStore` 分片锁同步读写 mtime 与过期驱逐；`FileUtils.deleteRecursivelySafe` 基于 `NOFOLLOW_LINKS` 安全删除目录与符号链接本身；面板只读/监控/SSE 路由统一执行 `publicDashboardRead` 鉴权，`/api/snapshot` 在 `txRepeatableReadOnly` 内同步重读最新项目版本并据实生成响应 `ETag` 与缓存键；静态文件服务剥离 `rootPath`、拒绝 `frontendDir` 指向 `workDir` 或其祖先目录并基于规范相对路径决定 `immutable` 缓存头，SVG 预览附带 `X-Content-Type-Options: nosniff` 与沙箱 `Content-Security-Policy`。
4. **四项自治机制闭环（`CardSplitService`）**：
   - **目标与实现解耦 + 笔记约束**：每张标准/终极卡绑定 DB 权威目标 `cards.target_code`（逻辑路径 `src/Targets/<Code>.lean`，优先于主线解析且禁止会话修改；正式发布前二次校验 `card.targetCode` SHA-256 与送验清单一致）；普通卡实现代码统一放在语义化命名 `src/<ModuleRoot>/Impl/...` 下，而 `SPEC` 定义卡交付独占 `src/<ModuleRoot>/Specs/*.lean`（及可选辅助 `src/<ModuleRoot>/Impl/` 良定义性证明），并与个人数学笔记 `notes/<Code>.tex`（`requireCardNotes=true` 时提交验收校验非空）同属卡片所有区。
   - **创世 `GENESIS` → 纵向里程碑 `MILESTONE` / 前置 `SPEC`（可选滚动多波） → 终极卡 `TERMINAL`**：`GENESIS` 会话无目标锁定文件，在阅读 `OVERVIEW.md` / `docs/` / `.deps/` 后，既可直接通过 `/submit_terminal` 提交 `src/Targets/<TERMINAL[-N]>.lean` 与 `src/<ModuleRoot>/Specs/`，也可调用 `/split` 拆出纵向 `kind == MILESTONE` 阶段里程碑切片（免人工审批、内部可再拆局部 `SPEC`/`PROOF`、完成后项目保持 `ACTIVE`；单里程碑失败或管理员回退走独立 `rollbackMilestoneInTx`，仅回滚自身子拆卡并经 `computeDeadOutgoingVoidedCodes` 级联取消仅服务该里程碑的未完成前置卡、绝不误杀并发兄弟里程碑，并向 `GENESIS` 写入 `MILESTONE_ROLLED_BACK` 通知）和/或前置 `SPEC` 定义卡 DAG（本波依赖全部结清后 `GENESIS` 自动恢复 `READY` 滚动规划下一波或最终提交 `TERMINAL`）；`TERMINAL_TYPECHECK` 预检通过后创建 `TERMINAL` 卡（自动将项目内全部已 `COMPLETED` 的 `MILESTONE` 写入 `dependsOn` 以衔接完整阶段血缘，不将 `GENESIS` 设为前置依赖；`requireTerminalApproval=true` 时初始为 `PENDING_APPROVAL`，需全局 `ADMIN` 或本项目管理员审阅批准后变为 `READY`；即使后续 `TERMINAL` 回滚回 `GENESIS`，已完成 `MILESTONE` 仍完整保留）并完结 `GENESIS`。当 `TERMINAL` 卡最终通过正式验收时，所属项目自动流转为 `COMPLETED`。
   - **单汇点 DAG 拆卡、Proof-Carrying 平铺直拆、机器内核 1 击证伪与精准不连坐回滚（`CardGraphValidator` + `LeanImportsGenerator.generateSplitReductionAuditLean` / `generateRefutationAuditLean` + `JobService.tryTriggerPendingDominoesInTx` + `CardSplitService.executeRollbackInTx`）**：子卡数量受 `maxChildrenPerSplit`（默认 `32`）、深度受 `maxSplitDepth`（默认 `10`）约束；同层并发未完成兄弟卡在 `src/<ModuleRoot>/Impl/` 上互斥；诱导子图 `G_split` 保证全图无环、全部新增子卡均存在有向路径抵达被拆父卡且唯一出度为 0 的汇点即父卡；合并父卡依赖时始终保留 `parentCard.dependsOn` 既有历史依赖（`(existingParentDeps + rewireDeps).distinct()`，含前次拆卡留下的 `COMPLETED` 与 `ERROR`/`CANCELED` 子卡，避免二次拆卡导致历史子卡脱链成为孤立节点）；临时 `stubFiles` 随 `SPLIT_TYPECHECK`/`REFUTATION_CHECK` 丢弃，绝不入主线，且 `JobDispatcher` 严格仅将 `typecheckOverlayAndStubs(job)` 中的 `stubPaths` 列入 `allowSorryPaths`。平台默认统一执行三项自治增强机制（不再设开关）：① **平铺一级直拆（方案 A）与父卡归约证明 `reductionFiles`**（对非 `GENESIS`/`SPEC`/`MAINTENANCE`、具有锁定 `targetCode` 且全部子卡为 `PROOF` 的拆卡强制生效：新拆子卡间严禁互相 `dependsOn`，`rewireParentDependsOn` 须含本次全部新子卡，必填无 `sorry` 归约证明并经 `test/Test/SplitReductionAudit.lean` 在 `trustLevel := 0` 下完成内核审计（含统一防套壳/防多跳循环/防并发克隆门禁：经共享 `voirileanLoadEnv`（`enableInitializersExecution` + `Elab.processHeader (trustLevel := 0)` 加载语法与实例扩展）、`voirileanValueHasSorry`（`value? (allowOpaque := true)`，兼顾 Lean 4.37+ `.thmInfo`/`.opaqueInfo`）与 `Elab.Frontend.runCommandElabM` / `List.isPrefixOf` 零额外 `lake build` 繁饰项目内全部未完成且未作废卡片的 `targetCode` 类型，跨 Lean 4.16～4.37+ 零版本分支兼容，禁止任一新子卡与父卡或项目内任意既有未完成卡满足 `Meta.isDefEq`）与全绿后 `AutoDomino` 自动多米诺验收——多米诺作业直接挂载于原已 `COMPLETED` 的拆卡会话 `card_splits.session_id` 名下、不创建假会话也不写入 `session_files`，以 `CardStatus.ACTIVE` 承担卡片与路径/维护卡互斥锁，派发组装与最终合入均直接读取 `card_splits.reduction_files_json`，完成耗时记为本次验收作业耗时，失败/取消/管理员回滚时仅释放卡片锁或取消在跑作业而不改动原拆卡会话终态并保留 `splitReductionDraft` 草稿回退；`GENESIS`/`SPEC` 及含 `SPEC`/`MILESTONE` 子卡的规划型拆卡不受平铺约束，仍支持多层单汇点 DAG）；② **Proof-Carrying Refutation（`POST /work/session/{id}/refute`、`vl.sh refute`、MCP `submit_refutation`、`JobKind.REFUTATION_CHECK`）**：允许 Agent 在仅 `import <ModuleRoot>`（禁 `sorry`、禁 `import Targets.*`）的临时模块 `src/Targets/__VoirileanRefutation.lean` 中提交 `Target → False` 机器反证（`stubFiles` 可选或自动带入会话叠加层 `Impl` 桩），由 `test/Test/RefutationAudit.lean`（`trustLevel := 0`）验证目标类型零非-`sorry` 桩污染、反证传递依赖零 `sorry`/零桩模块/仅合法公理、且至少一条声明与 `Targets.<Code>` 某声明的 `tCi.type → False` 满足 `Meta.isDefEq`；通过后 **1 击生效**：将会话标记 `COMPLETED`（托管 Agent 记为 `REFUTED` 并计入完成数，对齐 Prover 领卡前 2 分钟自检反例激励）、写入 `MACHINE_REFUTED` 反馈并立即触发卡片终结；③ **精准依赖回滚（平铺兄弟零连坐）**：单卡触发 `ERROR`（无论机器证伪、3 次 `INVALID_STATEMENT` 还是管理员点「标 ERROR」）时，仅沿同次拆卡 `dependsOn` 正向 BFS 取消该卡及其真正下游依赖卡（保留独立平铺兄弟卡与已完成兄弟卡，并失效旧自动多米诺脚本）；管理员在卡片档案可通过显式「回滚整次拆卡」（`rollback_split`）按钮按需整批回滚。
   - **结构化放弃、`TOO_HARD` 降权自愈与「命题错误」两项独立规则 + 出边全作废级联**：`giveup` 支持 `INVALID_STATEMENT` 与 `TOO_HARD`（均强制 ≥20 字符 `evidence`）；卡片在 `GET /work/cards` 与托管 Agent 自动选卡中按「未消化 `TOO_HARD` 计数升序 → `priority` 降序 → `projectId` 升序 → `code` 升序」排序实现自动降权；默认 `deduplicateInvalidBySameUser=false`（允许同用户不同独立 AI 会话独立累计）；当 `INVALID_STATEMENT` 达到 `invalidStatementThreshold`（默认 `3`）或 `TOO_HARD` 达到 `tooHardThreshold`（默认 `5`，`0` 禁用，按独立会话计数）时，统一由 `CardSplitService` 在 PG 事务（按 `projects → jobs → sessions` 严格行锁序先锁会话再清虚拟覆写）内按两条独立规则处理：（1）**标记终结**：`INVALID_STATEMENT` 将触发子卡标 **`ERROR`**，`TOO_HARD` 将触发子卡标 **`CANCELED`**（`TERMINAL`/根卡转 `NEEDS_HUMAN_REVIEW`，不退回 `GENESIS`），仅沿同次拆卡 `dependsOn` 取消受影响的下游子卡及未完成子孙卡（保留独立平铺兄弟卡、已完成兄弟卡及其主线代码，不删除子卡、不改写父卡 `dependsOn`；同时失效旧自动多米诺脚本，并在全部独立兄弟卡皆已终结时将原 `card_splits` 标 `ROLLED_BACK`；已 `ARCHIVED` 项目禁止提交/合并拆卡、终极卡与验收）；同时向父卡写入含全部未消化 `INVALID_STATEMENT` 与 `TOO_HARD` 反馈依据（单条最高 1000 字符）与受影响子卡代号的 `ROLLBACK_NOTICE` 反馈，且 `ERROR`/`CANCELED` 子卡的 `targetCode` 仍可通过 `vl.sh card <CODE>` 与 `vl.sh doc src/Targets/<CODE>.lean` 只读查阅以防重复拆出错误或卡死子卡，**且不将已作废的 `ERROR`/`CANCELED` 卡片的反馈置为 `resolved_by_rollback=true`**（仅在卡片 `COMPLETED`、`MAINTENANCE` 修复目标、管理员 `reopen` 或父卡 `SPLIT_TYPECHECK` 时清零计数），保证面板准确保留报错/放弃计数；（2）**出边全作废不动点传播（`propagateDeadOutgoingEdgesInTx`）**：任何卡片转为 `ERROR`/`CANCELED` 后，在同事务内不动点扫描全图——凡未完成、未作废、非 `GENESIS`/`TERMINAL` 且至少存在一条出边（被下游依赖）的卡片，若其全部下游出边均已处于 `ERROR`/`CANCELED`，则自动关闭其活跃会话并将其标记为 **`CANCELED`**（写 `OUTGOING_ALL_VOIDED` 反馈），并沿依赖链继续向上游传递；（3）**依赖结清自动解锁**：调用 `refreshBlockedToReady`，因 `COMPLETED`/`ERROR`/`CANCELED` 均满足依赖条件（`isDependencySatisfied()`），原父卡无需手动修改状态即自动恢复为 `READY`（且 `submitAcceptance` 同步遵循该依赖规则）；终极卡因 `INVALID_STATEMENT`/机器证伪触发驳回或退回 `GENESIS` 时标记为 `CANCELED` 并重开 `GENESIS`（`autoRollbackGenesis=false` 时转 `NEEDS_HUMAN_REVIEW`）。
5. **派发时实时组装 Lean-Only 清单、内存态基线围栏与原子发布（`JobService` + `JobDispatcher`）**：
   - 入队阶段（`POST /work/session/{id}/finish`、`check`、`split`、`submit_terminal`、`refute`、`submitProjectRebuild` 与 `AutoDomino`）仅执行快速同步校验并落库极简增量载荷 `jobs.payload_json`（不向 `jobs` 表写入全量文件清单、审阅文本、基线序号或执行阶段 `phase`），彻底消除大项目单作业 ~250 KB JSONB 写放大。
   - **统一派发组装 + 项目级公平 FIFO 读写锁 + 跨项目并行**：所有 7 类作业出队派发时统一经 `JobService.prepareAndClaimJobForDispatch` 在 `projects → jobs → sessions` 行锁事务内基于最新主线（`SourceStore.filterLeanBuildFiles` + 重建 `src/<ModuleRoot>.lean` 与 `test/Test/AxiomAudit.lean` + 增量叠加层）现拼 Lean-Only 派发清单直发 Worker，同时把该次派发的基准快照 `DispatchedJobSnapshot`（`mainlineLeanRevisionSeq`、`targetCodeSha`、`targetFileEntry`、已验证 `overlay` 与维护卡目标基线）与完整清单保存在内存 `JobDispatcher.DispatchedJobContext`（并向 `StorageJanitor` 暴露活跃 Blob GC 根）。调度层通过 `Jobs.projectLockMode` / `Jobs.isProjectLockDeferred` 对同项目实施**严格公平 FIFO 读写锁**（无需额外 DB 列）：`WRITE`（排他：`ACCEPTANCE`、`TERMINAL_TYPECHECK`、带 `specPaths` 的 `SPLIT_TYPECHECK`）在同项目存在任意在途 `WRITE`/`READ` 或**更早入队**的排队 `WRITE`/`READ`（`(createdAt, id) < self`）时让行，彻底杜绝后排写作业在锁释放瞬间插队；`READ`（共享：不带 `specPaths` 的 `SPLIT_TYPECHECK`、`REFUTATION_CHECK`、`REBUILD`）可同项目多条并行，仅在存在在途 `WRITE` 或更早入队的排队 `WRITE` 时让行，读写双方互不饥饿；`JobDispatcher.dispatchCycle` 遇同项目正式作业 `Deferred` 后本轮短路跳过该项目后续正式作业（消除同项目多排队作业重复抢锁与 JSON 解析开销）；`NONE`（`LEAN`/`CHECK` 诊断）与跨项目作业完全无锁并行。`validateSpecAndStubFiles` 同步校验 `existingSpecOwnedPaths`，禁止拆卡/终极卡 `specFiles` 抢注已有未作废 `SPEC` 卡的独占路径。
   - 当管理员更新 `OVERVIEW.md` 或 `docs/` 时，**不推进 `projects.head_lean_revision_seq`**；在项目级读写锁保障下正常并发流不再产生主线竞态撞车，已移除 `jobs.rebase_attempt` 列（`jobs` 表精简至 21 列）及自动 Rebase 重验机制，仅保留回执落库前的内存 `headLeanRevisionSeq` / `targetCodeSha` 安全断言以拦截罕见的管理员同步修改（工具链、依赖钉选、终极卡回退）；中央重启时 `recoverOrphanedJobsOnStartup` 将在跑作业重回 `QUEUED`，Worker 重连后从 `payload_json` 增量重新基于最新主线组装续跑。
   - 验收节点通过 `ProjectDependencyCache` 按拓扑序准备并只读挂载上游依赖、再执行 `lake build <ModuleRoot>` + `lake build Targets.<Mod>`（每次编译后均核验 `lean-toolchain`/`lakefile.*`/合并后的 `lake-manifest.json`/`src/<ModuleRoot>.lean`/`src/<ModuleRoot>/Specs/**`/`src/Targets/**` SHA-256 未被编译期宏篡改）+ 在 `tmpDir` 现取已校验 Blob 执行隔离式 `VoirileanAxiomAudit.lean`（仅 `import Lean` 并以 `importModules ... (trustLevel := 0)` 与 `CollectAxioms.collect` 离线审计 `.olean`；通过 C 底层 `Array` 迭代直接索引 `env.header.moduleNames`/`env.header.moduleData` 中的当前项目模块——规避全量 `env.constants.toList` 扫描与 `#eval` 解释器下 `Std.Range` 栈溢出——并在每次确认声明公理全部合法后沿依赖图复用 `cleanVisited : NameSet`，将全项目审计复杂度由 $O(D_{\text{project}}\times N_{\text{Mathlib}})$ 降至 $O(D_{\text{project}} + N_{\text{reachable}})$，发现违规时对当条声明独立重跑 `CollectAxioms.collect` 精确报告未批准公理；精准跳过 Lean 编译器内部 `unsafe` IR 桩 `cinfo.isUnsafe && isInternalModuloPrivate` 如 `_cstage1`/`_cstage2`/`_elambda_*`/`_spec_*`，拒绝非内部 `unsafe` 声明并全量审计公开与 `private` 安全声明，仅对 `JobPhase.AXIOM_AUDIT` 阶段输出执行公理扫描）后，中央以 `(jobId, attempt)` 围栏校验归属并在单个 PG 事务内执行行锁发布：将完整变更（含 `notes/<Code>.tex`）合入最新主线发布新 Revision、写入 `project_revision_snapshots`、清空 `session_files`、更新卡片 `COMPLETED` 并写入完成者归属与耗时（`TERMINAL` 同步标记项目 `COMPLETED`）并广播 `project_changed` + `jobs_changed` SSE 事件。
6. **单向 Git 同步镜像（`GitMirrorService`）**：
   - **PG 主线 → 本地 Git（`dataDir/git-mirrors/<projectId>/`，被 `bwrap --tmpfs` 自动隔离）→ 多 HTTPS Remote**：每次主线变更事务提交后（建项目、验收、拆卡/终极卡 Specs、文档/`docs/shared/`、`OVERVIEW.md`、`lean-toolchain`、项目间依赖、终极卡回滚）在后台 `bgScope` 异步排队至项目级 `commitMutex`（突发性连续变更自动跳过 `!isBehind` 冗余全量扫描，绝不阻塞验收回执或 HTTP 请求）按文件体积与 SHA-256 增量同步工作树（自动清理已删除文件与空目录并跳过顶层 `.git`）并本地 `git commit`（本地异常仅记入 `git_state.lastCommitError`，绝不回滚主线业务），再合并唤醒后台异步 `pushMutex` 协程依次向各启用 Remote 推送 `HEAD:refs/heads/<targetBranch>`（本地 `init`/`add`/`commit` 维持 `GIT_CONFIG_NOSYSTEM=1` + `GIT_CONFIG_GLOBAL=/dev/null` 确定性隔离，而 `git push --no-verify` 放开读取宿主机 git 配置以原生支持 `http.<url>.proxy`、`http.sslCAInfo` 等运维网络配置，保留 `GIT_TERMINAL_PROMPT=0` 与有 Token 时的内联 `credential.helper` 覆盖；各 Remote 失败互不阻塞，独立记录 `remoteStates`）；中央启动时自动追平未提交或落后 Remote。
   - **文件与身份规则**：同步全部主线文件并**原样保留 `lakefile.toml`（含 `.voirilean-deps` 声明）**，仅排除 `.voirilean-deps/`、`.deps/`、`.git/` 目录本身；`Committer` 固定为项目配置的系统用户，`Author` 在操作者具备有效邮箱时使用操作者姓名/邮箱，否则回退系统用户；推送不写 `.git/config` 远端，PAT 通过临时 `chmod 700` 的 `GIT_ASKPASS` 脚本从子进程环境变量读取，日志与报错均自动脱敏。

### 7.2 多版本 Lean 工具链自动供给（`ToolchainManager` & `JobDispatcher`）、共享 `WorkerEngine` 与资源隔离

1. **分项目外部运行环境哈希与自动供给**：
   - 中央根据每个项目主线的 **`lean-toolchain` + 剥离 `.voirilean-deps/` 内部块后的 `lakefile.toml` 外部 `[[require]]` 依赖块 + 剔除内部本地路径包后的 `lake-manifest.json` 外部 `"packages"` 规范化列表** 计算确定性 `runtimeEnvHash`（自动忽略项目 `name`、`version`、`defaultTargets`、`[[lean_lib]]`、`srcDir` 及 manifest 根项目 `"name"`），使得相同 Lean 版本与相同外部依赖的不同项目（以及互相依赖的上下游项目）直接复用同一外部工具链/包环境而不重复下载；`BuildSeedCache` 与 `BuildArtifactLayout` 则联合 `manifest["lean-toolchain"]`、`manifest["lakefile.toml"]`、`manifest["lake-manifest.json"]`、`runtimeEnvHash` 与 `depsFingerprint` 计算兼容键，精确隔离不同上游修订下的 `.lake/build` 缓存。
   - **Worker 侧上游项目依赖缓存（`ProjectDependencyCache`）**：位于 `dataDir/project-deps/<depCacheKey>/`，按拓扑序准备作业的全部传递上游依赖：通过每 key 互斥锁防并发重编，通过 `activeUses` 引用计数防止在用目录被 LRU 驱逐；冷建时先物化导出用 2→1 库 `exportedLakefileToml`（不含 `Targets`）与 `exportedManifest`（不含 `src/Targets/**`）、链接只读外部 `.lake/packages` 与其直接上游 `.voirilean-deps/<slug>`、合并 Lake v1.1.0 `"type": "path"` 包条目至 `lake-manifest.json`，尝试拉取中央钉选已验收便携产物回放后执行 `lake build <dep.moduleRoot>` 校验并写入 `.ready.json`；执行目标项目时在 `workDir/.voirilean-deps/<slug>` 创建只读软链、动态合并 `workDir/lake-manifest.json`（在 `verifyProtectedFilesIntact` 前计算最新哈希），并在 `BUBBLEWRAP` 隔离下通过 `extraReadOnlyBinds` 以 `--ro-bind` 只读挂载 `project-deps/<depCacheKey>`；每次准备完成后按 `capacity.dependencyCacheMaxBytes`（默认 8 GiB）执行 LRU 容量淘汰。
   - 从属节点与中央内置 `central` 节点共用同一套 **`WorkerEngine`**（`CentralLocalExecutor` 与 `WorkerWsClient` 均为极薄传输适配层，消除重复执行逻辑）。启动时扫描本地 `toolchainsDir` 与 `packagesDir`，通过 `ToolchainManager.diagnosePackageEnvHealth` 与可执行文件存在性逐项核验 `.ready.json`（含 Mathlib 依赖环境下的 `O(1)` 预编译产物哨兵校验 `isMathlibCacheHealthy`，兼容 Lean `<= 4.16` 的 `.lake/build/lib/` 与 `4.17+` 的 `.lake/build/lib/lean/` 下的 `Mathlib.olean`/`Mathlib.trace`/`Mathlib/Init.olean`/`Mathlib/Init.trace`），发现产物缺失或残缺时自动作废陈旧 `.ready.json` 并上报真实 `readyEnvs`、`preparingEnvs`、`failedEnvs`、`envVersions`（同时在每次 `runtimeSnapshot()` 心跳采样期间复检已就绪环境）。当收到 `central.welcome.requiredEnvs` 或 `central.prepare_runtime`（且 `autoProvision=true` 或 `force=true`）时，优先匹配 `offlineLocalToolchains`（按精准字符串、去掉前缀或通配 `*`）或在完全隔离的 `toolchains/<sanitized>/` 目录从镜像下载解压 Lean Release（Linux/macOS 优先 `.tar.zst`/`.tar.gz`，通过内置纯 JVM `commons-compress` + `io.airlift:aircompressor` 直接解压并还原 POSIX 权限/软链/硬链与防 Tar-Slip，彻底零依赖宿主机 `tar`/`zstd`；Windows 原生优先 `.zip` 并以内置纯 Java 解压防 Zip Slip，同时自动解析 `lake.exe`/`lean.exe`、透传 `TEMP`/`TMP` 并清理 Windows 只读文件属性）并准备 `packages/<envHash>/` 依赖（含 `lake-manifest.json` 外部包时执行跨平台 `lake env <leanExe> --version` 物化锁定包，否则含 `[[require]]` 时执行 `lake update --keep-toolchain` 解析依赖；检测到 `mathlib` 依赖或 `.lake/packages/mathlib` 时，若尚未通过 `.store/` 软链复用健康缓存则执行 `lake exe cache get` 拉取/解压预编译 `.olean` 缓存；随后在冻结进只读 `.store/` 前先确认 Mathlib 缓存健康（防止无缓存时从源码编 Mathlib），凡本环境存在尚未通过可写预热标记（`PKG_READY_MARKER = "v2\n"`）的外部包时，在 `warmupBuildMutex` 串行保护下统一执行一次 `lake build @<dep1> @<dep2>...` 预热所有直接与传递外部依赖（无包名硬编码，一次同时补齐缺失/损坏短 `.hash` 如 `proofwidgets` 与 Mathlib 前导零丢失哈希并预编译非 Mathlib 第三方外部库，彻底杜绝 Linux `bwrap --ro-bind` 撞 `EROFS`），再将已复用旧包标记原地升级或新实体包原子提升进 `.store/` 写 `"v2\n"`，且在写入 `.ready.json` 前强制复验 `diagnosePackageEnvHealth`），命令均通过 `ProcessRunner.mergeEnvironment` 在 Windows 上按大小写不敏感去重合并环境变量（写入 `PATH`/`TEMP`/`TMP` 或清除 `ELAN_HOME` 前自动剔除原有混合大小写键如 `Path`/`Temp`/`Elan_Home`，彻底规避 OpenJDK `ProcessEnvironment` 与 Lean `process.cpp` 的双键遮蔽）、隔离置空 `ELAN_HOME`、固定设置 `MATHLIB_NO_CACHE_ON_UPDATE=1`（防止 Mathlib `post_update` 钩子强行调用宿主机全局 `elan` 导致无 `elan` 裸机 `lake update` 报错 `error code: 2` 或污染 `~/.elan`）并重定向 `XDG_CACHE_HOME` 至 `packagesRoot/.cache`，在 macOS 上由 `ToolchainManager.applyPlatformLeanEnv`（及 `LeanExecutor` 与一键包 `start.sh`）在未显式指定时自动注入 `MACOSX_DEPLOYMENT_TARGET=14.0`（规避 Lean 内置旧版 LLVM 15 在 macOS 15.4+/26+ 上溢出为 `macosx99.0.0` 触发 `dyld` `__DATA_CONST segment missing SG_READ_ONLY flag` / `exit 134`），默认 `packageDownloadTimeoutSeconds = 1800`，**严禁污染宿主机 `~/.elan` / `~/.lake` / `~/.cache`**。
   - **单包级共享对象池（`packages/.store/<pkgKey>`）与工作区依赖注入（`ToolchainManager`）**：`ReadyMarker` 强制携带 `layoutVersion = 3`（启动扫描 `scanExistingEnvs()` 自动跳过 `.` 开头目录、作废缺失/旧版 `.ready.json`；对 `layoutVersion = 2` 升级态保留其 `.store/` 引用免被 `gcUnusedStorePackages` 误删，待重准备时以 `isStorePackageReusable` 零重下复用旧 `"ok\n"` 包并经 ~3 秒 `lake build @<deps>` 原地升级为 `"v2\n"`，真正孤立 `.store/` 目录仍照常回收）。`prepareRuntime` 开始前先以 `NOFOLLOW_LINKS` 安全清空本环境 `.lake/packages`（绝不修改 `.store/`），在 `lake update` / `lake env` 写出 `lake-manifest.json` 后按 `leanToolchain + name + url + rev + subDir + 该包自身 manifest 依赖在根 manifest 中解析出的精确 commit SHA` 计算确定性 `pkgKey`；凡 `.store/<pkgKey>` 满足 `isStorePackageReusable`（含 `.pkg-ready.json` 且 Mathlib `.olean`/`.trace` 哨兵健康）的包在执行 `lake exe cache get` 前即通过原子软链复用（若 `mathlib` 已命中共享池则直接跳过 `lake exe cache get`，实现不同组合项目共享同一份 5 GiB Mathlib），全部包均已具备 `"v2\n"` 标记时 0 秒跳过预热，否则经 `lake build @<deps>` 可写预热后原地升级旧标记并将未命中实体包按每 `pkgKey` 互斥锁原子 `rename` 提升进 `.store/<pkgKey>` 写 `"v2\n"` 并以软链回指（无软链权限的 Windows 自动回退保留实体目录）。`linkOrCopyPackagesFromRoot` 向作业工作区创建单跳规范软链直指 `.store/<pkgKey>`（缺失 `lake-manifest.json` 时补充拷贝环境锁文件），同时 `roBindDirsForEnv` 仅向 `BUBBLEWRAP` 传入 `<envHash>` 与该环境实际引用到的 `.store/<pkgKey>` 只读挂载目录，保持跨项目隔离。
2. **环境感知的执行隔离与引用计数暖缓存（`BuildSeedCache`）**：
   - `WorkerEngine.handleJobAssign` 接单前与 `LeanExecutor` 注入 `.lake/packages/*` 后、启动 `lake` 之前均执行 `O(1)` 运行时与工作区 Mathlib 预编译缓存健康复核（`ToolchainManager.ensureReadyEnvHealthy` + `isMathlibCacheHealthy(workDir)`）；一旦检测到预编译 Mathlib 产物缺失或软链失效，立即失效该节点对应 `.ready.json`、抢先回传更新后的 `WorkerHeartbeat` 同步中央 `readyEnvs`，并拒绝接单或返回 `RESOURCE_FAILED (retryable=true)` 交由中央改派其他健康节点，严禁任何作业在 `SUBPROCESS` 模式下默默从源码全量重编 Mathlib 或并发写坏共享 `.lake/packages/mathlib`。
   - `LeanExecutor` 根据 `assign.runtimeEnvHash` 从本地 `ToolchainManager` 查得对应版本的 `lean`/`lake` 二进制注入子进程 `PATH` 最前，并按 `runtimeEnvHash` 与诊断/验收用途隔离 `BuildSeedCache` 诊断暖缓存与验收 Verified Seed。
   - `BuildSeedCache` 引入 **真实 `.olean` 记账 + 跨池择优恢复 + `slotKey` 线性覆写与纯空间上限真 LRU + 分池引用计数防竞态**：
     - `saveSeed` 通过 `filterBuiltInputs` 仅将 `.lake/build/lib/` 或 `.lake/build/lib/lean/` 中**实际存在对应 `.olean`** 的 `src/**/*.lean` 模块写入 `SeedMetadata.inputs`（自动忽略 `0` 模块空构建；加载磁盘 `meta.json` 时严格核验 `savedAtMs > 0`、`inputs` 非空且每个声明路径在磁盘存在真实 `.olean`，不符合则视为无效条目拒用并由淘汰逻辑清理），并记录 `slotKey`（`verifiedPool` 为 `compatKey` 即每项目严格留最新 1 份，`diagPool` 为 `compatKey:sessionId` 即每会话严格留最新 1 份，彻底杜绝同一会话连跑多次诊断把多槽退化为单会话历史副本）。
     - `restoreSeed`（返回 `SeedRestoreResult`）对全部非 `--clean` 作业统一无嵌套锁地向 `diagPool` 与 `verifiedPool` 预占候选（各自递增 `activeRestores` 并在命中时刷新内存 `lastUsedMs` 与 `meta.json` mtime），按**真实匹配 `.olean` 数量**降序择优（同分优先 `verifiedPool`、再按最新写入时间）；两池职责收敛为写入与淘汰隔离（`verifiedPool` 仅由 `ACCEPTANCE`/`REBUILD` 写入守住每项目 1 份主线基准，`diagPool` 仅由 `LEAN`/`CHECK` 写入按会话分槽，同一节点先诊断后验收零重编）。`LeanExecutor` 同步在日志输出命中的池与模块数（`pool=... matched=X/Y modules`）。
     - 驱逐淘汰（`selectPruneCandidatesLocked`）取消冗余的全局条数上限配置（移除 `diagnosticCacheEntries` / `verifiedSeedEntries`），先按 `slotKey` 仅保留每键最新 1 份，再严格按真实命中时间执行全局字节上限（`diagnosticCacheMaxBytes` / `verifiedSeedMaxBytes`）LRU 淘汰（跳过正在拷贝的 `activeRestores > 0` 目录并在归零后回收）；此外当普通诊断作业（`LEAN`/`CHECK`，非 OOM/非取消/无临时桩）编译失败但已成功产生新前置依赖 `.olean` 或已回放新中央缓存模块（经 `seedRes.matchedPaths ∪ remoteAppliedPaths ∪ lake Built` 精确集合核验且数量严格大于 `localMatched`）时，同样安全写入 `diagPool`（不触碰 `verifiedPool`），避免高频迭代诊断反复重编前置依赖；恢复拷贝后先清理已删 `Impl`/`Targets`/`Specs` 模块残留产物（覆盖 `lib/`、`lib/lean/` 与 `ir/`），每次仍执行内容 trace 的 `lake build` 与 `AxiomAudit.lean`。
   - **跨节点增量编译产物同步（`BuildArtifactLayout` + `BuildArtifactStore` + `artifactBlobCache`）**：
     - **严格便携白名单（跨 Linux/macOS/Windows 复用）**：`BuildArtifactLayout` 计算与 OS/架构无关的 `portableCompatibilityKey`（基于 `runtimeEnvHash` + `lean-toolchain` + `lake-manifest.json` + `lakefile.toml`），仅收集 `lib/`（Lean `<= 4.16`）、`lib/lean/`（Lean `4.17+`）下的 `.olean`/`.ilean`/`.trace`/`.hash` 与 `ir/` 下的 `.c`/`.bc`/`.hash`（实测 Lake 跨目录/跨工具链路径回放需同时携带 `lib` 与 `ir` 便携产物，同时严格排除 `.c.o`/`.a`/`.so`/`.dylib`/`.dll`/`bin/` 原生机器码），并按每模块全部便携文件计算确定性 `bundleHash`（同时捕获源码改动与上游 `Specs/` 变更引起的传递重编译）。
     - **执行前按需增量补齐（`gap >= K`）**：`LeanExecutor` 在本地 `BuildSeedCache.restoreSeed` 后计算可编译模块缺口 `gapModules = expectedSrcModules - localMatched`；当 `capacityConfig.remoteCacheSyncMinGapModules > 0`（默认 `K = 5`）、`gapModules >= K` 且中央持有匹配的 `portableCompatKey` 时，拉取中央已验收清单，跳过工作区已物化模块与本地 `dataDir/artifact-blobs/` 已命中 Blob，仅分批下载缺失 Blob（校验 SHA-256）并先清后写覆盖至 `workDir/.lake/build`，使冷节点或落后节点跳过冷编译直接 `Replayed`；同步异常时自动清理半写模块并静默回退本地编译，绝不阻断作业。
     - **`ACCEPTANCE` 后受信任节点增量回传**：仅 `trusted && allowAcceptance` 节点在 `ACCEPTANCE`/`REBUILD` 完整构建与 `VoirileanAxiomAudit.lean` 通过后（含 Phase 2 维护卡桩隔离守卫），对比中央现有 `bundleHash` 仅分批上传变化模块的新 Blob 并暂存清单，由 `JobService` 在正式集成提交后原子晋升；`StorageJanitor` 定时执行 `BuildArtifactStore.gcUnreferencedAndEnforceCap` 回收过期未引用 `.olean` Blob 并强制执行 `jobConfig.artifactCacheMaxBytes`（默认 `8 GiB`）全局上限。
   - 支持 `allowSorryPaths` 在 `SPLIT_TYPECHECK` / `TERMINAL_TYPECHECK` 时仅对临时 `stubFiles` 豁免 `sorry` 词法检测，而对其 `src/Targets/*.lean` 与 `src/<ModuleRoot>/Specs/**` 严格禁含禁用词，且所有 `Specs`/`Impl`（含临时 `stubFiles`）均严禁反向 `import Targets`。
3. **Linux 隔离模式、弹性 cgroup 内存池与差异化并发预算（`CgroupGuard` / `WorkerEngine` / `LeanExecutor`）**：
   - 支持 4 种隔离模式（默认 `AUTO`；Linux 隔离模式均 fail-closed，缺失对应系统工具时直接抛 `IllegalStateException`，绝不静默降级为无隔离）：`AUTO`（默认：Linux 自动优先启用 `BUBBLEWRAP` 并在支持时叠加 `systemd-run --user` cgroup 限制，缺少 `bwrap` 时自动回退 `SYSTEMD_CGROUP`，两者皆不可用则直接报错；Windows / macOS 自动使用 `SUBPROCESS`）、`SUBPROCESS`（跨平台普通子进程，仅做进程树与超时清理）、`SYSTEMD_CGROUP`（Linux `systemd-run --user` 将所有作业瞬态单元挂入共享 `--slice=voirilean-jobs.slice`，经 `systemctl --user set-property --runtime voirilean-jobs.slice MemoryMax=<usable> MemorySwapMax=2G` 锁死全部作业总内存上限保护宿主机与 Worker JVM；单作业施加 `MemoryHigh=<perSlotMem>` 均分软限优先回收 `.olean` 页缓存并温和限流、`MemoryMax=<usable>` 弹性硬限允许空闲时借用闲置内存、`MemorySwapMax=2G` 吸收短时尖峰，以及 `TasksMax=4096`/`CPUQuota`/`RuntimeMaxSec`/`KillMode=control-group`；若宿主机不支持 slice `set-property` 则探测一次并缓存结果，自动回退原有单作业 `MemoryMax=<perSlotMem>` + `MemorySwapMax=0`）、`BUBBLEWRAP`（Linux 强隔离模式，使用 `bwrap` 只读挂载根文件系统，用 `--tmpfs` 遮蔽 `/root`、`$HOME`、`workDir`、`dataDir` 后仅按需 `--ro-bind` 挂载当前工具链与包目录、`--bind` 挂载作业 `workDir`/`tmpDir`，并开启 `--unshare-net`/`--die-with-parent`；若宿主机 `systemd-run --user` 可用则自动在外层叠加上述 cgroup 弹性内存池）。若检测到 `oom_kill` 或退出码 `137`，回传 `RESOURCE_FAILED` (`retryable=true`) 触发自动重排。
   - **弹性内存池 + 单文件 `lean` 与多模块 `lake build` 差异化并发预算**：`CgroupGuard.computeBudget(configuredSlots, totalMemoryBytes, cpuCores, maxSeconds, activeBusySlots)` 将每槽均分软限 `memoryHighBytes` 固定为 `usable / configuredSlots`、弹性硬限 `memoryMaxBytes` 设为 `usable`，按实时活跃槽数计算单进程 `lean` 线程预算 `threads = min(ceil(maxCpu / activeBusySlots), (perSlotMem - 1GiB) / 512MiB, 16)`（单进程共享 `.olean` mmap），并单独收敛多模块 `lake build` 并发度 `buildThreads = min(threads, max(1, perSlotMem / 2GiB))`（掐断多 `lean` 子进程叠加 Mathlib 堆引发 OOM）。`WorkerEngine` 通过 `budgetProvider` 实时读取当前活跃槽数，`LeanExecutor` 在每个命令阶段启动前重算预算：对多模块 `lake build`（含 Phase 2 临时桩与 `ProjectDependencyCache` 上游依赖水合）注入 `LEAN_NUM_THREADS=$buildThreads`，对 `lake lean <target> -- -j$threads` 同时以 `LEAN_NUM_THREADS=$buildThreads` 约束脏依赖编译并以 `-j$threads` 保持单文件阐述满核，对 `lake env lean -j$threads` 与公理审计注入 `threads`，且日志首行同步打印 `[LEAN_NUM_THREADS=..., MemoryHigh=..., MemoryMax=...]`。

### 7.3 统一调度器（`JobDispatcher`）、零节点排队告警与超时豁免（`SessionLifecycleService`）

- **统一作业调度、按活跃槽利用率负载均衡与安全围栏**：基于单表 `jobs` 按 `priority DESC, created_at ASC, id ASC` 调度（全部参与读写锁的正式作业 `ACCEPTANCE`/`REBUILD`/`SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK`/`REFUTATION_CHECK = 100 > CHECK/LEAN = 10`，同级严格 FIFO）；同项目实施公平 FIFO 读写锁（`Jobs.isProjectLockDeferred` + `JobService.prepareAndClaimJobForDispatch` 在 `projects → jobs → sessions` 锁序下原子判定并基于最新主线实时组装清单，读写互不饥饿），不同项目与普通诊断（`NONE`）完全互不阻塞；仅向满足 `online && enabled && runtimeEnvHash in live.readyEnvs && freeSlots.isNotEmpty()` 且 `WorkerNodeRecord.allowsJobKind(kind)` 匹配的节点派单——4 个正交布尔开关完整划分全部 7 类作业：`LEAN`/`CHECK` 要求 `allowDiagnostic`，`SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK`/`REFUTATION_CHECK` 要求 `trusted && allowTypecheck`，`ACCEPTANCE`/`REBUILD`（含产物上传）要求 `trusted && allowAcceptance`（派发端与 Worker 接单端校验；已派发在途作业凭 `(jobId, workerNodeId, attempt, kind)` 归属完成产物上传与结果入库，避免运行中途调整节点算力分工时误杀已完成编译的作业），而普通用户注册节点默认保持 `enabled=false, trusted=false, allowDiagnostic=true, allowTypecheck=false, allowAcceptance=false, allowAgentSandbox=false`（上线不自动下载 Lean 工具链、不开启沙箱，待管理员在「算力网」按需开启；开启 Lean 调度后自动触发工具链预热并立即具备普通诊断角色）。在全部合规空闲节点之间，`JobDispatcher.pickLeastLoadedWorker` 按 **活跃槽利用率（`slotLoadRatio = occupiedSlotsCount / configuredSlots`）升序 → 剩余空闲槽数（`freeSlotsCount`）降序 → 最近派单时间（`lastAssignedAtMs`）升序 → 节点 ID 升序** 择优派发（取代原先按绝对空闲槽数挑最大节点导致小槽位节点长期饥饿冷缓存的策略），确保大小算力节点按槽位比例分摊负载并持续保持各自 `BuildSeedCache` 温热。内置 `central` 执行器通过进程内 `CentralLocalExecutor`（使用异步 `Channel<WorkerFrame>` 队列包装传输无关的 `WorkerEngine`，彻底消除同步重入与 `isLocal`/`yield()` 特判；停机时等待取消中的执行协程最多 2s 释放子进程）直连 `JobDispatcher` 与 `SourceStore`（无需绑定用户、无需 WebSocket 与 Blob 传输），且在调度普通诊断时若启用 `preferRemoteForDiagnostic` 并存在空闲远程诊断节点则优先派往远程节点；`TelemetryStore`、`Monitor` 与 `OperationsQueryService` 全部使用内置 `central` 的真实 `WorkerNodeId` UUID（并带 `isBuiltinCentral=true`），彻底消除虚构节点与监控重影。中央启动时自动回收上次异常退出遗留的在途作业，Worker 断线/心跳超时/删除时立即关闭对应 WebSocket（`Close 4002` + 3s 强制 `cancel()` 兜底，防止中央摘除节点后底层 `Pong` 仍应答导致客户端永久假死不重连）并由 `handleWorkerDisconnected` 触发重试或失败，并设 30s `DISPATCHING` ACK 超时、30s 重连待回传结果宽限与僵尸 `RUNNING` 作业自动对账（心跳失踪或超过 `maxTimeout + 120s` 硬超时均加锁重试/终结）、`(jobId, attempt)` 结果围栏核验、节点级授权批量 HTTP Blob Pull（`readAuthorizedSourceBlobs`/`readAuthorizedArtifactBlobs` 白名单校验 + `BlobCache.putVerified` SHA-256 校验）、单日志 32 MiB 上限、`JobLogStore` UTF-8 多字节边界对齐分片读与 Worker 断线重连后待回传结果队列。
- **零在线算力节点安全排队与心跳环境自愈**：当无匹配算力节点在线时，`check`（`LEAN`/`CHECK`）、`finish`、`split`、`submit_terminal` 均安全落库 `jobs`（`QUEUED`）返回 `202` 并在响应中附带 `warning`；`GET /api/operations` 的 `warnings` 实时汇总缺节点/供给中提示；待匹配 Worker 上线或工具链供给就绪并上报 `worker.runtime_ready` 后自动恢复派单。无论远程 WebSocket 节点（`WorkerWs`）还是内置 `CentralLocalExecutor`，心跳经 `JobDispatcher.onWorkerRuntimeHeartbeat` 发现节点 `readyEnvs` 变化（如节点本地失效破损 Mathlib 缓存）时，同步落库并广播节点状态，且在 `autoProvision=true` 时立即对该节点触发 `provisionNode(nodeId, force = false)` 后台自愈，同时跳过已入 `failedEnvs` 的环境防止失败循环。
- **活跃作业会话超时豁免**：`SessionLifecycleService.sweepExpiredSessions()` 统一豁免在 `jobs` 表存在任意活跃作业（`QUEUED`/`DISPATCHING`/`RUNNING`，覆盖 `LEAN`/`CHECK`/`SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK`/`ACCEPTANCE`）的 `ACTIVE` 会话不被不活动超时清理。

### 7.4 「参与协作」弹窗（个人工作区 ZIP、算力节点一键 ZIP 与 MCP 接入）与 `voirilean.py` 限时设计

- **统一「参与协作」入口**：面板右上角按钮统一为「参与协作」（同时在「从属计算节点」页提供快捷入口），弹窗顶部展示共用 `Work UUID`（复制/重置），下方分为 **「下载工作区 ZIP」**、**「下载算力节点 ZIP」** 与 **「MCP 接入」** 三个页签。算力节点页签支持自动探测目标系统、填写节点名、实时查看中央 OpenJDK 17 JRE 缓存就绪状态并一键流式下载免装 Java 的 `.zip` 部署包（`Voirilean.kt` 继续严格强制 Java `== 17`）；「MCP 接入」页签展示默认打码的免鉴权私密链接（显示/隐藏、复制与独立重置 `mcpToken`）以及请求头鉴权接入（`/api/mcp` + `X-User-UUID` 一键复制 JSON 配置）。
- **工作区模板与 CLI**：`AGENTS.md` 及五大技能 `skills/{voirilean-workflow,literature-aligned-planning,card-splitting-dag,genesis-formalization,lean-proof-and-notes}/SKILL.md` 完整写明：**文献对齐铁律**（定义、拆卡与证明路线必须优先严格对齐 `docs/` 与 `docs/shared/` 中的论文原文，严禁凭空规划冲突路线或拆出比论文更强/缺前提的子引理；缺论文时先联网检索权威文献并上传至 `docs/shared/`，仅在穷尽检索无参考时才允许自研路线）、`docs/shared/` 共享资料目录规范、`card.ownedPaths` 规则（支持单文件、多文件与 `src/<ModuleRoot>/Impl/` 目录前缀、`SPEC` 卡 `src/<ModuleRoot>/Specs/*.lean` 精确文件约束、并发无依赖兄弟卡路径/目录重叠判定、`notes/<CODE>.tex` 自动附带、严禁 `Specs`/`Impl` 反向 `import Targets`）、跨项目依赖 `.deps/<depSlug>/` 只读探索与申请规程及 `scratch/*.lean` 单文件 `LEAN` 诊断支持；内置 `scripts/voirilean.py`（零依赖 Python 3 标准库，含纯标准库 `multipart/form-data` 编码器，附 `scripts/vl.sh` 与 `scripts/vl.ps1`）仅从 `.voirilean/credentials.json` 加载凭据（已彻底移除 `.voirilean/session.json` 与 `doctor` 中的 `localSession`，所有会话命令须显式传 `--session <SID>` 或设置进程级 `VOIRILEAN_SESSION`）：

| CLI 命令（`bash scripts/vl.sh ...`） | 调用接口与说明 |
| --- | --- |
| `doctor [--all] [--sessions]` | `GET /work/me` —— 启动必跑自检：校验连接与凭据、账号能力、工作区 `sessionsDir`/当前会话 `sessionDir`、`activeSessionsCount` 与精简 `ACTIVE` 项目列表（`AgentProjectBrief`；传 `--all` 含非活跃项目、`--sessions` 按需展开 `activeSessions`） |
| `projects` | `GET /work/projects` —— 默认以紧凑单行格式列出可用项目（加 `--json` 取完整 `ProjectSummary`） |
| `docs [dir] [--project SLUG] [--non-recursive]` | `GET /work/project/{id}/docs` —— 默认紧凑单行列出主线与 `.deps/<depSlug>/` 目录（去重 `name`，加 `--json` 取 JSON） |
| `doc <path> [--project SLUG] [--start 1] [--end 200]` | `GET /work/project/{id}/doc` —— 默认输出元信息头 + 带行号原文（零 JSON 转义，加 `--json` 取 JSON；二进制文件提示改用 `download`） |
| `deps [--project SLUG]` | `GET /work/project/{id}/dependencies` —— 查看项目当前直接/传递依赖、钉选修订与上游最新版本、下游项目以及待审依赖变更申请 |
| `request-dep --action ADD\|UPGRADE\|REMOVE --upstream <depSlug> --reason "..." [--rev N] [--card CODE] [--project SLUG]` | `POST /work/project/{id}/dependency-requests` —— Agent 无需活跃会话随时提交项目间依赖新增/升级/移除申请（待管理员审批生效） |
| `cancel-dep-request <reqId> [--project SLUG]` | `DELETE /work/project/{id}/dependency-requests/{reqId}` —— 申请人自主撤回 `PENDING` 依赖申请 |
| `search <query> [--limit 60] [--project SLUG]` | `GET /work/project/{id}/search` —— 跨本地源码与全部已钉选上游依赖检索 Lean 定理/定义声明与位置 |
| `download <path> [--project SLUG] [--out LOCAL]` | `GET /work/project/{id}/doc/download` —— 下载项目主线二进制/PDF 论文至 `downloads/` 本地阅读 |
| `doc-write <path> [--project SLUG] (--from FILE \| --stdin \| --content TEXT)` | `POST /work/project/{id}/shared-docs` —— 向 Agent 共享目录 `docs/shared/` 写入或更新 UTF-8 文献索引/笔记 |
| `doc-upload <files...> [--project SLUG] [--dir DIR] [--path PATH]` | `POST /work/project/{id}/shared-docs/upload` —— 通过 `multipart/form-data` 上传论文 PDF/图片等二进制或文本文件至 `docs/shared/`（单文件上限 32 MiB） |
| `doc-rename <from> <to> [--project SLUG]` | `POST /work/project/{id}/shared-docs/rename` —— 在 `docs/shared/` 内重命名或移动文件/子目录 |
| `doc-delete <path> [--project SLUG] [--recursive]` | `DELETE /work/project/{id}/shared-docs` —— 删除 `docs/shared/` 内文件或子目录（禁止删改 `docs/shared` 根目录或 `.keep`） |
| `cards [--project SLUG] [--status ...] [--ready] [--q KEY]` | `GET /work/card/list` —— 筛选项目任务卡 |
| `card <cardIdOrCode> [--project SLUG]` | `GET /work/card/{id}` —— 读取详情、锁定目标、笔记与 `feedbacks` |
| `create-card --file <card.json> [--project SLUG]` | `POST /work/cards` —— 全局管理员或该项目管理员自主建卡 |
| `start <cardIdOrCode> [--project SLUG]` | `POST /work/session` —— 领卡并在工作区自动创建 `sessions/<sessionId>/` 本地临时目录（输出去壳紧凑 JSON 含 `localSessionDir`/`localSessionRelDir` 并在 `stderr` 打印单行提示；会话结束后目录保留不自动删除） |
| `status` | `GET /work/session/{id}/status` —— 状态轮询（含统一 `jobs` 列表，并自动续期会话） |
| `split --file <split.json> [--wait] [--full-log] [--timeout S]` | `POST /work/session/{id}/split` —— 提交单汇 DAG 子卡与临时桩预检（返回 `typecheckJobId`） |
| `submit-terminal --file <term.json> [--wait] [--full-log] [--timeout S]` | `POST /work/session/{id}/submit_terminal` —— `GENESIS` 提交终极卡（返回 `typecheckJobId`） |
| `giveup [--reason-type INVALID_STATEMENT\|TOO_HARD\|OTHER] --reason "..." [--evidence "..."]` | `POST /work/session/{id}/giveup` —— 结构化放弃并触发回滚检测 |
| `check [--kind LEAN\|CHECK\|SOURCE] [--path FILE] [--wait] [--full-log] [--timeout S]` | `POST /work/session/{id}/check` —— `SOURCE` 同步返回结果（`200`）；`LEAN`/`CHECK` 异步返回 `jobId`（`202`） |
| `finish --review-file <path> [--wait] [--full-log] [--timeout S]` | `POST /work/session/{id}/finish` —— 提交正式验收（返回 `jobId`） |
| `ls` / `read` / `write` / `delete` / `replace` | 虚拟工作区文件操作（`ls`/`read` 默认紧凑文本/带行号原文，任意命令可加 `--json` 输出去壳格式化 JSON；修改 `src/Targets/**` 等由服务端返回 `403`） |
| `log --job <id> [--follow] [--full-log] [--timeout S]` | 统一按字节偏移分页/跟踪任意作业日志（`--wait`/`--follow` 自动归档完整原始日志至 `sessions/<SID>/job-<jobId>.log`，超过 40 行时默认输出最后 40 行尾部摘要，加 `--full-log` 全量输出） |
| `cancel [--job <id>] [--reason "..."]` | `POST /work/session/{id}/job/{jobId}/cancel` —— 取消会话内进行中作业（省略 `--job` 时自动定位当前唯一活跃作业；验收作业取消后会话退回 `ACTIVE`） |

- **单卡任务边界（One Session = One Card）与多会话并发隔离**：`AGENTS.md`（精简单一信源，含 `MILESTONE` 模板路由）/ `CLAUDE.md` / `GEMINI.md` 与五大 `SKILL.md` 明确约定：**每次接到“领取并完成一个任务”指令时，始终领取一张新的 `READY` 卡片，严禁擅自接管同账号下的其他 `activeSessions`（除非用户明确给出 `--session <ID>`）**；遇到大型/多引理卡或复杂定义 `GENESIS` 时鼓励主动调用 `vl.sh split` 拆为单汇点子卡 DAG；一旦所领卡片达成任一终态（`finish` PASSED / `split` PASSED / `submit-terminal` PASSED / `giveup`），立即向用户汇报并硬停止，严禁自己认领拆出的子卡或第二张卡。同时，`vl.sh start` 会对 `sessionId` 做路径安全校验并在工作区自动创建专属临时目录 `sessions/<sessionId>/`（已加入工作区 `.gitignore`，会话结束后保留不自动删除），并在返回 JSON（`localSessionDir`/`localSessionRelDir`）及 `stderr` 中简洁提示 Agent 将本会话全部临时文件统一放入 `sessions/<sessionId>/`（禁止写入 `/tmp` 或工作区外部路径，且严禁触碰并发会话的 `sessions/<OTHER_SID>/`）。`voirilean.py` 所有会话子命令均支持 `--session <ID>` 与 `VOIRILEAN_SESSION` 环境变量，默认自动剥离 HTTP `ApiResponse` 外壳输出紧凑 JSON（`read`/`doc`/`ls`/`docs`/`projects`/`log` 默认输出人类与 LLM 友好的紧凑文本/带行号原文，任意命令均可传 `--json` 获取格式化 JSON），`stream_job_log` 自动将完整原始日志落盘至 `sessions/<SID>/job-<jobId>.log` 并在超过 40 行时默认输出最后 40 行尾部摘要（`--full-log` 全量流式输出），`download` 64 KiB 分块下载采用临时文件 + `os.replace` 原子落盘。
- **限时等待约定**：`check --wait` 与 `log --follow` 默认 `--timeout 600`（`check` 硬上限 `1800s`，`log --follow` 硬上限 `3600s`）；`finish --wait`、`split --wait`、`submit-terminal --wait` 默认 `--timeout 1200`（硬上限 `3600s`）。超时（`<=0` 报错，超过硬上限自动截断并在 `stderr` 提示）到达时 **不取消服务端后台作业**，打印 `jobId` 与恢复命令并以退出码 **`124`** 退出。

### 7.5 分布式云电脑内置托管 Agent 与 6 层防 Docker 泄露体系

1. **脑手分离与零密钥入沙箱架构**：
   - 中央 `AgentRunService` 监督本地回环 Bun Sidecar（`agent-sidecar/` 在构建期由 Gradle 打包进 `voirilean.jar` 内 `/agent-sidecar/server.js`，中央按需按 SHA-256 释放至 `dataDir/agent-sidecar/server.js` 并自动探测系统 `bun` 或经 `ArchiveDownloader` 便携下载至 `dataDir/agent-sidecar/bin/bun`；使用 `@earendil-works/pi-agent-core` + `@earendil-works/pi-ai/providers/all` `builtinModels()` + `@earendil-works/pi-ai/bun-oauth` `registerBunOAuthFlows()` 静态内嵌全部 OAuth 流程与续期实现 + 严格隔离的空 `BLANK_AUTH_CONTEXT` 防读取宿主机环境变量/凭据），直接支持 43+ 内置厂商与 OAuth 订阅登录/自动刷新（启动阶段即失败的 OAuth 会话直接返回 `400` 附带报错原因而不留僵尸会话），API Key 与 OAuth JSON 经 `AgentCrypto`（AES-256-GCM）落库、全链路日志与报错均做 `redactSecrets` 打码；
   - **预算校验与最大时长硬上限**：`maxSteps` 与 `maxTotalTokens` 取消硬夹断（缺省 `0` 不限，任意正整数原样生效，`< 0` 直接返回 `400 BadRequest`）；`maxDurationMinutes` 缺省取 `min(360, agent.maxDurationMinutes)`，须 `>= 1` 且不得超过 `central.yaml` 中管理员配置的 `agent.maxDurationMinutes`（默认 `1440` 分钟，超过返回 `400 BadRequest`；且在预领卡创建会话前即完成参数校验，零会话泄露）；沙箱容器 TTL 仅保留下限 `300s` 不再硬截断于 `86_400s`；`maxCards` 默认 `10`（`1..100`），单槽资源默认 `1536 MiB / 1.5 CPU / 256 pids`；
   - **网站统一治理与零手动配置镜像自动构建**：`central.yaml` 与 `worker.yaml` 均不包含 `agentSandbox` 配置节；节点始终探测本地 `docker info` 并通过心跳上报 Docker 可用性与镜像就绪状态，管理员在网页「算力网 → 节点配置」弹窗中启用云电脑沙箱并设置槽位（`1..32`，默认 `2`）及单容器资源上限（内存 `256..32768 MiB` 默认 `1536`、CPU `0.25..32` 核默认 `1.5`、进程数 `64..4096` 默认 `256`）后，中央通过 `CentralConfigUpdate` 即时下发至对应节点（含内置 `central` 与远程 Worker），节点收到后立即自动释放 `voirilean.jar` 内嵌 `/agent-sandbox/Dockerfile` 并在后台执行 `docker build -t voirilean-agent-sandbox:latest` 完成自动构建（并发锁去重）；
   - **Loop 异常重试、8 次退避、真实口径统计、全项目选卡与空池挂起唤醒**：Sidecar 对所有 LLM 调用异常（含限流、5xx、SSE 流中途截断无 `finish_reason`、网络抖动、中转站非标错误等）统一执行指数退避重试（`[2s, 4s, 8s, 16s, 30s, 60s, 60s, 60s]` 最多 8 次，解析服务端 `Retry-After` 并封顶 60s，每次重试自动剥除尾部半截失败 `assistant` 消息再 `agent.continue()`；8 次全部耗尽后按 `quota_exhausted`/`auth_failed`/`llm_error` 标记终态）；常规工具反馈（如 `loogle_search` 查无匹配/语法提示、`rg`/`grep` 无匹配或 Lean 编译迭代报错）均作为正常上下文反馈返回模型，绝不因连续搜不到或编译试错而误杀运行；累计总 Token 与预算上限统一按 `promptTokens（未缓存输入）+ cachedTokens（缓存读取）+ cacheWriteTokens（缓存写入）+ completionTokens（输出）` 统计，并实时回传每步瞬时上下文 `contextTokens`；后端移除 `AgentRunMode` 枚举，所有托管运行统一由单协程 `while (cardsCompleted < maxCards && withinBudget)` 循环驱动：若指定 `resumeSessionId` 或 `targetCardCode` 则强制限定单项目、`maxCards == 1` 且 `waitWhenIdle == false`（否则 `400`），否则按 `projectId`（留空则跨全部活跃项目按 `priority DESC, projectId ASC, code ASC`）自动经 `CardGraphValidator.checkClaimable` + `sessionLifecycle.createSession` 领卡并初始化 `sessions/<sid>/` 目录（若沙箱启动阶段失败则自动释放刚预领的会话），同时在 `ActiveSandboxBinding.attemptedCardKeys` 中按 `projectId:cardCode` 仅在成功领卡/接管后记录本次运行已尝试过的卡号（避免竞态抢卡失败误拉黑，也确保定点卡或自动领卡在 `TOO_HARD`/`GIVEN_UP` 放弃后绝不会被同一 Run 重复领回）；勾选 `waitWhenIdle` 后，当循环内暂时无可领卡则挂起进入 `WAITING` 状态（不消耗 LLM 额度，保留时长上限计时），在由 `PanelSnapshotService.revisionUpdates`（`project_changed` 事件）驱动的 `cardChangeSeq: MutableStateFlow<Long>` 上零漏失即时唤醒（辅以 30s 超时兜底）并 `continue` 回到循环顶部领卡恢复；每次完成前经 `/before-complete` 核验 PostgreSQL 真实 `sessions` 与 `jobs` 状态——若会话仍为 `ACTIVE` 且无在途 `ACCEPTANCE`/`SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK` 作业，先在原对话内保留 KV 缓存自动续推纠偏（最多 2 次），仍未结清则判定 `FAILED (incomplete_session)` 绝不误加 `cardsCompleted`；有效完成（证明验收、拆卡与经 `card_feedbacks` 核验的 `INVALID_STATEMENT` 证伪上报）计入 `cardsCompleted + 1`（`TOO_HARD`/其他放弃不计入），每轮结束将精确 `.jsonl` 字节偏移 `[startOffset, endOffset]` 与 `projectId`/结果写入 `rounds_json`；异常/超限终止时按 `autoGiveUpOnFailure` 自动 `giveup` 释放卡锁（绝不触碰存在在途正式作业的会话）或保留会话支持面板点击「基于此会话续跑」打开预填 `resumeSessionId` 的锁定单卡启动弹窗按需调整模型/节点/预算后续跑；`GET /api/agent/runs/{id}` 实时核验该会话仍为 `ACTIVE`、无在途正式作业且未被其他活跃内置 Agent 托管时才返回 `resumable=true`，`startRun` 接管 `resumeSessionId` 时同样做正式作业与防双开冲突校验（含进程内防双击占位，命中返回 `409 Conflict`）；
   - 外部联网工具（`web_fetch` 经双重 SSRF 防护、`loogle_search`、按引擎动态切换 Schema/说明的 `web_search` DeepSeek/Tavily/Brave/SearXNG，以及基于 `@earendil-works/pi-mcp` 的平台统一远程 Streamable HTTP `mcpServers`）运行在中央 Sidecar 侧，算力节点侧 Docker 云电脑容器以 `--rm --cap-drop=ALL --security-opt=no-new-privileges` 隔离运行，将 `rootDir/workspace` 与 `rootDir/tmp` 分别挂载至 `/workspace:rw` 与 `/tmp:rw`（允许容器联网访问公开资料，同时 `read`/`write`/`edit` 均支持相对路径与 `/workspace/...`、`/tmp/...` 绝对路径并严格防路径/符号链接逃逸）；
   - **单跳临时 `agt_` 令牌直连标准 Workspace（零 `voirilean.py` 分叉、零代理转发）**：每次运行生成独立随机 `agt_...` 令牌写入标准工作区 `.voirilean/credentials.json`，容器内 `scripts/vl.sh` 直接与中央 `/work/**` 通信；除 `POST /work/session`（`vl.sh start`）对 `agt_` 令牌返回 `403` 硬禁止手动领卡外，其余 `/work/**` 能力与本地 Workspace 完全一致（单项目模式仅约束中央自动选卡范围，不额外加接口作用域锁），运行结束立即吊销令牌，用户真 `workUuid` 与 LLM 凭据永不进容器；`READ` 读取大图（>1.5 MiB）时由纯 JDK `ImageIO` 自动缩放转 JPEG 返回多模态 `imageBase64` 供视觉模型阅读 `pdftoppm` 渲染后的论文 PDF 页面；多轮运行时每轮在 `/complete` 唤醒协程后复用同一沙箱并累加 `initialStepCount`/`initial*Tokens`，支持单次托管连续攻坚多张 `READY` 卡片。
2. **6 层防 Docker 容器泄露机制（`AgentSandboxManager` + `Power` + `WorkerWsClient`）**：
   - **第 1 层（实例级归属标签）**：所有受管容器统一打标 `voirilean.managed=true`、`voirilean.owner=<instanceKey>`、`voirilean.worker_pid`、`voirilean.sandbox_id`，精确区分同宿主机多实例互不误杀；
   - **第 2 层（容器 PID 1 自毁看门狗，防 `kill -9` / OOM）**：Worker 每 10s 触摸只读挂载的 `/run/vl-bridge/alive` mtime，容器 PID 1（`WATCHDOG_ENTRYPOINT`）每 5s 检查文件存在性与 mtime 差值，一旦 Worker 崩溃或被 `kill -9` 超过 45s 或触达 `VOIRILEAN_MAX_TTL_SEC` 立即自行 `exit 0` 并由 `--rm` 自动清除容器；
   - **第 3 层（同步批量停机清理 + JVM ShutdownHook）**：`Power.kt` 注册 `Runtime.getRuntime().addShutdownHook` 覆盖 `SIGTERM`/`SIGINT`/`Ctrl+C` 与自更新 `exit 75`，触发 `AgentSandboxManager.closeAll()` 先删 `alive` 标记、取消在途 `exec` 子进程、单批 `docker rm -f` 移除全部受管容器并清理临时目录；中央停机时 `AgentRunService.stop()` 同步广播 `central.sandbox_close`；
   - **第 4 层（启动孤儿清扫）**：Worker 与 `CentralLocalExecutor` 启动时调用 `cleanupStaleSandboxes()` 按 `voirilean.owner=<instanceKey>` 清理上次异常残留的容器与目录；
   - **第 5 层（创建前预登记与 `open`/`close` 竞态闭锁）**：在调用 `docker run` 之前即登记 `trackedDockerContainers`，并用 `cancelledBeforeOpen` 闭锁创建途中到来的 `close()` 指令，任何失败/取消/抢先关闭均立即执行 `docker rm -f` 与目录清理；
   - **第 6 层（断连宽限自清 + 重连对账 + 定期 TTL/存活巡检）**：Worker 断连超 45s 自动执行 `closeAll()`；重连收到 `CentralWelcome.activeSandboxIds` 立即通过 `reconcileActiveSandboxes()` 清除孤儿沙箱；看门狗每 30s 巡检容器存活与最大生命周期。

---

## 8. 面板前端架构（`frontend/`，第一性原理重构）

以 React 19 + TypeScript + 原生 WebGL2 重构全部展示与协作界面，彻底删除原 DQ 遗留组件与样式，全面采用 `camelCase` API、SPA 无刷新路由、`React.lazy` + `<Suspense>` 分块按需加载、类型化 SSE 实时驱动，以及**全站纯中性黑曜石暗色（Obsidian Dark，默认）+ 浅色编辑纸面（Editorial Light）双主题系统**：

- **视觉系统与顶层壳层（`styles.css`, `App.tsx`, `navigation.ts`, `CommandPalette.tsx`, `AuthModal.tsx`, `AccountView.tsx`）**：
  - 全站采用国风矿物雅色双主题系统（暗色玄墨 / 浅色宣纸，配黛青/霜青、竹青/碧玉、赭黄/鎏金、朱砂/丹砂），在 `frontend/client/styles.css` 以 `--vl-m-*` 令牌与可组合的 `.vlm-*` 编辑部原语作为单源真值（含排版微原语、全站唯一按钮原语 `.vlm-btn*`、印记/胶囊/色调、页壳/顶栏导航、表格/KPI/抽屉/空态/骨架）；主 CTA、激活页签与选中态统一为高对比黑白反色，危险操作为朱砂细线。`styles.css` 先于各业务页样式表加载，独立页面样式表零 `!important` 覆盖；进度条填充保持直角零间隙；全站遵循 `:root` 圆角阶梯，顶部悬浮胶囊、左侧模式栏、2D/3D 悬浮 HUD 胶囊与头像/圆点/滚动条滑块保留胶囊圆角。全局启用 `scrollbar-gutter: stable` 与滚动锁宽度补偿防水平抖动，禁用移动触控高亮闪烁，并对 2D/3D 交互画布启用防选区与手势约束。3D 宇宙（昼山/夜宇）与 Lean 3D 墨莲涌泉原生支持昼夜双境切换。
  - **顶部单行三列悬浮胶囊顶栏（`.vl-topbar`）** 取代旧左侧栏与浮动 `50vw` 叠加层：全站所有页面（3D 宇宙与全部非 3D 实用/编辑视图）统一采用 `display: grid; grid-template-columns: minmax(0, 1fr) auto minmax(0, 1fr)` 与 `--vl-scroll-lock-pad` 滚动锁补偿的左中右三枚 `.vl-glass` 悬浮毛玻璃胶囊；左侧区域（`.vl-topbar-left`）保留 `Voirilean` 品牌按钮（一键退回星系群全景）与**实时层级面包屑**（宇宙尺度显示 `/ 星系群全景`，进入项目后显示 `/ <项目名 ⌄> / [任务卡 | Lean 代码]` 内联视角切换胶囊（含带选中勾选标记的 Portal 项目切换菜单），进入治理项目工作区时同步显示 `/ 治理 / <slug>`）；居中导航统一收容全部 **6 大顶层领域**（`宇宙` / `调度中心` / `算力网` / `贡献榜` / `统计` / `治理`，`治理` 附待审批黄点；点击 `宇宙` 一律复位回到星系群全景，治理子页内点击 `治理` 一律复位回到项目管理列表），并按视口断点仅挂载单一 `<nav>` 地标；右侧保留全局工具（项目视图下的无边框实时 SSE 状态指示（附连接详情提示，避免误读为可点击按钮）、`⌘K` 检索、暗/亮主题切换经 `useLayoutEffect` 在浏览器绘制前同步更新 `data-theme` 并在切换瞬间通过 `.theme-switching` 原子禁用过渡消除按钮白底白字闪烁，按钮悬停/聚焦提前预载对侧 3D 分包，并通过可抢占的 `300ms` View Transitions 圆形波面过渡（连点调用 `skipTransition()` 即刻接管、暂停信号下沉至空间容器避免 `<App />` 顶层多余重绘）无缝贯通全站含 `3D 宇宙`（昼山/夜宇）与 `Lean 3D 墨莲涌泉`（宣纸/墨玉，改用 `useLayoutEffect` 同步重绘）在内的全部视图，已移除旧 `isDarkLean3D` 特判、`浅色 · 3D深空` 顶栏补丁与提示 toast；鉴权检测期间以呼吸闪烁等宽骨架 `.vl-topbar-user-skel` 消除右侧胶囊位移、用户名直达个人中心及以竖线隔离并带二次确认的退出按钮）；移动端（`<= 768px`）隐藏品牌文字保留 `<Orbit />` 图标、精简登录 CTA 为 `登录` 并仅展示叶级面包屑（项目切换保留下拉指示），彻底避免半字截断，同时底部采用居中悬浮毛玻璃胶囊底栏 `.vl-mobile-nav`（6 格领域切换带激活胶囊高亮并在 3D 沉浸态自动切换深空毛玻璃）。
  - **顶栏内联主视角 + 左侧纵向纯图标模式栏（`.vl-mode-rail`，位于 `<Suspense>` 之外、零闪烁零遮挡）**：
    - 首次打开 `/` 默认处于 **多项目星系群全景**（保持 URL 为 `/` 不污染 `?projectId=`），不渲染模式栏；
    - 进入任意项目后，`任务卡 | Lean 代码` 主视角直接收纳于顶栏左侧面包屑胶囊内；处于 `任务卡` 或 `Lean 代码` 视角时，屏幕左侧垂直居中挂载纯图标纵向毛玻璃悬浮栏 `.vl-mode-rail`，且两视角共用同一 `ProjectViewMode`（`3d / 2d / list`）模式状态（在 `任务卡` 对应 `3D 视图 / 2D 拓扑 / 卡片清单`，切至 `Lean 代码` 自动保持对应 `3D 星群 / 2D 模块图 / 模块分布`，悬浮附 `title` 与 `aria-label`），非 3D 实用视图通过 `.has-mode-rail` 自动左留安全边距互不压盖，2D 画布视图（`.vl-main-workspace.is-dag-view`）在桌面端采用 `height: max(100dvh, 620px)` 纵向 Flex 列并保留 `padding-top: 72px` 彻底清让固定顶栏且撑满底部全视口，彻底省去顶部第二排工具栏高度（项目「总纲」与「文件」入口收纳于单星系 3D HUD 底部并排按钮，所有源码与声明行号跳转统一落入「项目文件」）。
  - **弹窗顶部锚定、单层滑动胶囊、全端触控与输入防护**：`SlidingTabs` 采用按激活项精确布局偏移（`offsetLeft`/`offsetTop`/`offsetWidth`/`offsetHeight` + `border-box` 监听与 `rAF` 复测）定位的底层胶囊滑块（无重复文本节点，彻底消除 DOM/无障碍树重影与窄屏动态计数变更时的胶囊裁切或相邻重叠）；全站设置 `html { scroll-padding-top: 118px; }`（移动端 `72px`）并在切换项目子视图/模式时自动重置 `window.scrollTo(0, 0)`，防止页内锚点、声明跳行与总纲控制栏被顶栏或吸顶项目栏遮挡；`.vl-modal-backdrop` 采用顶部固定锚定（`align-items: flex-start; padding-top: clamp(28px, 8dvh, 92px)`）确保带标签页弹窗（`AuthModal` 等）切换页签时零垂直跳动；`.vl-modal` 拆分为 `overflow: hidden` 外壳 + 固定 `.vl-modal-head` + 内层 `.vl-modal-scroll`（`scrollbar-width: thin` 保证非滚动弹窗左右严格对称居中并配常驻细滚动条与底部 28px 渐隐遮罩防长表格硬腰斩）+ 可选独立轻洗分隔栏 `.vl-modal-foot`（`--vl-m-wash` + `1px` `--vl-m-line` 顶线，统一宣纸/玄墨底与青瓷聚焦环）（`CreateProjectModal`、`CreateCardModal`、`StartAgentModal`、`ComputeGridView` 节点配置均统一通过 `Modal.footer` 置于滚动区之外彻底杜绝按钮跌出首屏）；`SlideOverDrawer` 移动端采用双行顶栏（首行左标题 + 右固定关闭按钮，次行独立排布操作按钮，彻底消除 `SessionJobsDrawer`/`CardDossierDrawer`/`JobDetailDrawer` 长卡号碰撞与关闭键出界裁切）；异步列表、运行台看板、算力网、总纲、3D/2D 模块图谱、系统设置与详情抽屉（`Leaderboard`、`MissionControlView`、`MissionAnalyticsTab`、`ComputeGridView`、`ProjectOverviewEditor`、`ProjectDependenciesTab`、`SystemSettingsTab`、`CardDossierDrawer`、`LeanConstellation3D`、`LeanSpectralGraph2D`）统一采用结构化骨架屏与错误重试按钮消除假空态/`0` 值闪烁；`TimingGanttBar` 标为“多段耗时构成条”（9px 高度配 2px 分段间隙及含占比悬浮提示），单作业条采用最大余数法使各阶段整秒之和严格对齐墙上总耗时（悬浮显示毫秒级精确值），队列条件均值双卡片对称提供虚线悬浮口径提示与下方统一高对比脚注（`--text-2`），会话作业列表在多作业等比缩放时顶部显式标出最长作业比例基准；`ProjectDocsDrive` 统一提供全仓库文件浏览与源码行号直达能力（支持 `initialPath` / `initialLine` 透传给 `<CodeViewer targetLine>` 并同步 `?doc=...&line=...`，在项目「文件」视图下以 `readOnly` 只读浏览全部源码 `src/`、`src/Targets/`、`.deps/`、`docs/`、`notes/` 与 `OVERVIEW.md`，管理员页头附「前往治理管理文件 ↗」直达；在「治理 · 文件」下顶部附文件规模摘要条并开放 `docs/` 上传/新建/重命名/删除），切目录/切文件采用单调序号防中断噪音，预览头部路径单行截断并附完整 `title`、只读/共享徽章单行精简（`只读共享` / `共享可编辑`）保持操作按钮同行对齐；桌面端采用视口定高双栏独立滚动（左侧 `minmax(290px, 35%)` 留足文件名宽度）、超 40 项大目录自动启用目录内检索与 80 项分页加载（防千文件目录 DOM 膨胀与右侧空洞），桌面端文件操作图标采用悬停右缘浮层（非悬停态文件名享 100% 宽度不挤压截断）并提高暗色图标对比度，PDF 预览附「新标签页打开 ↗」兜底条并在卸载/切文件时立即重置 `iframe.src = "about:blank"` 防止残留合成层，移动端目录胶囊折行展示无右缘裁切；`2D 拓扑` 切换全图与子图坐标系时瞬时居中零白屏、左下角缩略导航图默认收起按需点击展开（激活时采用反色 CTA 高亮按钮）防压盖首列节点、`fitNodes` 底部留足安全边距防底排节点裁切、深/浅色模式下常规节点/淡出节点/连线与虚线已取消节点均保持高对比度清晰可读且搜索信标胶囊避让邻接节点、工具栏在常态与筛选态下均保留带方向箭头色标（`→前置边` / `→下游边`）与节点状态圆点彻底区分的内联精简图例且移动端画布高度锁定于底栏上方确保缩放控件首屏完整露出、卡片清单与 2D 拓扑统一有效/全量统计分母口径（卡片清单桌面端采用固定列宽（卡号 26% 配合 `middleTruncate` 保留首尾辨识度并附完整 `title`）消除 `1280px` 横向溢出、移动端采用 3 列紧凑微统计网格将单卡高度压至约 185px、默认 25 条/页并在顶部与底部同步配备分页条免 7000px 长滑翻页）、表格筛选栏与 `2D 拓扑` 桌面端统一收敛为单行紧凑筛选工具栏并精简页头释放约 68% 视口高度给画布（`2D 模块图` 同步释放约 72% 视口高度）；勾选「隐藏已取消/回滚」时同步收起空置的已隐藏状态标签页（取消勾选即恢复）并支持移动端整卡点击，3D 星系图例与宇宙星系标签统一使用全站规范状态圆点（`进行中` 统一为蓝点 `dot-active`、`已完成` 为绿点、`就绪` 为白点、`待依赖` 采用空心圆环与淡灰 `已取消` 明确区分，并在 2D 拓扑画布中同步体现）与「待审/复核」术语，宇宙首页顶栏常驻「实时」状态胶囊并并行拉取主星系拓扑（背景星系按卡片规模降序优先拉取，加载中星系展示等比微光晕与「载入星团中…」提示），宇宙群全景机位自动上移避开左下遥测胶囊并在竖屏移动端居中放大星系群分布，宇宙群星系标签（复用 `spatial/overviewLabelLayout.ts`）执行纯镜头近远顺序的遮挡去重（带 `0.03` 滞回防旋转闪烁；无全局数量上限与远景硬封禁——互相遮挡时仅留更近项，无遮挡的远处星系群仍展示其最前面的一座；无无碰撞局部空位或引线穿核/穿框时非悬停项置 `callout: null` 仅留细腻星环、绝不强画叠字），常态采用极简细横线与单行柔银标题（悬停/选中时提亮并展开 `已证 / 总数 · %`，同时柔和淡化邻标；不画暗框、引线避让标签与星核、不支持点击标签飞入仅保留双击星系飞入）并同步扩大星系拾取半径与双端双击检测、竖屏移动端自动抬升俯仰角并采用多方位+扩大避核净空（`>= 38px`）+无漏置引导线兜底与完整星系名宽限，确保居中主星系标牌稳定展示且不压核，3D HUD 深色令牌提升次级文本与提示对比度（`--text-2: #D4D4D8`、`--text-3: #A1A1AA`、`rgba(250,250,250,0.90)`）、选中星系时直接于底部遥测栏展示完整信息与「进入星系 ↗」按钮，星系群首帧 6 并发无延迟加载消除远端星系微点空窗；`math.ts` `\maketitle` 自动按首个 `\\` 拆离主标题与副标题 `.tex-subtitle` 防止超大 H1 粘连，完整支持 Pandoc 跨行 `\[...\]`、跨行 `` `\boxed{...}`{=tex} ``、平衡括号 `(S=s\^{-1}(0))`、内嵌转义括号 `\[X\]`、`\left{`/`\right}`/`\middle\|`、`*` 下标还原、文档级单字母/简式括号公式、公式容器统一附 `role="math"` 与 `aria-label` 无障碍标签（配合 `.doc-content .katex` 显式前景继承）、行内代码路径语义 `<wbr>` 断行（`insertCodePathBreaks`，保护 `.lean`/`.tex` 后缀不拆裂）与安全行内公式渲染（`renderInlineMathHtml` / `<InlineMathText>` 复用于运行台任务卡摘要与卡片档案标题），`RenderedMathView` 自动为 `>= 4` 节的长 Markdown/TeX 文档提供可折叠「文档目录」快速跳转（`.doc-toc`，`flex-shrink: 0` 保证长目录滚区内逐行完整清晰）、以 `requestAnimationFrame` 节流监测溢出 `.math-block`（零 `ResizeObserver loop` 告警）并开启可见细横滑条与右缘渐隐滚动提示（`tabindex="0"` 支持键盘横滑），TeX 表格容器启用 `width: max-content; min-width: 100%` 横滑保护短列不竖排折字且原始 `.tex` 源码联动换行；`body` 启用克制明暗过渡、`.vl-chk` 禁止折行且浅色禁用态保持高对比边框/勾选填充，全宽匹配工作区尺寸的懒加载骨架屏（`.vl-page-skeleton` + `.vl-skel-grid`）并配首屏空闲后自动预取主域 Chunk 消除切页闪烁；移动端（`<= 768px`）统一覆盖全部文本/搜索/密码/邮箱/数字 `<input>` 与 `<textarea>` 为 `font-size: 16px` 防 iOS 自动缩放，顶栏触控按钮（含用户按钮 `min-width: 40px`）与弹窗底部操作按钮最小触控高度 `>= 40px`、治理项目与系统设置页签统一采用无框青瓷底线 `.vlm-utabs`（`admin/governance.css`，已清退旧 `.vl-panel-tabs`/`.vl-settings-tabs`/`.vl-badge`/`.vl-card-box`/`.vl-user-table`/`.vl-drive-*` 双轨及 `settingsAdmin.css`），`算力网` 移动端保留 2×2 紧凑指标趋势网格压缩单节点高度、其余紧凑交互控件最小触控高度 `>= 36px`（声明大纲项 `.vlm-btn.vl-decl-item` 恒为 `height: auto` 防多行重叠），窄屏 `<= 640px` 隐藏项目子视图冗余副眉并收紧 Dock/标题间距释放画布空间，窄屏 `LeanTreemapView` 分组折行展示无裁切，其余窄屏 `SlidingTabs` 自动转为单行横向滑动条且 `PaginationBar`（超 2 页时桌面端提供智能页码直达跳转，超 7 页支持输入页码配高对比边框与显式「跳转」按钮直达） 在 `<= 640px` 收敛为三列单行对称网格。
  - **`CommandPalette.tsx`**（`⌘K` / `Ctrl+K`）支持跨项目、当前项目全部任务卡、全项目 Lean 模块（打开 `⌘K` 时自动按需水合与缓存 `snapshot.modules`，无需先进入 Lean 视图即可即时匹配模块文件名与按需 `/api/module-search` 声明，检索与水合期间明确展示加载微动效而非误报无结果，并在输入栏下方明确标注当前卡片与 Lean 作用域）的键盘即时检索与跳转（模块行右侧仅展示目录层级与声明计数避免文件名双重截断，空查询时精简各类首屏条数 `3/3/2` 让「快捷操作」分组在 1280×800 首屏直接可见，列表底缘附 44px 渐隐滚动遮罩与 `scroll-padding-bottom` 防硬腰斩），以及快速切换主题与视图。
  - 共享基础层保留精简模块化工具：`api.ts`（单一 `rawRequest` + `postJson` / `cardEndpoint` / `readStorage` / `writeStorage`，支持 `fetchDocument` / `cancelJob` / `forceCloseSession` / `fetchPanelSessionDetail` / `fetchPanelJobLog` / `approveTerminalCard` / 流式下载进度）、`schema.ts`（复用 `JobExecutionFields` 等共享字段接口）、`domain.ts`（含 `isVoidedCard` / `isDebrisCard` / `selectFrontierNodes` / `badgeToneToMineral` / `isCardPendingReview` / `canRepairCardTarget` / `canRollbackTerminalToGenesis` / `jobKindShortLabel` / `LAKE_COMPILE_STEP_KEYS` / `LAKE_COMPILE_STEP_LABELS` / `jobDisplayStateLabel` / `canCancelJob` / `patchJobProgressRow` / `sessionStatusLabel` / `sessionStatusTone` / `buildCacheBadgeMeta` 共享领域谓词与状态元数据映射）、`format.ts`（含 `computeFourStageTiming` / `errorMessage` / `finishedJobDurationMs` / `matchesQuery` / `compactDateTime` / `clockTimeMs` / `formatSandboxMemMb` / `setBoundedCache` / `computeProgressIntPercent`）、`browser.ts`（含 `acquireBodyScrollLock` 与 `copyTextToClipboard`）、`hooks.ts`（共享 `useMediaQuery` / `useDeclarationLinks` / `useNowSec` / `useBackdropDismiss`（所有弹窗/抽屉/命令面板/移动端底部选择器统一要求按下与抬起均落在遮罩层本身才关闭，杜绝窗内拖拽选中滑出误关）/ `useDialogEscapeAndScrollLock` 与 `useDismissibleLayer`（共用统一 Esc 顶层弹栈防嵌套弹层误关抽屉）/ `usePopoverDismiss`（支持 `captureEscape` / `ignorePortaledSelect`）/ `isEditableTarget` / `useAbortableLoader` / `useKeyedAction` / `useClientPagination` / `useDebouncedModuleSearch` / `shallowEqual` 与统一 `promptDangerAction` 取消作业/强制释放/回滚 GENESIS 确认弹窗动作）、`pointerGestures.ts`（跨 2D 与 3D 共享的 `createPanZoom2DController` / `computeZoomAround` / `createDoubleTapDetector` / `computeBounds2D` / `usePanZoom2D` / 多指触控与轨道指针防滚动手势内核，复用于 `CardDagCanvas.tsx`、`LeanSpectralGraph2D.tsx`、`CosmosCanvas.tsx` 与 `LeanConstellation3D.tsx`）、`LeanShared.tsx`（Lean 三视图共享 `layerColor` / `layerRgb` / `layerColumnLabel` / `useLayerFilterStats` / `analyzeLeanImportGraph`、`<LeanLayerFilterTabs />` 与无框矿物轨道加载态 `<LeanLoadingOverlay />`（样式提升至全局 `styles.css`，并由 `App.tsx` 复用于主 3D 空间舞台 `Suspense` 占位与初始 `!projectsLoaded` 加载态））、`spatial/threeUtils.ts`（Three.js 共享 `srgbColor` / `disposeObjectTree` / `disposeWebGLRenderer`）、`useSseEvents.ts`（全局单连接共享 SSE Hub （`useSseResource<T>` 内置 32 条轻量 SWR 内存缓存，跨顶层领域切回贡献榜/算力网/耗时分析时即时呈现暖数据零骨架闪烁并后台静默复检），复用单一 `EventSource("/api/events")` 并在 SPA 路由切换期间保持连接常驻仅在鉴权变更或 `pagehide` 时重连/关闭，且在组件卸载/关闭抽屉或 `⌘K` 时改以单调请求序号丢弃过期响应而非强行 `abort()` 在途短请求，彻底消除 `/api/events` 与 `/api/snapshot` 的 `ERR_ABORTED` 网络噪音，监听 `project_changed`/`jobs_changed`/`workers_changed`/`job_progress` 并按 `document.hidden` 脏标记切回补刷，首屏直拉零延迟且对 SSE 事件突发启用可配置尾缘防抖合并 `sseDebounceMs` 彻底消除 `/api/monitor` 与 `/api/queue-metrics` 等聚合接口重复并发请求；`CommandPalette` 与 `LeanAtlasView` 的 `/api/module-search` 采用 300ms 防抖与单调序号丢弃过期响应避免打字中断噪音），`useSnapshot.ts`（非 `lean` 子视图仅传 `omitModules=1` 拉取极简 8 字段卡片拓扑与依赖边且按 `(projectId, stateVersion)` 缓存已加载模块并在切入 `lean` 视图时于首帧同步标记 `modulesPending` 零 `0 模块` 闪烁后触发含 `modules` 的全量拉取、跨顶层领域保留快照并按 `ETag` 轻量复检，并含按 3 并发小批次拉取且跳过当前活跃项目的多项目轻量卡片图缓存 `useUniverseCardGraphs`）、`FormControls.tsx`（含 `CopyButton` / 全手写零原生浏览器 `<select>` 的自定义 WAI-ARIA `VlSelect`（支持 `searchable` 实时关键词检索与完整 `aria-label` 无障碍绑定，用于 47 厂商与内置模型下拉选择）/`VlCheckbox`/`SearchInput`/`SlidingTabs`/`PaginationBar`（超 2 页时桌面端提供智能页码直达跳转，超 7 页支持输入页码配高对比边框与显式「跳转」按钮直达）/`DagZoomControls`/`SkeletonLines`/`TableSkeletonRows`/`isLongExpandableText`/`ExpandableText`）、`Modal.tsx`（Portal 挂载，复用于 `DialogHost.tsx`）、`DialogHost.tsx`（全站统一自定义确认/输入模态对话框服务，彻底取代所有浏览器原生 `window.confirm`/`window.prompt`/`window.alert`）、`ToastHost.tsx`（全站命令式全局悬浮 Toast 通知服务 `toast.ok/error/warn/info`，Portal 挂载于桌面右上角顶栏下方 / 移动端顶部居中且 `z-index: 420` 高于弹窗与抽屉，自动消失、鼠标悬停暂停、最多 3 条堆叠与 1.5s 防刷屏去重，彻底替代全站散落的文档流内联 `.vl-success` 成功绿框、瞬态按钮报错与孤立主题提示，不再挤动页面布局）、`SlideOverDrawer.tsx`（`CardDossierDrawer`、`SessionJobsDrawer`、`JobDetailDrawer` 与 `AgentRunDrawer` 共用宽幅右侧滑出抽屉壳，统一「全屏展开 / 还原宽度 / 关闭面板」操作文案）、`TimingGanttBar.tsx`（共用 4 段作业耗时甘特条）、`ProjectOverviewEditor.tsx`（统一项目总纲预览与管理中心编辑）、`prismInit.ts` + `highlight.ts`（按需加载 `prismjs` 负责 LaTeX/Markdown/TOML/JSON/YAML/Python/Bash 7 门语言 + 保留精简 Lean 4 嵌套注释/文档块内反引号标识符/禁用词高亮器与共享 `escapeHtml`）、`CodeViewer.tsx`（支持 `targetLine` 行高亮与滚动定位，自动换行按词边界优先断行避免拆裂标识符）、`mathCore.ts`（纯零依赖数学/缓动/配色与画布字体常量，供 3D/2D/动效模块直接引入，隔离 KaTeX/Marked/Prism 出首屏入口）、`math.ts`（仅含文档/TeX/Markdown 渲染，不重导出 `mathCore.ts`）与 `RenderedMathView.tsx`；`build-options.ts` 在存在 `font/woff2` 时自动剔除冗余 `woff`/`ttf` 字体回退；`build.ts` 仅在开发模式或 `SOURCEMAP=1` 时生成外置 `.js.map`（生产构建体积直降约 7.85 MB 且不暴露源码），并自动移除 Bun splitting 产出的未引用重复懒加载 `.css` chunk（全部样式已按原始层叠顺序打包进 HTML 引用的 `style-*.css`）；全部 8 处数据表格统一经 `.vl-resp-table` 单一 JSX 树与 `@media (max-width: 768px)` 响应式卡片变形渲染。
- **原生 WebGL2 3D 宇宙展示引擎与对称双视图（`cosmos/cosmosShaders.ts`, `cosmos/cosmosLayout.ts`, `cosmos/cosmosLabelLayer.ts`, `cosmos/CosmosCanvas.tsx`, `cosmos/CardDagCanvas.tsx`, `cosmos/CardPracticalViews.tsx`, `ProjectOverviewEditor.tsx`）**：
  - **原生 WebGL2 `#version 300 es` 多尺度连续引力场管线（15 支着色器）**：纯黑曜石深空天穹（**彻底移除所有程序化背景白点**，保证画面中每一点星光皆为真实任务卡）、无悬浮原点黑洞圈/天穹切片的单张连续奇点时空流形与单一闭合等势线融合引力场（`BULK_STRATA_VS` / `BULK_STRATA_FS`：`fwidth` 导数抗锯齿极细等势线，外部大宇宙奇点与各星系内部黑洞通过真实势能叠加形成洛希瓣潮汐弯曲与鞍点过渡，收紧星系局部下沉深度以对齐黑洞中心，星系内部移除交叉次级旋丝与半截谐波环仅保留零交叉闭合等势线，主旋丝退避星系盆地之外并放宽远场视界裁剪基准使星系内抬眼仍可见大宇宙主场）、星系体积星尘底光（`GALAXY_VOLUME_VS` / `GALAXY_VOLUME_FS`：分离暖核 `vec3(1.0, 0.92, 0.78)` 与冷臂 `vec3(0.78, 0.86, 0.96)`，带平视柔化与软高光肩部压制，主星系内对远景星盘平滑衰减以防过曝白条）、HDR 半分辨率辉光模糊与单一 `COMPOSITE_FS` ACES 色调映射、全宇宙多星系双通道 `gl.POINTS` **幂律星等光学点扩散着色器（前景/主星系保持超巨星灯塔 4 向天文衍射十字星芒 + 柔和冕晕、主序星旋臂星云底光及 `0.76~1.4 px` 针尖钻石微点；非当前星系且距相机 `>= 2600` 的远景星点拆至低能小尺寸通道，按真实距离收敛至 `2.2–5.8 px` 并禁用远景十字芒以防地平线叠加过曝白条）**批渲染真实卡片星点、84 步 Schwarzschild 测地线引力透镜厚重吸积盘黑洞（全景下平滑放大吸积盘存在感）、双质量行星/恒星/创世白洞/**三级分层星环浑天仪圣殿 `SPEC` 行星**（近景以解析球面光线追踪渲染多阶 fBM 凹凸黑曜石盆地、纹脉象牙大理石高原、极地冰冠与微透流云，镶嵌夜半球发光的赤道/经线/板块金纹，并经 `uRingStyle` 按层级严格区分星环：`Tier-1` 圣殿主星环绕 `2.28R` 主赤道星环与慢速进动的 `1.90R` 倾角子午环，`Tier-2` 规约行星佩戴轻盈单层赤道环 `2.05R`，`Tier-3` 规约卫星为无环鎏金大理石卫星 `uRingStyle = 0`，完整实现行星本影与环带双向投射阴影、前后深度排序遮挡及 6 状态动态配色；中景同步采用带强制离轴晨昏线、临边昏暗与匹配层级环提示的解析球实现 3 级 LOD 无缝过渡）、以及仅在悬停/选中或深入星系内部才显现的克制发丝级共面轨道线（行星与卫星轨道倾角归零 `inc = 0` 确保同心嵌套零交叉；单系统二级行星 `> 10` 仅绘制最外轨与悬停/选中轨，三级卫星 `> 6` 仅在悬停/选中时显示；恒星聚焦/近景隐藏穿过自身的 `Tier-1` 银心轨道线并柔和衰减出屏长跨度依赖弧线）。
  - **全平台真实卡片同步渲染、奇点共转星系群、幂律星等双旋臂涡旋星系与自底向上零穿模引力领地（`cosmosLayout.ts`）**：
    - `buildUniverseGalaxies(projects)` 以固定原点奇点（`UNIVERSE_ORIGIN_POS = [0, 0, 0]`、`UNIVERSE_REF_BASIN_SCALE = 6800`）与共享时空势阱函数 `evaluateSpacetimeWellY` 为基准，严格按卡片总数与 slug 确定性排序、以统一角速度 `UNIVERSE_ORBIT_SPEED` 在分环安全轨道（`orbitR = 3700 + 5400 * ring`、`radius <= 1850`）共转排布，并通过 `buildGalaxyOrientationBasis` 赋予贴合势阱斜率且阻尼受限的近平面微倾（`<= 6°`），切换项目与任意时刻 `t` 下星系间距永不瞬移、零碰撞；
    - 宇宙群全景下通过 `useUniverseCardGraphs` 拉取全部项目的真实卡片拓扑，**同步真实渲染每一座星系内的黑洞、白洞与全部真实任务卡星点**——7 卡、80 卡与 1,282 卡项目的体量差距一眼真实可见，且从星系群推镜进入任意星系全程零贴图切换、零淡入闪烁；
    - 单星系内采用 **严格三层星系扇区展开（`0 = 黑洞/白洞`、`1 = 超巨星/巨星/矮星（含直挂银心主旋臂的 MILESTONE 阶段主星）与 SPEC 浑天仪主星`、`2 = 行星`、`3 = 卫星`，全局保证 `0 <= tier <= 3`）**、**深宽 `SPEC` 子枢纽双侧提升（`TERMINAL` 与 `GENESIS` 两侧均按 `allSubtreeHeight` 将深层或宽分支 `SPEC` 子枢纽提升为独立 `Tier-1` 圣殿主星，避免深层规约树被拍扁成拥挤卫星群）**、**自底向上精确包络（`bodyVisualExtent`）无重叠同心轨道分配（Tier-2 `SPEC` 半径压缩至母星 `0.18~0.22×` 且每颗行星轨道严格累加子系统包络与安全净空，先建子系统后以真实 `systemR` 参与三维排斥松弛）**、**按 `subtreeSize` 分级的幂律星等体量（>2.4× 半径跨度，覆盖主干章节与大型深层子枢纽并沿双旋臂中脊均匀分布超巨星灯塔）**、**活态子卡自动跨越已回滚/作废祖先重挂最近活态祖先（已作废/回滚卡不生成 3D 天体，绝不连带隐藏主线已保留的 `COMPLETED` 子树）**与 **Float64 相机相对原点偏移**：恒星排布于 **紧凑三维椭球银心核球（`orbitY` 厚度）+ 中心对称的双臂满圈指数盘对数涡旋（`180°` 对称、单臂卷绕近整圈并附自然羽状拖尾支刺，保证四象限星数均衡、内臂致密外尖轻盈且留出宽阔清晰的臂间暗裂隙）**，经分级三维最小间距排斥松弛后绕银河纵轴以统一密度波角速度（`GALAXY_PATTERN_SPEED = 0.0052`）柱面共转，任意时刻 `t >= 0` 三维天体（含双环包络）间距严格大于防撞下限；`GENESIS` 白洞以同一密度波角速度共转衔接于主旋臂尾端并随外围规约群真实包络动态外推防穿模，外围 `SPEC` 浑天仪主星组成统一角速度共转的三维排斥星群（`orbitSpeed = 0.012`、`inc = 0`），由白洞/银心提供真实定向光照并在任意时刻保持完整星环安全净空；
    - **内聚引力圈与延后远距舒展（`effectiveOrbitRadius`）**：近景保持精确自底向上无重叠近轨，远景（`moonFarT` 延迟至相机距离 `220..1050` 生效）才让行星与卫星温和单调舒展（行星 `orbitR * 1.26 + 3.8`、卫星至少大于原轨 `1.35× + 1.2`），既不叠死成单像素，又严格保持在各自母恒星的清晰引力领地内绝不窜入邻星或冲散臂间暗带。
  - **无缝 L1–L2 连续过渡、全自由度 3D 探索、连续 3 级 LOD 与防重叠极简标牌（`CosmosCanvas.tsx`）**：
    - L1 宇宙全景与 L2 星系内部共享同一连续时空流形与平滑 `manifoldFade`（移除硬 `reportedScope` 闪烁与滚轮强行 `flyTo` 劫持），支持对称俯仰旋转与触控板双指缩放；**未选中任何星体时向前缩放仅锚定引力中心（宇宙奇点或最近/当前星系中心黑洞），绝不飞向空白处或未选中恒星**；**单击选中任意星体即平滑将其设为缩放参考点与旋转轴**（`Esc` 或点击空白无跳变释放），同时保留 450ms 磁吸式纯滚轮/捏合自动进星系、跨星系天体优先拾取、自由平移脱轨与零跳变三阶退焦（`tier3/tier2/tier1&0`）及防瞬移守卫；
    - 每帧按天体屏幕投影半径 `pxR` 连续切换三级渲染：`pxR >= 5.2` 即启用全 3D 体积光追/多阶 fBM；`2.4 <= pxR < 5.2`（行星/卫星/晶石至 `2.8`）使用带立体明暗与临边昏暗的 2D 解析替身；更远天体合并入全宇宙单次 `gl.POINTS` 滤色星光批调用；`computeUniverseOverviewDistance` 在星系未加载前返回 `9800` 并经 `initialUniverseAlignedRef` 与单星系解锁下限保护连续缩放切域逻辑，同时 `CosmosCameraCommand` 经 `onConsumeCameraCmd` 执行即消费清零，并在模块级 `savedCosmosView` 快照中持久化卸载时的相机姿态（`yaw`/`pitch`/`distance`/`target`/`panOffset`，飞行途中落点自动折算）、聚焦天体/预览卡、模拟时刻 `simTime` 与暂停态，彻底杜绝首屏 `/` 误自动跳入单星系以及由 2D 拓扑 / 卡片清单 / Lean 视图切回同项目 3D 星系重新挂载时视角被重置回全景总览；单星系 3D HUD 保持自适应内容宽度与极简信息展示（进度、净代码/定理数、独立拆行的状态圆点图例与操作提示、以及底部并排「总纲」「文件」直达按钮）；宇宙群星系标牌仅在 `universe` 尺度显现，严格杜绝与星系模式 `<ProjectDock />` 底栏重影（移动端标牌上限放宽至 `206–216px` 完整呈现长星系名，`已归档` 圆点在深色 HUD 下提亮至 `#A1A1AA` 带细描边确保高对比）；星系全景默认以 `32°` 斜俯仰角（`pitch = 0.56`）居中框选完整双旋臂与 `GENESIS`，仅显示 `TERMINAL`/`GENESIS`、经空间分散精选的至多 6 颗超巨星旋臂地标及当前悬停/选中卡号，并经屏幕边界框防重叠剔除，彻底消除末梢卡号刷屏；
    - **严格分级星团点选、聚焦隔离（`focusTier1Id`）与选中按需加载详情**：宇宙群尺度仅允许点选星系；星系全景下仅允许点选 `tier <= 1` 中心天体（黑洞、白洞、各恒星与 `SPEC` 浑天仪主星），并为带行星团的 `Tier-1` 恒星/浑天仪主星自动生成覆盖整个行星团投影范围的整团点击区（点击星团任意位置均稳定命中中心天体，彻底消除鼠标抖动误触微点）；单击选中任意天体立即基于极简图节点展示卡号、标题、状态、父卡与前置依赖数，同时按需调用 `GET /api/cards/{code}/detail`（带 `(projectId, stateVersion, code)` 64 条 LRU 缓存）填充完成耗时与源码文件数，底部仅保留单一「档案」主按钮，点击时将已预取详情直接透传给 `CardDossierDrawer` 消除重复请求；双击飞入某颗恒星或 `Tier-1 SPEC` 圣殿主星后，按真实子系统最大轨道自动取景框住全部二级行星，并以 `focusTier1Id` 严格隔离当前聚焦子星系的轨道线、标牌与二级行星点选（不再误把所有同挂 `GENESIS` 的邻近 `SPEC` 卫星同时放开点选）；再次双击飞入某颗行星后解锁其三级卫星点选；滚轮拉远无缝收回子层点选且绝不突跳相机焦点；交互支持**左键拖拽旋转、右键/中键/`Shift` 或 `Alt`+左键拖拽按屏幕平面 1:1 像素跟随平移（含共转近轨 `panOffset` 叠加与捕获阶段 `mousedown`/`pointerdown`/`auxclick`/`contextmenu` 拦截）、滚轮缩放、`Space` 暂停（冻结态无变化时跳过 WebGL 重绘与 SVG 刷新）与 `Backspace` 逐层退回**，并补齐 `visibilitychange` 切后台与全局抽屉/弹窗遮挡暂停 `requestAnimationFrame`、可复用暂存 `Float32Array` 缓冲、`powerPreference: "default"` 以及基于 `cosmosLabelLayer.ts`（`CosmosLabelLayer` + `shouldSyncCosmosLabels`）的**常驻 SVG 节点池差量复用与动态同步**（拖拽、平移、缩放含 `180ms` 惯性尾窗、飞行与居中对焦期间 1:1 逐帧同步，消除 `innerHTML` 全量重建开销；空闲态保留 `48ms` 节能限频、暂停冻结 `0 Hz`，悬停/选中/预览变更与停动末帧即时刷新）。
  - **昼山地形交互降载、近远裁剪与免重排标牌（`spatial/overviewLabelLayout.ts`, `topography/{TopographyCanvas.tsx,topographyScene.ts,topography.css}`）**：总览地形固定 `512×512` 网格、聚焦层固定 `createFocusedPlaneGeometry(384)` 中心加密网格（彻底消除拖拽/旋转时 `512↔256` 网格切换引起的等高线波浪折曲与跳动），仅通过 `uInteracting` 暂歇片元微斜角采样（绝不动态调整 DPR/重建 WebGL 缓冲）；悬停 SDF 纹理改为单通道 `R32F`（传输带宽降 75%）且拖拽中跳过非选中态重算；昼山总览标牌与夜宇共用 `overviewLabelLayout.ts`，按相机深度近远顺序执行纯遮挡去重（带 `0.03` 滞回防旋转闪烁，无全局上限与远景硬封禁：互相遮挡时只留更近山峰，无遮挡的远处山群仍显示其最前面一座），常态收为紧凑单行柔墨标题并收窄片元净空半径 `uLabels`（仅传入可见标牌），悬停山峰或标牌时置顶展开完整标题与进度并淡化邻标；单项目视图隐藏总览标签时通过 `uLabelCount` 跳过片元标签循环与隐藏投影；`TopographyCanvas` 拖拽启停改为直接切换容器 `.is-moving` class 与 `tabIndex`（零 React 重渲染）并在拖拽期关闭胶囊 `backdrop-filter` 读回，静止态保留原毛玻璃质感；总览标签与胶囊缓存尺寸以消除强回流，胶囊候选集未变时直改 `transform`。
  - **实用卡片双视图与总纲（`CardDagCanvas.tsx`, `CardPracticalViews.tsx`, `cardAtlas.css`, `ProjectOverviewEditor.tsx`）**：统一对齐「算力网 / 统计 / 卡片档案」国风矿物雅色与无框发丝编辑美学（独立作用域 `.ca-workspace`：无框单行刊头、底线搜索框、`1px` 发丝筛选带配 `2px` 青瓷底线页签，移除旧版套娃工具栏与外框盒）；`2D 拓扑`（`1B` 轻矿淡染）将卡片圆角收紧至 `7px`，常态/已完成/就绪/待依赖节点使用宣纸/玄墨素面轻染（`7.5%–8.5%`）+ 低饱和 `1px` 矿物边，进行中/待审/错误/悬停/命中节点提浓至 `16%–19%` 突出瓶颈，背景连线降至细腻墨丝并在画布内浮置极简匹配跳转条与双色方向图例；`卡片结构化清单` 采用无框发丝台账（去外框盒与灰底表头、纯净矿物圆点状态、去盒化类型标记、右对齐 `tabular-nums` 且零值淡化 `—`、`定位 3D ↗` 青瓷文字链，保留 `showDebris=true` 默认全量与移动端 3 列卡片折叠）。`buildCardDagLayout` 先将非孤立图拆分为相互独立的弱连通分量，对每个分量分别执行四阶段确定性 Sugiyama 分层拓扑引擎（最小边跨度 Network-Simplex 式单点与紧块层级收紧 + 等度零成本列均衡，虚拟通道节点与 12 轮中位数重心交叉最小化 + 相邻交换，基于 PAVA 保序回归的邻居对齐非重叠纵坐标布局，以及专用 `18px` 跨层边通道与极端星型扁平列折叠保护），再按不重叠架式装箱（`152px` 横向 / `128px` 纵向分量净空 + 悬殊高度分架 + 孤立节点底部紧凑带）排布各连通分量，彻底消除不连通子图堆叠穿插与长跨度乱线；`2D 拓扑` 由高 DPI HTML5 `<canvas>` 引擎 `CardDagCanvas` 渲染（全 `ref` 驱动零 React 重渲染拖拽/缩放/悬停、视口剔除、空间哈希 O(1) 命中、2 级缩放语义 LOD、超 80 节点大图默认以可读缩放居中定位主干节点并内嵌可点击跳转且随全景自动显隐、高不透明度实底带柔影防穿底的左下角实时 Canvas Minimap、`shadowBlur` 仅限悬停/聚焦卡且匹配底色预混、大子图远景跳过亚像素箭头及明暗主题 CSS 变量同步，千卡项目全量与高基数筛选均保持丝滑帧率），悬停节点以蓝/绿双向高亮前置与下游依赖；当启用状态筛选或关键词搜索时，自动提供 **`仅看子图`（默认，聚焦匹配卡及其 1 跳直接上下游并只保留触及匹配卡的边）** 与 **`全图定位`（背景未匹配节点与连线降至低透明度，匹配卡高亮着色外框并附带缩放无关的视口内防重叠屏幕空间信标胶囊且支持直接点击胶囊打开档案及自动聚焦视角）** 双模式切换，配 `‹ 当前卡号 1/N ›` 逐个飞镜定位条与空匹配清除提示；`全部` 状态筛选默认真实展示所有状态的全部卡片（含已取消与回滚错误卡，2D 拓扑中已取消节点以虚线边框区分），各状态标签统一附带实时计数，其中「待审/复核」统一覆盖 `pending_approval` 与 `needs_human_review`，并将列表匹配计数稳固置于页头摘要避免筛选栏折行跳动（「清空筛选」按钮显式标注当前激活筛选条件数而非结果数），并提供右侧一键「隐藏已取消/回滚」切换（含 `有效 X 张（不含 Y 张已取消/回滚）` 显式统计口径说明与悬浮公式提示），卡片清单表标题/卡号带清晰可点击下划线与悬浮强调色，配套支持独立滚区吸顶表头（桌面端 `top: 0` 零漏缝 `sticky`）、表头排序提示（`↕/↑/↓` 与 `aria-sort`，切换排序自动回第 1 页，移动端附带「升序 ↑ / 降序 ↓」切换）与状态/关键词过滤的卡片清单表（点击任意行按需拉取完整档案）与集成 `ProjectCodeStats` 指标条（`文献资料` 卡片可一键直达项目主工作区「文件」`sub=docs` 浏览全部源码、参考论文与共享资料）及显式「编辑总纲」按钮（将编辑态与「阅读预览 / 源码」标签分离防误触）的共享 `ProjectOverviewEditor` 总纲视图。
- **Lean 形式化图谱三视图（`lean/{LeanAtlasView,LeanShared,leanLayout.ts,leanScene.ts,leanAtlas.css,leanGraphGeometry.ts,leanAtlasLayout.ts,LeanConstellation3D,LeanSpectralGraph2D,LeanTreemapView}.tsx`）**：
  - `LeanAtlasView.tsx` 作为薄路由壳按激活模式**条件挂载**对应子组件（未激活视图零 Hook/零布局计算，透传 `theme`、`onOpenOverview`、`onOpenDocs`），跨视图共享 `src.` 归一化模块依赖边解析（`buildModuleImportEdges`）、双境国风矿物色板 `layerColor(layer, theme)`（昼宣纸 `#B87333/#4A6B82/#2F7D6D/#586270`、夜墨玉 `#DFA55B/#7EA6C2/#4FA893/#8D98A8`）、`Specs / Impl / Targets / Docs` 四层分类、标识符语义断点辅助（`renderBreakableIdent`）与本地即时匹配 + 防抖服务端声明检索；
  - **`✦ 3D 墨莲涌泉`（`leanLayout.ts`, `leanScene.ts`, `leanAtlas.css`, `LeanConstellation3D.tsx`）**：彻底抛弃旧版按 `Specs/Impl/Targets` 硬切三层圆盘与死黑 2D Canvas，改为由真实 Lean `import` DAG 驱动的 **Three.js 黄金角叶序曲面（Phyllotaxis Proof Bloom）**。`leanLayout.ts` 纯函数计算最长路径拓扑深度 `topoDepth`（Kahn 算法 + 环安全兜底）、被引用枢纽度 `hubScore`、外部依赖数、命名空间扇瓣（上限 10 瓣，仅统计实际入穹顶的连通模块避免孤立分支切出空楔，扇区间隙按绝对弧度限幅并随深度靠近顶端平滑收拢避免少扇区穹顶顶部被劈开）与预计算上下游邻接表（`upstreamAdj`/`downstreamAdj` 供 `O(|cone|)` 依赖锥查询），沿悬链碗面（外缘根基 `D0` → 中心主定理 `Dn`）以黄金角排布模块（孤立模块归入外环静区），确保 30–2,000+ 模块零重叠（紧致穹顶外径 `108..200`）且按自适应预算（`280/380/480`）抽取均衡覆盖每一拓扑深度层级的主干弧丝（`fromDepthNorm`/`toDepthNorm`）；`leanScene.ts` 以单 Draw Call 自定义 GLSL `Points` 着色器渲染昼宣纸微点墨滴 / 夜墨玉温润星砂（`powerPreference: "default"`、DPR 上限 `2`、原生满帧流畅动画、全局抽屉/弹窗遮挡与 `visibilitychange` 自动暂停、`dispose()` 完整释放 `renderLists` 与 WebGL 上下文），搭配 **GPU 深度同步脉动群发传输**（双波前交错持续脉动（总览单波 `6.8s` 缓升、每 `3.4s` 从 `D0` 持续起跳新簇，聚焦态 `4.4s` / `2.2s`，无需等待前波登顶：`D0` 基础地基触发外扩发射脉冲环并沿全部主干弧丝同步发射三连簇前导粒子 → `SILK_FLOW_VS/FS` 彗尾行波与依深度渐变的矿石色微光（暗色鎏金→霜青→碧玉加色辉光，浅色赭金→深石青→深黛翠）上涌 → 中层引理节点接收微膨与亮晕呼应 → 逐级接力汇入中心主定理，含 `CASCADE_BEAD_VS/FS` 全 GPU 零 CPU 逐帧计算三连簇火花，并在默认视角略微抬升穹顶以避让底部遥测栏）、聚焦上下游方向锥（石青上游 / 黛翠下游，复用常驻着色器材质并配备 64 项 cone 与 16 项几何 LRU 缓存，节点与光丝同帧同步更新）、展卷浮生入场、柔镜飞跃、`prefers-reduced-motion` 静息降级与 WebGL 兜底一键切 2D；`LeanConstellation3D.tsx` 配备模块指纹 LRU 布局缓存与每项目视角记忆（`useSnapshot` 对等效模块数组保留引用稳定防无关 SSE 刷新重置布局），地标/扇区与悬停微卡改为零 React 重渲染的批量读写 DOM ref 定位（`screenHits` 随相机脏标记懒投影，保留磨砂玻璃质感）；舞台底部复用全站居中单行 `.vl-telemetry-dock` 遥测栏（集成模块/声明/层深读数、`深度 / 枢纽 / 角色` 三维着色切换、快速搜索飞镜定位弹层、复位、总纲、文件与移动端 2D 切换），悬停展示双境微卡，单击展开无强锁暗色的双境 `ModuleInspectorAside`（附加 `Dn` 与 `↑/↓` 拓扑统计）。`App.tsx` 统一识别 `isProjectSwitching`（`selectedProjectId !== snapshot.project.id`）并透传 `effectiveSnapshotLoading` 至 `LeanAtlasView`（3D / 2D / 模块分布三视图）、`CardPracticalViews` 与 `CommandPalette`，配合 `LeanLoadingOverlay`（支持自定义 `label`）、3D 双帧 `rAF` 延后重排（先绘加载帧再计算布局与上传 WebGL 缓冲，切换期间淡出旧画布并隐藏过期标牌/悬浮卡）及 `ProjectDocsDrive` 切项目即清空旧文件列表，避免跨项目切换卡顿与陈旧内容闪现。**`⬡ 2D 超图模块图谱`**（`leanGraphGeometry.ts`, `leanAtlasLayout.ts`, `LeanSpectralGraph2D.tsx`：单模式 CatNote 式递归层级超图地图，取代旧版静态四列网格；`buildLeanHierarchy` 按 `h:root → h:layer:<layer> → h:ns:<layer>:<ns>` 组织并执行防碎片折叠（单层 `<= 8` 模块或单命名空间直挂、单层超 14 命名空间尾项合并为 `其他 (N)`），计算拓扑深度、枢纽度、跨命名空间桥接分与聚合内聚度；`computeLeanAtlasLayout` 以黄金角圆堆叠与边权吸引排斥松弛排布零重叠领地，叶领地内部按 `topoDepth` 左基础右高阶排列且大簇自动启用网格分桶加速；`projectLeanAtlasCut` 配合屏幕半径语义缩放阈值（`depth 1 >= 54px`、`depth 2 >= 80px`，锚定静态包络零拖拽闪烁）自动在行星式超级节点（含计数与内聚度外弧）与展开圆形领地间执行 `200ms easeOutCubic` 渐隐切换，支持顶栏「自动缩放 / 全展开 / 全折叠」切换；跨领地边采用父层级贝塞尔捆绑（`computeBundledCurve`）与按层对配额均衡的纯净聚合方向超边（不画中点数字徽章，悬停/选中时全量点亮并拉直以霜青/黛青（上游）与碧玉/竹青（下游）高亮方向箭头与完整依赖锥）；支持 `SpatialHashGrid` O(1) 命中、画布平移与指数阻尼缩放、双击领地钻入面包屑（`Esc` 逐级回退）及 `placeLabelsCollisionFree` 防重叠带晕描边屏幕标签；`onDown` 不急切调用 `setPointerCapture` 杜绝吞点击，并保留全量筛选、检索聚焦与右侧检视栏自动居中联动），**`模块分布`**（`LeanTreemapView.tsx`，桌面端默认呈现按声明数等比面积划分的**两级嵌套交互式矩形树图**（父层目录框自动展开占权 `>= 75%` 的单一主导子目录以直接露出二级子命名空间比例块，消除空白巨框与细条挤压，自动压缩单子中间目录并直塌单文件目录为可一步直达源码的叶模块、顶层/下钻视图（`< 2.5%`）与嵌套子图（`< 3.6%`）均自动折叠极小窄条防空白碎块，子色块统一带省略号裁切、基于舞台总面积占比（`effW`/`effH`）判定子色块计数展示阈值彻底避免窄块截断数字并为桌面/移动端全量色块补齐显式语义 `aria-label`、支持悬停页眉实时展示完整模块路径与声明统计，点击目录逐层下钻与面包屑回退、点击叶模块直达源码阅读、超大平铺目录自动聚合尾项一键切至列表），移动端自动转为全宽可触控的**占比分布条形列表**（`>= 58px` 行高配百分比与水平占比条），同时支持一键切换「密度列表」等宽分页卡片视图、层级筛选且按全项目存在性稳定展示 `Docs` 签、对 `Basic`/`Defs`/`Solve`/`Proof` 等泛化叶模块自动保留 `Parent.Leaf` 标题消除重名、子命名空间采用中段省略保留辨识尾部、仅采用单层 CSS 省略展示完整卡号徽章、声明密度进度条与 60 条分页避免数千 DOM 一次挂载）、**`双栏对照阅读`**（`LeanSourceReader.tsx`，全宽可搜索模块下拉、与检索结果实时联动并显式展示可一键清除的检索筛选胶囊（无独立笔记的桌面双栏模式下左栏已呈现大纲故自动隐藏重复的右上角大纲切换钮）、支持一键开关带搜索过滤的独立「声明大纲」（`>= 1440px` 宽屏或单栏源码态为 288px 内联右侧栏、`769px–1439px` 双栏阅读态为锚定于 `.lean-reader-grid` 右缘且位于工具栏与窗头下方（`top: 52px`）的 300px 非模态浮层卡片（不遮挡工具按钮、不模糊代码，可边看代码边连续跳行）、移动端弹出底部 Sheet，选行即跳并自动收起，紧凑 `thm`/`lem`/`def` 类型胶囊配按 `_`/`.` 语义折行的多行完整定理名与行号，彻底消除同类定理名截断）、不拆分文件后缀的断行路径、默认开启「自动换行」且未换行时完整横向滚动、加载态防空态闪烁（笔记拉取期间不提前渲染「暂无独立数学笔记」且以单调有效性守卫取代强行 `abort()`）、右侧 `RenderedMathView` 支持 TeX `\begin{tabular}` 原生 HTML 表格渲染、「渲染预览 / 原始 `.tex`」一键切换与 `--`/`---` 排印转换）。
- **宽幅卡片档案抽屉与可点击会话作业流水线（`dossier/{CardDossierDrawer.tsx,cardDossier.css}`）**：
  - 独立作用域 `.cd-drawer`（曜石暗 / 宣纸亮双主题国风矿物雅色发丝体系，零套娃大卡片、零 `>=2px` 方向强调边框，不影响其他共享 `.dossier-*` 抽屉）：采用三层克制顶栏（轻量化面包屑返回上一卡与父卡 → 主标题主角 → 单行身份与可点击运行摘要直达「会话与动态」）与无框 `2px` 青瓷底线页签——**`档案与契约`**（审批工作台、支持成对反引号行内代码的描述、合并式紧凑发丝谱系矩阵保留 `>24` 筛选展开、单一边框代码面配合克制青瓷切换态 `自动换行` 与沉底单行管理操作条）、**`会话与动态 (N)`**（统一收拢 4 栏 `1px` 发丝数字台账、发丝折叠会话与作业流水线及反馈变更日志时间线，避免运行态跨页撕裂）、**`数学笔记`**（常驻独立页签，无已发布笔记时展示空态提示并跳过无效拉取）。桌面端默认 `760px` 宽抽屉（支持一键无延迟 `width: 100%` 全贴边全屏展开且头部与正文严格对称 1120px 居中、点击空白/`Esc` 收起，3D 深空视图下自动同步暗色主题消除明暗割裂，移动端自动全屏），内置全局 LIFO `Escape` 弹层栈与跨卡跳转历史回退栈（`← 返回上一卡` 且按 `Esc` 同步逐级回退；由卡片档案钻入 `JobDetailDrawer` / `SessionJobsDrawer` 时继承全屏态并保留 `← 返回卡片` 且按 `Esc` 完整还原全屏态、跨卡返回栈、原页签与已展开会话），集成审批放行/驳回与管理员全套状态/回滚/维护卡修复操作。
  - **会话与作业钻取、显式错误标示与语义染色**：`概览与契约` 的「反馈与状态变更日志」与 `会话与作业` 全部胶囊均采用统一矿物色印记（`vlm-stamp vlm-tone-jade/celadon/ochre/cinnabar/plum/muted`，由 `badgeToneClass` 统一输出），后端由 `card_feedbacks.session_id` 直接关联并返回 `PanelCardSessionItem.{feedbackId,feedbackKind,feedbackReason}`，前端直接渲染红色 `命题错误`、琥珀色 `难度过高` 与红色 `最近作业失败` 标识（活跃会话存在在途作业时徽章按 `sessionStatusLabel` / `sessionStatusTone` 动态染色展示：`实现中` 蓝、`*排队中` 琥珀、`诊断中`/`拆卡检查中`/`终极预检中` 紫、`正式验收中` 绿）；会话列表完整展示持续时长 `durationMs`、状态与放弃原因；点击任意会话即按需调用 `GET /api/sessions/{id}` 展开按时间倒序（最新在上）排列的作业列表，每条作业配备 **按会话内最长作业比例缩放且含调度间隙灰尾与图例项的 4 段耗时甘特进度条（`TimingGanttBar`，墙上总耗时附取整/重叠差异提示）** 与右上角 **`详细信息`** 按钮（原地打开全局 `JobDetailDrawer` 步骤详情侧边栏，不强制跳离当前页面）；从慢作业诊断页透传 `highlightSessionId` + `highlightJobId` 直拉目标单会话并高亮定位目标作业行（零盲搜）。
- **调度中心（原运行台）轻盈双栏看板、全局右侧抽屉（卡片档案 / 会话作业清单 / 作业多步骤详情与流式终端）与行内慢作业瓶颈诊断（`mission/MissionControlView.tsx`, `mission/DispatchCardIcons.tsx`, `mission/dispatchExitMotion.ts`, `mission/dispatchCenter.css`, `mission/DispatchJobsView.tsx`, `mission/dispatchJobs.css`（独立清新国风实时「作业」总览视图：专注进行中与排队作业，历史统一收口至顶栏右上角 `[历史]` 单栏细线台账表，空态提供直达历史台账入口；左栏「验收（`ACCEPTANCE` + `REBUILD`）」、右栏「诊断与检查（其余全部实时作业）」`1fr : 1fr` 淡墨发丝分栏，顶置单行项目下拉、搜索与 `全部 / 运行 / 排队 / 多米诺` 底线筛选；每条采用与调度中心同款 `10px` 扁平无左竖线轻卡——第 1 行项目名 + 类型印（及 `多米诺`/`×N` 印）+ 图标总耗时，第 2 行全宽单行卡名超长省略，第 3 行矿色阶段计时印（`[编译主库 | 42s]`，排队为虚线空心印，由后端 `OpsJobRow.activeStepStartedAt` 与 `JobProgressSseEvent.activeStepStartedAt` 精确透传支撑）+ 百分比与底边 `2.5px` 极缓流光进度丝，整卡直达 `JobDetailDrawer`、悬停显档案/取消操作；证明卡与作业卡完成退场时均先将进度条丝滑跑满至 100%，再呈现全卡面覆盖翡翠绿勾/扫光并收束为小签条弧线飞入右上角 `[历史]` 按钮配 FLIP 补位与按钮微亮，活跃卡内嵌作业完成时先将执行条跑满至 100% 再呈现全条扫光反馈并平滑收合高度，失败/取消走朱砂/灰轻淡出，筛选切换与首屏加载零动画，并发限 3 枚飞片且兼容 `prefers-reduced-motion`）, `mission/{MissionAnalyticsTab.tsx,missionAnalytics.css}`（重构为国风矿物雅色克制无卡片发丝驾驶舱：进入分析子视图时隐藏外层 `.dc-masthead` 消除重复顶栏，合并为单层无框编辑部顶栏（`onBack` 下沉，右置 `1小时 / 24小时 / 7天` 下划线时间窗、统计口径浮卡按钮与刷新按钮）、4 栏极简三行脉搏底账（总吞吐、正式验收通过率、正式端到端均值、最慢节点 P90，悬停展开明细）、中部双栏单节奏布局（左：支持「同尺对比 / 满宽占比」切换的队列四段直角耗时条与精简均值/P90 文本读数；右：全列可排序、单条负载通败柱与紧凑均值/P90 的执行节点台账，点行筛选下方慢榜），以及底部全宽「最慢作业 · Top 12」瓶颈瀑布（按最慢项等比对齐、标出主导阶段、行内平滑展开详情直达日志/卡片档案））, `mission/SessionJobsDrawer.tsx`, `mission/{JobDetailDrawer.tsx,jobDetail.css}`）**：
  - **轻盈主视觉双栏架构**：沿用全站矿物中性双主题配色。开放式页眉左侧展示标题与实时计数，右侧收容次级视图切换（`托管` / `历史` / `分析`，保留 URL 参数深链）与 `+ 启动 Agent` 主按钮；主工作区为左主区任务卡网格 + 右侧常驻 `可领取 (READY)` 清册（移动端自动折至下方），无会话系统作业统一收归独立「作业」视图，支持轻盈/紧凑密度切换。
  - **四要素轻盈任务卡（`DispatchCardIcons.tsx`）**：将实时编译/验收阶段融入所属活跃会话卡（矿色执行条与底边细进度丝）；聚焦几何状态环（`CardStatusRing`）、紧凑耗时、提供者姓名与模型品牌图标（`ModelBrandIcon`）+ 轮次，收拢续跑/作业日志/安全操作菜单；托管 Agent 与常规会话合流展示，`历史` 与 `作业` 复用基于 `IntersectionObserver` 的无限滚动 Hook。
  - **点击卡片 vs 点击会话「作业」vs 点击单作业的全局右侧抽屉（`App.tsx` 顶层互斥挂载）**：
    - 点击任意**任务卡片**（「领取中」或「可领取」卡片）直接在右侧弹出与宇宙视角完全一致的 **`CardDossierDrawer`**；
    - 所有「领取中」任务卡片均无条件展示 **`作业`** 按钮（无论当前会话是否已提交过作业），点击后在右侧弹出 **`SessionJobsDrawer`**（按需拉取 `GET /api/sessions/{id}` 并订阅 SSE `jobs_changed`/`project_changed` 实时刷新，与 `CardDossierDrawer` 共用 `SessionJobList`），展示该次会话的持有者/已工作时长/作业数等 KPI 及按创建时间倒序排列的**本次会话全部作业**（作业行保留状态、4 段耗时甘特条与 `exit` 退出码，不内联展开失败详情红框）；点击任意作业行或其 **`详细信息`** 按钮即切换至对应 **`JobDetailDrawer`** 查看完整步骤/失败原因与日志（顶栏附带 **`← 会话作业`** 一键返回）；
    - 点击任意**作业卡片**或在卡片档案/会话作业清单中点击作业行/**`详细信息`** 时，在右侧原地弹出同风格宽幅 **`JobDetailDrawer`**（独立作用域 `.jd-drawer` / `mission/jobDetail.css`，国风矿物雅色零套娃发丝架构，与 `CardDossierDrawer`、`SessionJobsDrawer` 同级互斥挂载于 `App.tsx`，默认进入步骤详情视图并支持全屏切换与 `Esc`/空白关闭，运行中步骤进度与日志增量完全由 SSE `job_progress` / `jobs_changed` 驱动，零定时轮询）：三层克制顶栏依次呈现「状态·类型·短 UUID 行内复制 / 卡片链接与末段文件名高亮路径 / 无框 `2px` 青瓷底线双页签（`执行步骤` / `查看日志`）」；步骤页顶部为无框耗时总览带（大号等宽实时耗时、节点/发起人/尝试/时间戳内联遥测与 `4px` 矿物四段细丝耗时条）及扁平失败提示；主体去盒化呈现步骤时间线（单次尝试直出干净步骤流，多次尝试提供眉栏轻切换标签 `.jd-att-tab` 与「本次日志」快捷入口；已完成步骤极简轻勾并隐藏粗绿 100% 满进度条，仅运行中步骤突出 `3px` 青瓷细进度条）；`查看日志` 页签搭载无框发丝工具栏与克制青瓷激活态按钮（支持按尝试范围切换、关键字过滤、仅看告警/错误、自动追尾、复制、下载 `.log` 及全屏展开，关闭抽屉时自动清空日志/事件缓冲并在途请求 `abort()`，日志缓冲上限 `1.5M` 字符按整行滚动裁切）。
  - **耗时与吞吐分析（`GET /api/queue-metrics`）**：分窗统计正式验收/普通诊断队列均值与 P90 及执行节点吞吐；**最慢作业瓶颈诊断榜**支持 `正式验收 Top 12` / `普通诊断与预检 Top 12` 通道切换并将 `准备` / `构建` / `审计` 拆为三列独立对齐展示（任务卡列将项目前缀收为紧凑徽章并对长卡号采用 `middleTruncate` 保留后缀辨识），**点击任意慢作业行原地展开行内诊断面板**，直接呈现四段耗时甘特条、自动识别的主瓶颈阶段徽章、6 项精确阶段耗时（端到端 / 排队等待 / 节点处理 / 编译前准备 / Lake 构建 / 公理审计）、持有者/节点/目标路径/重试/UUID 元信息，以及「查看作业步骤与日志 ↗」与「打开卡片档案并定位此作业 ↗」两个直达入口。
- **统一算力网与 4 维交互曲线（`grid/ComputeGridView.tsx`, `grid/computeGrid.css`）**：
  - 合并原「服务器监控」与「计算节点」：单一订阅统一 `GET /api/monitor?range=1h|6h|24h|3d[&projectId=<slug>]` 并通过统一 `PATCH /api/workers/{id}` 调优节点名（移除冗余 `label`，直接以 `nodeName` 展示并支持在线/离线改名）、槽位与角色开关；节点标题前状态圆点仅反映在线/离线连接状态（在线竹青/碧玉、离线朱砂/丹砂），节点列表将内置中央节点置顶，其余按在线且已启用 Lean 或 Agent 沙箱分档再按节点名升序排布（后端 `AgentRunService` 同步解除沙箱调度对 Lean `enabled` 开关的绑定，两者完全独立），集中展示操作系统与架构（`Linux x86_64` / `macOS arm64` / `Windows x86_64`）、所属用户、硬件配置、IP 脱敏显隐切换、工具链预热（`provision`）、槽位在线调优与角色开关（限全局 `ADMIN`）。
  - **两层扁平发丝架构**：沿用全站国风矿物雅色双主题。页头（标题、采样窗、「下载节点 →」/刷新）与集群摘要筛选栏（排版 KPI、工具链下拉、仅我的节点与时间窗切换）保持去外框，整页收敛为无框页眉台账层与单层发丝节点面板。
  - **无气泡 Chip 槽位道与交互引导**：节点中段为双栏发丝槽位道（无内套盒、无圆角气泡 Chip），「Lean 编译槽」（附行内工具链版本状态）与「Agent 沙箱容器」（附单容器配额提示）顶部对称展示分段刻度槽位条（`SlotTicks`）与 `占用/总量`；在途 Lean 作业采用 `2.5px` 黛青/赭黄左竖标整行可点交互条（`日志/阶段 ↗` 直达 `JobDetailDrawer`），运行中沙箱容器采用碧玉左竖标条；仅活跃任务条与运行中沙箱条（`.grid-job-row`）自身呈现由左向右的 GPU 合成矿物光波涌动效果（外层节点卡片保持静止，多任务错峰扫掠，按 `验收=赭黄/鎏金`、`诊断=黛青/霜青`、`沙箱=竹青/碧玉` 配色，兼容 `prefers-reduced-motion` 关闭动画）；单个能力未启用（且无在途作业/容器）时该栏仅保留空白背景占位（移动端单列自动隐藏），两者均未启用时整行隐藏，节点身份栏直接衔接四栏遥测矩阵。
  - **直落式四栏遥测矩阵**：节点底部以发丝分隔线直接承载 **CPU（黛青/霜青）/ 内存（赭黄/鎏金）/ 磁盘（竹青/碧玉）/ 网络收发（RX 实线 + TX 虚线 + 周期累计字节）** 四张交互 SVG 折线图（零盒中盒），非网络读数 `>= 85%` 自动转朱砂/丹砂提示高载；采样窗于页头单次呈现并在悬停任意时刻时动态显示精确时间戳，远短于所选窗口时自动拉伸横轴并标注采样跨度，保留独立纵轴刻度列（`.grid-metric-yaxis`）防波形压字；响应式在 `<= 1160px` 折为 `2×2`、`<= 820px` 槽位道改为上下叠放。
- **协作者榜单与治理中心（`Leaderboard.tsx`, `AdminPanel.tsx`, `admin/*`, `ProjectDocsDrive.tsx`）**：
  - 沿用现有权限边界与接口契约并全面适配黑曜石/浅色纯中性视觉体系：`Leaderboard.tsx`（标题与顶栏「贡献榜」统一，采用对标算力网的国风矿物雅色两层扁平发丝布局：无框页眉含极简标题与双图标按钮（统计口径/刷新）；开放上下发丝线台账栏左侧为竖线分隔 KPI（未登录/未上榜自动收起「我的席位」），右侧为无框底线维度切换、项目下拉与透明底线筛选框；移除与表格前 3 行重复的 Top-3 领奖台卡片，直接以开放式发丝表格承载泥金/石青/石绿三甲印、朱砂「我」闲章与平直左竖标（无笨重外框与冗余提示小字）；`6px` 矿物色水平分段构成条复用 `SegmentedBar` + Portal 定位的 `MetricPopover` 构成明细浮窗（下方彻底留白零单字缩写）；右侧 `SlideOverDrawer` 协作者档案抽屉集成 4 格个人 KPI、构成图例与底部固定 `PaginationBar` 分页完成卡清单（左侧汇总总数，右侧集中收拢 `‹` / 页码 / `›` 与一体化 `[页码 | 跳转]` 框并移除抽屉内重复顶线；移动端切换为左 `x / y 页 · 共 z 项` 与右紧凑翻页箭头），卡片编码改为单次 CSS `ellipsis` 截断消除双重省略号、耗时改用紧凑 `compactDuration` 消除等宽空格拉散，且默认不暴露邮箱；保留跨页复用的 `.leaderboard-{pagination,page-info,note-disclosure,title-clamp}` 样式）；`AdminPanel.tsx`（URL 同步 `sec`/`gProject`/`ptab`/`sg`、顶部副眉随「项目管理 / 用户与权限 / 系统设置」动态切换、进入项目/切区自动滚顶与待审批圆点逐级下钻至「项目管理」及对应项目卡片、`ProjectListView` 专注作为治理中心高密度 `.vl-resp-table` 管理表（列头精简为 `状态` 并左对齐 `操作` 按钮，支持项目状态筛选并直达管理配置与重编译预热），为项目状态徽章及进度条按状态语义统一着色（`进行中` 蓝 / `已完成` 绿 / `已归档` 灰，全站 `.olean` 缓存就绪徽章在列表与项目设置页统一采用翡翠绿成功语义）、`ProjectDependenciesTab` 精简上游占位提示并配全宽自适应浮层、`ProjectSettingsTab` 脏检查禁用未改保存、定宽防碰撞 `CardsTab` 表格与折行自适应待审横幅及统一首尾保留路径截断、`CardDossierDrawer` 将视图切换与管理操作分栏隔断、限高目标契约代码块并附优先级/深度悬浮说明、`SessionJobList` 将作业主徽章（含 `暖种子`）与次级退出码/时间/节点分两行排布彻底消除折行、`LeanSpectralGraph2D` 采用双态 `SlidingTabs` 切换宏观聚类/微观模块且宏观簇支持悬停双向依赖高亮与跨列弧线避让、`AccountView` 采用柔和国风矿物分组设计（`accountView.css`，`max-width: 980px`，严格复用 `--vl-m-*` 与 `--vl-radius-*` 圆角阶梯）：无用户头像、无「返回」按钮、无通栏硬分割线与套娃盒；页眉右侧收口极简无框链接（`活跃会话 N ↗ · 节点 N ↗ | 退出登录`）；左侧 `184px` 导航轨采用天青淡染圆角激活态，右侧各分区补齐标题与副标题，并采用单层圆角矿物分组行与胶囊分段子页签（`个人工作区 / MCP 接入 / 算力节点`）；保存、修改密码、取消、确认、下载、新增、显隐、复制、复制 JSON、重置、刷新、测试、编辑与删除全部改为纯图标按钮；`账号与安全` 内的 `登录密码` 通过 `Pencil` 图标打开原生精简 `Modal` 弹窗修改，换绑邮箱默认收起、展开为左标签右输入框对齐式抽屉表单；`AgentProfilesTab` 收拢为单层矿物分组列表，运行台危险操作按钮（`.vlm-btn.is-danger`）常驻克制红色描边防误触、以及跨项目/运行台/算力网统一的全局 SSE 实时状态指示器、运行台全卡采用 `.vl-stretched-trigger` 零嵌套可访问整卡点击（`MissionControlView`/`Leaderboard`/`CardPracticalViews`/`MissionAnalyticsTab` 全面消除可点击容器嵌套 `<button>` 与 `<tr>` 语义覆盖），`Leaderboard` 贡献档案抽屉对长 Lean 卡号采用单次 CSS `ellipsis` 截断并配完整 `title`，TeX `\v`/`\H`/`\u` 重音与 `<wbr />` 语义路径断行支持）保持所有人只读可进、项目管理员管理本项目、全局管理员管理用户/建项目权限与全局节点的严格分权。
- **前端核心文件目录清单（`frontend/client/`）**：
  - 顶层壳层与基础：`frontend/dev.ts`（`bun run dev` 本地热更新开发与 API 反向代理服务，默认代理至 `BACKEND_URL`（缺省 `http://127.0.0.1:8080`）并支持 SPA 回退）, `env.d.ts`, `main.tsx`, `App.tsx`（顶栏已登录态展示显示名，直达 `?view=account` 设置页；「治理」入口在桌面顶栏、移动端底栏自适应 5/6 列及 `⌘K` 命令面板中仅对全局 `ADMIN` 或项目管理员可见，无权直输 `?view=governance` 自动回退总览；登录自动关闭落地封面，新注册自动跳入 `?view=account&tab=onboarding`；未登录态主 CTA 与欢迎屏统一为「参与协作」按钮，点击打开登录/注册弹窗；基于当前 `snapshot` 与 `projects[].pendingDependencyRequests` 汇总驱动顶栏治理待办红点）, `styles.css`（按固定层叠顺序组织：`:root`/`[data-theme="light"]` `--vl-m-*` 矿物令牌 → `.vlm-*` 可组合原语层 → 全站壳层与基础控件 → 视图特化与响应式，含 `--font-mono`；各业务子视图样式表禁止重定义 `--vl-m-*` 或硬编码复制通用矿物色板变量，仅保留视图专属增量、动效与断点）, `navigation.ts`（支持 `view=account&tab=onboarding|llm|security` 三分组，默认 `security`）, `api.ts`, `schema.ts`, `domain.ts`, `format.ts`, `browser.ts`, `hooks.ts`, `pointerGestures.ts`, `useSseEvents.ts`（无订阅者空闲 `3s` 后自动关闭全局 `EventSource`、强制刷新及卸载时主动 `abort()` 在途请求）, `useSnapshot.ts`（等效 `modules` 数组保留引用稳定防 3D 布局误重置）, `CommandPalette.tsx`（按 `canAccessGovernance` 过滤治理入口）, `FormControls.tsx`（新增共享 `SortTh`/`SegmentedBar`/`MetricPopover` 原语供统计、贡献榜与耗时分析复用）, `Modal.tsx`, `DialogHost.tsx`, `ToastHost.tsx`, `SlideOverDrawer.tsx`, `TimingGanttBar.tsx`, `ProjectOverviewEditor.tsx`, `AuthModal.tsx`（纯粹未登录弹窗：支持用户名/邮箱登录、强验邮注册与邮箱找回密码，回调回传 `"login" | "register"`）, `AccountView.tsx`（柔和国风矿物分组设置页，搭专属 `accountView.css`，严格复用 `--vl-m-*` 与 `--vl-radius-*`：无头像、无返回按钮与通栏硬分割线，页眉右侧为极简无框 `活跃会话 / 节点 | 退出登录`；左侧 `184px` 天青淡染圆角 3 分区导航轨，右侧含分区标题与单层圆角矿物分组行：`接入配置`（顶置 `Work UUID` 分组行 + 胶囊分段子页签 `个人工作区 / MCP 接入 / 算力节点` + OpenJDK 17 JRE 预准备 `2px` 细线进度条，支持从算力网直达 `worker` 子页签）、`大模型凭证`（直嵌单层分组 `AgentProfilesTab`，新增/保存/取消/测试/编辑/删除/复制全纯图标化，含自定义 User-Agent 与快捷预设及 OAuth 设备码）、`账号与安全`（显示名称行内短框 + 纯 `Check` 保存图标，绑定邮箱行内状态 + 显隐/换绑图标，登录密码通过 `Pencil` 图标打开原生精简 `Modal` 弹窗，内含 3 行输入与 `X`/`Check` 纯图标按钮））, `accountView.css`, `AgentProfilesTab.tsx`, `FormControls.tsx`（`CopyButton` 支持可选 `iconOnly`/`icon`/`ariaLabel` 与复制成功 `is-copied` 碧玉态）, `CodeViewer.tsx`, `prismInit.ts`, `highlight.ts`, `mathCore.ts`（纯零依赖数学/缓动/配色与画布字体常量，包含 `easeOutCubic`/`parseHexRgb`/`hexAlpha`/`rrect` 等）, `math.ts`（仅含文档/TeX/Markdown 渲染）, `RenderedMathView.tsx`
  - 宇宙与卡片视图：`cosmos/cosmosShaders.ts`, `cosmos/cosmosLayout.ts`, `cosmos/cosmosLabelLayer.ts`, `cosmos/CosmosCanvas.tsx`, `cosmos/CardDagCanvas.tsx`, `cosmos/CardPracticalViews.tsx`, `cosmos/cardAtlas.css`
  - 昼山夜宇主视觉与空间浮层：`topography/{TopographyCanvas.tsx,topography.css,topographyLayout.ts,topographyScene.ts,topographyTransition.ts}`（浅色主题按需加载昼山地形水脉视图：多峰随子树完成度由淡墨初胚渐隆转实、主峰保留焦墨收束点并经铅垂细线悬纯几何对称素瓷「倒悬空山」等高线天冠（4/7/9 层随进度演进，概览态轻缩柔显、深缩放 2.15–3.35× 优雅隐退），仅保留主/次两级宣纸等高线并在片段着色器升级为 **4×4 Catmull-Rom 双三次逐像素高程与 C¹ 解析法线**（搭配固定 `createFocusedPlaneGeometry(384)` 中心加密非均匀聚焦网格，消除拖拽网格切换跳动），任意倍率放大彻底消除峰顶五边形/八边形等高线、山谷锯齿缝与折角外轮廓；高度场保持自然坡势，地形着色器经 `uMarkPos`/`uMarkMeta` 直接在双三次曲面上绘制 **100% 贴山原版极简细环与圆点**（无石台压平、无 3D 底座、无晕染波纹：已完成/受阻里程碑配细白晕圆核，未完成为素灰细环，活跃里程碑与活跃/受阻开拓点配贴山细环、极细针孔接触阴影与根部微点），活跃开拓点与活跃里程碑保留原版**竖直细针 + 白边菱晶顶珠**（`createSurveyPin`，无浮空独立底环，竖针直插贴山细环圆心，统一温润赭橙 `#b87333` 100% 专用于正在挖掘/待审前沿；命题错误 `error` 与受阻卡不再插常驻红色立针，且 `error` 卡默认不显示浮层胶囊，仅在深缩放 `> 1.9×`/悬停/选中时以柔羽朱砂表面微染与红点选中胶囊/右上角预览卡提示）；**零交叉连线与三元融合高亮（柔羽水墨脉络 + 瞬态接力流光 + 外环勘测罗盘）**：彻底移除旧 `silkFilament` 跨山细丝与静态 `drawArcs` 血缘/跨依赖线网，保留水脉河丝与入口双环；悬停或选中任务卡时：① **解析级柔润圆形墨晕 + 贴山同心定标环**：移除锯齿离散 Voronoi 块面填色（`uCellHighlightTex`），改由 `uGlowPos`/`uGlowMeta`（四维半径与焦点标记）逐像素计算双高斯宣纸水墨晕染（聚焦卡青黛 `#2e4f6a` / 异常卡朱砂 `#a63d2f`，强度 `0.36`、随缩放自适应 `30–68px`；相关卡 `0.18` 轻染，空闲已完成里程碑 `0.09`），并在片段着色器按 `slopeScale`/`fwXZ` 抗锯齿贴坡绘制双层同心定标环（`uFocusRing` + `uFocusRingColor`，任意倍率放大零锯齿零虫形畸变）；② **克制黛青接力细墨流**沿 `smoothClearanceArc` 平滑祖先链仅绘制 `2.4px` 短尾墨青亮滴（透明度封顶 `0.52`，无常驻暗线，兼容 `prefers-reduced-motion`）；③ **常驻聚焦山外环 120 刻度勘测罗盘**（`<canvas class="vl-topo-survey">`，`scope === "project"` 且 `zoomScale < 2.1` 时显现，深缩放自动淡出，多山场景经总览着色器 `uNeighborFade` 柔雾淡退邻山）：按 `computeCompassSafeEllipse` 严格避让顶栏、左侧模式栏、底栏与右上角预览卡片安全边界，聚焦/选中时于外环带绘制非穿越弦弧、径向刻度标签与可点击跳转的热区（单点外环刻度直接切换选中目标卡）；**与夜宇对齐的卡片点选交互与悬停锁定**：单击山体卡片/标记/浮层胶囊/罗盘外环刻度仅选中并弹出右上角浅瓷 `.cosmos-preview.vl-glass` 轻量预览卡（复用 `styles.css` 样式，按需调用 `fetchPanelCardDetail` 配合 64 条 LRU 缓存，动态避让罗盘与浮层胶囊），选中态以 `selected ?? hovered` 锁定关系高亮并屏蔽山体其他位置的悬停提示（外环刻度仍保留悬停与点击跳转），直到点空白 / `Esc` / `×` 取消选中后才恢复山体悬停，双击或点「档案 ↗」打开 `CardDossierDrawer` 并透传预取详情；**山心旋转轴与直接零阻尼旋转手感**：解锁 `OrbitControls` 俯仰至 `12°..73°`、`rotateSpeed: 0.68`、`enableDamping: false` 并放宽 `currentSpherical` 仰角钳制，禁用 `screenSpacePanning`（水平 XZ 平移并约束于整体世界边界 `terrainSize * 0.48`，平移靠近邻山时自动平滑移交聚焦），`focusView` 通过生长不变的 `computeMountainCorePivot` 直锚山体主峰核心纵轴并对称取景；进入单山后邻山、中央泉眼、河丝、入口环与天冠恒常实显（`focusGround` 移除 `clearDepth()`，改用 `polygonOffset` + 微抬升 + 山脚无等高线区 alpha 柔融与 `alpha < 0.04` 深度剔除实现真实 3D 深度合成；`focusBakeProjects` 令 `uFocusHeightTex` 同步烘焙与 `focusBox` 重叠邻山的 `macroVisible` 山脊（仅保留聚焦山写入 `full`/Voronoi 切面/山包细节）并扩展射线检测上界 `top`，`terrainHeight` 与 `Terrain.baseHeight` 对非 `full` 采样按 `uFocusBox` 边缘 `0.39..0.49` 平滑混合，`computeFocusKeys` 纳入邻山结构与高度键，`ground` 的 `fSink` 收敛至 `0.015` 且 `discard` 仅对 `uFocusHeightTex`/`localHeight` 有高度区域生效，避免邻山被误挖空或标注错位；`OrthographicCamera` 裁剪范围扩为 `near = -80, far = 240`，消除低仰角前景山体近平面剖切）；`buildTopographyLayout` 与 3D Overlay 彻底解耦 `scope`/`activeProjectId`/`snapshot`（且 `useUniverseCardGraphs` 在整个 3D 空间舞台常开）实现进出切山零布局重算、零 Overlay 重建、零着色器重编译；天冠呼吸移至 GPU uniform 消除空闲/过渡帧重传，`FocusField` 升级为 GPU 实例池（桌面 2 座 / 移动 1 座）配合 Worker 零拷贝挂接与 2 帧交错纹理上传；滚轮/双指推近跨总览与单山双态统一按 `resolveZoomAnchor` 锚定指针下山峰（山名标牌滚轮直传 `projectId`，总览态山体直捕优先于泉眼并配 `450ms` 锁存，单山态悬停可见邻山直接覆盖锚点并经 `switchFocusedProject` 无缝移交聚焦、预烘焙邻山高清层，停留本山深缩放 `>=2.2×` 时保留局部坡面微移以便细看卡片），以与夜宇对齐的跃进增益 `min(0.58, Δ*2.6)` 推进，并经 `pivotLock` + `stepPivotTarget` 在渲染帧内按指数缓动（`rate=9.5`）把转动轴柔滑收拢至新山主峰核心（左键旋转稳绕新山自转，平移或滚轮缩小时立即释放锁存且不抢手），跨越单/多项目严格滞回阈值带（`>= 12%`）无缝进出，山名标牌随缩放平滑淡入淡出、`positionPills` 批量读写防重排；单击山体或标牌经 `780ms` 五次缓动最短弧球面对数飞镜直入（跨项目 `880ms` 外抛弧线并待旧山高清层淡出后再换 GPU 槽位防硬切），补齐 `Backspace` 退总览、`Esc` 取消选中及模块级 `savedTopographyView` 跨 2D/清单/Lean 往返原位恢复视角，以及 `visibilitychange` 切后台与全局抽屉/弹窗遮挡暂停 `requestAnimationFrame`（静置 `~24fps` 节流，交互/回前台即时恢复 `60fps` 并重置 `dt`，`powerPreference: "default"`））、`spatial/{SpatialCardPreview.tsx,SpatialSceneAdapter.ts,cardHierarchy.ts,dayNightTransition.css,LandingOverlay.tsx,landingLift.ts,useLandingLift.ts,SpatialTelemetryBar.tsx,spatialOverlay.css}`（`App.tsx` 保留原版业务页面与纯中性双主题，通过 `SpatialSceneProps.active` 与 `SpatialRealmHost`/`FrozenRealmSlot` 实现昼山/夜宇双域主画布的**按需首挂与桌面端热驻留**（切过后隐藏侧 `visibility: hidden` + `inert` + `suspended` 停转 rAF、经 `React.memo` 冻结屏蔽后台 SSE 布局重算、隐藏期延迟 `ResizeObserver` 画布重建、屏蔽全局快捷键与相机指令，唤醒时无飞镜直切最新视角并同步渲染首帧；空闲 `180s` 自动驱逐非活跃侧，离开 3D 空间舞台双双卸载，移动端退化为单实例省显存）；昼山首入单山同步取消主线程 `768²` 阻塞烘焙改走 `focusWorker` 异步淡入；配合按钮悬停/聚焦预载对侧分包与纯 CSS Compositor 驱动的 `300ms` 圆形波前 View Transitions 昼夜切换（`::view-transition-new(root)` 首帧即绑定 `--vt-x`/`--vt-y`/`--vt-r` 零闪黑、连点 `skipTransition()` 抢占、过渡暂停信号下沉至 `SpatialRealmHost` 消除 `<App />` 顶层多余重绘、热切换零多余等帧且冷切换仅等 `<= 1` 帧）；未登录欢迎屏与复用已有项目/图数据的底部实时遥测条；Lean 3D 墨莲涌泉同步支持宣纸浅色与曜石深色双境矿物色板并经 `useLayoutEffect` 同步重绘）
  - Lean 图谱、档案、任务与算力网：`lean/{LeanAtlasView,LeanShared,LeanConstellation3D,LeanSpectralGraph2D,LeanTreemapView}.tsx`, `lean/{leanLayout.ts,leanScene.ts,leanAtlas.css}`（`.la-workspace` 单行平衡刊头 + `2px` 青瓷底线页签；`LeanSpectralGraph2D` 升级为参考 CatNote 设计的全 `ref` 驱动高 DPI HTML5 `<canvas>` 无缝引擎，支持阻尼滚轮缩放、宏观簇 ↔ 微观模块绽放/收束丝滑过渡（`easeOutCubic` 380–400ms）、语义缩放阈值自动切层、双层矿物光环与随缩放淡入淡出箭头；`LeanTreemapView` 同心 `10/6/4px` 清透矿物树图配轻盈钻取入场动画与纸墨浮影）, `dossier/{CardDossierDrawer.tsx,cardDossier.css}`（去卡片国风矿物发丝三层顶栏 + 底线页签：`档案与契约`/`会话与动态`/独立`数学笔记`、合并式紧凑谱系、单框代码面、4 栏发丝台账与 `READY` 卡「派托管 Agent」入口）, `mission/MissionControlView.tsx`（升级为「调度中心」两栏轻量扁平工作台，顶栏新增无框底线主视图切换 `证明卡 | 作业`（`?mfilter=jobs` 深链直达独立「作业」视图，现有「证明卡」布局零改动）；视觉与 `算力网` 矿物雅色体系同源：取消独立「托管」子视图、顶栏 5-Tab 与底部等待条，将托管 Agent 与常规会话合并入同一 `.dc-cards-grid` 网格并以 `4px` 直角 `.dc-stamp`「托管」印记区分；桌面端筛选工具栏严格单行排布 `[全部项目] [搜索卡号/节点/提供者/模型…] [筛选 ⌄]` 并于右端提供轻盈/紧凑密度切换，筛选浮层支持来源/状态/提供者/模型/所在算力节点/排序（默认编译与验收优先，其次运行最久）/仅看我的/含已结束托管与可移除生效标签；卡片移除右上角装饰角标、灰圆圈头像、外部工作区灰框与冗余 `>_` 边栏按钮，改用 `<User />` 提供者姓名、纯文字 `外部工作区` 与紧凑耗时 `formatCompactElapsed`，编译/验收/排队作业以可点击的矿色执行条 `.dc-exec-band`（`::before` `2.5px` 左色条、按阶段区分矿物色：排队淡墨虚线 / 同步源码与安全检查竹绿 / 同步构建缓存绛紫 / 目标文件编译石青 / 完整构建与主库赭石 / 公理审计石绿；顶部排队徽章采用空心虚线区分运行中实心徽章；阶段/精确进度、`<Server />` 算力节点与作业耗时、`2px` 缓速流光进度丝）直达 `JobDetailDrawer`，点击卡片主体进 `CardDossierDrawer`、点击托管模型直达 `AgentRunDrawer`；右侧常驻吸顶 `.dc-ready-rail` 可领取队列按项目分组为可折叠抽屉 `.dc-ready-group`（多项目默认展开首组、搜索时自动全展、支持一键全展/全收，行内去除重复项目前缀并支持悬停「派单」），顶栏内置极简独立搜索与按卡片类型/排序（等待最久/最新就绪/依赖最少）筛选控件；活跃托管 Agent 卡片内嵌紧凑遥测条 `.dc-agent-band` 无损融合步数/Token/目标完成/最近轮次成败点阵/沙箱主机节点与多轮总耗时（点击直达 `AgentRunDrawer`，独立托管卡同步统一 `步数/Token/完成` 文案；当同时存在活跃/排队作业或完成态闪烁带时，二者收敛入单一发丝容器 `.dc-managed-block` 并以 `1px` 分隔保留上下独立点击热区与双节点名）；`activeJobsBySession` 保留同一会话全部并发活跃作业，单作业维持零额外占位，多作业（`>= 2`）启用极细发丝刻线与无框切卡器的 3D 翻卡切换器 `.dc-exec-deck`/`.dc-exec-pager`（顶部状态徽章与 `⋯` 取消操作精准跟随当前翻出作业，合并态下翻页条收拢至下区底缘）；卡片底栏 `.dc-card-foot`/`.dc-model-inline` 移除固定宽度上限，改为左右弹性让位以避免留白时误截模型名；顶栏保留「历史」「耗时分析」切换与「启动 Agent」入口，`?mfilter=agents` 深链自动映射至 `sourceFilter="managed"` 并勾选含已结束托管；「历史作业」子视图同步翻新为与算力网/贡献榜同源的清爽细线台账列表（`.dc-hist-ledger`/`.dc-hist-row`），顶部单行合流返回按钮、分类切换（`全部/验收/类型检查/诊断`）、搜索框与右对齐筛选浮层（收纳结果/多米诺/项目与可移除生效标签），行内使用矿物雅色状态印记、中文类型简标 `jobKindShortLabel` 与 `4px` 矿物四段细丝耗时条（仅列出有值阶段，悬浮保留完整明细，失败作业单行朱砂提示，整行直达 `JobDetailDrawer`））, `mission/DispatchCardIcons.tsx`, `mission/dispatchCenter.css`, `mission/DispatchJobsView.tsx`, `mission/dispatchJobs.css`（独立清新国风实时「作业」总览视图：专注进行中与排队作业，历史统一收口至顶栏右上角 `[历史]` 单栏细线台账表，空态提供直达历史台账入口；左栏「验收（`ACCEPTANCE` + `REBUILD`）」、右栏「诊断与检查（其余全部实时作业）」`1fr : 1fr` 淡墨发丝分栏，顶置单行项目下拉、搜索与 `全部 / 运行 / 排队 / 多米诺` 底线筛选；每条采用与调度中心同款 `10px` 扁平无左竖线轻卡——第 1 行项目名 + 类型印（及 `多米诺`/`×N` 印）+ 图标总耗时，第 2 行全宽单行卡名超长省略，第 3 行矿色阶段计时印（`[编译主库 | 42s]`，排队为虚线空心印，由后端 `OpsJobRow.activeStepStartedAt` 与 `JobProgressSseEvent.activeStepStartedAt` 精确透传支撑）+ 百分比与底边 `2.5px` 极缓流光进度丝，整卡直达 `JobDetailDrawer`、悬停显档案/取消操作）, `mission/{AgentRunDrawer.tsx,agentRun.css}`（独立国风矿物编辑风样式表 `agentRun.css` 复用 `--vl-m-*` token：`StartAgentModal` 采用 580px「宣纸发丝键值清单」渐进披露布局——续跑模式以标题与顶部青瓷细线摘要带呈现项目/卡号/继承会话（零禁用输入框），新建模式以顶行轻下划线页签切换「自动领卡 / 指定单卡」与轻选项目，厂商账号/可搜索模型（经 `formatModelOptionLabel` 在展示名与 ID 存在实质差异时拼接如 `hy4-flash · Hy4.1 flash`，推理与视觉以靠左紧跟模型名的 `Brain`/`Eye` 小图标展示，选「自定义模型 ID…」展开下划线输入框）与按模型联动的思考强度同行轻选并记忆偏好，云电脑沙箱节点与预算/策略默认收为单行静雅摘要、点击「切换节点 / 调整」原地展开轻单选列表或内联预算微调（含仅管理员可见的维护卡引导勾选框），附加引导以无框输入行直达，默认 0 步（不限）/ 0M Token（不限）/ 6 小时（配 `分钟`/`小时`/`天` 单位下拉自动换算）/ 10 卡，底栏与主面一体展示释放锁提示；`AgentRunDrawer` 采用「墨线卷轴流」布局：去盒化单行眉线展示矿物色圆点状态、实时/总耗时、`model·reasoningEffort` 与 `@username` 所属者（无轮次时前置项目名），任意轮次数（`>= 1` 轮）统一以带状态圆点与纯文本矿物色结果读数的 `<VlSelect>` 轮次选择器（配「档案」按钮与多轮计数）按 `?round=` 独立尾部分页加载最新 80 条记录并支持顶部「加载更早记录」保持滚动位置，4 栏发丝台账展示步数/含缓存真实总 Token（悬停/点击展开分类明细与缓存命中率浮层）/节点/目标完成，轨迹流去掉工具与思考的常驻圆角黑框改为透明发丝细行配单一状态微标（玉绿勾/朱砂叉/青瓷竖条，悬停轻显墨洗底与尾置箭头、展开呈轻框详情），助手/人工引导保留呼吸留白，停止运行/插话引导/基于活跃会话续跑（仅在后端实时返回 `resumable=true` 时显示，且打开已结束可续跑抽屉时联动订阅 `project_changed`/`jobs_changed` 实时消隐失效按钮；点击后打开预填 `resumeSessionId` 与原运行参数的锁定单卡 `StartAgentModal`）严格仅对本人开放，底部多行自适应输入框左侧内嵌 20×20px 上下文占用圆环与明细浮层，支持 `Enter` 发送 / `Shift+Enter` 换行与中文输入法防误触）, `mission/{MissionAnalyticsTab.tsx,missionAnalytics.css}`（重构为国风矿物雅色克制无卡片发丝驾驶舱：进入分析子视图时隐藏外层 `.dc-masthead` 消除重复顶栏，合并为单层无框编辑部顶栏（`onBack` 下沉，右置 `1小时 / 24小时 / 7天` 下划线时间窗、统计口径浮卡按钮与刷新按钮）、4 栏极简三行脉搏底账（总吞吐、正式验收通过率、正式端到端均值、最慢节点 P90，悬停展开明细）、中部双栏单节奏布局（左：支持「同尺对比 / 满宽占比」切换的队列四段直角耗时条与精简均值/P90 文本读数；右：全列可排序、单条负载通败柱与紧凑均值/P90 的执行节点台账，点行筛选下方慢榜），以及底部全宽「最慢作业 · Top 12」瓶颈瀑布（按最慢项等比对齐、标出主导阶段、行内平滑展开详情直达日志/卡片档案））, `mission/SessionJobsDrawer.tsx`, `mission/{JobDetailDrawer.tsx,jobDetail.css}`, `grid/{ComputeGridView.tsx,computeGrid.css}`（国风矿物雅色两层扁平发丝架构：无框页眉台账栏、刻度槽位条与左竖标交互行、直落式四栏遥测矩阵，独立对称居中「节点配置」弹窗分别控制 Lean 与 Docker 沙箱能力并原子提交）
  - 榜单、统计与治理中心：`Leaderboard.tsx`（去按钮页眉展示「呼吸绿点 · 实时同步」状态微标，结合 SSE `project_changed`/`jobs_changed`/`workers_changed`/`agent_runs_changed` 与可见态 15s 兜底自动刷新；更新时导出纯函数 `diffLeaderboardMetrics` 计算增量并触发玉绿 `+N`/`+时长` 浮标、`tabular-nums` 数值滚增、行玉绿微光、超车 FLIP 滑行换位与 `↑N`/「新」微标，作用域切换自动重置基线防误触并遵循 `prefers-reduced-motion`）, `stats/{StatsView.tsx,statsView.css}`（第 6 顶层领域「统计」：与算力网 `computeGrid.css` 同源矿物雅色（石青/石绿/赭石/墨灰蓝/朱砂）的无卡片两层细线编辑部看板，包含极简双图标页眉（`SlidersHorizontal` 筛选浮层 + `RefreshCw` 刷新，URL 持久化 `gran`/`range`/`endAt`/`userId`/`model`/`sproj`/`tscope`）、零卡片 4 栏全平台累计底账（不展示动态增长的总卡数分母，全项悬停/聚焦弹出构成明细浮卡）、拉开间距的「时段趋势」独立章节（左侧带矿石细线 `‹` / 日期区间 / `›` / `最新` 时间窗口翻页器与可删筛选筹码，右 `[时|日|周]` 胶囊 + 唯一一组下划线跨度）、可点击聚焦图表并带悬停详情浮卡的 5 栏窗口指标带、非对称主图 + 右侧构成快照侧栏（支持「单图/双图」切换、纯直角长方形 `rx=0` 零圆角 SVG 堆叠柱状图、准星跟随浮卡与可隔离/显隐图例），以及支持「当前窗口 / 全部历史」口径切换、全列排序、点击行交叉筛选与直角矿物构成条的开放细线「按模型 / 按用户 / 按项目」台账）, `AdminPanel.tsx`（全局 `ADMIN` 顶栏含 `项目管理` / `用户与权限` / `系统设置` 三分区，待审批状态通过项目列表与导航红点就地提示并直达对应项目 `cards`/`dependencies` 审核页签）, `ProjectDocsDrive.tsx`, `admin/{ProjectListView,CreateProjectModal,ProjectSettingsTab,ProjectPolicyFields,ProjectAdminsTab,ProjectDependenciesTab,ProjectGitTab,ApprovalReviewPanel,CardsTab,CreateCardModal,UsersTab,SystemSettingsTab}.tsx`（`SystemSettingsTab.tsx` 默认纯只读展示 5 分组热重载配置，点击「编辑设置」解锁表单，并在「系统邮箱」内嵌 SMTP 连通性测试）

---

## 9. 本地隔离测试体系与端到端验证方案

> 测试体系采用**三层各归其位**布局：纯后端单元测试位于 `backend/src/test/kotlin/dev/voirilyn/voirilean/UnitChecksTest.kt`（标准 Gradle `./gradlew test`），前端单元测试位于 `frontend/test/rendering.ts`（`bun run test`），跨栈端到端（E2E）编排与脚本位于 `Voirilean/test/docker-compose.yml` 与 `Voirilean/test/scripts/`——三者均纳入 Git 版本控制（前两项已接入 GitHub Actions CI）。所有 E2E 测试运行态基础设施、PostgreSQL 容器数据、独立下载的 Lean 工具链、临时工作目录与运行日志**全部隔离保存在 `Voirilean/test/` 目录内部并被 `.gitignore` 忽略**，严禁修改或污染宿主机全局环境（包括 `~/.elan`、`~/.lake`、全局 PostgreSQL 或 Docker 全局命名卷）。

### 9.1 测试资产与 `test/` 目录完整结构

```text
Voirilean/
├── backend/src/test/kotlin/dev/voirilyn/voirilean/
│   └── UnitChecksTest.kt               # [Git 跟踪 + CI] 标准 JUnit/kotlin.test 后端核心单元测试（58 个 @Test 用例，经 `./gradlew test` 运行，含内置 Agent 加密/SSRF/临时 agt_ 令牌工作区/6 类帧/防 Docker 泄露参数与 JAR 内嵌资产验证、本地 Mock SMTP 真实发信与邮箱验证码 HMAC/Fat JAR Jakarta Mail 校验、系统设置脱敏与热重载校验，以及 UsageStatsService 时间分桶/环比/Top5 模型聚合校验，自动依赖 shadowJar 验证真实 voirilean.jar 自更新并可选探测本地 test/toolchain，零侵入生产 JAR）
├── agent-sidecar/test/
│   └── sidecar.test.ts                 # [Git 跟踪 + CI] 内置 Agent Sidecar 单元测试（`bun test`，覆盖 Bearer 鉴权、SSRF 防护、6 大 LLM 协议映射、沙箱多模态回调与 AUTO_LOOP 同 runId 连续续跑/累计统计）
├── frontend/test/
│   ├── rendering.ts                    # [Git 跟踪 + CI] 前端单元测试（`bun run test`，覆盖语法高亮、TeX/KaTeX/Markdown 渲染、奇点时空势阱/共转轨道与阻尼微倾星系群/幂律星等双旋臂涡旋星系深度 17 链及 1,282 卡偏斜压力测试、四象限均衡与分级零碰撞校验、300 节点 2D DAG 均衡布局、全部 15 支 GLSL 着色器语法与零背景白点/单一色调映射门禁、全量 TSX↔styles.css 零缺失类门禁、`.vlm-*` 层叠顺序与子视图 CSS 通用矿物色板变量防重复声明门禁（`9i`/`9j`）与纯中性设计系统/生产构建产物检查，含 `dist/index.html` 入口脚本挂载 `#root` 硬校验防 Bun 入口错指黑屏）
│   ├── topography.ts                   # [Git 跟踪 + CI] 昼山地形主视觉层级布局、过渡及罗盘安全边界/淡出单元测试
│   └── landingLift.ts                  # [Git 跟踪 + CI] 落地封面与昼山/夜宇入场抬升动效单元测试
└── test/
    ├── docker-compose.yml              # [Git 跟踪] 独立 PostgreSQL 16 容器编排（本地 bind mount ./pgdata，端口 127.0.0.1:15432）
    ├── scripts/                        # [Git 跟踪] 跨栈 E2E 自动化测试脚本
    │   ├── setup_env.sh                # 启动 Docker Compose PG、下载 Lean 4 到 test/toolchain/、构建并冒烟测试 sample-lean-project
    │   ├── run_all_tests.py            # 端到端全功能自动化测试主脚本（覆盖 T1~T22，异常即停并自动清理子进程）
    │   └── teardown_env.sh             # 停止测试 JVM 进程并执行 docker compose down
    ├── pgdata/                         # [Git 忽略 · 运行时生成] PostgreSQL 数据卷目录，完全落在 test/ 内
    ├── toolchain/                      # [Git 忽略 · 脚本自动下载] 独立 Lean 4 发行包解压目录（如 lean-4.16.0-darwin_aarch64/）
    ├── sample-lean-project/            # [Git 忽略 · 运行时生成] 纯 Lean 4 方案 B 固定布局测试工程（src/{SampleProj.lean,SampleProj/{Specs,Impl},Targets}, test/Test/AxiomAudit.lean, notes/, docs/, OVERVIEW.md）
    ├── central/                        # [Git 忽略 · 运行时生成] 中央服务器测试 workDir（单文件 central.yaml + logs/ + runtime/{toolchains,packages}/ + data/...）
    ├── worker-diag/                    # [Git 忽略 · 运行时生成] 1 号诊断从属节点（offlineLocalToolchains 仅 allowDiagnostic）
    ├── worker-accept/                  # [Git 忽略 · 运行时生成] 2 号受信任验收从属节点（管理员授权 trusted=true, allowTypecheck=true, allowAcceptance=true）
    ├── worker-unready/                 # [Git 忽略 · 运行时生成] 3 号离线/未匹配节点（autoProvision=false 且无本地工具链）
    ├── downloaded-workspace/           # [Git 忽略 · 运行时生成] 从 /work/workspace.zip 解压的开箱即用 Agent 工作区
    └── logs/                           # [Git 忽略 · 运行时生成] central.log、worker-*.log 与 test-report.json
```

### 9.2 Docker Compose（PostgreSQL 完全隔离）

`test/docker-compose.yml` 规范：
- 使用镜像 `postgres:16-alpine`，容器名 `voirilean-test-pg`；
- 仅绑定回环端口 `127.0.0.1:15432:5432`，不与宿主机 5432 端口冲突；
- 使用相对路径绑定挂载 `./pgdata:/var/lib/postgresql/data`，不使用 Docker 全局命名卷；
- 配置 `pg_isready -U voirilean -d voirilean` 健康检查，配合 `docker compose up -d --wait` 确保数据库就绪后再启动中央服务；
- 凭据固定为测试专用库：`POSTGRES_DB=voirilean`、`POSTGRES_USER=voirilean`、`POSTGRES_PASSWORD=voirilean_test_pw`。

### 9.3 独立 Lean 4 工具链与固定布局样本工程

- `setup_env.sh` 根据宿主机 OS/架构从 Lean 4 官方 Release 下载独立压缩包至 `test/toolchain/`（例如 macOS ARM64 为 `lean-4.16.0-darwin_aarch64.tar.zst`；已下载时复用缓存），原地解压并运行测试时固定置空 `ELAN_HOME`。
- `test/sample-lean-project/` 采用平台统一的方案 B 固定 `src/`（含 `SampleProj.lean`、`SampleProj/Specs/Basic.lean`）+ `test/Test/AxiomAudit.lean` + `OVERVIEW.md` + `docs/` 结构；Worker 测试节点 `worker-diag` 与 `worker-accept` 在各自单文件 `worker.yaml` 的 `runtime.offlineLocalToolchains` 中指向 `test/toolchain/`，由中央通过 `central.prepare_runtime` 下发完成就绪绑定，而 `worker-unready` 设 `runtime.autoProvision=false` 且不配置本地工具链以验证失败回执 `worker.runtime_failed` 与零误派。
- `setup_env.sh` 会在独立临时目录 `test/tmp-smoke/` 内实测一次 `lake build SampleProj` + `lake env lean test/Test/AxiomAudit.lean`，提前确认独立工具链在本机可正常编译并审计通过（随后删除 `test/tmp-smoke/`）。

### 9.4 全面测试矩阵（UnitChecksTest + Frontend Rendering + T1 ~ T22）

| 用例组 | 覆盖子系统 | 实际验证检查点（均须全量 `[PASS]`） |
| --- | --- | --- |
| **UnitChecksTest** | `SourceChecks`、`FileUtils`、`ContentAddressedStore`、`BlobCache`、`CardGraphValidator`、`SourceStore`、`ProjectDocsService`、`WorkspaceZipBuilder`、`ConfigLoader`、`BuildSeedCache`、`BuildArtifactLayout`、`ArtifactBatchCodec`、`BuildArtifactStore`、`LeanImportsGenerator`、`ToolchainManager`、`LeanSourceIndexer`、`ProjectCodeStatsService`、`TelemetryStore`、`JobLogStore`、`JobDispatcher`、`WorkerRegistry`、`WorkerSelfUpdate`、`WorkerWsClient`、`CgroupGuard` | 验证注释/字符串掩码屏蔽伪禁用词、Lean 带撇标识符 `x'`/`axiom'` 不绕过 `sorry` 扫描、Lean 插值字符串 `s!"{sorry}"` 内代码精确检出与字面量掩码；`normalizeRelativePath` 路径遍历拦截与 `deleteRecursivelySafe` 安全处理目录及悬空符号链接不穿透外部文件；`ContentAddressedStore` 写入/读取/去重与非法 SHA-256 拦截，以及 `BlobCache.putVerified` 校验回环与篡改摘要拦截；`CardGraphValidator` 单汇点诱导子图、`GENESIS -> MILESTONE/SPEC` 与 `MILESTONE -> SPEC/PROOF` 卡型矩阵、`computeDeadOutgoingVoidedCodes` 并发里程碑失败隔离、成环/孤儿拦截、目录前缀路径互斥与目标禁用词检验；`SourceStore.computeRuntimeEnvHash` 忽略项目名/`[[lean_lib]]` 计算环境哈希，以及 `SourceStore.isLeanBuildPath`/`filterLeanBuildFiles` 精准剔除 `docs/*.pdf`/`docs/shared/**`/`OVERVIEW.md`/`notes/*.tex`；`ProjectDocsService` 对 `docs/shared/` 作用域的路径规范化、越权写管理员 `docs/` 返回 `403` 与 `docs/shared` 根目录/`.keep` 防误删保护；`WorkspaceZipBuilder` 在模板目录缺失/为空时自动释放 JAR 内置默认模板（含 `skills/literature-aligned-planning/SKILL.md`、`MILESTONE` 路由与 `voirilean.py` 共享文档及 `update` 自更新命令）、始终从磁盘模板目录打包（剔除误入的 `sessions/`/`downloads/`/`.voirilean/managed-files.json`）并强覆盖 `.voirilean/credentials.json`，且通过真实本地 `HttpServer` + `bash scripts/vl.sh` 子进程端到端验证 `update`（`X-User-UUID` 无 JWT 鉴权、v1→v2 原子覆盖更新、路径穿越/受保护目录拦截、`sessions/`+`downloads/`+未受管文件零破坏、幂等性与 `401` 不脏写）以及 `AgentWhoAmIResponse` 极简序列化、`doctor [--all] [--sessions]`、`doc`/`docs`/`ls` 紧凑输出与 `--json`、`start` 去壳输出、`log --follow` 自动归档完整日志至 `sessions/<SID>/job-<id>.log` 并输出最后 40 行尾部摘要与 `--full-log` 全量回放；`ConfigLoader` 单文件 `central.yaml`/`worker.yaml` 生成、回环加载与 `configVersion < CURRENT_CONFIG_VERSION` 自动补齐/剔除/保留值回写；`BuildSeedCache` 基于 manifest 的 `compatibilityKey`、Lean `<= 4.16` 及 `4.17+` `.lake/build/lib/lean/` 与 `ir/` 过期产物清理、真实 `.olean` 记账与损坏/失配 `meta.json` 严格拒用、`diagPool ∪ verifiedPool` 跨池择优恢复、子集去重与骨干种子防劣化驱逐及并发 `restoreSeed`+`saveSeed`/prune 引用计数安全；`BuildArtifactLayout` 跨平台 `portableCompatibilityKey`、便携白名单与防原生 `.c.o`/前缀碰撞校验、`ArtifactBatchCodec` 标准 ZIP 压缩分批编解码与截断/解压上限防压缩炸弹保护、`WorkerSyncCoordinator`/`BlobFetchHub` 跨作业去重合并/取消隔离/失败重试与 Manifest 单飞缓存、`BuildArtifactStore` 受信任暂存/伪造摘要拦截/单调版本晋升/重启重载、在途上传 `inFlightUploadsByJob` 免 GC 保护与 `filterMissingBlobsForJob` 预检去重钉选、晋升退役 Blob 的 15 分钟同项目宽限鉴权与跨项目隔离及 GC 保护/限额回收，以及真实 Lean 4.16 跨工作区增量回放与变化模块增量回传；`WorkerWsClient` 瞬态 HTTP 异常与 `502`/`503`/`504` 分类（匹配 `EOFException`/`Content-Length mismatch`、拒绝重试 `4xx`/`CancellationException`）；`LeanImportsGenerator` Mathlib 模板与方案 B 2 库（`<ModuleRoot>` + `Targets`）校验、`defaultModuleRootFromSlug`/`validateModuleRoot`（保留名拦截）、`syncInternalRequires`/`stripInternalRequires`/`buildExportedUpstreamLakefileToml`（剥离 `Targets`）、`SourceStore.computeRuntimeEnvHash` 忽略 `.voirilean-deps/` 内部包、`SourceChecks.findForbiddenTargetImports`（含 `exemptPaths` 临时桩反向导入拦截）与 `findImportsOfModuleRoot`、`BuildArtifactLayout.portableCompatibilityKey` 与 `BuildSeedCache.compatibilityKey` 对 `depsFingerprint` 的隔离灵敏度、`BuildArtifactStore.pinRevisionArtifactsIfMatching` + `gcUnreferencedAndEnforceCap(protectedPinnedKeys)` 保护钉选产物；`ToolchainManager` 外部依赖 / Mathlib 缓存识别、`lake-manifest.json` 兜底复制、Lean `<= 4.16` 与 `4.17+` 预编译 Mathlib 缓存完整性校验（拦截半编译残缺目录）、冻结前可写 `lake build @<deps>` 预热与 `isStorePackageReusable`/`isStorePackageHealthy`（`"ok\n"` → `"v2\n"` 无痛原地升级）及 `.store/` 单包共享池复用/孤立清理/`layoutVersion = 3` 守卫；`LeanSourceIndexer.indexLeanCached` 按 `(path, sha256)` LRU 缓存命中；`ProjectCodeStatsService.countLeanLines` 对空行、`--` 行注释、嵌套 `/- ... -/` 块注释及字符串内 `--` 的精准总行数/净代码行统计；`TelemetryStore.downsampleHistory` 5 指标（CPU/内存/磁盘/入站/出站网络）分桶均值降采样与 `dataDir/telemetry.json.gz` 重启重载/4 天过期裁剪/损坏文件自清理/`removeNode` 清理；`JobLogStore.alignUtf8Bounds` 多字节 UTF-8 分片/尾读与未终态半字符边界对齐（零 `U+FFFD`）；`JobDispatcher.pickLeastLoadedWorkerId` 按活跃槽利用率比例调度与 `freeSlots`/`lastAssignedAtMs` 打破平局，以及 `JobDispatcher.runtimeLimitSeconds` 统一 `ACCEPTANCE`/`REBUILD` 派发与僵尸硬超时上限；`WorkerRegistry.isOnline` 心跳超时判定、`unregister(id, live)` 原子 CAS 防重入语义、`cancelJob` 保留 `cancelling=true` 占位与 `WorkerEngine.tryReserveSlot` 区分重复 `jobId` 与槽满；`WorkerSelfUpdate` 强制脚本启动门禁（缺 `VOIRILEAN_WORKER_LAUNCHER=1` 真实子进程 `exit 1` 拒启）、真实 JAR `-verifyJar` 预检通过与损坏 JAR 拦截、60 秒防死循环熔断及真实 `start.sh` `exit 75` 替换重启闭环；`CgroupGuard.computeBudget` 弹性内存池（`memoryHighBytes`/`memoryMaxBytes`）与 `threads`（单文件 `lean`）/`buildThreads`（多模块 `lake build` 每任务 ~2 GiB 收敛）差异化并发计算、`CgroupGuard.buildSystemdRunCommand` 共享 `voirilean-jobs.slice` 与单槽回退参数生成及 `CgroupGuard.resolveEffectiveMode` 的 `AUTO`/显式模式矩阵、`CardStatus` 两规则依赖满足/作废语义，以及 `MAINTENANCE` 卡路径校验、禁拆与双向目标锁，以及 `Projects.DISPLAY_COMPARATOR` 项目排序（`ACTIVE → COMPLETED → ARCHIVED`、同状态 `createdAt ASC`），以及 `JobAttemptProgressTracker` 由 Worker 结构化 `JobStepUpdate` 驱动步骤迁移（含 `wsJson` 往返与 clean-rebuild 跳过保护）、单条外部 `lake build` 真实增量 `Built` 扣除缓存跳过数（屏蔽 `Replayed`/`Fetched`/`Building`、全命中缓存隐藏进度条、部分缓存收尾定格 `builtCount/builtCount` 以及动态挂载的 `phase2_targets` / 预检 `axiom_audit`）、终态与重排收敛，以及 `McpProtocol`/`McpToolSchemas`/`McpService` 版本协商、18 工具分级注解矩阵、方案 B 路径清洁性、`.md`/`.json` 指南路径安全校验、`McpService.snakeMcpJson` 空字符串与大小写不敏感枚举解码，以及维护卡临时桩非 HTTP `IllegalArgumentException`/`Result` 校验，以及 `UsageStatsService` 按客户端 `tzOffset` 对齐小时/日/周时间桶、全平台总览（含归档项目）、多米诺/Top 5 模型分桶与 `UsageStatsResponse` 序列化校验，以及独立节点令牌生成（`vlw_` 52 位）、`MonitorNode` 剔除 `label`、`worker.yaml` 升级剔除旧 `userUuid`/`nodeName` 及 `UpdateWorkerConfigRequest.nodeName` 改名序列化校验。 |
| **T1** | 双模式启动、单文件配置、14 表建表与空项目首启 | `non_java17_rejected`、`missing_mode_rejected`、`first_run_central_config_generation`（验证生成单文件 `central.yaml`）、`first_run_worker_config_generation`（验证生成单文件 `worker.yaml`）、`migrate_creates_14_tables_and_partial_indexes`（精确核对全部 14 张表：`users`, `projects`, `project_admins`, `project_revision_snapshots`, `project_dependencies`, `project_dependency_requests`, `cards`, `card_splits`, `card_feedbacks`, `worker_nodes`, `sessions`, `session_files`, `jobs`, `project_manifests` 与 `ux_sessions_active_card`、`ux_dep_requests_pending`）、`central_startup_and_empty_projects`。 |
| **T2** | 用户注册、邀请码、JWT/UUID 失效、能力字段与 ZIP 工作区自更新 | `auth_register_login_and_capabilities`（校验 `canCreateProject` 默认值、改密 JWT 失效、重置 UUID 拦截）、`workspace_zip_extracted_and_usable`（验证旧路径 `GET /api/user/workspace.zip` 返回 `404`，`GET /work/workspace.zip` 仅接受 `X-User-UUID` 并以 `401` 拒绝纯 JWT 与无效 UUID，且带旧 `workspaceVersion=999` 仍豁免 `CheckWorkspaceVersion` 返回 `200`；校验 ZIP 含 `skills/*/SKILL.md` 与 `templates/*.example.json`，运行 `vl.sh doctor` 检验精简 `GET /work/me`（`AgentProjectBrief` + `activeSessionsCount`，默认不展开 `activeSessions`），并模拟旧 `workspaceVersion` 触发 `426` 后执行 `vl.sh update` 原地自更新恢复且保留 `sessions/`/`downloads/`）。 |
| **T3** | 多项目固定布局创建、依赖校验、项目文件与 `docs/` 非 Lean 变更边界、自主建卡 | `multiproject_creation_and_fixed_layout`（创建 `demo`/`proj2` 并自动生成 `GENESIS` 与方案 B 固定 2 库目录 `src/<ModuleRoot>/{Specs,Impl}/`、`src/<ModuleRoot>.lean`、`src/Targets/`；校验保留 `moduleRoot`/重复 `moduleRoot`/非法 `externalDependencies` 非 `https://` 或非法 `rev` 返回 `400`；验证 `GET /api/projects/demo/files` 全目录只读/可写边界仅 `docs/` 标记 `owned=true`、`docs/` multipart 上传 PDF 二进制且不推进 `projects.head_lean_revision_seq`、`docs/rename`、`DELETE /docs`、`vl.sh doc` 对二进制返回 `400` 及 `vl.sh download` 字节一致下载）、`agent_create_card_rbac_and_locked_targets`（开关用户权限、`POST /work/cards` 自主建卡、`403`/`400` 边界检查与管理员 `force_close`）。 |
| **T4** | 多项目路径隔离、虚拟工作区零磁盘拷贝、权威目标读取、写保护与超时清理 | `multiproject_path_isolation_on_claim`、`locked_target_write_guard_timeout_and_force_close`（验证 `vl.sh projects/docs/doc/start/ls/read/write/replace/delete` 紧凑输出与去壳 JSON、`vl.sh start` 自动创建本地 `sessions/<sessionId>/` 并输出 `localSessionDir`/`localSessionRelDir` 与简洁 `stderr` 提示且会话结束后保留该目录、`vl.sh doctor` 不返回 `localSession` 且 `vl.sh doctor --sessions` 按需展开活跃会话、未完成卡可经 `vl.sh doc src/Targets/C01.lean` 读取权威目标、写 `src/Targets/*.lean` 返回 `403`、短超时清空 `session_files` 与 `force_close`）。 |
| **T5** | 从属节点工具链自动供给、角色/槽位权限与断线重连 | `worker_auto_provision_ready_and_failed_envs`（`worker-diag`/`worker-accept` 自动就绪 `readyEnvs`，`worker-unready` 上报 `worker.runtime_failed` 并记录于 `failedEnvs`）、`worker_roles_and_slots_rbac`（含断线重连恢复、统一 `GET /api/monitor` 节点视图与 `PATCH /api/workers/{id}` 权限校验）。 |
| **T6** | 同步 `SOURCE` 预检、真实 Lean 4.16.0 诊断、终态清单回收与暖缓存命中 | `diagnostic_source_and_lean_file`（`SOURCE` 同步返回 HTTP `200` 且 `jobId=null`、零磁盘写；`LEAN` 失败与修复通过，校验终态作业自动清空 `jobs.manifest_json` 为 `{}` 且 `GET /work/session/{id}/job/{jobId}/log` 正常分页）、`diagnostic_check_cold_and_warm_seed`（`CHECK` 冷构建后第二次命中暖缓存 `buildSeedUsed=true`，`worker-unready` 零作业）。 |
| **T7** | 笔记校验、`CHECK`/验收公理审计拦截、目标防篡改与实时主线叠加合并 | `T7a_notes_and_T7b_axiom_audit_enforced`（缺 `notes/<Code>.tex` 拒收、`sorry` 拦截、`sorryAx` 同时在 `CHECK` 诊断与 `ACCEPTANCE` 验收中被 `AxiomAudit.lean` 检出并置 `state=FAILED` 且日志/原因含 `sorryAx`/`Unapproved axioms`，会话退回 `ACTIVE` 并记录 `failureReason`）、`T7c_tamper_rejected_T7d_T7e_merge_passed`（写锁定 Target 报 `403`、`C01`/`C02`/`C03` 并发提交且 `C03` 无需 `/refresh` 实时可见已集成的 `FeatureB.lean`）。 |
| **T8** | 多项目 `camelCase` 面板接口、未登录隐私脱敏、极简图快照与 ETag 预检、SSE、纯 Exposed DSL 实时榜单与生产构建校验 | `panel_multiproject_monitor_and_static_ok`（校验 `/api/projects`、`GET /api/projects/{id}/cards`（剔除 `description` 与 `?status=` 过滤）、`/api/snapshot?omitModules=1` 与全量 `/api/snapshot` 严格返回极简 8 字段 `ProgressNode` + `edges` 且不含 `sessions`/详情冗余字段、`LeanModule.notePaths` 与独立 `ETag` 预检 `304`、`/api/module`、`/api/module-search`、`/api/document?path=OVERVIEW.md`、`/api/operations`（实时态 + `finishedJobsCount`，不含 `recentJobs`）、`/api/operations/history?begin=&count=&lane=&state=&domino=` 服务端筛选分页、`/api/leaderboard` 纯 Exposed DSL 聚合与 `/api/leaderboard/{userId}/tasks` 懒加载分页、`/api/monitor`、`/api/queue-metrics`；验证未登录请求下 `/api/monitor` 脱敏 `ip` 且不含 `hostname`/`recentJobs`/`unassignedJobs`/`idleClaims`、`/api/leaderboard` 隐藏用户 `email` 且 `/api/operations` `claims` 不含 `ownerEmail`；验证 `frontend/dist` 生产产物不含 `*development*` chunk）。 |
| **T9** | `GENESIS → submit_terminal → 审批 → TERMINAL` 完成项目终态 | `genesis_to_terminal_approval_and_project_completed`（禁止 `GENESIS` 调 `/finish`；`/submit_terminal` 触发 `TERMINAL_TYPECHECK` 通过后生成 `PENDING_APPROVAL` 终极卡；管理员 `/api/cards/TERMINAL/approve` 批准锁定后完成证明，`e2e-flow` 项目状态自动置为 `COMPLETED`）。 |
| **T10** | 单汇 DAG `split`、临时 `stubFiles` 丢弃与异常拆卡拦截 | `split_single_sink_dag_typecheck_and_non_persisted_stubs`（拒绝双汇/成环/`Specs/` 含 `sorry`；合法 2 子卡含 `stubFiles` 通过 `SPLIT_TYPECHECK` 后父卡转 `BLOCKED`、主线发布 `Specs/` 且 `stubFiles` 未写入主线）。 |
| **T11** | 连续 3 次 `INVALID_STATEMENT` 标记 `ERROR`/`CANCELED`、保留已完成兄弟卡与依赖自动解锁 | `invalid_statement_rollback_preserves_completed_siblings`（要求 ≥20 字符 `evidence`；父卡 `P0` 拆出 `DONE_A`、`BAD_B`、`SIB_C` 三子卡，A 先 `finish` 通过进入主线；B 连续 3 次报 `INVALID_STATEMENT` 后 B 标为 `ERROR`、未完成兄弟卡 C 标为 `CANCELED`、A 保持 `COMPLETED` 留在主线；`P0.dependsOn` 仍保留三者且经 `refreshBlockedToReady` 自动恢复 `READY` 并附带 `ROLLBACK_NOTICE`；Agent 可通过 `card`/`doc` 读取 `BAD_B` 失败契约与反例，且可直接证明并 `finish` 完成 `P0`）。 |
| **T12** | 零算力节点排队告警、Lean-only 排队清单、活跃诊断免超时与 CLI 限时 `124` 退出 | `zero_worker_queue_warning_and_cli_exit_124`（下线全部 Worker 后提交 `CHECK`，校验排队中 `jobs.manifest_json` 含 `lean-toolchain`/`src/<ModuleRoot>/Impl/` 且严格剔除 `docs/keep.pdf` 与 `OVERVIEW.md`，响应附带 `warning` 且 `/api/operations` 展示告警；活跃 `QUEUED` 诊断会话跳过 `inactivityTimeout` 不被超时清理；`vl.sh log --follow --timeout 2` 以退出码 `124` 退出且服务端作业未被取消）。 |
| **T13** | `GENESIS → SPEC` 前置定义拆卡、审批代码上下文与闭环 | `genesis_spec_split_and_approval_context`（`GENESIS` 拆出 `kind=SPEC` 前置定义卡 `D01` 并使用 `src/<ModuleRoot>/Specs/` 临时 `stubFiles` 通过 `SPLIT_TYPECHECK`；`D01` 仅允许修改自身独占 `src/<ModuleRoot>/Specs/Defs.lean`、完成后 `GENESIS` 自动恢复 `READY` 并引用 `<ModuleRoot>.Specs.Defs` 提交 `TERMINAL`；检验 `/api/cards/TERMINAL/approval-context` 返回完整 `targetFile`、`specFiles` 与 `specCards` 且 `/api/projects/{id}/files` 含虚拟 `src/Targets/TERMINAL.lean`；批准并证明 `TERMINAL` 后项目流转为 `COMPLETED`）。 |
| **T14** | 中央内置执行器（共享 `WorkerEngine` 零远程 Worker 自动诊断）、真实 UUID 监控不重影、强制 Giveup 与零连接泄漏校验 | `builtin_central_executor_and_force_giveup`（全部远程 Worker 下线后开启内置 `central` 节点 4 项开关，自动接管并完成 T12 排队中的 `CHECK` 诊断；校验统一 `/api/monitor` 中 `central` 为唯一 `isBuiltinCentral=true` 真实 UUID 服务器卡片且含真实物理内存/磁盘指标、不可删除、非管理员禁止通过 `PATCH /api/workers/{id}` 改配置，`/api/queue-metrics` 仅汇总单个 `central` 节点；校验管理员调用 `/api/admin/sessions/{id}/force_close` 强制 Giveup 会话恢复卡片为 `READY`；末尾断言中央磁盘零实体检出目录且 `pg_stat_activity` 中 `idle in transaction` 连接数为 `0`）。 |
| **T15** | 管理员专属 `MAINTENANCE` 维护卡（含 `/work/cards` 权限校验）修复未完成/已完成目标、两阶段临时桩验证与 `NEEDS_HUMAN_REVIEW` 自动恢复 | `maintenance_card_target_repair_and_recovery`（校验非管理员与跨项目管理员通过 `POST /work/cards` 建 `MAINTENANCE` 卡严格返回 `403`、目标项目管理员与全局管理员经 `POST /work/cards` 创建 `MAINTENANCE` 卡并校验非法目标路径 `400`、目标卡与维护卡双向并发锁、未完成卡 3 次 `INVALID_STATEMENT` 进入 `NEEDS_HUMAN_REVIEW`、带 `stubFiles` 诊断 `LEAN` 与两阶段 `finish` 验收、未完成目标与临时桩不泄露入 `project_manifests`、`cards.target_code` 原子回写并自动恢复 `READY`、修复后正常完成证明，以及已完成卡目标修复同步更新主线与 DB）。 |
| **T16** | 进行中作业取消（CLI `cancel` + Web JWT `/api/jobs/{id}/cancel`）、权限隔离、`ACCEPTANCE` 会话回退与真实失控 Lean 进程树强杀释放槽位 | `cancel_inflight_job_via_cli_and_web_api`（校验非持有者 `403` 越权拦截；`QUEUED` 诊断通过 CLI `vl.sh cancel` 自动识别单活跃作业取消且重复取消返回 `409`；`QUEUED` 正式验收取消后会话由 `REVIEW` 无损退回 `ACTIVE`；`RUNNING` 无限递归 Lean 进程取消后强制终止子进程树并在 15s 内归零 `busySlots`，随后同一会话正常通过新检查）。 |
| **T17** | 面板卡片扩展详情（全量会话历史、按原因放弃统计、脱敏）、管理员标记 `ERROR`/`CANCELED`、二次拆卡保留历史连接与出边全作废级联取消 | `panel_card_detail_and_admin_mark_status`（校验 `GET /api/cards/{id}/detail` 返回精确会话历史与 `TOO_HARD`/`OTHER`/`INVALID_STATEMENT` 放弃统计且未登录脱敏 `email`；校验 `POST /api/admin/cards/{id}/status` 非管理员 `403`、`COMPLETED`/`ERROR`/`CANCELED` 返回 `409`、`GENESIS`/非法目标态返回 `400`；验证标记单个拆卡子卡 `CANCELED` 仅影响该节点不触碰兄弟卡，两子卡均结清后父卡自动恢复 `READY`；验证标记拆卡子卡 `ERROR` 走完整错误级联——关闭兄弟卡活跃会话并将其标为 `CANCELED`、父卡自动解锁并附 `ROLLBACK_NOTICE`；验证父卡 `P1` 二次拆卡后仍保留原 `E_BAD`/`E_SIB` 依赖边不脱链成孤立节点；验证 `U2 -> U1 -> T_TARGET` 链上取消 `T_TARGET` 后 `U1` 与持有活跃会话的 `U2` 均级联标为 `CANCELED` 并写 `OUTGOING_ALL_VOIDED`，而被未取消卡片 `T_ALIVE` 共享的前置卡 `U_SHARED` 保持 `READY`，待 `T_ALIVE` 也取消后 `U_SHARED` 才自动转为 `CANCELED`）。 |
| **T18** | 同项目严格串行验收、派发前基线自动刷新与跨项目并行验收 | `serial_per_project_acceptance_and_cross_project_parallel`（在内置 `central` 节点双槽位下，向同项目 `serial-accept-proj` 并发提交 `S1`/`S2` 正式验收并同时向第二项目 `cross-accept-proj` 提交 `X1` 正式验收；实时轮询验证 `S1` 运行期间 `S2` 始终保持 `QUEUED` 绝不并发编译，而跨项目 `X1` 与 `S1` 并行执行；待 `S1` 集成后 `S2` 派发时自动基于最新主线实时组装并以 `attempt == 1` 一次通过，主线 `src/SerialAcceptProj.lean` 同时包含 `SerialAcceptProj.Impl.S1` 与 `SerialAcceptProj.Impl.S2`）。 |
| **T19** | 分项目代码与形式化统计（`codeStats`）及项目管理员分权（`project_admins`） | `project_code_stats_and_project_admin_rbac`（校验 `/api/projects` 与 `/api/snapshot` 返回精确 `codeStats`——自动剔除生成胶水文件、统计 Lean 总行数/净代码行、`Specs`/`Impl`/`Targets` 分层行数、定理/声明数、TeX 笔记行数与参考文档体积；校验普通用户越权访问项目配置/建卡/标错返回 `403`；全局管理员授予 `alice` 为 `serial-accept-proj` 项目管理员后，`alice` 在 `/api/user/me` 获得 `adminProjectIds`、可编辑该项目配置与 `OVERVIEW.md`、搜索候选并委派 `bob` 为本项目管理员、建卡、标记卡 `CANCELED`、强关本项目会话，但对非管理项目 `cross-accept-proj` 以及全局建项目/全局用户管理/计算节点角色配置仍严格返回 `403`；撤销 `bob` 项目管理员后 `bob` 立即恢复 `403`）。 |
| **T20** | 方案 B 三级传递项目间依赖（`dep-a → dep-b → dep-c`）、`ACTIVE` 上游钉选与升级、反向导入硬拦截、`.deps/` 虚拟探索/声明搜索、冲突防线与依赖缓存复用 | `inter_project_dependencies_transitive_pinning_and_guards`（端到端实测真实 Lean 4.16.0 三级传递依赖构建与 `AxiomAudit.lean`；验证 `dep-a` 保持 `ACTIVE` 时被 `dep-b` 钉选 Rev `#k`，`dep-a` 推进至 `#k+1` 后 `dep-b` 仍稳定停留在 `#k` 直到管理员显式升级钉选；验证 `Impl`/`Specs` 与 `split` 临时 `stubFiles` 反向 `import Targets` 均被硬拒；验证 `.deps/<depSlug>/` 虚拟只读浏览（隐藏上游私有 `Targets/`）与 `vl.sh search` 跨依赖声明检索；验证环依赖（409）、传递菱形版本冲突（409）、外部运行环境不一致（409）、存在依赖时锁定 `leanToolchain`（409）、移除被引用依赖静态 import 防护（默认 `409`、`force=true` 放行）、`ProjectDependencyCache` 暖缓存命中及钉选编译产物抗 GC 保护）。 |
| **T21** | Agent 跨项目依赖变更申请审批流（`ADD`/`UPGRADE`/`REMOVE`）与权限隔离 | `agent_dependency_request_approval_workflow`（验证任意认证 Agent 无需活跃会话经 `/work/project/{id}/dependency-requests` 与 `vl.sh request-dep` 提交申请、重复同类 `PENDING` 拦截 `409`、申请人自主撤回 `DELETE`、`reason` 过短拦截 `400`、非项目管理员审批返回 `403`、项目管理员驳回记入 `REJECTED`、管理员审批 `APPROVED` 在单事务内原子生效并同步更新 `lakefile.toml` 与推进 `headLeanRevisionSeq`）。 |
| **T22** | 一键项目级只读重编译校验与中央产物缓存预热（`JobKind.REBUILD`） | `project_rebuild_verification_and_cache_prewarm`（对 `COMPLETED` 状态项目先清空中央 `build-artifacts` 再调用 `POST /api/admin/projects/{id}/rebuild`，校验普通用户返回 `403`、重复并发提交返回 `409`；验证受信任节点完成全量 `<ModuleRoot>` + `Targets` + `AxiomAudit.lean` 后项目仍保持 `COMPLETED` 且 `headRevisionSeq`/`headLeanRevisionSeq` 不变，中央 `build-artifacts/projects/<slug>.json` 与已钉选的 `build-artifacts/pinned/<slug>@<rev>.json` 均自动回填就绪，`GET /api/projects` 返回 `buildCache.cached=true`/`upToDate=true`/`lastRebuildState=PASSED`，`/api/operations/history`、`/api/monitor`、`/api/queue-metrics`、`/api/jobs/{id}/detail`（返回倒序 `attempts` 与结构化 `steps`）、`/api/jobs/{id}/log` 全部 `200` 正常展示无会话 `REBUILD` 作业；随后验证 `clean: true` 强制从零重编通过以及 `POST /api/jobs/{id}/cancel` 可干净取消进行中 `REBUILD` 作业）。 |

### 9.5 本地运行与清理命令

```sh
# 1. 运行后端核心模块单元测试（标准 Gradle test，自动依赖 shadowJar，不污染生产 JAR）
(cd backend && ./gradlew compileKotlin buildFatJar test -Dorg.gradle.jvmargs=-Xmx2g -Dkotlin.daemon.jvm.options=-Xmx2g --console=plain)

# 2. 运行前端类型检查、生产构建与单元测试
(cd frontend && bun run typecheck && bun run build && bun run test)

# 3. 初始化隔离 E2E 环境（Docker Compose PostgreSQL + 下载独立 Lean 4.16.0 至 test/toolchain + 构建固定布局样本工程）
bash test/scripts/setup_env.sh

# 4. 运行 T1~T22 端到端全功能自动化测试（自动拉起/销毁测试中央与从属进程，输出 test/logs/test-report.json）
python3 test/scripts/run_all_tests.py

# 5. 清理测试容器与残留进程（追加 --purge-runtime 可清除 pgdata 与临时 workDir，保留 toolchain 缓存）
bash test/scripts/teardown_env.sh
```
