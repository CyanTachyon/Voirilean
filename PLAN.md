# Voirilean 详细架构与接口设计方案（PLAN）

> 本文档是 **Voirilean** 平台的最新完整架构与接口设计规范，始终与实际代码、数据库 Schema、前端面板和 `test/` 隔离测试保持完全一致。
>
> **定位说明**：Voirilean 是一套独立、全新的 Lean 4 多项目自主协作形式化验证平台，吸收 `deformation-quantization` 在 **固定 Lean 工具链校验、只读依赖共享、暖构建种子缓存、显式全项目公理审计、Linux cgroup 资源隔离** 上的工程实践，并演进出 **PostgreSQL 事务权威 + 数据库虚拟叠加工作区（中央零进程内锁、零磁盘工作区副本）、单文件 `central.yaml`/`worker.yaml` 配置、零配置固定 `src/`/`test/` 目录契约、仅含 Lean 编译文件的轻量化作业清单、中央协同多版本工具链自动供给、统一 `jobs` 作业管线与共享 `WorkerEngine`、`Targets/` 锁定签名与语义化 `Impl/` 解耦、独立 `notes/<CardCode>.tex` 数学笔记，以及 `GENESIS → TERMINAL → 单汇 DAG split → 连续命题错误回滚` 自治闭环**。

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

Voirilean 在运行时由四个核心逻辑组件协作完成（后端单一 FatJar `voirilean.jar` 通过 `--mode` / `-mode` 切换中央与从属两种启动模式）：

1. **中央服务器（Central Mode，Kotlin + Ktor）**
   - 唯一状态与源码权威：连接 PostgreSQL，以 PostgreSQL ACID 事务（`SqlDatabase.tx` + `projects` 行级 `FOR UPDATE` + `pg_advisory_xact_lock`）彻底取代进程内互斥锁与三方磁盘合并，统一管理用户能力权限（`canCreateCard`/`canSplitCard`/`canApproveTerminal`）、多项目定义、任务卡、会话、虚拟叠加文件（`session_files`）、统一作业队列（`jobs`）、拆卡谱系/反馈、从属节点配置与分项目主线版本链（`revisions.manifest_json`）。
   - 在 `dataDir/objects/` 下维护全局去重内容寻址对象库，在 `dataDir/jobs/` 下仅存放流式构建日志（**中央磁盘不落地 `mainline/`、`workspaces/`、`CURRENT.json`、`runtime.lock` 或 `revisions/*.json`**）；固定采用 `OVERVIEW.md` + `docs/` + `notes/<CardCode>.tex` + `src/{Specs,Targets,Impl,Main.lean}` + `test/{Test.lean,Test/AxiomAudit.lean}` 目录契约。
   - 暴露三类网络入口：
     - `/work/**`：供 Agent 调用的 HTTP 工作接口（`X-User-UUID` 鉴权，含无会话项目级探索、自主建卡、单汇 DAG `split`、`submit_terminal`、同步进程内 `SOURCE` 预检与结构化 `giveup`）。
     - `/api/**` 与 `/`：供面板前端使用的统一 `camelCase` REST / 类型化 SSE 接口（JWT 鉴权）以及静态 SPA 托管。
     - `/ws/worker`：供从属计算节点接入的双向 WebSocket 信道（`X-User-UUID` 鉴权，支持多版本 `readyEnvs` 增量差量同步与 `central.prepare_runtime` 自动供给指令）。
2. **从属服务器（Worker Mode，Kotlin + Ktor Client）**
   - 无数据库依赖，仅凭单文件 `worker.yaml` 中的中央服务器地址/端口与所属用户 UUID，通过 WebSocket 主动连接中央服务器，并与中央内置执行器共用同一套 **`WorkerEngine`** 槽位/取消/供给/执行引擎。
   - 通过 `ToolchainManager` 在本地隔离 `toolchainsDir` 与 `packagesDir` 中维护按 `leanToolchain` / `runtimeEnvHash` 隔离的多版本 Lean/Lake 工具链、只读 `.lake/packages`、内容寻址 Blob 缓存与引用计数防竞态的暖构建种子缓存（`BuildSeedCache`），不触碰宿主机 `~/.elan`。
   - 按槽位与项目环境命中（`runtimeEnvHash in readyEnvs`）并发执行中央派发的统一作业（`LEAN` / `CHECK` / `SPLIT_TYPECHECK` / `TERMINAL_TYPECHECK` / `ACCEPTANCE`；派发清单经 `SourceStore.filterLeanBuildFiles` 过滤，绝不向 Worker 传输 `docs/` PDF 或 `notes/`），通过 Linux `systemd-run --user` + cgroup v2 实施内存/进程/超时硬隔离，以 `(jobId, attempt)` 代际校验防陈旧回执，并持续上报主机 CPU/内存/磁盘指标与增量日志。
3. **数据库（PostgreSQL）**
   - 使用 Exposed + HikariCP 管理 **10 张表**：`users`、`projects`、`cards`、`card_splits`、`card_feedbacks`、`worker_nodes`、`sessions`、`session_files`、`jobs`、`revisions`（已将旧 `diagnostics` + `acceptances` 合并为 `jobs`，移除冗余 `worker_runtimes` 表，新增虚拟叠加表 `session_files`）。
4. **面板前端（React + Bun）与个人工作区工具包**
   - 适配并扩展 React 面板前端（移除原 Bun 服务端，统一接入 Kotlin 中央 `/api/**`），支持多项目切换、`OVERVIEW.md`「全项目计划」预览、SPA 无刷新跨页跳转、类型化 SSE 实时更新、登录/注册、个人工作区 ZIP 下载、`GENESIS`/`TERMINAL` 审批与回滚历史展示、多环境算力节点监控与工具链供给控制。
   - 用户从面板下载预配置好个人 `workUuid` 与服务器地址的工作区 ZIP 包，解压后本地无需维护 Git 副本，Agent 直接通过随包脚本调用中央 `/work/**` 接口完成探索、证明、拆卡与验收全流程。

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
        SourceStore["Content-Addressed SourceStore\n(仅 dataDir/objects/ + DB revisions.manifest_json)"]
        AutoEngine["Autonomy Engine\n(JobService · CardSplitService [含树形回滚])"]
        Dispatcher["JobDispatcher & CentralLocalExecutor\n(按 project.runtimeEnvHash 匹配 readyEnvs · 运行环境自动供给 · HTTP Blob 授权 · 共享 WorkerEngine)"]
    end

    PG[("PostgreSQL (10 Tables · ACID TX)\nusers · projects · cards · card_splits · card_feedbacks\nsessions · session_files · jobs · revisions · worker_nodes")]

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

在 `/Users/cyan/me/Projects/Voirilean` 下建立全新 Git 仓库，按企划要求设立 3 个顶层功能目录（其中 `test/` 写入 `.gitignore`，不由 Git 管理）：

```text
Voirilean/
├── .gitignore                 # 忽略 test/、build/、.gradle/、dist/、node_modules/、*.jar、work-dir 等
├── AGENT.md                   # 开发与测试核心规范（代码与 PLAN.md 强制同步、test/ 完全隔离原则）
├── AGENTS.md                  # AGENT.md 摘要入口
├── README.md                  # 项目总览与快速部署说明
├── PLAN.md                    # 本文档
├── 企划.md                     # 原始需求企划
├── backend/                   # Kotlin + Ktor Gradle 后端（中央 + 从属一体化构建）
├── frontend/                  # 复用并适配的 React + Bun 面板前端
└── test/                      # [Git 忽略] 完全隔离的本地测试目录（Compose PG、独立 Lean 工具链、样本工程与全部测试）
```

`.gitignore` 核心条目：

```gitignore
test/
backend/.gradle/
backend/build/
frontend/node_modules/
frontend/dist/
*.jar
.DS_Store
.idea/
```

---

## 2. 参考项目共性复用与代码规范

为保持与 `/Users/cyan/me/Projects/SSubitOBackend` 和 `/Users/cyan/me/Projects/SubQuiz` 完全一致的工程组织与编码手感，后端严格复用以下共性架构，并落实企划中的两项明确变更：

| 维度 | 参考项目共性规范（优先沿用较新的 `SubQuiz` 体系） | Voirilean 中的具体落地 |
| --- | --- | --- |
| **包名与坐标** | `cn.org.subit` / `moe.tachyon.quiz` | **统一改为 `dev.voirilyn.voirilean`**（企划要求） |
| **API 文档** | `ktor-swagger-ui` + `schema-kenerator` + `plugin/ApiDocs.kt` | **完全移除 Swagger/OpenAPI 相关依赖、插件、配置与路由 DSL**，使用原生 Ktor `Routing`（企划要求） |
| **技术栈版本** | Kotlin `2.3.10`、Ktor `3.4.0`、JDK `17`、Exposed `0.61.0`、HikariCP `5.1.0`、PostgreSQL `42.7.8`、Koin `3.5.6`、`kaml 0.80.0`、`bcrypt 0.10.2`、Logback `1.5.13`、JLine `3.30.3`、Jansi `2.4.1`、`BluestarAPI-kotlin 4.3.7` | 完全沿用；移除邮件/腾讯 COS/PDFBox/Selenium/POI/MCP 等无关依赖，新增 `ktor-client-websockets` 与 `ktor-server-compression-jvm` |
| **配置系统** | `Loader.mergeConfigs` 合并 `application.yaml` 与外部 `config.yaml`；`ConfigLoader` 托管 `configs/*.yml` | **单文件直读启动**：中央模式直接由 `ConfigLoader.initCentral` 解析 `central.yaml` 并以 Ktor `embeddedServer(Netty, serverConfig { ... })` 启动（彻底移除 `application.yaml`、`EngineMain`、`/tmp/voirilean-resConfig*.yaml` 临时文件与三重 YAML 序列化）；从属模式仅读写 `worker.yaml`（`ConfigLoader.initWorker`），保留控制台 `config reload` 热重载 |
| **数据库访问** | `SqlDao<T : Table>` 基类 + `newSuspendedTransaction(Dispatchers.IO, database)` + `SqlDatabase` 自动 Koin 注册与 `SchemaUtils.createMissingTablesAndColumns` + `WrapColumnType` + `Query.asSlice(begin, count)` | 升级为 `TRANSACTION_READ_COMMITTED` 与可组合多 DAO 事务 `SqlDatabase.tx { ... }`（自动复用活跃 `TransactionManager.currentOrNull()`）；所有主键/外键封装为 `@JvmInline value class`（`UserId`、`CardId`、`SessionId`、`JobId` 等） |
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

# 从属服务器模式
java -jar voirilean.jar worker -workDir=./worker -dataDir=./worker/data

# 仅执行建表/迁移检查后退出（中央模式）
java -jar voirilean.jar center -workDir=./central -migrate=true

# 首次引导创建管理员账号（密码从环境变量 VOIRILEAN_ADMIN_PASSWORD 读取）
VOIRILEAN_ADMIN_PASSWORD='StrongPassword!' \
  java -jar voirilean.jar center -workDir=./central -bootstrapAdmin=admin
```

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| 位置参数 `<center\|worker>` | **必填** | 运行模式：`center`（中央）或 `worker`（从属）；缺失或非法则报错退出 `exit 1` |
| `-workDir` / `--work-dir` | `.` | 工作目录，存放 `central.yaml`（或 `worker.yaml`）与 `logs/` |
| `-dataDir` / `--data-dir` | `<workDir>/data` | 数据目录（中央仅存内容寻址对象库与作业日志，从属存 Blob 缓存、工具链/依赖、暖构建种子与临时作业目录） |
| `-config` / `--config` | `<workDir>/central.yaml` 或 `<workDir>/worker.yaml` | 单文件完整配置文件（可通过此参数覆盖默认路径） |
| `-debug` / `--debug` | `false` | 开发调试模式（开启 pretty JSON、放宽 CORS `anyHost()` 等） |
| `-migrate` / `--migrate` | `false` | 仅中央模式：连接 PostgreSQL 初始化表结构后退出 |
| `-bootstrapAdmin` / `--bootstrap-admin` | 无 | 仅中央模式：引导创建或提升初始 `ADMIN` 账号后退出 |

### 3.2 中央模式单文件配置：`central.yaml`

首次运行自动在 `<workDir>/central.yaml` 生成完整配置模板（已彻底合并旧 `config.yaml` + `configs/*.yml`，删除未消费死字段 `serverUrl`/`minFreeDiskBytes`/`maxJobDiskBytes`/`requireExactRuntimeLock`/`useBubblewrap`/`autoGenerateImports`）：

| 顶层配置节 | 对应配置类 | 核心字段与默认值 |
| --- | --- | --- |
| `ktor` / `serverHost` / `jwt` / `database` | `CentralYamlConfig`（直接由 `Voirilean.kt`、`CORS.kt`、`JwtAuth.kt`、`SqlDatabase.kt` 读取，无 `/tmp` 临时配置） | `ktor.deployment.{host: "0.0.0.0", port: 8080, rootPath: ""}`、`serverHost`（CORS 域名白名单）、`jwt.secret`（留空自动生成临时高熵 32 字节密钥并告警；缓存线程安全 `JWTVerifier`）、`database.sql.{url, user, password, driver, lazyInit, poolSize}` |
| `system` | `SystemConfig` | `projectName: "Voirilean"`、`frontendDir: "../frontend/dist"`、`workspaceTemplateDir: null`、`minAgentProtocol: 1`、`publicBaseUrl: "http://127.0.0.1:8080"`、`defaultProjectPolicy: ProjectPolicyConfig(...)`（内嵌新项目默认治理策略） |
| `auth` | `AuthConfig` | `inviteCodeEnabled: true`、`inviteCode: "CHANGE_ME_INVITE"`、`inviteCodes: []`、`tokenValidityDays: 30`、`publicDashboardRead: true`、`allowSelfRegister: true` |
| `sessions` | `SessionConfig` | `inactivityTimeoutSeconds: 7200`、`sweepIntervalSeconds: 30`、`maxActiveSessionsGlobal: 32`、`maxActiveSessionsPerUser: 4`、`allowConcurrentJobsPerSession: false` |
| `jobs` | `JobConfig` | `diagnosticTimeoutSeconds: 3600`、`splitTypecheckTimeoutSeconds: 600`、`acceptanceTimeoutSeconds: 7200`、`maxRebaseAttempts: 3`、`maxDiagnosticRetries: 2`、`workerHeartbeatTimeoutSeconds: 45`、`blobChunkBytes: 262144`、`allowedAxioms: ["propext", "Classical.choice", "Quot.sound"]`、`forbiddenTokens: ["sorry", "admit", "axiom", "native_decide", "implemented_by", "unsafe"]` |
| `files` | `FileConfig` | `maxWriteBytes: 2097152`（2 MiB）、`maxDocUploadBytes: 33554432`（32 MiB）、`maxReadBytes: 1048576`、`maxReadLines: 2000`、`maxListEntries: 2000`、`protectedPaths`、`scratchPrefix: "scratch/"` |
| `localExecutor` | `LocalExecutorConfig` | `enabled: true`、`allowDiagnostic: true`、`allowAcceptance: true`、`preferRemoteForDiagnostic: true`、`label: "中央服务器 (Central)"` |
| `runtime` | `RuntimeConfig` | 中央内置执行器与从属节点共用的工具链/隔离配置（见 3.3） |
| `capacity` | `CapacityConfig` | 中央内置执行器与从属节点共用的槽位/内存/暖缓存配额配置（见 3.3） |
| `logger` | `LoggerConfig` | `matchers`、`whiteList`、`level`、`showLoggerName`、`color`、`effect`、`logFileSaveTime` |

### 3.3 从属模式单文件配置：`worker.yaml`

从属模式 **不读取** 数据库配置，首次运行自动生成单个 `<workDir>/worker.yaml`，包含 4 个配置节：

| 顶层配置节 | 对应配置类 | 核心字段与默认值 |
| --- | --- | --- |
| `worker` | `WorkerConfig` | `centralHost: "127.0.0.1"`、`centralPort: 8080`、`useTls: false`、`wsPath: "/ws/worker"`、`userUuid: "00000000-0000-0000-0000-000000000000"`、`nodeName: "worker-1"`、`reconnectInitialMs: 1000`、`reconnectMaxMs: 30000`、`heartbeatIntervalSeconds: 15` |
| `runtime` | `RuntimeConfig` | `toolchainsDir: "./runtime/toolchains"`、`packagesDir: "./runtime/packages"`、`autoProvision: true`、`toolchainDownloadMirrors: ["https://releases.lean-lang.org/lean4", "https://github.com/leanprover/lean4/releases/download"]`、`packageDownloadTimeoutSeconds: 1800`、`offlineLocalToolchains: {}`、`minFreeDiskBytesForProvision: 2 GiB`、`isolationMode: "SUBPROCESS"`（Linux 生产可设为 `SYSTEMD_CGROUP`） |
| `capacity` | `CapacityConfig` | `defaultSlots: 0`（`0` 按硬件自动推荐 $\max(1, \min(\lfloor\text{availMem}/3\text{GiB}\rfloor, \lfloor\text{cpus}/2\rfloor, 8))$）、`hardwareMaxSlots: 8`、`memoryFraction: 0.90`、`hostMemoryFloorBytes: 536870912`、`maxCpuCores: 0`、`maxJobSeconds: 7200`、`diagnosticCacheEntries: 3`、`diagnosticCacheMaxBytes: 4294967296`、`verifiedSeedEntries: 2`、`verifiedSeedMaxBytes: 4294967296`、`blobCacheMaxBytes: 2147483648` |
| `logger` | `LoggerConfig` | 同上 |

### 3.4 磁盘数据目录布局与固定多项目源码结构

中央服务器磁盘彻底轻量化，**仅保存不可变内容对象与作业流式日志**；主线清单驻留 PostgreSQL `revisions.manifest_json`，活跃会话工作区完全由 PostgreSQL `session_files` 虚拟叠加层提供，**不产生任何 `mainline/`、`workspaces/`、`CURRENT.json`、`runtime.lock` 或 `revisions/*.json` 目录/文件**：

```text
# 中央服务器 dataDir/（零磁盘工作区、零磁盘主线副本）
central/data/
├── .central.lock                           # 文件排他锁，防止同目录重复启动中央实例
├── objects/<ab>/<sha256>                   # [全局共享] 内容寻址不可变文件对象（多项目去重只读存储）
└── jobs/
    └── <jobId>.log                         # 统一作业流式构建/审计日志（StorageJanitor 定期清理过期日志）

# 逻辑多项目固定布局（存储于 revisions.manifest_json + objects/，Worker 仅物化 Lean 编译必需子集）
<virtual-project-tree>/
├── OVERVIEW.md                             # [受保护] 项目总纲 Markdown（直连“全项目计划”，修改不触发 Lean 重验）
├── docs/                                   # [受保护] 参考 PDF 与辅助文档（绝不随作业下发至 Worker）
├── notes/<CardCode>.tex                    # [卡所有区] 每张卡独立 LaTeX 数学笔记
├── lean-toolchain                          # [受保护 · Lean 编译集] 例如 leanprover/lean4:v4.16.0
├── lakefile.toml                           # [受保护 · Lean 编译集] 固定 5 库：Specs / Targets / Impl / Main + Test
├── lake-manifest.json                      # [受保护 · Lean 编译集] 依赖锁定清单
├── src/
│   ├── Main.lean                           # [自动生成 · Lean 编译集] 聚合导入 Specs / Targets / Impl 全部模块
│   ├── Specs/                              # [契约锁定 · Lean 编译集] 语义化命名共享定义
│   ├── Targets/<CardCode>.lean             # [DB 权威只读注入 · Lean 编译集] 直接从 cards.target_code 注入，免哈希校验
│   └── Impl/                               # [卡所有区 · Lean 编译集] 人类可读语义化路径实现代码
└── test/
    ├── Test.lean                           # [自动生成 · Lean 编译集]
    └── Test/AxiomAudit.lean                # [自动生成 · Lean 编译集] 对 Specs/Targets/Impl/Main 全声明执行 collectAxioms

# 从属服务器 workerDataDir/
worker/data/
├── .worker.lock                            # 文件排他锁
├── blobs/<ab>/<sha256>                     # 本地内容寻址源码缓存（增量同步用）
├── toolchains/<sanitizedToolchain>/        # [ToolchainManager] 按工具链版本隔离解压目录
├── packages/<runtimeEnvHash>/              # [ToolchainManager] 按项目环境哈希隔离的共享 .lake/packages + .ready.json
├── cache/
│   ├── diagnostic/<seedId>/                # 诊断暖构建缓存（meta.json + build/；activeRestores 引用计数防竞态）
│   └── verified/<seedId>/                  # 已通过正式验收的构建种子（meta.json + build/；activeRestores 引用计数）
└── executor-jobs/<jobId>/                  # 执行期间临时目录，作业结束 finally 自动删除
    ├── work/                               # 仅物化 Lean 编译集（.lake/packages 只读软链；.lake/build 独立拷贝）
    ├── tmp/                                # 隔离 TMPDIR
    └── output.log                          # 本机临时编译日志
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
    │   │   └── agent-workspace/                # 个人工作区 ZIP 静态模板目录
    │   │       ├── AGENTS.md                   # Agent 协作总协议（严禁本地运行 Lean/Lake/Git + 技能路由）
    │   │       ├── CLAUDE.md                   # 指向 AGENTS.md 与铁律的精简入口
    │   │       ├── GEMINI.md                   # 指向 AGENTS.md 与铁律的精简入口
    │   │       ├── README.md                   # 用户快速上手与目录说明
    │   │       ├── gitignore.template          # ZIP 中输出为 .gitignore（忽略 .voirilean/ 与 downloads/）
    │   │       ├── .voirilean/
    │   │       │   └── credentials.json        # 占位模板（每次下载动态替换为当前用户 UUID）
    │   │       ├── skills/
    │   │       │   ├── voirilean-workflow/SKILL.md       # 通用远程工作流、PDF 下载、超时 124 恢复
    │   │       │   ├── genesis-formalization/SKILL.md    # GENESIS 创世形式化与 submit-terminal 规范
    │   │       │   ├── card-splitting-dag/SKILL.md       # 单汇 DAG split、路径互斥与 stubFiles 指南
    │   │       │   └── lean-proof-and-notes/SKILL.md     # 远程证明迭代、notes/<Code>.tex 与验收/纠错
    │   │       ├── templates/
    │   │       │   ├── submit-terminal.example.json      # submit-terminal 标准 JSON 模板
    │   │       │   ├── genesis-split-spec.example.json   # GENESIS -> SPEC 拆卡 JSON 模板
    │   │       │   ├── split.example.json                # split 标准 JSON 模板
    │   │       │   └── create-card.example.json          # create-card 标准 JSON 模板
    │   │       └── scripts/
    │   │           ├── voirilean.py            # 零依赖 Python 3 CLI，封装全部 /work/** 与下载自检接口
    │   │           ├── vl.sh                   # Linux / macOS 快捷脚本（0755）
    │   │           └── vl.ps1                  # Windows PowerShell 快捷脚本
    │   └── kotlin/dev/voirilyn/voirilean/
    │       ├── Voirilean.kt                    # main() 命令行解析、双模式分发、embeddedServer(Netty) + Application.init()
    │       ├── Loader.kt                       # Jar 资源读取工具
    │       ├── JwtAuth.kt                      # JWT HS512 签发/缓存 JWTVerifier + BCrypt 2B 密码哈希
    │       │
    │       ├── config/
    │       │   ├── Config.kt                   # CentralYamlConfig / WorkerYamlConfig 单文件配置加载与热重载
    │       │   ├── LoggerConfig.kt             # logger 节
    │       │   ├── SystemConfig.kt             # system 节（中央）
    │       │   ├── AuthConfig.kt               # auth 节（中央：邀请码、JWT 有效期、公开读开关）
    │       │   ├── SessionConfig.kt            # sessions 节（中央：超时、并发上限）
    │       │   ├── JobConfig.kt                # jobs 节（中央：队列、公理白名单、禁用词）
    │       │   ├── FileConfig.kt               # files 节（中央：文件大小/路径保护）
    │       │   ├── WorkerConfig.kt             # worker 节（从属：中央地址、userUuid、nodeName）
    │       │   ├── RuntimeConfig.kt            # runtime 节（中央内置执行器 & 从属共用：Lean/Lake、隔离模式）
    │       │   ├── LocalExecutorConfig.kt      # localExecutor 节（中央内置执行器开关与默认策略）
    │       │   └── CapacityConfig.kt           # capacity 节（中央内置执行器 & 从属共用：槽位、内存/缓存限额）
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
    │       │       └── CardCommand.kt          # 控制台导入/查看任务卡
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
    │       │   ├── ContentNegotiation.kt       # contentNegotiationJson / dataJson / showJson
    │       │   ├── Koin.kt                     # 中央与从属各自对应的 Koin 依赖注入模块
    │       │   ├── RateLimit.kt                # 登录/注册/提交检查/写文件限流规则
    │       │   ├── SSE.kt                      # Server-Sent Events 支持
    │       │   ├── StatusPages.kt              # CallFinish、异常兜底与标准错误状态码映射
    │       │   └── WebSockets.kt               # Ktor Server WebSockets（心跳、8 MiB 帧上限）
    │       │
    │       ├── dataClass/
    │       │   ├── Ids.kt                      # UserId、ProjectId、CardId、SplitId、SessionId、JobId、WorkerNodeId、RevisionId
    │       │   ├── Project.kt                  # ProjectId/ProjectRecord/ProjectStatus/ProjectPolicyConfig/ProjectSummary DTO（含 runtimeEnvHash、headLeanRevisionSeq、stateVersion）
    │       │   ├── Permission.kt               # enum Permission { USER, ADMIN }
    │       │   ├── Slice.kt                    # 统一分页容器 Slice<T>
    │       │   ├── User.kt                     # UserRecord、AuthUser、UserProfile、注册/登录/改密 DTO
    │       │   ├── Card.kt                     # CardStatus（已移除 PARTIAL）、CardKind、Split/Approve/ApprovalContext/Rollback/Feedback DTO
    │       │   ├── Session.kt                  # SessionState（已移除 CONFLICT）、GiveUpReason、SessionRecord、SessionStatusView（含统一 jobs）
    │       │   ├── Job.kt                      # 统一 JobKind（LEAN/CHECK/ACCEPTANCE/SPLIT_TYPECHECK/TERMINAL_TYPECHECK）、JobState、JobPhase、JobRecord、CheckRequest/Response、FinishRequest/Response、JobView、JobLogSlice
    │       │   ├── WorkerNode.kt               # WorkerNodeRecord（readyEnvs/preparingEnvs/failedEnvs/envVersions）、WorkerRuntimeEntryView、WorkerNodeView
    │       │   ├── Revision.kt                 # RevisionRecord（含 leanChanged、jobId、files）、FileEntry
    │       │   ├── WorkApi.kt                  # list_files/read_file/write_file/delete_file/replace_file 请求与响应 DTO
    │       │   ├── Panel.kt                    # 统一 camelCase Snapshot、ProjectCardItem、OpsJobRow、OperationsSnapshot、MonitorSnapshot、QueueMetricsResponse、LeaderboardResponse
    │       │   └── WorkerProtocol.kt           # 中央↔从属 WebSocket sealed interface WorkerFrame 与 RuntimeEnvSnapshot（含 attempt/targetPaths/runtimeEnvHash/readyEnvs）
    │       │
    │       ├── database/
    │       │   ├── SqlDatabase.kt              # SqlDao 基类、HikariCP、SqlDatabase.tx 事务复用、Exposed 10 表与声明式部分索引自动建表
    │       │   ├── Users.kt                    # users 表 DAO
    │       │   ├── Projects.kt                 # projects 表 DAO（含 lockForUpdate、lockGlobalClaim、bumpStateVersion、updateHeadRevision）
    │       │   ├── Cards.kt                    # cards 表 DAO（复合 <slug>:<code> 主键）
    │       │   ├── CardSplits.kt               # card_splits 表 DAO（单汇 DAG 拆卡谱系）
    │       │   ├── CardFeedbacks.kt            # card_feedbacks 表 DAO（持久放弃/命题错误/回滚反馈）
    │       │   ├── Sessions.kt                 # sessions 表 DAO
    │       │   ├── SessionFiles.kt             # session_files 表 DAO（数据库虚拟叠加工作区，FK CASCADE）
    │       │   ├── Jobs.kt                     # 统一 jobs 表 DAO（manifest_json/payload_json/target_paths/SQL PERCENTILE_CONT/Slowest/Throughput）
    │       │   ├── WorkerNodes.kt              # worker_nodes 表 DAO（ready_envs/preparing_envs/failed_envs/env_versions JSONB）
    │       │   ├── Revisions.kt                # revisions 表 DAO（manifest_json JSONB + lean_changed）
    │       │   └── utils/
    │       │       └── Utils.kt                # Query.asSlice、single/singleOrNull、WithQuery
    │       │
    │       ├── source/
    │       │   ├── ContentAddressedStore.kt    # 共享内容寻址对象存储（<root>/<2hex>/<sha256>），供中央 SourceStore 与从属 BlobCache 复用
    │       │   ├── SourceChecks.kt             # 词法级注释剥离、禁用词扫描、模块可达性及 Target 只读保护校验
    │       │   ├── SourceStore.kt              # 全局去重 objects/、isLeanBuildPath/filterLeanBuildFiles、TOML 解析与 PG 事务主线发布（并发文档编辑保序免重验）
    │       │   ├── WorkspaceManager.kt         # 纯数据库虚拟叠加工作区（单文件按路径直查 session_files/base manifest，零磁盘副本）
    │       │   ├── ProjectDocsService.kt       # 主线文件浏览、文本/二进制读取（含虚拟 Targets 回退与文档大小/二进制防护）及 docs/ CRUD
    │       │   └── LeanImportsGenerator.kt     # 固定目录扫描生成 src/Main.lean、test/Test.lean 与 test/Test/AxiomAudit.lean
    │       │
    │       ├── jobs/
    │       │   ├── ProjectService.kt           # 项目原子创建（单事务建项目+Revision#1+GENESIS）、配置与 OVERVIEW 更新、严格项目解析与单项目摘要
    │       │   ├── CardService.kt              # 卡片列表/详情、统一可领取判定（含归档项目拦截）、建卡/改卡全图环检测、重开/归档与 TERMINAL 审批
    │       │   ├── CardGraphValidator.kt       # 单汇点诱导子图 DAG 校验、环检测、并发 Impl/Specs 路径互斥与 Target 词法检验
    │       │   ├── CardSplitService.kt         # 单汇 DAG split、GENESIS submit_terminal、jobs.payload_json 暂存、SPLIT/TERMINAL_TYPECHECK 落库与连续 INVALID_STATEMENT 树形回滚
    │       │   ├── SessionLifecycleService.kt  # 会话创建/续期/状态聚合/刷新/普通与强制放弃（阈值回滚委托 CardSplitService）与超时回收
    │       │   └── JobService.kt               # 统一作业提交、同步进程内 SOURCE 预检、(jobId, attempt) 代际核验、Lean-only 重验、统一取消与原子发布
    │       │
    │       ├── dispatch/
    │       │   ├── WorkerRegistry.kt           # 维护在线从属节点 WS 会话与内置中央直连通道、活跃槽位、readyEnvs、心跳差量检测与可见性判定
    │       │   ├── CentralLocalExecutor.kt     # 中央进程内置 Lean 执行器：通过异步 Channel 队列 WorkerTransport 复用共享 WorkerEngine（无重入）
    │       │   ├── JobDispatcher.kt            # 中央统一调度循环（priority DESC, createdAt ASC）、多版本运行环境按需供给（central.prepare_runtime）与在途作业 HTTP Blob 授权白名单
    │       │   └── TelemetryStore.kt           # 环形缓冲存储各节点 3 天内 CPU/内存/磁盘历史曲线（实名 WorkerNodeId，与 Operations 解耦）
    │       │
    │       ├── worker/
    │       │   ├── WorkerEngine.kt             # 中央内置执行器与远程 Worker 共享的传输无关槽位、HTTP Blob 拉取、取消、供给、执行核心引擎
    │       │   ├── ProcessRunner.kt            # 共享子进程流式执行、超时与进程树强杀工具（LeanExecutor/ToolchainManager/CgroupGuard 复用）
    │       │   ├── ToolchainManager.kt         # 隔离多版本 toolchains/ + packages/<runtimeEnvHash>/ 下载/镜像解压/离线绑定
    │       │   ├── WorkerWsClient.kt           # 轻量化 Ktor Client WebSocket 控制面 + 授权 HTTP Blob 拉取（委托 WorkerEngine）与断线指数退避重连
    │       │   ├── BlobCache.kt                # 基于 ContentAddressedStore 的从属本地内容寻址缓存与 SHA-256 校验落盘（putVerified）
    │       │   ├── BuildSeedCache.kt           # 基于 manifest 哈希直算 compatibilityKey 与 SeedPool 引用计数防删除竞态的暖种子缓存
    │       │   ├── LeanExecutor.kt             # 注入选中版本 bin PATH 与只读 packages 软链、执行 Lean/Lake 编译、解析公理审计输出
    │       │   ├── CgroupGuard.kt              # Linux systemd-run --user + cgroup v2 / bubblewrap 隔离与 OOM 检测
    │       │   └── SystemSampler.kt            # 采集本机 CPU/内存/磁盘指标供心跳上报与硬件槽位推算
    │       │
    │       ├── workspace/
    │       │   └── WorkspaceZipBuilder.kt      # 打包 agent-workspace 模板并动态替换 .voirilean/credentials.json
    │       │
    │       ├── dashboard/
    │       │   ├── LeanSourceIndexer.kt        # 索引主线 .lean 模块与声明签名（按 path:sha256 LRU 缓存）
    │       │   ├── PanelSnapshotService.kt     # stateVersion ETag 前置短路、单飞 LRU 快照缓存、轻量项目卡片接口与类型化 SSE 广播
    │       │   ├── OperationsQueryService.kt   # 组装 OperationsSnapshot 与 MonitorWorkloadBundle
    │       │   ├── QueueMetricsService.kt      # 组装窗口排队/耗时分位数、最慢作业与节点吞吐量统计
    │       │   └── LeaderboardService.kt       # 实时 SQL 贡献者排行榜与个人已完成任务分页查询
    │       │
    │       ├── storage/
    │       │   ├── JobLogStore.kt              # 作业日志落盘、UTF-8 多字节边界对齐尾读/分片读取与 7 天过期日志回收
    │       │   └── StorageJanitor.kt           # 定期清理未被引用的 objects/ Blob（受 revisions + session_files + active jobs 保护）与调用 JobLogStore 回收日志
    │       │
    │       ├── route/
    │       │   ├── Router.kt                   # 总路由装配（/work、/ws/worker、/api、/ 静态前端）
    │       │   ├── Auth.kt                     # /api/auth/**（配置查询、注册、登录）
    │       │   ├── User.kt                     # /api/user/**（个人资料、改密、重置 UUID、下载 workspace.zip）
    │       │   ├── Work.kt                     # /work/**（薄路由层：委托 Project/ProjectDocs/Card/Session/Job/Workspace 服务）
    │       │   ├── Panel.kt                    # /api/projects、/api/projects/{id}/cards、/api/cards/{id}/{approval-context,approve}、/api/snapshot、task/module/document、operations、queue-metrics、leaderboard、typed SSE /api/events
    │       │   ├── Worker.kt                   # /api/workers/**（节点列表、runtimes JSONB 视图、槽位、角色、预热）
    │       │   ├── WorkerWs.kt                 # /ws/worker（控制面 WebSocket）与 GET /api/worker/jobs/{jobId}/blobs/{sha256}（授权 HTTP Blob Pull）
    │       │   ├── Admin.kt                    # /api/admin/**（路由级 RequireAdmin 插件 + 薄路由层：委托 Project/ProjectDocs/Card/Session/CardSplit 服务与事务化用户管理）
    │       │   ├── Monitor.kt                  # /api/monitor（节点硬件遥测与单节点作业视图）
    │       │   ├── Static.kt                   # 托管 frontend/dist 静态文件与 SPA index.html 回退
    │       │   └── utils/
    │       │       ├── CallFinish.kt           # CallFinish 异常与 finishCall* 快捷函数
    │       │       └── Utils.kt                # getPage()、loginUser、agentUser、requireAdmin、getRealIp
    │       │
    │       └── utils/
    │           ├── HttpStatus.kt               # HttpStatus 常量、Response<T>、respond 扩展函数
    │           ├── Power.kt                    # Java 17 校验、优雅停机钩子、实例锁释放
    │           ├── FileUtils.kt                # SHA-256、原子写文件、安全相对路径规范化、NOFOLLOW_LINKS 安全递归删除
    │           ├── KtorClient.kt               # CIO HttpClient（启用 WebSockets 与 ContentNegotiation）
    │           └── Utils.kt                    # UUID/Enum 解析、getKoin()、LinePrintStream、suspendLazy
```

> **测试资产位置说明**：所有单元测试与端到端集成测试脚本、Docker Compose 配置及测试夹具均位于仓库根目录的 `Voirilean/test/` 下（见 [第 9 节](#9-本地隔离测试体系与端到端验证方案)），不在 `backend/src/test/` 内放置会依赖外部服务或污染仓库构建的测试文件。

### 4.2 关键包职责补充说明

- **`dev.voirilyn.voirilean` 根包**：`Voirilean.kt` 解析命令行并分流：`center` 通过 `ConfigLoader.initCentral` 直接加载单文件 `central.yaml`，以 `embeddedServer(Netty, serverConfig { ... })` 启动 `Application.init()`（无 `application.yaml` 与 `/tmp` 临时配置）；`worker` 通过 `ConfigLoader.initWorker` 加载 `worker.yaml` 直接在 `Voirilean.kt` 内运行从属主循环（启动 `workerKoinModule` 与 `WorkerWsClient.connectLoop`，不加载 `SqlDatabase`、不监听 HTTP 端口）。停机与 `-migrate`/`-bootstrapAdmin` 退出时自动调用 `SqlDatabase.close()` 回收 HikariCP 连接池。
- **`config/`**：通过 `ConfigLoader` 读写单一 `central.yaml` 或 `worker.yaml`，修改后可在控制台执行 `config reload` 热生效，无需重启。
- **`source/` 与 `jobs/`（零进程内并发锁，全 PostgreSQL 事务串行化）**：
  - 所有跨表状态转换与主线发布均在 `SqlDatabase.tx { ... }` 内使用 `projects.lockForUpdate(projectId)`（以及创建会话时的 `projects.lockGlobalClaim()` 咨询锁 `pg_advisory_xact_lock`）保证 ACID 串行一致性；耗时的 Lean 编译与公理审计完全在事务外由 `WorkerEngine` 异步执行。
  - **两哈希极简原则**：系统内部仅保留两个功能性 SHA-256 哈希——(1) **单文件 Blob 内容寻址 `sha256`**（用于全局 `objects/` 去重、Worker 增量同步与 `BuildSeedCache` 兼容性键）；(2) **`runtimeEnvHash`**（由 `lean-toolchain` + `[[require]]` + manifest `"packages"` 规范计算，用于 Worker 多环境隔离与匹配）。已彻底清除所有 `treeHash`/`sourceTreeHash`/`candidateTreeHash`/`source_key`/`card.targetSha256`/`Snapshot.fingerprint` 冗余哈希。

---

## 5. PostgreSQL 数据库设计

### 5.1 表总览

PostgreSQL 共创建 **10 张表**（由 `SqlDatabase` 启动时通过 Exposed 0.61 `SchemaUtils.create` 自动建表，全部部分索引与组合索引均直接在各 `Table.init {}` 中以 Exposed DSL `index`/`uniqueIndex` + `filterCondition` 声明，已移除手写 `Transaction.init()` DDL 与 `SqlDao.init()`）：

- **核心业务表**：`users`、`projects`、`cards`、`card_splits`、`card_feedbacks`、`sessions`、`session_files`、`jobs`
- **运行与版本支撑表**：`worker_nodes`、`revisions`

### 5.2 各表详细结构

#### 1) `users` — 用户表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `SERIAL` | `PRIMARY KEY` | 自增整数，对应 `UserId` |
| `username` | `VARCHAR(64)` | `NOT NULL UNIQUE` | 登录用户名（正则 `[A-Za-z0-9_.-]{3,64}`） |
| `display_name` | `VARCHAR(128)` | `NOT NULL` | 面板/榜单显示名（默认同 `username`） |
| `email` | `VARCHAR(255)` | `NULL UNIQUE` | 可选邮箱 |
| `password_hash` | `TEXT` | `NOT NULL` | BCrypt 2B（cost=12）密码哈希 |
| `permission` | `VARCHAR(16)` | `NOT NULL DEFAULT 'USER'` | `USER` 或 `ADMIN` |
| `can_create_card` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否允许其 Agent 直接调用 `/work/cards` 新建规划卡 |
| `can_split_card` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否允许其 Agent 对已有卡片执行 `split` / `submit_terminal` |
| `can_approve_terminal` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否允许其审批 `PENDING_APPROVAL` 终极卡（`ADMIN` 默认允许） |
| `work_uuid` | `UUID` | `NOT NULL UNIQUE` | 用户专属工作凭据 UUID（Agent 请求头与 Worker 配置使用） |
| `disabled` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否被管理员禁用 |
| `last_password_change` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 修改密码时更新，早于此时间签发的 JWT 自动失效 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

索引：`idx_users_work_uuid (work_uuid)`、`idx_users_username (username)`。

#### 2) `projects` — 形式化项目表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | `PRIMARY KEY` | 项目唯一标识符（正则 `[a-z0-9][a-z0-9_-]{1,47}`；DTO 中 `slug` 计算等于 `id`，`overviewPath` 固定 `"OVERVIEW.md"`） |
| `title` | `VARCHAR(256)` | `NOT NULL` | 项目标题 |
| `goal` | `TEXT` | `NOT NULL` | 项目总目标描述 |
| `status` | `VARCHAR(24)` | `NOT NULL DEFAULT 'ACTIVE'` | `ACTIVE` / `COMPLETED` / `ARCHIVED` |
| `lean_toolchain` | `VARCHAR(128)` | `NOT NULL` | 项目固定 `lean-toolchain` 内容（如 `leanprover/lean4:v4.16.0`） |
| `runtime_env_hash` | `CHAR(64)` | `NOT NULL` | 该项目依赖与工具链环境规范 SHA-256 |
| `config` | `JSONB` | `NOT NULL` | `ProjectPolicyConfig`（`requireTerminalApproval`、`requireCardNotes`、`invalidStatementThreshold`、`deduplicateInvalidBySameUser`、`autoRollbackGenesis`、`maxSplitDepth`、`maxChildrenPerSplit`、`allowSorryPaths`） |
| `genesis_card_id` | `VARCHAR(128)` | `NULL` | 关联的创世 `GENESIS` 卡片 ID（`<slug>:GENESIS`） |
| `terminal_card_id` | `VARCHAR(128)` | `NULL` | 已提交的终极 `TERMINAL` 卡片 ID |
| `head_revision_id` | `UUID` | `NULL` | 当前主线 HEAD 版本 UUID（取代磁盘 `CURRENT.json`） |
| `head_revision_seq` | `BIGINT` | `NOT NULL DEFAULT 0` | 当前主线修订序号 |
| `head_lean_revision_seq` | `BIGINT` | `NOT NULL DEFAULT 0` | 最近一次修改 Lean 编译集文件的修订序号（文档编辑不递增，避免无谓触发验收重验） |
| `state_version` | `BIGINT` | `NOT NULL DEFAULT 1` | 项目可见状态单调版本号（供 `/api/snapshot` ETag 前置 304 短路） |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

#### 3) `cards` — 任务表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | `PRIMARY KEY` | 复合主键 `<projectId>:<code>`（对应 `CardId`） |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID（由 `ux_cards_project_code` 最左前缀索引覆盖） |
| `code` | `VARCHAR(64)` | `NOT NULL` | 项目内卡片代号（`GENESIS`、`TERMINAL`、`C01` 等），唯一索引 `(project_id, code)` |
| `title` | `VARCHAR(256)` | `NOT NULL` | 任务标题 |
| `kind` | `VARCHAR(24)` | `NOT NULL DEFAULT 'PROOF'` | `GENESIS` / `TERMINAL` / `SPEC` / `PROOF` / `MATH` / `DESIGN` / `MAINTENANCE` |
| `group_code` | `VARCHAR(32)` | `NOT NULL DEFAULT 'G'` | 数学方向分组前缀（用于前端方向筛选与配色） |
| `status` | `VARCHAR(24)` | `NOT NULL DEFAULT 'READY'` | `PLANNED` / `PENDING_APPROVAL` / `READY` / `BLOCKED` / `ACTIVE` / `COMPLETED` / `DESIGN` / `NEEDS_HUMAN_REVIEW` / `ROLLED_BACK` / `ARCHIVED` |
| `priority` | `INTEGER` | `NOT NULL DEFAULT 0` | 优先级（越大越优先） |
| `scope` | `TEXT` | `NOT NULL DEFAULT ''` | 目标与数学范围/假设摘要 |
| `description` | `TEXT` | `NOT NULL DEFAULT ''` | 完整任务卡 Markdown 正文 |
| `depends_on` | `JSONB` | `NOT NULL DEFAULT '[]'` | 前置依赖卡片代号列表 `List<String>` |
| `owned_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 允许修改的源码/笔记相对路径列表（`src/Impl/...`、`notes/<Code>.tex`） |
| `deliverables` | `JSONB` | `NOT NULL DEFAULT '[]'` | 验收必须存在的实质交付路径列表 `List<String>` |
| `target_path` | `VARCHAR(256)` | `NULL` | 锁定目标契约文件路径（`src/Targets/<Code>.lean`，`GENESIS` 为 `NULL`） |
| `target_code` | `TEXT` | `NULL` | 锁定目标 Lean 源码文本（验收与虚拟工作区直接从 DB 权威注入）；DTO `notesPaths` 动态派生自 `kind`/`code` |
| `split_depth` | `INTEGER` | `NOT NULL DEFAULT 0` | 拆卡层级深度（由 `card.splitDepth <= project.maxSplitDepth` 约束） |
| `created_by_split_id` | `UUID` | `NULL` | 若由拆卡产生，记录对应的 `card_splits.id` |
| `invalid_statement_streak` | `INTEGER` | `NOT NULL DEFAULT 0` | 连续报告 `INVALID_STATEMENT`（「命题错误」）次数（验收通过或成功 `split` 时清零） |
| `review_summary` | `TEXT` | `NULL` | 最近一次通过验收的范围审查摘要 |
| `result_revision_id` | `UUID` | `NULL` | 集成发布的主线版本 UUID |
| `created_by` | `INTEGER` | `NULL REFERENCES users(id)` | 创建者 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

索引：`ux_cards_project_code (project_id, code)`、`idx_cards_status (status)`。

> **状态计算约定**：`GENESIS` 提交 `TERMINAL` 后先进入 `PENDING_APPROVAL`（若 `requireTerminalApproval=true`）；前置依赖有未完成卡时呈现 `BLOCKED`；前置依赖全部完成且无活跃会话占用时为 `READY`；存在活跃会话（`ACTIVE`/`REVIEW`/`VALIDATION_FAILED`）时为 `ACTIVE`；`TERMINAL` 卡片进入 `COMPLETED` 时自动标记所属 `projects.status = COMPLETED`；被回滚的分支卡置为 `ROLLED_BACK`。

#### 4) `card_splits` — 拆卡谱系记录表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 拆卡记录 UUID，对应 `SplitId` |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `parent_card_id` | `VARCHAR(128)` | `NOT NULL REFERENCES cards(id)` | 被拆分的父卡（也是该次拆卡子图的唯一汇点） |
| `child_card_ids` | `JSONB` | `NOT NULL DEFAULT '[]'` | 本次生成的新前置子卡 ID 列表 |
| `parent_prev_depends_on` | `JSONB` | `NOT NULL DEFAULT '[]'` | 拆卡前父卡原有 `depends_on` 快照（供精确回滚） |
| `status` | `VARCHAR(24)` | `NOT NULL DEFAULT 'PENDING_TYPECHECK'` | `PENDING_TYPECHECK` / `APPLIED` / `FAILED` / `ROLLED_BACK` |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |

#### 5) `card_feedbacks` — 卡片放弃原因、命题错误与回滚历史表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 反馈记录原生 UUID |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `card_id` | `VARCHAR(128)` | `NOT NULL REFERENCES cards(id)` | 关联任务卡 |
| `by_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 提交用户 |
| `split_id` | `UUID` | `NULL` | 若因某次拆卡回滚产生，关联 `card_splits.id` |
| `kind` | `VARCHAR(32)` | `NOT NULL` | `GIVE_UP` / `INVALID_STATEMENT` / `ROLLBACK_NOTICE` / `HUMAN_NOTE` |
| `reason` | `VARCHAR(64)` | `NULL` | 枚举分类或简短原因（`INVALID_STATEMENT` / `TOO_HARD` / `NEED_SPLIT` 等） |
| `message` | `TEXT` | `NOT NULL` | 详细说明与强制提交的命题错误证据 |
| `resolved_by_rollback` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否已被拆卡回滚消化处理 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 记录时间 |

#### 6) `sessions` — 会话表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 会话 UUID，对应 `SessionId` |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `card_id` | `VARCHAR(128)` | `NOT NULL REFERENCES cards(id)` | 关联任务卡 |
| `user_id` | `INTEGER` | `NOT NULL REFERENCES users(id)` | 持有用户（通过 `X-User-UUID` 绑定） |
| `state` | `VARCHAR(24)` | `NOT NULL DEFAULT 'ACTIVE'` | `ACTIVE` / `REVIEW` / `VALIDATION_FAILED` / `COMPLETED` / `GIVEN_UP` / `TIMED_OUT` / `ROLLED_BACK` |
| `base_revision_id` | `UUID` | `NOT NULL` | 创建或最近一次 `refresh` 时的主线基线版本 UUID |
| `published_revision_id` | `UUID` | `NULL` | 正式验收或拆卡/终极提交发布后的版本 UUID |
| `last_activity_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 最后活动时间（任意 `/work/session/{id}/**` 调用自动刷新） |
| `expires_at` | `TIMESTAMPTZ` | `NOT NULL` | 超时截止时间（`last_activity_at + inactivityTimeoutSeconds`） |
| `failure_reason` | `TEXT` | `NULL` | 最近一次失败/超时/放弃原因（结构化放弃与命题错误证据统一存于 `card_feedbacks`） |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |
| `finished_at` | `TIMESTAMPTZ` | `NULL` | 进入终态时间 |

约束与索引：
- **部分唯一索引**：`ux_sessions_active_card ON sessions (card_id) WHERE state IN ('ACTIVE', 'REVIEW', 'VALIDATION_FAILED')` —— 数据库层兜底保证同一张任务卡同一时刻最多只有一个活跃会话。
- **部分过期扫描索引**：`ix_sessions_expiring ON sessions (expires_at) WHERE state IN ('ACTIVE', 'VALIDATION_FAILED')`。
- 其余常规索引：`project_id`、`card_id`、`user_id`、`state`。

#### 7) `session_files` — 会话虚拟叠加文件表（零磁盘工作区）

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `UUID` | `PK 1/2 REFERENCES sessions(id) ON DELETE CASCADE` | 所属会话 ID |
| `path` | `VARCHAR(512)` | `PK 2/2` | 相对工作区路径（仅存储 `ownedPaths` 或 `scratch/` 中被修改/删除的差异项） |
| `blob_sha256` | `CHAR(64)` | `NULL` | 写入或替换后的内容寻址对象哈希（`deleted=TRUE` 时为 `NULL`） |
| `size` | `BIGINT` | `NOT NULL DEFAULT 0` | 文件字节大小 |
| `deleted` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 软删除墓碑（覆盖主线中原本存在的同名文件） |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 最近写入时间 |

#### 8) `jobs` — 统一作业队列与执行表（合并原 `diagnostics` 与 `acceptances`）

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 作业 UUID，对应 `JobId` |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `session_id` | `UUID` | `NOT NULL REFERENCES sessions(id)` | 所属会话 |
| `card_id` | `VARCHAR(128)` | `NOT NULL REFERENCES cards(id)` | 所属任务卡 |
| `user_id` | `INTEGER` | `NOT NULL REFERENCES users(id)` | 提交用户 |
| `split_id` | `UUID` | `NULL` | 若为 `SPLIT_TYPECHECK`，关联 `card_splits.id` |
| `kind` | `VARCHAR(24)` | `NOT NULL` | `LEAN` / `CHECK` / `ACCEPTANCE` / `SPLIT_TYPECHECK` / `TERMINAL_TYPECHECK`（同步 `SOURCE` 预检不入表） |
| `priority` | `INTEGER` | `NOT NULL DEFAULT 10` | 调度优先级：`ACCEPTANCE=100`、`SPLIT_TYPECHECK/TERMINAL_TYPECHECK=50`、`CHECK/LEAN=10` |
| `state` | `VARCHAR(24)` | `NOT NULL DEFAULT 'QUEUED'` | `QUEUED` / `DISPATCHING` / `RUNNING` / `PASSED` / `FAILED` / `RESOURCE_FAILED` / `CANCELLED` |
| `phase` | `VARCHAR(24)` | `NOT NULL DEFAULT 'QUEUED'` | `QUEUED` / `SYNCING` / `SEEDING` / `SOURCE_CHECK` / `COMPILING` / `FULL_BUILD` / `AXIOM_AUDIT` / `FINISHED` |
| `worker_node_id` | `UUID` | `NULL REFERENCES worker_nodes(id)` | 分配到的执行节点（验收须满足 `allow_acceptance = TRUE`） |
| `slot_index` | `INTEGER` | `NULL` | 占用的槽位编号（从 0 起） |
| `target_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 需要编译检查的目标文件路径列表 `List<String>` |
| `target_mainline_revision_id` | `UUID` | `NULL` | 验收叠加目标主线版本 |
| `published_revision_id` | `UUID` | `NULL` | 发布成功后生成的新主线版本 UUID |
| `manifest_json` | `JSONB` | `NOT NULL DEFAULT '{}'` | 仅含 Lean 编译集的作业清单 `Map<String, FileEntry>`（进入终态时在 `markFinished` 自动清空，防止 JSONB 膨胀） |
| `payload_json` | `TEXT` | `NULL` | `SPLIT_TYPECHECK` / `TERMINAL_TYPECHECK` 暂存请求体（终态自动清空） |
| `changed_files` | `JSONB` | `NOT NULL DEFAULT '[]'` | 本次验收变更路径列表 |
| `review_text` | `TEXT` | `NULL` | 正式验收提交的数学/范围审查文本 |
| `audit_passed` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 独立公理审计是否通过 |
| `audited_declarations` | `INTEGER` | `NOT NULL DEFAULT 0` | 公理审计核验声明数量 |
| `build_seed_used` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否命中暖构建种子 |
| `attempt` | `INTEGER` | `NOT NULL DEFAULT 1` | 代际尝试计数（`(jobId, attempt)` 防过期/乱序 Worker 回执） |
| `rebase_attempt` | `INTEGER` | `NOT NULL DEFAULT 0` | 验收期间因主线 Lean 代码推进触发的自动重验次数 |
| `exit_code` | `INTEGER` | `NULL` | 进程退出码 |
| `failure_reason` | `TEXT` | `NULL` | 失败或资源错误说明 |
| `log_excerpt` | `TEXT` | `NOT NULL DEFAULT ''` | 最近 4 KiB 日志尾部摘要（日志路径固定为 `jobs/<jobId>.log`） |
| `duration_ms` / `prepare_ms` / `build_ms` / `audit_ms` | `BIGINT` | `NULL` | 实测总耗时与三阶段耗时（供 `/api/queue-metrics` SQL 聚合） |
| `created_at` / `started_at` / `finished_at` | `TIMESTAMPTZ` | `created_at NOT NULL` | 入队、开始、结束时间 |

部分热路径索引（均通过 Exposed 0.61 `JobTable.init {}` `filterCondition` 声明）与轻量投影：`ix_jobs_queued_order ON jobs (priority, created_at) WHERE state = 'QUEUED'`、`ix_jobs_active_session ON jobs (session_id) WHERE state IN ('QUEUED', 'DISPATCHING', 'RUNNING')`；运营/监控/日志/队列接口统一通过轻量 `JobSummary` 投影查询，避免反序列化 `manifest_json`/`payload_json`/`review_text`。

#### 9) `worker_nodes` — 计算节点表（含系统内置中央节点与从属节点）

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 节点 UUID，对应 `WorkerNodeId` |
| `owner_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 节点所属用户（系统内置 `central` 为 `NULL`；远程从属节点来自 `userUuid`） |
| `node_name` | `VARCHAR(64)` | `NOT NULL` | 节点名称（内置中央固定为 `"central"`；远程节点同一用户下 `UNIQUE(owner_user_id, node_name)`） |
| `label` | `VARCHAR(128)` | `NOT NULL` | 面板展示名称 |
| `is_builtin_central` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否为中央服务器内置系统算力节点（不可删除） |
| `enabled` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | 管理员可停用/启用 |
| `configured_slots` | `INTEGER` | `NOT NULL DEFAULT 1` | 面板可调槽位数（受 `hardware_max_slots` 约束） |
| `hardware_max_slots` | `INTEGER` | `NOT NULL DEFAULT 1` | 节点上报硬件允许最大槽数 |
| `allow_diagnostic` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | 是否负责诊断/预检 |
| `allow_acceptance` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否负责正式验收（内置节点默认读 `localExecutor`；远程默认 `FALSE`） |
| `prefer_remote_for_diagnostic` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | 内置中央节点策略：存在空闲远程诊断节点时优先派给远程 |
| `ready_envs` | `JSONB` | `NOT NULL DEFAULT '[]'` | 已就绪的 `runtimeEnvHash` 列表（仅当环境集合变化时写库，消除 15s 心跳写风暴） |
| `preparing_envs` | `JSONB` | `NOT NULL DEFAULT '[]'` | 正在自动下载/预热的环境哈希列表 |
| `failed_envs` | `JSONB` | `NOT NULL DEFAULT '{}'` | 预热失败的环境哈希 -> 错误原因映射 |
| `env_versions` | `JSONB` | `NOT NULL DEFAULT '{}'` | 环境哈希 -> `leanToolchain` 版本字符串映射 |
| `hostname` / `remote_address` | `VARCHAR` | `NULL` | 主机名与最近连接来源 IP |
| `cpu_cores` / `memory_total_bytes` / `disk_total_bytes` | `INT/BIGINT` | `NULL` | 硬件资源规格 |
| `sandboxed` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否启用 cgroup v2 隔离 |
| `last_seen_at` / `created_at` / `updated_at` | `TIMESTAMPTZ` | — | 最近连接/变更时间 |

#### 10) `revisions` — 分项目主线版本链表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 版本 UUID，对应 `RevisionId` |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `seq` | `BIGSERIAL` | `NOT NULL UNIQUE` | 全局单调发布序号 |
| `parent_id` | `UUID` | `NULL REFERENCES revisions(id)` | 同项目上一个主线版本 |
| `card_id` | `VARCHAR(128)` | `NULL REFERENCES cards(id)` | 触发发布的任务卡 |
| `session_id` | `UUID` | `NULL REFERENCES sessions(id)` | 触发发布的会话 |
| `job_id` | `UUID` | `NULL REFERENCES jobs(id)` | 对应的验收作业 ID |
| `author_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 作者用户 |
| `lean_changed` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | 本版本是否变更了 Lean 编译集文件（纯 `docs/`/`OVERVIEW.md` 提交为 `FALSE`） |
| `manifest_json` | `JSONB` | `NOT NULL DEFAULT '{}'` | 主线全量文件清单 `Map<String, FileEntry>`（取代磁盘 `revisions/*.json`） |
| `changed_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 相对父版本的新增/修改/删除路径 |
| `summary` | `TEXT` | `NOT NULL DEFAULT ''` | 发布摘要 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 发布时间 |

索引：`ix_revisions_project_seq ON revisions (project_id, seq)`（Exposed `RevisionTable.init {}` 声明，PG B-Tree 逆序扫描 $O(\log N)$）；`Revisions.listAllReferencedBlobs()` 使用原生 PostgreSQL `jsonb_each(manifest_json)` 执行全库 Blob 引用去重扫描，`worker_nodes` 通过 `WorkerNodeTable.init {}` 声明 `ux_worker_builtin_central` 部分唯一索引保证唯一内置节点。

### 5.3 核心状态机

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: POST /work/session\n(PG 事务创建虚拟叠加会话)
    ACTIVE --> ACTIVE: heartbeat / 虚拟文件读写 / check / refresh
    ACTIVE --> REVIEW: POST /work/session/{id}/finish\n(生成 Lean-only 候选清单并入队 ACCEPTANCE)
    REVIEW --> COMPLETED: 验收通过且主线原子发布成功\n(清空 session_files, 更新 card=COMPLETED)
    REVIEW --> VALIDATION_FAILED: 构建或公理审计失败\n(保留 session_files 供修复)
    VALIDATION_FAILED --> ACTIVE: 修改文件 / check / refresh
    ACTIVE --> GIVEN_UP: POST /work/session/{id}/giveup\n(清空 session_files, 释放 card)
    VALIDATION_FAILED --> GIVEN_UP: giveup
    ACTIVE --> TIMED_OUT: 超过 inactivityTimeoutSeconds\n(自动清空 session_files, 释放 card)
    VALIDATION_FAILED --> TIMED_OUT: 超时自动回收
    COMPLETED --> [*]
    GIVEN_UP --> [*]
    TIMED_OUT --> [*]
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
| 面板与管理接口 | `/api/user/**`, `/api/workers/**`, `/api/admin/**` | `Authorization: Bearer <jwt>` | 登录用户的 JWT；`/api/admin/**` 额外要求 `permission == ADMIN`；`GET /api/cards/{id}/approval-context` 与 `POST /api/cards/{id}/approve` 供 `canApproveTerminal`/`ADMIN` 审阅代码并审批 |
| 面板观测接口 | `/api/projects`, `/api/projects/{id}/cards`, `/api/snapshot`, `/api/task`, `/api/module`, `/api/module-search`, `/api/document`, `/api/project/overview`, `/api/project/files`, `/api/project/docs`, `/api/project/doc/raw`, `/api/operations`, `/api/events`, `/api/monitor`, `/api/leaderboard`, `/api/queue-metrics` | 可选 JWT（当 `auth.publicDashboardRead=false` 时强制 JWT；`?token=<jwt>` 仅限 `/api/events` SSE 端点；SSE 在升级前通过 route-scoped 插件拒绝未授权请求返回 `401`；未登录视图自动屏蔽用户 `email` 与节点 `ip`/`hostname`） | 多项目观测接口（全 `camelCase` DTO；`/api/snapshot` 支持轻量 ETag 预检；`/api/projects/{id}/cards` 专供管理台轻量拉卡；`/api/project/files` 返回全项目文件与 DB `src/Targets/*.lean`；`/api/project/doc/raw` 支持回退读取虚拟 Target 代码） |
| Agent 工作接口 | `/work/**` | 请求头 `X-User-UUID: <uuid>`（可选 `X-Voirilean-Protocol: 1`） | 校验用户存在且未禁用；`/work/session/{id}/**` 额外校验 `session.userId == 当前用户` 并自动刷新会话活动时间 |
| 从属节点信道 | `/ws/worker` | 握手请求头 `X-User-UUID: <uuid>` + `X-Node-Name: <name>` | 校验所属用户存在且未禁用，首帧 `worker.hello` 完成注册 |

#### 4) 标准错误码与 `subStatus` 约定

| HTTP `code` | `subStatus` | 含义 | 典型场景 |
| --- | --- | --- | --- |
| `200` | `0` | 操作成功 | 查询、心跳、读写、状态更新、同步 `SOURCE` 词法预检 |
| `201` | `0` | 创建成功 | 注册、创建会话、创建任务卡 |
| `202` | `0` | 已受理入队 | 提交异步诊断 `check`（`LEAN`/`CHECK`）、提交正式验收 `finish`、提交 `split`/`submit_terminal` |
| `400` | `0` / 细分子码 | 请求参数非法 | 路径包含 `..`、无效枚举、空 `review`、非法 `begin/count` |
| `401` | `1001` / `1002` / `1003` | 未认证或凭据无效 | 缺少/失效 JWT（1001）、缺少/无效 `X-User-UUID`（1002）、账号密码错误或已禁用（1003） |
| `403` | `2001` / `2002` / `2003` / `2004` | 权限不足 | 非 ADMIN 访问管理接口（2001）、访问他人会话/他人节点（2002）、写入或删除 `ownedPaths` 之外的文件（2003）、邀请码错误或未开放注册（2004） |
| `404` | `0` | 资源不存在 | 任务卡/会话/文件/节点/作业不存在 |
| `409` | `3001`..`3008` | 状态或并发冲突 | 用户名重复（3001）、任务卡已被占用或已完成（3002）、前置依赖未完成或文件路径与活跃会话重叠（3003）、会话已进入终态或非预期状态（3004）、同一会话存在未结束的活跃作业（3005）、`replace_file` 匹配次数不符或 `expectedSha256` 过期（3006）、虚拟叠加叠加至最新主线时同 ownedPath 冲突（3007）、达到并发会话上限（3008） |
| `413` | `0` | 请求体或文件过大 | 超过 `files.maxWriteBytes` |
| `426` | `0` | 协议版本过旧 | `X-Voirilean-Protocol < system.minAgentProtocol`，提示重新下载工作区 ZIP |
| `429` | `0` | 请求过于频繁 | 触发 `RateLimit` |
| `503` | `0` | 服务暂不可用 | 无可用的诊断/验收节点在线或磁盘空间不足 |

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
    "projectName": "Voirilean",
    "allowSelfRegister": true,
    "inviteCodeRequired": true,
    "publicDashboardRead": true
  }
}
```

#### 2) `POST /api/auth/register` — 用户注册
- **认证**：无（限流：同 IP 每分钟最多 10 次）
- **Request Body**：
```json
{
  "username": "alice",
  "password": "StrongPassword123",
  "displayName": "Alice",
  "email": "alice@example.com",
  "inviteCode": "INVITE-2026"
}
```
  - `displayName`、`email` 可选；当 `central.yaml` 中 `auth.inviteCodeEnabled = true` 时 `inviteCode` 必填且须匹配配置的邀请码。
  - 注册成功后自动分配唯一 `workUuid` 与默认权限 `USER`。
- **Response (`201`)**：
```json
{
  "code": 201,
  "subStatus": 0,
  "message": "创建成功",
  "data": {
    "token": "eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...",
    "expiresAt": "2027-01-02T15:30:00Z",
    "user": {
      "id": 2,
      "username": "alice",
      "displayName": "Alice",
      "email": "alice@example.com",
      "permission": "USER",
      "canCreateCard": false,
      "canSplitCard": false,
      "canApproveTerminal": false,
      "workUuid": "8d4c7a90-2b3f-4e1a-9f6b-1c8e7d6a5b4c",
      "createdAt": "2026-12-03T15:30:00Z"
    }
  }
}
```
- **典型错误**：`403/2004`（邀请码无效或关闭注册）、`409/3001`（用户名或邮箱已存在）、`400`（用户名或密码格式不合规）。

#### 3) `POST /api/auth/login` — JWT 登录
- **认证**：无（限流）
- **Request Body**：
```json
{
  "username": "alice",
  "password": "StrongPassword123"
}
```
- **Response (`200`)**：同注册响应 `data`（`token`, `expiresAt`, `user`）。
- **典型错误**：`401/1003`（用户名或密码错误 / 账号已禁用）。

#### 4) `GET /api/user/me` — 获取当前用户信息
- **认证**：JWT Bearer
- **Response (`200`)**：`data` 为 `UserProfile`（含 `workUuid`、`permission`、个人活跃会话数、名下节点数）。

#### 5) `POST /api/user/password` — 修改密码
- **认证**：JWT Bearer
- **Request Body**：
```json
{
  "oldPassword": "StrongPassword123",
  "newPassword": "NewStrongPassword456"
}
```
- **Response (`200`)**：更新 `lastPasswordChange` 使旧 Token 失效，并签发并返回新 `token` 与 `expiresAt`。

#### 6) `POST /api/user/uuid/reset` — 重置个人工作 UUID
- **认证**：JWT Bearer
- **Request Body**：空或 `{}`
- **说明**：生成新的 `workUuid` 写回数据库；旧 UUID 立即失效，正在连接的旧 Worker 需更新配置，旧工作区 ZIP 需重新下载。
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

#### 7) `GET /api/user/workspace.zip` — 下载个人工作区 ZIP 包
- **认证**：JWT Bearer
- **响应格式**：二进制流 `Content-Type: application/zip`、`Content-Disposition: attachment; filename="voirilean-workspace-<username>.zip"`、`Cache-Control: no-store`。
- **内容**：静态模板文件（`AGENTS.md`、`CLAUDE.md`、`GEMINI.md`、`README.md`、`.gitignore`、`skills/*/SKILL.md`、`templates/*.example.json`、`scripts/{voirilean.py,vl.sh,vl.ps1}`）+ 动态实时生成的 `.voirilean/credentials.json`（含当前用户 `workUuid` 与中央 `publicBaseUrl`）。

---

### 6.3 Agent 工作接口（`/work/**`）

> 所有 `/work/**` 接口必须在请求头携带 `X-User-UUID: <uuid>`；推荐携带 `X-Voirilean-Protocol: 1`。
> 所有 `/work/session/{id}/**` 接口成功通过鉴权且会话处于活跃状态时，自动更新 `sessions.last_activity_at = NOW()` 和 `sessions.expires_at = NOW() + inactivityTimeout`。

#### 0) 环境自检、无会话项目探索/下载与自主建卡接口
- `GET /work/me` — 返回当前登录身份、权限开关（`canCreateCard`, `canSplitCard`, `canApproveTerminal`）、当前活跃会话摘要与平台项目列表（供 `vl.sh doctor` 使用）。
- `GET /work/projects` — 分页/全量列出活跃项目摘要（`id`, `slug`, `title`, `status`, `leanToolchain`, `runtimeEnvHash`）。
- `GET /work/project/{projectId}/docs?dir=&recursive=true` — 无会话只读列出项目主线目录/文档（如 `OVERVIEW.md`、`docs/`、`src/Specs/`、`src/Targets/`）。
- `GET /work/project/{projectId}/doc?path=OVERVIEW.md&startLine=1&endLine=200` — 无会话只读读取项目 UTF-8 文本文件（遇到 `.pdf`/图片等二进制文件拒绝并返回 `400` 指引下载接口）。
- `GET /work/project/{projectId}/doc/download?path=docs/paper.pdf` — 无会话只读下载项目原始二进制或大文档（上限 `maxDocUploadBytes`，供 `vl.sh download` 下载到本地阅读）。
- `POST /work/cards` — 需 `user.canCreateCard == true || ADMIN`：提交 `AdminCreateCardRequest`（`projectId`, `code`, `title`, `kind`, `dependsOn`, `ownedPaths` 须在 `src/Impl/` 内且自动附加 `notes/<Code>.tex`, `deliverables`, `targetCode`），经 `SourceChecks` 校验后原子建卡。

#### 1) `GET /work/card/list` — 分页获取任务列表（摘要）
- **认证**：`X-User-UUID`
- **Query 参数**：
  - `projectId`（可选）：按项目筛选（未传时跨项目检索）
  - `status`（可选，可逗号分隔多值，如 `READY,ACTIVE`）：按任务状态过滤
  - `kind`（可选）：`GENESIS` / `TERMINAL` / `SPEC` / `PROOF` / `MATH` / `DESIGN` / `MAINTENANCE`
  - `group`（可选）：按 `groupCode` 过滤
  - `readyOnly`（可选，`Boolean`，默认 `false`）：仅返回可立即领取的任务（依赖全完成且无活跃会话且无 `src/Impl/` 路径冲突）
  - `q`（可选，最长 100 字符）：按 `id` / `code` / `title` 模糊搜索
  - `begin`（可选，`Long`，默认 `0`）、`count`（可选，`Int`，默认 `20`，最大 `100`）
- **Response (`200`)**（含 `id`=`<slug>:<code>`、`projectId`、`code`、`kind`、`status`、`targetPath`、`ownedPaths`、`notesPaths`、`claimable`）。

#### 2) `GET /work/card/{id}` — 获取指定任务的详细信息
- **认证**：`X-User-UUID`
- **Path / Query 参数**：`id`（可为完整 `<slug>:<code>` 或卡片 `code`）；传 `code` 时可通过 `?projectId=<slug>` 定位项目。
- **Response (`200`)**：包含 `targetPath`、`targetCode`、`splitDepth`、`createdBySplitId`、`invalidStatementStreak`、`dependsOn`（含状态）、`ownedPaths`、`deliverables`、`notesPaths`、`feedbacks`（持久化放弃/命题错误/回滚记录列表）、`claimable`、`unclaimableReason`。
- **典型错误**：`404`（任务卡不存在）。

#### 3) `POST /work/session` — 创建新会话并初始化虚拟叠加工作区
- **认证**：`X-User-UUID`
- **Request Body**：
```json
{
  "projectId": "demo",
  "cardId": "C01"
}
```
- **执行流程**：
  1. 在单个 PostgreSQL 事务内锁定项目行（`Projects.selectForUpdate`），校验 `X-User-UUID` 对应用户有效且未达 `maxActiveSessionsPerUser` / `maxActiveSessionsGlobal`。
  2. 检查任务存在且状态为 `READY`；全部 `dependsOn` 均为 `COMPLETED`；无其他活跃会话占用同一 `cardId` 或与 `ownedPaths` 中 `src/Impl/` / `src/Specs/` 文件重叠（辅以部分唯一索引 `ux_sessions_active_card` 兜底）。
  3. 取该项目最新主线版本 `currentRevisionId`，插入 `sessions` 记录（`state = ACTIVE`），**零磁盘工作区拷贝**——仅在 `session_files` 表为缺失的 `src/Impl/...`、`src/Specs/...` 与 `notes/<Code>.tex` 写入初始占位模板对象指针，并更新 `cards.status = ACTIVE`。
- **Response (`201`)**：返回 `sessionId`, `projectId`, `cardId`, `cardCode`, `cardTitle`, `cardKind`, `userId`, `username`, `state`, `baseRevisionId`, `runtimeEnvHash`, `leanToolchain`, `ownedPaths`, `targetPath`, `targetCode`, `notesPaths`, `deliverables`, `feedbacks`, `inactivityTimeoutSeconds`, `lastActivityAt`, `expiresAt`, `createdAt`。
- **典型错误**：`404`（任务不存在）、`409/3002`（任务已占用/已完成/待审批 `PENDING_APPROVAL`）、`409/3003`（前置依赖未完成或实现路径重叠）、`409/3008`（超过并发上限）。

#### 4) `POST /work/session/{id}/heartbeat` — 会话心跳续期
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：空或 `{}`
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "sessionId": "550e8400-e29b-41d4-a716-446655440000",
    "state": "ACTIVE",
    "serverTime": "2026-12-03T16:00:00Z",
    "lastActivityAt": "2026-12-03T16:00:00Z",
    "expiresAt": "2026-12-03T18:00:00Z",
    "remainingSeconds": 7200
  }
}
```
- **典型错误**：`409/3004`（会话已超时/放弃/完成）。

#### 5) `GET /work/session/{id}/status` — 获取会话状态与统一作业列表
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
    "cardId": "demo:C02a",
    "cardCode": "C02a",
    "cardTitle": "中心化法向球面闭包构造",
    "cardKind": "PROOF",
    "userId": 2,
    "username": "alice",
    "state": "ACTIVE",
    "baseRevisionId": "a1b2c3d4-1111-4222-8333-444455556666",
    "latestMainlineRevisionId": "a1b2c3d4-1111-4222-8333-444455556666",
    "publishedRevisionId": null,
    "ownedPaths": [
      "src/Impl/Config/NormalSphereClosure.lean",
      "notes/C02a.tex"
    ],
    "targetPath": "src/Targets/C02a.lean",
    "notesPaths": ["notes/C02a.tex"],
    "changedFiles": [
      "src/Impl/Config/NormalSphereClosure.lean"
    ],
    "feedbacks": [],
    "lastActivityAt": "2026-12-03T16:00:00Z",
    "expiresAt": "2026-12-03T18:00:00Z",
    "remainingSeconds": 7200,
    "failureReason": null,
    "createdAt": "2026-12-03T15:30:00Z",
    "finishedAt": null,
    "jobs": [
      {
        "id": "d1000000-0000-4000-8000-000000000001",
        "projectId": "demo",
        "splitId": null,
        "kind": "LEAN",
        "targetPaths": ["src/Impl/Config/NormalSphereClosure.lean"],
        "state": "PASSED",
        "phase": "FINISHED",
        "workerNodeId": "w1000000-0000-4000-8000-000000000001",
        "workerNodeName": "pc-ubuntu-01",
        "slotIndex": 0,
        "baseRevisionId": "a1b2c3d4-1111-4222-8333-444455556666",
        "targetMainlineRevisionId": null,
        "publishedRevisionId": null,
        "changedFiles": [],
        "auditPassed": false,
        "auditedDeclarations": 0,
        "buildSeedUsed": true,
        "attempt": 1,
        "rebaseAttempt": 0,
        "exitCode": 0,
        "failureReason": null,
        "durationMs": 14230,
        "prepareMs": 1200,
        "buildMs": 13030,
        "auditMs": null,
        "logExcerpt": "Build completed successfully.",
        "createdAt": "2026-12-03T15:40:00Z",
        "startedAt": "2026-12-03T15:40:02Z",
        "finishedAt": "2026-12-03T15:40:16Z"
      },
      {
        "id": "a1000000-0000-4000-8000-000000000001",
        "projectId": "demo",
        "splitId": null,
        "kind": "ACCEPTANCE",
        "targetPaths": ["src/Targets/C02a.lean"],
        "state": "RUNNING",
        "phase": "FULL_BUILD",
        "workerNodeId": "w2000000-0000-4000-8000-000000000002",
        "workerNodeName": "central-verifier-01",
        "slotIndex": 0,
        "baseRevisionId": "a1b2c3d4-1111-4222-8333-444455556666",
        "targetMainlineRevisionId": "a1b2c3d4-1111-4222-8333-444455556666",
        "publishedRevisionId": null,
        "changedFiles": ["src/Impl/Config/NormalSphereClosure.lean"],
        "auditPassed": false,
        "auditedDeclarations": 0,
        "buildSeedUsed": true,
        "attempt": 1,
        "rebaseAttempt": 1,
        "exitCode": null,
        "failureReason": null,
        "durationMs": null,
        "prepareMs": null,
        "buildMs": null,
        "auditMs": null,
        "logExcerpt": "[142/180] Building Impl.Config.NormalSphereClosure",
        "createdAt": "2026-12-03T15:55:00Z",
        "startedAt": "2026-12-03T15:55:03Z",
        "finishedAt": null
      }
    ]
  }
}
```

#### 6) `POST /work/session/{id}/giveup` — 结构化放弃会话与「命题错误」计数
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**（可选）：
```json
{
  "reasonType": "INVALID_STATEMENT",
  "reason": "Missing non-degeneracy hypothesis on the Poisson tensor",
  "evidence": "Counterexample with zero bracket contradicts the goal conclusion"
}
```
  - `reasonType`：`TOO_HARD` / `NEED_SPLIT` / `INVALID_STATEMENT` / `OTHER`（默认 `OTHER`）。当为 `INVALID_STATEMENT` 时必须提供 ≥20 字符 `evidence`（否则 `400`）。
- **执行流程**：在 PG 事务内取消该会话在途 `jobs`、更新 `sessions.state = GIVEN_UP`、清空 `session_files`、持久化记录至 `card_feedbacks`；若为 `INVALID_STATEMENT` 则递增 `cards.invalid_statement_streak`，一旦达到项目 `invalidStatementThreshold` 即由 `CardSplitService` 自动触发树形拆卡回滚（或终极卡转 `NEEDS_HUMAN_REVIEW` / `GENESIS` 重开），并在响应返回 `rollbackTriggered: Boolean`、`rolledBackSplitId`、`revertedCardIds` 与 `needsHumanReview`。

#### 6a) `POST /work/session/{id}/split` — 单汇点 DAG 自主拆卡（返回 `202`）
- **认证**：`X-User-UUID`（须为会话持有者且具备 `canSplitCard` 或 `ADMIN`）
- **Request Body**：提交 `children`（每张含 `code`, `title`, `kind`, `groupCode`, `priority`, `dependsOn`, `ownedPaths`, `targetCode`）、`rewireParentDependsOn`、`specFiles`（`src/Specs/*.lean` 词法禁含禁用词，且不可与新 `SPEC` 子卡 `ownedPaths` 重叠）与 `stubFiles`（临时桩代码：`src/Impl/*.lean` 或对应新建 `SPEC` 子卡专属 `src/Specs/*.lean`）。
- **卡型与路径规则**：
  - `GENESIS` 允许拆卡，但子卡 `kind` **必须为 `SPEC`**（前置定义卡），且要求尚未生成活跃 `TERMINAL` 卡；
  - `SPEC` 父卡可继续拆出 `SPEC` / `PROOF` / `MATH` 子卡；非 `GENESIS`/`SPEC` 父卡不允许拆出 `SPEC` 子卡；
  - `SPEC` 卡必须在 `ownedPaths` 声明至少一个 `src/Specs/*.lean`（可选搭配 `src/Impl/` 辅助良定义性模块）；任何 `src/Specs/*.lean` 路径在全项目及主线中严格唯一且不可覆写已存在文件。
- **执行流程**：由 `CardGraphValidator` 校验规模上限（`maxChildrenPerSplit=32`, `maxSplitDepth=10`）、`Specs/` 全局唯一性、并发实现路径互斥与诱导单汇 DAG 无环性后，构造仅含 Lean 编译集的临时清单（叠加 `specFiles`/`stubFiles` 与自动生成的目标契约）写入 `jobs` 表（`kind = JobKind.SPLIT_TYPECHECK`），`JobDispatcher` 在预检阶段对 `stubFiles` 中的 `src/Impl/` 与对应 `src/Specs/` 临时桩豁免 `sorry`。Worker 类型预检通过后在 PG 事务内原子写入 `specFiles`、`card_splits` 与子卡（`SPEC` 卡的 `deliverables` 含其 `src/Specs/*.lean`），将父卡更新为 `BLOCKED` 并完结原会话为 `COMPLETED`（**`stubFiles` 绝不入主线**）；待所有子卡完成后父卡（包括 `GENESIS`）自动恢复 `READY`；响应返回 `typecheckJobId`，无在线匹配 Worker 时附带 `warning`。

#### 6b) `POST /work/session/{id}/submit_terminal` — 完成创世 `GENESIS` 并提交终极卡（返回 `202`）
- **认证**：`X-User-UUID`（仅允许 `kind == GENESIS` 会话持有者调用；禁止对 `GENESIS` 调 `/finish`）
- **Request Body**：提交 `title`, `description`, `ownedPaths`（`src/Impl/...`）、`specFiles`、`stubFiles`、`targetCode`（锁定目标 `src/Targets/TERMINAL.lean`）与 `review`。
- **执行流程**：提交 `JobKind.TERMINAL_TYPECHECK` 桩类型预检作业（响应返回 `typecheckJobId`），预检通过后在 PG 事务内提交 `Specs/`、创建 `kind = TERMINAL` 卡片（`requireTerminalApproval=true` 时初始为 `PENDING_APPROVAL`，否则为 `READY`）并标记 `GENESIS` 为 `COMPLETED`；无在线匹配 Worker 时响应附带 `warning`。

#### 7) `POST /work/session/{id}/check` — 发起一次诊断
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "kind": "LEAN",
  "path": "src/Impl/FeatureA.lean"
}
```
  - `kind`：可选，默认当提供 `path` 时为 `LEAN`，不提供 `path` 时为 `CHECK`；可选值：
    - `SOURCE`：**纯进程内同步执行**（词法禁用词 + 模块可达性校验），直接返回 HTTP **`200`**，`jobId = null`、`state = "PASSED" | "FAILED"`、`logExcerpt` 含详情（不写 `jobs` 表、不写日志文件、不进入派发队列）；
    - `LEAN`：单文件及导入闭包编译，仅打包 Lean 编译集清单落库 `jobs`（返回 HTTP `202` 与 `jobId`）；
    - `CHECK`：完整构建 + 公理审计诊断（不发布主线），打包 Lean 编译集清单落库 `jobs`（返回 HTTP `202` 与 `jobId`）。
- **Response (`200` for `SOURCE` / `202` for `LEAN`/`CHECK`)**：异步诊断若当前无匹配该项目 `runtimeEnvHash` 的在线诊断节点，依然安全落库 `QUEUED` 返回 `202`，并在 `CheckResponse.warning` 返回明确的排队告警提示。

#### 8) `POST /work/session/{id}/finish` — 发起中央正式验收
- **认证**：`X-User-UUID`（须为会话持有者；禁止对 `GENESIS` 卡调用）
- **前置校验**：
  - 全部 `changedFiles` 必须位于 `card.ownedPaths` 内且不能修改 `src/Targets/**`、`src/Specs/**`（`SPEC` 卡除外）或 `protectedPaths`；
  - 若项目启用 `requireCardNotes`（默认 `true`），检查虚拟工作区内 `notes/<Code>.tex` 存在且非空；
  - 虚拟工作区中的 `src/Targets/<Code>.lean` 直接源于主线锁定清单且禁止写入/删除，天然防篡改；
  - `SourceChecks` 词法检查通过（禁含 `sorry`/`admit`/`axiom`/`native_decide`/`implemented_by`/`unsafe`）。
- **Response (`202`)**：将当前 `session_files` 叠加至最新主线清单，重生成 `src/Main.lean`、`test/Test.lean`、`test/Test/AxiomAudit.lean`，筛选出 **Lean-only 编译集清单** 落库 `jobs`（`kind = ACCEPTANCE`，返回 `jobId`）并派发至满足 `allowAcceptance == true && runtimeEnvHash in readyEnvs` 的算力节点（无在线匹配验收节点时 `FinishResponse.warning` 明确提示）；当 `kind == TERMINAL` 的卡片通过正式验收并发布时，自动将所属项目置为 `COMPLETED`。

#### 9) `POST /work/session/{id}/list_files` — 列出虚拟工作区指定目录文件
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "path": "src/Impl/Config",
  "recursive": false,
  "maxDepth": 2
}
```
  - `path`：可选，默认 `""`（工作区根目录）；禁止绝对路径、`..`、反斜杠与隐藏内部目录（`.git`、`.lake`）。数据由「主线 `baseRevision` 清单 + `session_files` 增量叠加视图」实时合并生成。
  - `recursive`：可选，默认 `false`；`maxDepth`：可选，默认 `1`（最大 `8`）。
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "path": "src/Impl/Config",
    "truncated": false,
    "entries": [
      {
        "path": "src/Impl/Config/Basic.lean",
        "name": "Basic.lean",
        "type": "FILE",
        "size": 4821,
        "owned": false
      },
      {
        "path": "src/Impl/Config/NormalSphereClosure.lean",
        "name": "NormalSphereClosure.lean",
        "type": "FILE",
        "size": 1204,
        "owned": true
      }
    ]
  }
}
```

#### 10) `POST /work/session/{id}/read_file` — 读取虚拟工作区文件内容
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "path": "src/Impl/Config/NormalSphereClosure.lean",
  "startLine": 1,
  "endLine": 200
}
```
  - `startLine`（1-based，可选，默认 `1`）、`endLine`（1-based 含端点，可选，默认 `startLine + maxReadLines - 1`）。
- **Response (`200`)**：返回 `path`, `content`, `startLine`, `endLine`, `totalLines`, `truncated`, `size`, `sha256`（单文件 Blob 摘要，用于 `expectedSha256` 乐观锁）, `owned`。

#### 11) `POST /work/session/{id}/write_file` — 写入或创建虚拟工作区文件
- **认证**：`X-User-UUID`（须为会话持有者）
- **权限与状态检查**：
  - `path` 必须匹配当前任务 `ownedPaths` 或位于 `scratch/` 下，且不能命中 `protectedPaths` 或锁定目录 `src/Targets/`（否则返回 `403/2003`）。
  - 若会话处于 `REVIEW`（正在正式验收）则拒绝写入并返回 `409/3004`。
  - 写入内容首先存入全局对象库 `dataDir/objects/<ab>/<sha256>`（原子落盘去重），随后在 PostgreSQL `session_files` 中 upsert 对应 `(session_id, rel_path)` 记录（`deleted = false`）。
- **Request Body**：`{ "path", "content", "expectedSha256": null }`（提供 `expectedSha256` 且与当前虚拟文件不符时返回 `409/3006`）。
- **Response (`200`)**：返回 `path`, `created`, `size`, `totalLines`, `sha256`。

#### 12) `POST /work/session/{id}/delete_file` — 删除虚拟工作区文件
- **认证**：`X-User-UUID`（须为会话持有者）
- **权限检查**：仅允许删除 `ownedPaths` 或 `scratch/` 下的文件；在 `session_files` 中写入墓碑标记 `deleted = true`（若该路径仅存在于叠加层则直接删行）。
- **Request Body**：`{ "path", "expectedSha256": null }`。
- **Response (`200`)**：`{ "path", "deleted": true }`。

#### 13) `POST /work/session/{id}/replace_file` — 精确替换虚拟工作区文件内容
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：`{ "path", "oldText", "newText", "replaceAll": false, "expectedOccurrences": 1, "expectedSha256": "..." }`
  - `oldText` 不能为空字符串；当 `replaceAll = false` 时默认要求全文恰好出现 `expectedOccurrences`（默认 `1`）次，若实际匹配次数为 `0` 或多于预期则返回 `409/3006` 并在 `data` 中返回实际 `actualOccurrences`，避免静默误改。
- **Response (`200`)**：返回 `path`, `replacements`, `size`, `totalLines`, `sha256`。

#### 14) 配套工作辅助接口

| 接口 | 说明 | Request / Query | Response `data` |
| --- | --- | --- | --- |
| `POST /work/session/{id}/refresh` | 将会话的 `baseRevisionId` 前移至该项目最新主线版本，自动保留 `session_files` 中的全部作者修改并返回主线新增/修改/删除的非拥有路径列表；若最新主线修改了作者在 `session_files` 中也改动的同路径则返回 `409/3007` | 无 | `{ "sessionId", "baseRevisionId", "updatedFiles": [...], "removedFiles": [...] }` |
| `GET /work/session/{id}/job/{jobId}/log` | 统一按字节偏移分页读取任意类型作业（`LEAN`/`CHECK`/`ACCEPTANCE`/`SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK`）完整日志 | `?offset=0&limit=65536` | `{ "jobId", "state", "phase", "offset", "nextOffset", "totalBytes", "eof", "content" }` |

---

### 6.4 面板只读观测与监控接口（`/api/**`，全 `camelCase` 响应，支持 `?projectId=<slug>` 多项目上下文）

| Method & Path | 认证 | 说明 | Response `data` 结构 |
| --- | --- | --- | --- |
| `GET /api/projects` | 依 `publicDashboardRead` | 获取全部可用项目摘要列表（通过 SQL `GROUP BY` 一次性汇总 `completedCards`/`totalCards`/`activeSessions` 与就绪节点数） | `List<ProjectSummary>` |
| `GET /api/projects/{id}/cards` | 同上 | 轻量拉取指定项目全量任务卡元数据列表（供管理台使用，不解析任何 Lean AST 或主线文档） | `List<ProjectCardItem>` |
| `GET /api/snapshot?projectId=...&view=overview\|full` | 同上（支持 `ETag` 预检 -> `304`） | 先调用轻量 `computeSnapshotEtag`（只读版本号/活跃态，零快照构建），`If-None-Match` 命中直接 `304`；未命中时查 16 槽 LRU 缓存或构建分项目进度快照（仅加载活跃会话、Lean 模块按 `(path, blobHash)` 缓存解析） | `Snapshot` |
| `GET /api/task?projectId=...&id={cardIdOrCode}` | 同上 | 按需直接查询数据库单张任务卡完整 `ProgressNode`（含反馈与活跃会话，不触发全量快照重建） | `{ "revision": "...", "node": ProgressNode }` |
| `GET /api/module?projectId=...&id={moduleId}` | 同上 | 按需从内容缓存索引单个 Lean 模块的全部声明签名（不触发全量快照重建） | `LeanModule` |
| `GET /api/module-search?projectId=...&q={query}` | 同上 | 基于 `indexLeanCached` 缓存搜索该项目主线 Lean 声明名称与签名 | `{ "revision": "...", "query": "...", "ids": [...] }` |
| `GET /api/document?projectId=...&path={relPath}&line={n}` | 同上（支持 `ETag`） | 只读阅读该项目主线源码中的 `.lean`/`.tex`/`.md`/`.json` 文件 | `{ "path", "kind", "content", "line", "totalLines", "contentHash" }` |
| `GET /api/project/overview?projectId=...` | 同上 | 直接读取当前项目总纲 `OVERVIEW.md` 供前端「全项目计划」展示 | `{ "path", "kind", "content", ... }` |
| `GET /api/project/docs?projectId=...` | 同上 | 列出项目 `docs/`、`OVERVIEW.md` 与 `notes/` 文件列表 | `List<WorkspaceFileEntry>` |
| `GET /api/project/doc/raw?projectId=...&path=...&download=false` | 同上 | 按原始字节流读取或下载 `docs/` 内任意文件（支持前端 `<iframe>` 内联预览 PDF、图片与下载） | Binary / Text Stream |
| `GET /api/operations` | 同上 | 实时诊断/验收排队与最近记录（统一 `camelCase`：`formalActive`/`ordinaryActive`/`formalRecent`/`ordinaryRecent` 均按严格 FIFO `createdAt ASC` 排序且带 `projectId`/`cardCode`/`nodeId`）、全局活跃领取任务 `claims`（`ActiveClaimRow`）、总槽位 `totalSlots` 及零算力告警 `warnings` | `OperationsSnapshot` |
| `GET /api/events?projectId=...` | 同上（支持 `?token=<jwt>`） | 类型化 SSE 事件流：推送 `project_changed`（按 `projectId` 过滤）、`jobs_changed` 与 `workers_changed` 三类轻量事件 + 25s keepalive（前端各视图按事件类型精准刷新，零盲轮询） | `text/event-stream` |
| `GET /api/monitor?range=1h\|5h\|1d\|3d` | 同上 | 全局集群 CPU/内存/磁盘历史曲线（`TelemetryStore` 与 `OperationsSnapshot` 彻底解耦，移除零流量网络占位图与中央 JVM 冗余采样线程）、各节点按真实 `WorkerNodeId`（含 `isBuiltinCentral`）展示运行/派发中的作业（含 `ACCEPTANCE` 与 `DISPATCHING`）、未分配队列 `unassignedJobs` 与无活跃作业的领取会话 `idleClaims`（含 `REVIEW`）；`ip`/`hostname` 仅向管理员或节点所有者返回 | `MonitorSnapshot` |
| `GET /api/leaderboard?scope=project\|all&projectId=...` | 同上 | 实时向 PostgreSQL 汇总处于 `COMPLETED` / `DESIGN` 状态的卡片及完成者统计排名（支持按单项目或全平台聚合，不一次性下发任务明细） | `LeaderboardResponse` |
| `GET /api/leaderboard/{userId}/tasks?scope=...&projectId=...&page=1&pageSize=20` | 同上 | 懒加载分页查询指定协作者在当前项目或全平台下已完成的卡片清单与耗时明细 | `LeaderboardUserTasksResponse` |
| `GET /api/queue-metrics` | 同上 | 合并原 `/api/queue-observations` 与 `/api/queue-performance`：单次 SQL 汇总 `jobs` 表的 `24h`/`168h` 排队与执行分位统计（`AVG`/`PERCENTILE_CONT(0.9)`）、实测落库的 `prepareMs`/`buildMs`/`auditMs` 分阶段耗时、按 `Jobs.listSlowestFinished` 取出的慢作业榜与按节点吞吐表现 | `QueueMetricsResponse` |
| `POST /api/cards/{id}/approve?projectId=...` | JWT（需 `canApproveTerminal` 或 `ADMIN`） | 审批或驳回 `PENDING_APPROVAL` 终极卡（批准锁定 `READY` 或驳回回滚重拟） | `CardDetail` |

---

### 6.5 从属服务器管理接口（`/api/workers/**`）

#### 1) `GET /api/workers` — 查询算力节点列表
- **认证**：JWT Bearer（支持可选 `?projectId=<slug>` 计算节点是否具备该项目 `runtimeEnvHash` 的 `runtimeMatched` 标志）
- **可见范围**：
  - `ADMIN`：返回全部已注册节点（含系统内置 `central` 与远程从属节点、所属用户信息、在线状态、硬件参数、`readyEnvs`/`preparingEnvs`/`failedEnvs`/`envVersions`、槽位占用与角色）。
  - `USER`：返回自己名下的全部节点完整信息 + 可选 `scope=all` 查看全局集群节点的脱敏只读概览（`editable = false`）。

#### 2) `GET /api/workers/{id}/runtimes` 与 `POST /api/workers/{id}/provision` — 工具链供给状态与手动触发
- `GET /api/workers/{id}/runtimes`：直接从 `worker_nodes` 的 `ready_envs`/`preparing_envs`/`failed_envs`/`env_versions` JSONB 列组装返回指定节点的多环境准备状态视图（无需独立 `worker_runtimes` 表）。
- `POST /api/workers/{id}/provision`（`ADMIN` 或节点所有者）：指定 `projectId`（或默认全部活跃项目），通过 `JobDispatcher` 立即向该节点下发 `central.prepare_runtime`（对内置 `central` 节点直接异步调用本地 `ToolchainManager`）。

#### 3) `PATCH /api/workers/{id}/slots` — 修改算力节点槽位数
- **认证**：JWT Bearer
- **权限**：**节点所有者（`worker.ownerUserId == loginUser.id`）或 `ADMIN`**（其他人返回 `403/2002`；内置 `central` 仅限 `ADMIN`）。
- **Request Body**：
```json
{
  "configuredSlots": 3
}
```
  - 校验：`1 <= configuredSlots <= worker.hardwareMaxSlots`（若超限返回 `400`）。
  - 落库后若节点在线，中央立即通过 WebSocket 下发 `central.config_update`（内置节点即时更新 `WorkerEngine`）；正在运行的作业不受中断，新调度即刻采用新槽数。
- **Response (`200`)**：返回更新后的 `WorkerNodeView`。

#### 4) `PATCH /api/workers/{id}/roles` — 设置算力节点诊断/验收角色与启停
- **认证**：JWT Bearer（**仅 `ADMIN`**）
- **Request Body**（所有字段可选，局部更新）：
```json
{
  "allowDiagnostic": true,
  "allowAcceptance": true,
  "preferRemoteForDiagnostic": true,
  "enabled": true,
  "label": "官方正式验收节点 #1"
}
```
  - 业务说明：管理员通过此接口明确指定哪些节点负责普通诊断、哪些节点负责中央正式验收（同一节点可兼任，亦可专机专用；内置 `central` 额外支持 `preferRemoteForDiagnostic`）。落库后立即推送 `central.config_update` 并广播 `workers_changed` SSE 事件。
- **Response (`200`)**：返回更新后的 `WorkerNodeView`。

#### 5) `DELETE /api/workers/{id}` — 删除已下线从属节点记录
- **认证**：JWT Bearer（节点所有者或 `ADMIN`）
- **前置校验**：禁止删除系统内置 `central` 节点；仅允许删除当前离线且无活跃作业的远程节点（否则返回 `409`）。
- **Response (`200`)**：`data = { "id": "...", "deleted": true }`。

---

### 6.6 管理员控制接口（`/api/admin/**`，全部仅限 `ADMIN`）

| Method & Path | 功能 | Request Body 示例 | Response `data` |
| --- | --- | --- | --- |
| `POST /api/admin/projects` | 初始化并创建新形式化项目（列表查询统一复用 `GET /api/projects`；支持 `useMathlib`/`mathlibRev` 一键启用 Mathlib 或自定义 `lakefileToml`（校验含 `Specs`/`Targets`/`Impl`/`Main`/`Test` 五库）与 `lakeManifestJson`（校验合法 JSON），在 PG 写 `Revision #1`（`manifest_json`）并自动创建 `GENESIS` 初始卡） | `{ "slug", "title", "goal", "leanToolchain", "useMathlib", "mathlibRev", "lakefileToml", "lakeManifestJson", "overviewMarkdown", "docs", "seedFiles", "config": {...} }` | `ProjectSummary` (`201`) |
| `GET /api/admin/projects/{id}` / `PATCH /api/admin/projects/{id}/config` | 查询项目详情 / 修改项目自治策略（`requireTerminalApproval`、`requireCardNotes`、`invalidStatementThreshold`、`deduplicateInvalidBySameUser`、`autoRollbackGenesis`、`maxSplitDepth`、`maxChildrenPerSplit`） | `{ "requireTerminalApproval": true, ... }` | `ProjectDetail` |
| `PUT /api/admin/projects/{id}/overview` / `GET /api/admin/projects/{id}/files` / `GET/POST/DELETE /api/admin/projects/{id}/docs` | 更新项目 `OVERVIEW.md`、列出全项目文件树（含 `docs/`、`src/Specs/`、`src/Targets/`、`src/Impl/`、`notes/` 与 DB 虚拟目标，且仅 `docs/` 标记 `owned=true` 可写）、仅限 `docs/` 的上传/文本写入/删除（支持 `?recursive=true`）并推进主线 Revision（纯文档变更标记 `lean_changed = false`，**不推进 `head_lean_revision_seq`，绝不触发在途验收 rebase**） | `{ "content": "..." }` / `{ "path", "content" }` | 全项目或 `docs/` 条目列表或 Revision 信息 |
| `POST /api/admin/projects/{id}/docs/{upload,rename}` | `multipart/form-data` 二进制/拖拽上传（`upload`，支持 `.pdf`/图片等最大 32 MiB）、文件或目录无损重命名移动（`rename`）；均保持 `lean_changed = false` | Multipart / `{ "fromPath", "toPath" }` | 上传结果与 Revision 信息 |
| `POST /api/admin/cards` / `PUT /api/admin/cards/{id}` | 在指定项目创建/更新任务卡（非 `GENESIS` 卡须绑定 `src/Targets/<Code>.lean` `targetCode`；`SPEC` 卡须声明独占 `src/Specs/*.lean`，普通卡须位于 `src/Impl/`；活跃卡禁改 `ownedPaths`） | `{ "projectId", "code", "title", "kind", "dependsOn", "ownedPaths", "deliverables", "targetCode" }` | `CardDetail` |
| `GET /api/cards/{id}/approval-context` / `POST /api/cards/{id}/approve` | `ADMIN` 或 `canApproveTerminal` 拉取审批上下文（含完整 `src/Targets/<Code>.lean`、全量 `src/Specs/*.lean`、`SPEC` 定义卡列表、`GENESIS` 审查摘要与 `feedbacks`）并审批或驳回 `PENDING_APPROVAL` 终极卡（统一注册于 `Panel.kt`） | `{ "approved": true, "reason": "..." }` | `CardApprovalContextResponse` / `CardDetail` |
| `POST /api/admin/cards/{id}/rollback` | 管理员按目标子卡手动触发树形拆卡回滚（保留已完成兄弟卡，撤回未完成子树并清理其 `Targets/` 契约） | `{ "reason": "..." }` | `SplitRollbackResult` |
| `DELETE /api/admin/cards/{id}` | 归档任务卡（置 `status = ARCHIVED`，仅允许无活跃会话且未被未完成任务依赖的卡片） | 无 | `{ "id", "status": "ARCHIVED" }` |
| `GET /api/admin/users?begin=0&count=20` | 分页查看全部用户（含 `canCreateCard`、`canSplitCard`、`canApproveTerminal`） | Query | `Slice<AdminUserView>` |
| `PATCH /api/admin/users/{id}` | 修改用户角色、禁用/启用及 Agent 能力开关（禁止取消最后一个 `ADMIN` 的管理员权限） | `{ "permission": "USER", "disabled": false, "canCreateCard": true, "canSplitCard": true, "canApproveTerminal": false }` | `AdminUserView` |
| `POST /api/admin/sessions/{id}/force_close` | 强制关闭异常会话、取消关联活跃作业、清空 `session_files` 并释放卡片 | `{ "reason": "管理员手动释放" }` | `{ "sessionId", "state": "GIVEN_UP" }` |
| `POST /api/admin/jobs/{id}/cancel` | 统一取消指定作业（覆盖全部 `JobKind`） | `{ "reason": "..." }` | `{ "jobId", "state": "CANCELLED" }` |

---

### 6.7 中央 ↔ 从属服务器 WebSocket 协议（`GET /ws/worker`）

#### 1) 连接与握手认证
- URL：`ws(s)://<centralHost>:<centralPort>/ws/worker`
- 握手请求头：
  - `X-User-UUID: <workerConfig.userUuid>`（必填，决定该节点的 `ownerUserId`）
  - `X-Node-Name: <workerConfig.nodeName>`（必填，正则 `[A-Za-z0-9_.-]{1,64}`）
  - `X-Worker-Protocol: 1`
- 鉴权失败直接拒绝升级返回 HTTP `401` / `403`。
- 若同一 `(ownerUserId, nodeName)` 已有旧活跃连接，先优雅踢下旧连接（Close `4001: Replaced by newer connection`），避免双连接分裂。

#### 2) 文本帧信封格式（JSON）

所有控制与状态帧均为 UTF-8 JSON Text Frame，包含统一判别字段 `type` 与时间戳 `ts`：

##### A. 注册与配置同步

**`worker.hello`（Worker -> Central，连接建立后 10 秒内必发）**：
上报多环境就绪集合：`readyEnvs: List<String>`、`preparingEnvs: List<String>`、`failedEnvs: Map<String, String>`、`envVersions: Map<String, String>`、`sandboxed`、`hardware`（含 `recommendedSlots`, `hardwareMaxSlots`）与 `runningJobs`。

**`central.welcome`（Central -> Worker）**：
下发 `nodeId`、`requiredEnvs: List<RuntimeSourceSpec>`（各活跃项目 `runtimeEnvHash` + `leanToolchain` + `lakefileToml` + `lakeManifestJson`）、`enabled`、`configuredSlots`、`allowDiagnostic`、`allowAcceptance`、`heartbeatIntervalSeconds`；Worker 对 `requiredEnvs` 中缺失条目自动触发本地工具链检查/准备。

##### A2. 中央协同工具链自动供给帧
- **`central.prepare_runtime`（Central -> Worker）**：携带 `RuntimeSourceSpec` 指示 Worker 在隔离目录 `toolchainsDir` + `packagesDir` 中下载/绑定 `leanToolchain` 并准备依赖包。
- **`worker.runtime_progress`（Worker -> Central）**：上报 `runtimeEnvHash`, `leanToolchain`, `stage`, `message`。
- **`worker.runtime_ready`（Worker -> Central）**：上报就绪环境哈希，中央更新 `worker_nodes.ready_envs` JSONB 并立刻唤醒 `JobDispatcher` 派单、广播 `workers_changed`。
- **`worker.runtime_failed`（Worker -> Central）**：上报 `reason`，中央记录至 `worker_nodes.failed_envs` 并防止频繁盲目重试。

**`central.config_update`（Central -> Worker，面板修改槽位/角色/启停时实时推送）**：
```json
{
  "type": "central.config_update",
  "ts": "2026-12-03T16:05:00Z",
  "enabled": true,
  "configuredSlots": 3,
  "allowDiagnostic": true,
  "allowAcceptance": true
}
```

##### B. 定时心跳与遥测上报

**`worker.heartbeat`（Worker -> Central，默认每 15 秒）**：
仅采集真实 CPU、内存与磁盘指标（移除恒零网络流量字段）；中央收到心跳后仅更新内存遥测与活跃时间，**仅当 `readyEnvs`/`preparingEnvs`/`failedEnvs`/`envVersions` 与内存快照发生实质变化时才写 PostgreSQL**，消除周期性 DB 写风暴：
```json
{
  "type": "worker.heartbeat",
  "ts": "2026-12-03T16:00:15Z",
  "metrics": {
    "cpuPercent": 42.5,
    "memoryUsedBytes": 12884901888,
    "memoryTotalBytes": 34359738368,
    "diskUsedBytes": 214748364800,
    "diskFreeBytes": 322122547200,
    "diskTotalBytes": 536870912000
  },
  "busySlots": [0],
  "freeSlots": [1],
  "runningJobIds": ["d1000000-0000-4000-8000-000000000001"],
  "readyEnvs": ["3f9a...c210"],
  "preparingEnvs": [],
  "failedEnvs": {},
  "envVersions": { "3f9a...c210": "leanprover/lean4:v4.16.0" }
}
```

##### C. 作业派发与增量文件同步

**`central.job_assign`（Central -> Worker）**：
携带 `jobId`, `attempt`（单调重试代次围栏）, `kind` (`LEAN`/`CHECK`/`ACCEPTANCE`/`SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK`), `projectId`, `targetPaths`, `allowSorryPaths`（用于 `SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK` 允许 `stubFiles` 含 `sorry`）, `runtimeEnvHash`, `leanToolchain`, `allowedAxioms`, `forbiddenTokens`, `maxSeconds`, `manifest`（**仅含 Lean 编译集文件**，不含 `docs/`、`notes/`、`OVERVIEW.md` 等非编译文档）。
  - 当 `kind = "ACCEPTANCE"` 时，强制执行全流程（词法检查 + 模块可达性 + Verified Seed 恢复 + 完整 `lake build Main Test` + `lake build Targets.*` + `lake env lean test/Test/AxiomAudit.lean`）。

**`worker.job_accepted` / `worker.job_rejected`（Worker -> Central）**：
```json
{
  "type": "worker.job_accepted",
  "ts": "2026-12-03T16:01:00Z",
  "jobId": "d1000000-0000-4000-8000-000000000001",
  "slotIndex": 1,
  "memoryBudgetBytes": 10737418240,
  "threads": 4,
  "missingBlobs": ["4b227777d4dd1fc61c6f884f48641d02b4d121d3fd328cb08b5531fcacdabf8a"]
}
```
  - 节点对比本地 `blobs/` 缓存后，仅在 `missingBlobs` 列出缺失的 SHA-256；若全命中则为空列表并立即开始执行。
  - 若节点因资源不足/槽满/环境不匹配拒单，发送 `worker.job_rejected`（含 `jobId`, `retryable: true`, `reason`），中央立即改派其他节点。

**授权 HTTP Blob Pull（Worker -> Central，`GET /api/worker/jobs/{jobId}/blobs/{sha256}`）**：
替代原 WebSocket 二进制分片帧，所有控制面保持纯 JSON 文本帧，缺失的内容寻址 Blob 由 Worker 直接通过标准 HTTP GET 拉取：
- **请求头**：携带与 WS 握手一致的 `X-User-UUID` 与 `X-Node-Name`；
- **服务端校验**：中央校验节点归属与在线态，并通过 `JobDispatcher.isBlobAllowedForWorker(jobId, workerNodeId, sha256)` 严格验证该 `sha256` 属于当前派发给此节点的在途作业 manifest（否则返回 `403`），随后流式返回 `application/octet-stream` 原始字节（无 Base64 膨胀，利用 HTTP/TCP 原生背压）；
- **从属校验落盘**：`WorkerEngine` 收到字节后经 `BlobCache.putVerified(sha256, bytes)`（底层委托共享 `ContentAddressedStore`）校验 SHA-256 一致性并原子落盘至 `blobs/<2hex>/<sha256>`，随后进入编译执行阶段。内置 `central` 节点直接通过进程内回退读 `SourceStore`，零网络传输。

##### D. 进度、日志、结果与取消

**`worker.job_progress`（Worker -> Central，节流每 1~2 秒或阶段变更时发送）**：
```json
{
  "type": "worker.job_progress",
  "ts": "2026-12-03T16:01:05Z",
  "jobId": "d1000000-0000-4000-8000-000000000001",
  "phase": "COMPILING",
  "logOffset": 0,
  "logChunk": "Building Impl.Config.NormalSphereClosure\n"
}
```

**`worker.job_result`（Worker -> Central，终态回执）**：
以 `(jobId, attempt)` 围栏精确校验归属与防乱序覆盖（移除无意义的 `sourceTreeHash` 回声字段）：
```json
{
  "type": "worker.job_result",
  "ts": "2026-12-03T16:01:16Z",
  "jobId": "d1000000-0000-4000-8000-000000000001",
  "attempt": 1,
  "kind": "ACCEPTANCE",
  "state": "PASSED",
  "exitCode": 0,
  "runtimeEnvHash": "3f9a...c210",
  "auditPassed": true,
  "auditedDeclarations": 1482,
  "buildSeedUsed": true,
  "oomKilled": false,
  "retryable": false,
  "durationMs": 14230,
  "reason": null,
  "prepareMs": 1200,
  "buildMs": 10500,
  "auditMs": 2530
}
```

**`central.job_cancel`（Central -> Worker）与 `worker.cancel_ack`（Worker -> Central）**：
```json
{ "type": "central.job_cancel", "ts": "2026-12-03T16:02:00Z", "jobId": "...", "reason": "Session given up" }
{ "type": "worker.cancel_ack", "ts": "2026-12-03T16:02:01Z", "jobId": "...", "state": "CANCELLED" }
```

#### 3) 断线恢复与幂等保证
- Worker 进程与执行中的 cgroup 子进程解耦：短暂网络抖动（如 10 秒断网）**不会中止**节点正在编译的 Lean 作业；重连后通过 `worker.hello.runningJobs` 重新对齐状态并续传剩余日志与结果。
- 仅当节点离线超过 `workerHeartbeatTimeoutSeconds`（默认 45 秒）且未重连，中央才将在该节点上的未完成作业标记为 `RESOURCE_FAILED` 并递增 `attempt` 按 `maxDiagnosticRetries` 自动重排至其他健康节点；若原节点随后重连并上报旧 `(jobId, attempt)`，中央直接丢弃陈旧结果并返回 `central.job_cancel` 清理孤儿任务，绝不重复发布。

---

## 7. 核心子系统设计细则

### 7.1 分项目内容寻址对象库、PG 虚拟叠加工作区与 Lean-Only 验收发布

1. **项目初始化（`ProjectService.createProject`）**：管理员通过 `POST /api/admin/projects` 创建项目时，生成或校验标准化固定目录结构：`OVERVIEW.md`、`lean-toolchain`、`lakefile.toml`（固定 5 个库：`Specs`、`Targets`、`Impl`、`Main`（`srcDir="src"`）及 `Test`（`srcDir="test"`））、`lake-manifest.json`、`docs/`、`src/Specs/Basic.lean`、`src/Main.lean`、`test/Test.lean`、`test/Test/AxiomAudit.lean`。全部文件内容经共享 `ContentAddressedStore` 按单文件 SHA-256 去重写入全局共享 `dataDir/objects/<ab>/<sha256>`，并在 PostgreSQL `revisions.manifest_json` 写入 `Revision #1` 与唯一创世卡 `GENESIS`（**中央磁盘不落地任何 `mainline/`、`workspaces/` 或 `revisions/*.json` 目录**）。
2. **虚拟叠加工作区与写入边界（`WorkspaceManager` + `session_files`）**：
   - 创建会话时在 PG 事务（`Projects.selectForUpdate`）内完成唯一认领与路径互斥校验，随后仅在 `session_files` 表写入缺失的 `src/Impl/...`、`src/Specs/...` 与 `notes/<Code>.tex` 占位模板对象指针，**零全量文件拷贝**。
   - 读写/列目录/替换/删除全部基于「`baseRevision` 的 `manifest_json` + `session_files` 叠加层」实时合成；写入内容先落盘全局不可变对象库 `dataDir/objects/<ab>/<sha256>`（原子落盘去重），再 upsert `session_files` 行；`SessionLifecycleService` 在完成/放弃/超时/回滚时只需删除对应 `session_files` 行，彻底消除磁盘空间泄露与符号链接逃逸风险。
   - **工作区写入边界与安全防护**：写/改/删强制校验路径命中 `card.ownedPaths` 或 `scratch/`（`src/Impl/` 与 `src/Specs/` 仅允许 `.lean` 文件），严禁修改 `protectedPaths` 及锁定目录 `src/Targets/`；`src/Specs/` 仅允许 `kind == CardKind.SPEC` 的卡片修改其独占声明的 `src/Specs/*.lean` 文件，其余卡片写入 `src/Specs/` 一律返回 `403`。`SourceChecks` 在屏蔽 Lean 注释与字符串时正确区分标识符素号 `x'` 与单行字符字面量 `'a'`/`'\''`，防止以带撇标识符绕过禁用词扫描；`SourceStore`/`BlobCache` 严格校验 64 位十六进制 SHA-256；`FileUtils.deleteRecursivelySafe` 基于 `NOFOLLOW_LINKS` 安全删除目录与符号链接本身；面板只读/监控/SSE 路由统一执行 `publicDashboardRead` 鉴权，静态文件采用规范路径前缀防护，SVG 预览附带 `X-Content-Type-Options: nosniff` 与沙箱 `Content-Security-Policy`。
3. **四项自治机制闭环（`CardSplitService`）**：
   - **目标与实现解耦 + 笔记约束**：每张标准/终极卡绑定主线锁定文件 `src/Targets/<Code>.lean`（因会话写边界彻底禁写 `src/Targets/**`，无需冗余 `card.targetSha256` 校验）；普通卡实现代码统一放在语义化命名 `src/Impl/...` 下，而 `SPEC` 定义卡交付独占 `src/Specs/*.lean`（及可选辅助 `src/Impl/` 良定义性证明），并与个人数学笔记 `notes/<Code>.tex`（`requireCardNotes=true` 时提交验收校验非空）同属卡片所有区。
   - **创世 `GENESIS` → 前置 `SPEC` 定义卡（可选） → 终极卡 `TERMINAL`**：`GENESIS` 会话无目标锁定文件，在阅读 `OVERVIEW.md` / `docs/` 后，既可直接通过 `/submit_terminal` 提交 `src/Targets/TERMINAL.lean` 与 `Specs/`，也可先调用 `/split` 拆出 `kind == SPEC` 的前置定义卡 DAG 分治复杂定义与良定义性证明（`SPEC` 卡全部 `COMPLETED` 后 `GENESIS` 自动恢复 `READY` 再提交 `TERMINAL`）；`TERMINAL_TYPECHECK` 预检通过后创建 `TERMINAL` 卡（`requireTerminalApproval=true` 时初始为 `PENDING_APPROVAL`，需具备 `canApproveTerminal` 或 `ADMIN` 在审阅全量目标与 `Specs/` 代码后批准为 `READY`）并完结 `GENESIS`。当 `TERMINAL` 卡最终通过正式验收时，所属项目自动流转为 `COMPLETED`。
   - **单汇点 DAG 拆卡（`CardGraphValidator`）**：子卡数量受 `maxChildrenPerSplit`（默认 `32`）、深度受 `maxSplitDepth`（默认 `10`）约束；同层并发未完成兄弟卡在 `src/Impl/` 上互斥；诱导子图 `G_split` 保证全图无环、全部新增子卡均存在有向路径抵达被拆父卡且唯一出度为 0 的汇点即父卡；临时 `stubFiles` 随 `SPLIT_TYPECHECK` 丢弃，绝不入主线。
   - **结构化放弃与连续「命题错误」回滚**：`giveup` 支持 `INVALID_STATEMENT`（强制 ≥20 字符 `evidence`）；默认 `deduplicateInvalidBySameUser=false`（允许同用户不同独立 AI 会话独立累计）；达到 `invalidStatementThreshold`（默认 `3`）时，由 `CardSplitService` 在 PG 事务（`Projects.selectForUpdate`）内递归撤回生成该卡的那一次 `split`（将未完成子孙卡与会话置为 `ROLLED_BACK`，清空对应 `session_files`，**保留主线中已 `COMPLETED` 的并发兄弟卡及实现模块**，提交新 Revision 清理被回滚卡对应的 `src/Targets/<Code>.lean` 并重建 `src/Main.lean` 与 `AxiomAudit.lean`，汇总证据写入父卡 `card_feedbacks` 恢复父卡状态）；终极卡触发时按 `autoRollbackGenesis` 转 `NEEDS_HUMAN_REVIEW` 或重开 `GENESIS`。
4. **虚拟候选叠加、Lean-Only 清单裁剪与原子发布（`JobService`）**：
   - `POST /work/session/{id}/finish` 在内存将 `session_files` 叠加至当前最新主线清单（自动忽略 `scratch/` 与自动生成文件，校验无同 ownedPath 冲突），重建 `src/Main.lean`、`test/Test.lean`、`test/Test/AxiomAudit.lean`，再经 `SourceStore.filterLeanBuildFiles` 仅保留 **Lean 编译必需文件**（`lean-toolchain`, `lakefile.toml`, `lake-manifest.json`, `src/**`, `test/**`，剔除 `docs/*.pdf`、`OVERVIEW.md`、`notes/*.tex`）写入 `jobs.manifest_json` 派发至算力节点。
   - 当管理员更新 `OVERVIEW.md` 或 `docs/` 时，发布的 Revision 标记 `lean_changed = false`，**不推进 `projects.head_lean_revision_seq`**；因此仅当主线发生真实 Lean 代码变更（`head_lean_revision_seq` 前进）时，正在验收的作业才在 `onJobFinished` 触发自动 rebase（最多 `maxRebaseAttempts = 3` 次）。
   - 验收节点通过 `lake build Main Test` + `lake build Targets.<Mod>` + `lake env lean test/Test/AxiomAudit.lean`（仅对 `JobPhase.AXIOM_AUDIT` 阶段输出执行公理扫描）后，中央以 `(jobId, attempt)` 围栏校验归属并在单个 PG 事务内执行行锁发布：将完整变更（含 `notes/<Code>.tex`）合入最新主线发布新 Revision、清空 `session_files`、更新卡片 `COMPLETED`（`TERMINAL` 同步标记项目 `COMPLETED`）并广播 `project_changed` + `jobs_changed` SSE 事件。

### 7.2 多版本 Lean 工具链自动供给（`ToolchainManager` & `JobDispatcher`）、共享 `WorkerEngine` 与资源隔离

1. **分项目运行环境哈希与自动供给**：
   - 中央根据每个项目主线的 **`lean-toolchain` + `lakefile.toml` 中的 `[[require]]` 外部依赖块 + `lake-manifest.json` 中的 `"packages"` 规范化列表** 计算确定性 `runtimeEnvHash`（自动忽略项目 `name`、`version`、`defaultTargets`、`[[lean_lib]]`、`srcDir` 及 manifest 根项目 `"name"`），使得相同 Lean 版本与相同外部依赖的不同项目直接复用同一环境而不重复下载；`BuildSeedCache` 则直接基于 `manifest["lean-toolchain"]`、`manifest["lakefile.toml"]`、`manifest["lake-manifest.json"]` 与 `runtimeEnvHash` 计算兼容键 `compatibilityKey` 隔离 `.lake/build` 缓存。
   - 从属节点与中央内置 `central` 节点共用同一套 **`WorkerEngine`**（`CentralLocalExecutor` 与 `WorkerWsClient` 均为极薄传输适配层，消除重复执行逻辑）。启动时扫描本地 `toolchainsDir` 与 `packagesDir`，上报 `readyEnvs`、`preparingEnvs`、`failedEnvs`、`envVersions`。当收到 `central.welcome.requiredEnvs` 或 `central.prepare_runtime`（且 `autoProvision=true`）时，优先匹配 `offlineLocalToolchains`（按精准字符串、去掉前缀或通配 `*`）或在完全隔离的 `toolchains/<sanitized>/` 目录从镜像下载解压 Lean Release 并准备 `packages/<envHash>/` 依赖（含 `lake-manifest.json` 外部包时执行 `lake env true` 物化锁定包，否则含 `[[require]]` 时执行 `lake update --keep-toolchain` 解析依赖；检测到 `mathlib` 依赖或 `.lake/packages/mathlib` 时自动执行 `lake exe cache get` 拉取预编译 `.olean` 缓存），命令均隔离置空 `ELAN_HOME` 并重定向 `XDG_CACHE_HOME` 至 `packagesRoot/.cache`，默认 `packageDownloadTimeoutSeconds = 1800`，**严禁污染宿主机 `~/.elan` / `~/.lake` / `~/.cache`**。
   - **工作区依赖注入（`ToolchainManager.linkOrCopyPackagesFromRoot`）**：在作业临时目录链接 `.lake/packages/*` 的同时，若缺少 `lake-manifest.json` 而 `packages/<envHash>/lake-manifest.json` 存在，则补充拷贝该 manifest（不覆盖已有 manifest），保证离线复用 `.olean` 缓存而不触发重解析。
2. **环境感知的执行隔离与引用计数暖缓存（`BuildSeedCache`）**：
   - `LeanExecutor` 根据 `assign.runtimeEnvHash` 与 `assign.leanToolchain` 精选对应版本的 `lean`/`lake` 二进制注入子进程 `PATH` 最前，并按 `runtimeEnvHash` 与诊断/验收用途隔离 `BuildSeedCache` 诊断暖缓存与验收 Verified Seed。
   - `BuildSeedCache` 引入 **分池同步锁 + 活跃拷贝计数跳过驱逐机制**：`restoreSeed` 期间递增目标目录活跃计数，`pruneDir` 跳过正在被拷贝的目录并在下次保存且计数归零后安全回收，彻底根除高并发多槽读/删 `.olean` 竞态；且恢复拷贝后先清理已删 `Impl`/`Targets` 模块残留 `.olean`，每次仍执行内容 trace 的 `lake build` 与 `AxiomAudit.lean`。
   - 支持 `allowSorryPaths` 在 `SPLIT_TYPECHECK` / `TERMINAL_TYPECHECK` 时仅对临时 `stubFiles` 豁免 `sorry` 词法检测，而对其 `src/Targets/*.lean` 与 `src/Specs/**` 严格禁含禁用词。
3. **Linux cgroup v2 与防 OOM（`CgroupGuard`）**：
   - 生产环境使用缓存探测后的 `systemd-run --user`（传递 `--working-directory` 与 `--setenv`，限制 `MemoryMax`、`MemorySwapMax=0`、`TasksMax=4096`、`RuntimeMaxSec`）并可选结合 `bwrap --unshare-net` 绑定作业目录、工具链与依赖只读挂载；若检测到 `oom_kill` 或退出码 `137`，回传 `RESOURCE_FAILED` (`retryable=true`) 触发自动重排。

### 7.3 统一调度器（`JobDispatcher`）、零节点排队告警与超时豁免（`SessionLifecycleService`）

- **统一作业调度与安全围栏**：基于单表 `jobs` 按 `priority DESC, created_at ASC` 调度（`ACCEPTANCE=100 > SPLIT_TYPECHECK/TERMINAL_TYPECHECK=50 > CHECK/LEAN=10`，同级严格 FIFO）；仅向满足 `online && enabled && runtimeEnvHash in live.readyEnvs && freeSlots.isNotEmpty()` 且角色匹配（`allowAcceptance` / `allowDiagnostic`）的节点派单。内置 `central` 执行器通过进程内 `CentralLocalExecutor`（使用异步 `Channel<WorkerFrame>` 队列包装传输无关的 `WorkerEngine`，彻底消除同步重入与 `isLocal`/`yield()` 特判）直连 `JobDispatcher` 与 `SourceStore`（无需绑定用户、无需 WebSocket 与 Blob 传输），且在调度普通诊断时若启用 `preferRemoteForDiagnostic` 并存在空闲远程诊断节点则优先派往远程节点；`TelemetryStore`、`Monitor` 与 `OperationsQueryService` 全部使用内置 `central` 的真实 `WorkerNodeId` UUID（并带 `isBuiltinCentral=true`），彻底消除虚构节点与监控重影。中央启动时自动回收上次异常退出遗留的在途作业，Worker 断线/心跳超时/删除时立即 `handleWorkerDisconnected` 触发重试或失败，并设 30s `DISPATCHING` ACK 超时、`(jobId, attempt)` 结果围栏核验、在途作业授权 HTTP Blob Pull（`activeJobBlobs` 白名单校验 + `BlobCache.putVerified` SHA-256 校验）、单日志 32 MiB 上限、`JobLogStore` UTF-8 多字节边界对齐分片读与 Worker 断线重连后待回传结果队列。
- **零在线算力节点安全排队**：当无匹配算力节点在线时，`check`（`LEAN`/`CHECK`）、`finish`、`split`、`submit_terminal` 均安全落库 `jobs`（`QUEUED`）返回 `202` 并在响应中附带 `warning`；`GET /api/operations` 的 `warnings` 实时汇总缺节点/供给中提示；待匹配 Worker 上线或工具链供给就绪并上报 `worker.runtime_ready` 后自动恢复派单。
- **活跃作业会话超时豁免**：`SessionLifecycleService.sweepExpiredSessions()` 除豁免 `REVIEW` 状态外，同步豁免在统一 `jobs` 表存在任意活跃作业（`QUEUED`/`DISPATCHING`/`RUNNING`，覆盖 `LEAN`/`CHECK`/`SPLIT_TYPECHECK`/`TERMINAL_TYPECHECK`/`ACCEPTANCE`）的会话不被不活动超时清理。

### 7.4 个人工作区 ZIP 包与 `voirilean.py` 限时设计

内置 `scripts/voirilean.py`（零依赖 Python 3 标准库，附 `scripts/vl.sh` 与 `scripts/vl.ps1`）自动加载 `.voirilean/credentials.json` 与 `.voirilean/session.json`：

| CLI 命令（`./scripts/vl.sh ...`） | 调用接口与说明 |
| --- | --- |
| `doctor`（别名 `whoami`） | `GET /work/me` —— 启动必跑自检：校验连接与凭据、账号能力、可续接活跃会话及项目列表 |
| `projects` | `GET /work/projects` —— 列出可用项目 |
| `docs [dir] [--project SLUG] [--non-recursive]` | `GET /work/project/{id}/docs` —— 无会话浏览 `OVERVIEW.md`、`docs/`、`Specs/`、`Targets/` |
| `doc <path> [--project SLUG] [--start 1] [--end 200]` | `GET /work/project/{id}/doc` —— 无会话行切片读取文本文件（二进制文件会提示改用 `download`） |
| `download <path> [--project SLUG] [--out LOCAL]` | `GET /work/project/{id}/doc/download` —— 下载项目主线二进制/PDF 论文至 `downloads/` 本地阅读 |
| `cards [--project SLUG] [--status ...] [--ready] [--q KEY]` | `GET /work/card/list` —— 筛选项目任务卡 |
| `card <cardIdOrCode> [--project SLUG]` | `GET /work/card/{id}` —— 读取详情、锁定目标、笔记与 `feedbacks` |
| `create-card --spec-file <card.json> [--project SLUG]` | `POST /work/cards` —— 拥有 `canCreateCard` 时自主建卡 |
| `start <cardIdOrCode> [--project SLUG]` | `POST /work/session` —— 领卡并写入 `.voirilean/session.json` |
| `heartbeat` / `status` / `refresh` | 续期 / 状态轮询（含统一 `jobs` 列表） / 从主线刷新非拥有虚拟文件 |
| `split --spec-file <split.json> [--wait] [--timeout S]` | `POST /work/session/{id}/split` —— 提交单汇 DAG 子卡与临时桩预检（返回 `typecheckJobId`） |
| `submit-terminal --spec-file <term.json> [--wait] [--timeout S]` | `POST /work/session/{id}/submit_terminal` —— `GENESIS` 提交终极卡（返回 `typecheckJobId`） |
| `giveup [--category INVALID_STATEMENT\|TOO_HARD\|NEED_SPLIT\|OTHER] --reason "..." [--evidence "..."]` | `POST /work/session/{id}/giveup` —— 结构化放弃并触发回滚检测 |
| `check [--kind LEAN\|CHECK\|SOURCE] [--path FILE] [--wait] [--timeout S]` | `POST /work/session/{id}/check` —— `SOURCE` 同步返回结果（`200`）；`LEAN`/`CHECK` 异步返回 `jobId`（`202`） |
| `finish --review-file <path> [--wait] [--timeout S]` | `POST /work/session/{id}/finish` —— 提交正式验收（返回 `jobId`） |
| `ls` / `read` / `write` / `delete` / `replace` | 虚拟工作区文件操作（修改 `src/Targets/**` 等由服务端返回 `403`） |
| `log --job <id> [--follow] [--timeout S]` | 统一按字节偏移分页/跟踪任意作业日志 |

- **单卡任务边界（One Session = One Card）与多会话并发隔离**：`AGENTS.md` / `CLAUDE.md` / `GEMINI.md` 与四大 `SKILL.md` 明确约定：**每次接到“领取并完成一个任务”指令时，始终领取一张新的 `READY` 卡片，严禁擅自接管同账号下的其他 `activeSessions`（除非用户明确给出 `--session <ID>`）**；遇到大型/多引理卡或复杂定义 `GENESIS` 时鼓励主动调用 `vl.sh split` 拆为单汇点子卡 DAG；一旦所领卡片达成任一终态（`finish` PASSED / `split` PASSED / `submit-terminal` PASSED / `giveup`），立即向用户汇报并硬停止，严禁自己认领拆出的子卡或第二张卡。`voirilean.py` 所有会话子命令均支持 `--session <ID>` 与 `VOIRILEAN_SESSION` 环境变量，路径中的 `sessionId`/`jobId` 统一 URL 编码，`session.json` 写入与 `download` 64 KiB 分块下载均采用临时文件 + `os.replace` 原子落盘；`docs --non-recursive`、`create-card` 读取 JSON 内 `projectId`、同步 `check --kind SOURCE` 失败非零退出，以及 `stream_job_log` 瞬断退避重试与自适应轮询间隔均已内置。
- **限时等待约定**：`check --wait` 默认 `--timeout 600`（硬上限 `1800s`）；`finish --wait`、`split --wait`、`submit-terminal --wait` 与 `log --job --follow` 默认 `--timeout 1200`（硬上限 `3600s`）。超时（`<=0` 报错，超过硬上限自动截断并在 `stderr` 提示）到达时 **不取消服务端后台作业**，打印 `jobId` 与恢复命令并以退出码 **`124`** 退出。

---

## 8. 面板前端复用与适配方案（`frontend/`）

以 React + TypeScript 面板（5 大观测视图 + 节点管理 + 系统管理）承载多项目自主形式化全链路可视化，全面采用 `camelCase` API、SPA 无刷新路由、`React.lazy` + `<Suspense>` 全页按需拆包与类型化 SSE 实时驱动：

- **模块化基础层与共享 Hooks（`navigation.ts`, `format.ts`, `domain.ts`, `browser.ts`, `api.ts`, `useSseEvents.ts`, `useSnapshot.ts`）**：
  - `navigation.ts` 统一维护页面定义、URL 路径/查询串解析与 `replaceQueryParams`（消除 `DashboardPages` 与 `QueueMetrics` 循环引用）；`format.ts` 集中提供时长/时间/字节数/路径格式化；`domain.ts` 统一声明 `CARD_STATUS_META`、状态中文名、分组与作业/会话阶段映射；`browser.ts` 提供剪贴板回退复制与 Blob 下载；
  - `api.ts` 收敛为单一 `rawRequest` 核心，原生支持 `AbortSignal`、`FormData`、HTTP `204`/`304` 以及登录失效判定（仅 `401 && subStatus !== 1003` 触发全局登出事件）；`schema.ts` 集中定义全部后端 DTO（含 `Leaderboard*` 与 `AdminUserView extends UserDto`）；
  - `useSseEvents.ts` 统一封装 `/api/events` SSE 订阅、`visibilitychange` 后台节流恢复、防抖合并刷新、`authVersion` 重连、`AbortController` 防竞态及高层资源加载 Hook **`useSseResource<T>`**（供 `OperationsPanel`、`DashboardPages`、`QueueMetrics` 复用）；`useSnapshot.ts` 仅在「项目情况」页挂载并自动清理离页陈旧快照，同时提供按需 `useModuleDetails`。
- **共享 UI 基元（`FormControls.tsx`, `Modal.tsx`, `CodeViewer.tsx`, `admin/ProjectPolicyFields.tsx`）与去遗留清理（`scope.ts`, `TaskHolders.tsx`, `math.ts`）**：
  - `FormControls.tsx` 提供统一深青主题样式化的原生语义控件封装 **`VlSelect`** 与 **`VlCheckbox`**（无手写弹出层定位与状态机负担）；`Modal.tsx` 统一模态框外壳与 ESC/遮罩关闭；`CodeViewer.tsx` 抽离可复用的代码查看器、`CopyButton` 与 `FileImportButton`；`admin/ProjectPolicyFields.tsx` 统一新建项目与项目设置的 7 项自治策略表单；
  - 清除 `scope.ts` 中基于中文 `evidence` 魔术字判断、`campaign`/`horizon`/`P00` 遗留逻辑及冗余死字段，直接依据 `CardStatus`/`CardKind` 分类；`TaskHolders.tsx` 直接展示 Voirilean 在线用户、会话状态与到期时间；`math.ts` 使用通用 `VLMATHTOKEN` 占位符并以粘性正则（`BLANK_LINE_RE`/`TEX_COMMAND_RE`）与数组拼接消除 `renderTexFragment` 的 $O(N^2)$ 切片拷贝；
  - `styles.css` / `graph.css` / `dashboard-pages.css` 补齐 `pending_approval`/`needs_human_review`/`rolled_back`/`archived`/`ready` 全状态节点/图例/徽章样式、浅色纸张风格 `.inspector-approval-card`、独立 `.vl-btn.danger`、规范化 `.project-*`/`.vl-project-*` 命名、清理死样式与 `operations-viewport` 滚动陷阱，并修复移动端 7 页签侧栏横向滚动。
- **薄壳路由（`App.tsx`）与全页代码分割**：
  - `App.tsx` 仅保留全局鉴权/导航/侧栏外壳，全部 7 个页面（`ProjectPage`, `OperationsPanel`, `DashboardPages`, `QueueMetrics`, `Leaderboard`, `WorkerManager`, `AdminPanel`）及 `GraphView` / `DocumentViewer` 均通过 `React.lazy` + `<Suspense>` 按需分块加载（生产构建 `NODE_ENV=production`，零 `development.js` 与 `dist/monitor/`）；
  - 统一提供 SPA `navigate` 回调与浏览器 `popstate` / URL 查询参数同步；退出登录时若停留在 `admin`/`workers` 自动切回 `project`；冷启动等待 `projectsLoaded` 后仅发起单次快照请求。
- **「项目情况」与独立侧栏检视器（`ProjectPage.tsx`, `InspectorPanel.tsx`, `GraphView.tsx`, `graph-layout.ts`, `DocumentViewer.tsx`）**：
  - 项目切换 **`VlSelect`** 与视图/搜索/状态筛选本地状态均归属 `ProjectPage.tsx`，支持 `/?projectId=...&task=...` 与 `/?task=project:card` 深链接；维护 $O(1)$ `moduleById` 索引并将搜索词 `query` 与 `baseGraph` 解耦；提供 **「全项目计划」** 按钮直连 `GET /api/project/overview` 打开 `OVERVIEW.md`，底部「项目说明」链接指向 `https://github.com/CyanTachyon/Voirilean`；
  - `GraphView.tsx` 对齐全 `NodeStatus` 与 `CARD_STATUS_META`，通过轻量同步 Dagre `computeGraphLayout`（`graph-layout.ts`，移除独立 Web Worker 与 LRU 缓存）按拓扑变化重排并复用 React Flow 原生 `<Controls showInteractive={false} />`；`DocumentViewer.tsx` 使用单次 `DOMPurify.sanitize`、支持 `ETag`/`304`，并在同文件行号跳转时复用已加载内容避免闪白；
  - `InspectorPanel.tsx` 内置按 `resetKey` 自动复位的 `ViewBoundary`，展示 `targetPath` 锁定目标、语义化 `src/Impl/` 交付文件、KaTeX 渲染的 `notes/<Code>.tex`、`createdBySplitId` / `invalidStatementStreak`、历史 `feedbacks` 及浅色风格终极卡行内「审批通过 / 驳回并退回 GENESIS」操作（切卡自动重置表单态）。
- **算力节点、服务器与统一队列/性能观测（`WorkerManager.tsx`, `OperationsPanel.tsx`, `DashboardPages.tsx`, `QueueMetrics.tsx`, `PerformanceDetails.tsx`）**：
  - `OperationsPanel.tsx` 通过 `useSseResource` 订阅 `jobs_changed`/`workers_changed`，单请求直连 `GET /api/operations` 展示告警、按严格 FIFO 排序的排队队列与「领取中的任务」；右上角提供项目筛选 **`VlSelect`**，且**仅在「领取中的任务」卡片上展示管理员 `强制 Giveup` 按钮**；
  - `DashboardPages.tsx`（服务器监控页）通过 `useSseResource` 刷新并使用服务端 `shown.now` 计算过期判定，对齐真实 `WorkerNodeId` UUID（识别 `isBuiltinCentral`）、展示 CPU/内存/磁盘历史曲线与 `DISPATCHING`/`RUNNING` 作业及 `idleClaims`；
  - `QueueMetrics.tsx` 与 `PerformanceDetails.tsx` 共用单个合并接口 `GET /api/queue-metrics` 展示队列分位、实测 `prepareMs`/`buildMs`/`auditMs` 分阶段耗时、慢作业榜与节点吞吐；
  - `WorkerManager.tsx` 将系统内置 **`中央服务器 (central)`** 纳入统一管理（以 `focusedSlotWorkerId` 防止 SSE 刷新覆盖正在输入的槽位数值），提供可选目标项目 **`VlSelect`** 检查 `runtimeMatched`，按 Lean 工具链版本对 `readyEnvs` 聚合去重展示并支持手动 `POST /api/workers/{id}/provision`。
- **协作者榜单（`Leaderboard.tsx`）**：通过 `useSseEvents` 实时联动并请求 `GET /api/leaderboard` 汇总 `COMPLETED` / `DESIGN` 卡片统计（默认 **`全部项目`**），点击协作者行后通过 `GET /api/leaderboard/{userId}/tasks` 懒加载并分页展示已完成卡片清单（SPA 跳转对应项目任务卡）。
- **模块化管理员控制台与「项目文件」浏览器（`AdminPanel.tsx`, `admin/*`, `ProjectDocsDrive.tsx`）**：
  - `AdminPanel.tsx` 拆分为薄壳容器与 9 个独立子组件（`admin/ProjectListView.tsx`, `CreateProjectModal.tsx`, `ProjectSettingsTab.tsx`, `ProjectPolicyFields.tsx`, `ApprovalReviewPanel.tsx`, `CardsTab.tsx`, `CreateCardModal.tsx`, `OverviewTab.tsx`, `UsersTab.tsx`），新建项目后自动同步设置表单、`UsersTab` 懒加载分页、`ApprovalReviewPanel` 带 `AbortController` 与错误提示；
  - 默认展示「项目列表」卡片网格（右上角 **`+ 新建项目`** 弹窗支持勾选 **`启用 Mathlib 依赖`** 与 `rev` Tag，以及折叠区编辑/导入自定义 **`lakefile.toml`** 模板与 **`lake-manifest.json`**）与「用户与权限」顶层 Tab；点击项目进入单项目四页签工作台：
    1. **`项目文件`**（`ProjectDocsDrive.tsx`）：支持 `AbortController` 防切文件竞态、未保存编辑切换确认与准确的 `onDragLeave` 边界判定；严格限定**仅 `docs/` 目录允许上传/拖拽上传、新建文档/文件夹、重命名、文本编辑保存与删除**，`docs/` 之外所有目录与 Lean 源码均保持只读保护；
    2. **`任务卡与审批`**（`CardsTab.tsx`, `ApprovalReviewPanel.tsx`, `CreateCardModal.tsx`）：使用轻量 `GET /api/projects/{id}/cards`；针对 `PENDING_APPROVAL` 与 `NEEDS_HUMAN_REVIEW` 卡片内置 **TCB 代码审阅面板**（拉取 `/api/cards/{id}/approval-context` 查看锁定契约、全部 `src/Specs/*.lean`、前置 `SPEC` 卡、`GENESIS` 审查摘要与 `feedbacks`）并支持 **`+ 创建独立任务卡`**；
    3. **`总纲 (OVERVIEW.md)`**（`OverviewTab.tsx`）：在线编辑与从本地导入 `.md` 保存；
    4. **`基本信息与自治策略`**（`ProjectSettingsTab.tsx`）：完整回显并编辑项目标题、状态、Toolchain 与 7 项自治参数。
  - 用户管理表（`UsersTab.tsx`）支持分页查看与在线切换每用户的 `canCreateCard`、`canSplitCard`、`canApproveTerminal` 能力开关与管理员角色。

---

## 9. 本地隔离测试体系与端到端验证方案

> 所有测试基础设施、PostgreSQL 容器数据、独立下载的 Lean 工具链、临时工作目录、测试代码与运行日志**全部隔离保存在 `Voirilean/test/` 目录内部**（已在 `.gitignore` 中忽略），严禁修改或污染宿主机全局环境（包括 `~/.elan`、`~/.lake`、全局 PostgreSQL 或 Docker 全局命名卷）。

### 9.1 `test/` 目录完整结构

```text
Voirilean/test/
├── docker-compose.yml                  # 独立 PostgreSQL 16 容器编排（本地 bind mount ./pgdata，端口 127.0.0.1:15432）
├── pgdata/                             # [运行时生成] PostgreSQL 数据卷目录，完全落在 test/ 内
├── toolchain/                          # [脚本自动下载] 独立 Lean 4 发行包解压目录（如 lean-4.16.0-darwin_aarch64/）
├── sample-lean-project/                # 纯 Lean 4 固定布局测试工程（src/{Main.lean,Specs,Targets,Impl}, test/{Test.lean,Test/AxiomAudit.lean}, notes/, docs/, OVERVIEW.md）
├── central/                            # 中央服务器测试 workDir（单文件 central.yaml + data/{objects,logs,local-worker}/，零 workspaces/mainline 目录）
├── worker-diag/                        # 1 号诊断从属节点（单文件 worker.yaml 配 offlineLocalToolchains 仅 allowDiagnostic）
├── worker-accept/                      # 2 号正式验收从属节点（单文件 worker.yaml 配 offlineLocalToolchains，管理员授权 allowAcceptance=true）
├── worker-unready/                     # 3 号离线/未匹配节点（autoProvision=false 且无本地工具链，验证 runtime_failed 与零派单）
├── downloaded-workspace/               # 从 /api/user/workspace.zip 解压的开箱即用 Agent 工作区
├── scripts/
│   ├── setup_env.sh                    # 启动 Docker Compose PG、下载 Lean 4 到 test/toolchain/、构建并冒烟测试 sample-lean-project
│   ├── UnitChecks.java                 # 核心模块单元测试（SourceChecks、FileUtils、ContentAddressedStore、BlobCache、CardGraphValidator、SourceStore、ConfigLoader、BuildSeedCache、LeanImportsGenerator、ToolchainManager、LeanSourceIndexer、TelemetryStore、JobLogStore、CgroupGuard）
│   ├── run_all_tests.py                # 端到端全功能自动化测试主脚本（覆盖 T1~T14，异常即停并自动清理子进程）
│   └── teardown_env.sh                 # 停止测试 JVM 进程并执行 docker compose down
└── logs/
    ├── central.log
    ├── worker-diag.log
    ├── worker-accept.log
    ├── worker-unready.log
    └── test-report.json                # 自动化测试详细断言与耗时报告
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
- `test/sample-lean-project/` 采用平台统一的固定 `src/`（含 `Main.lean`、`Specs/Basic.lean`）+ `test/`（含 `Test.lean`、`Test/AxiomAudit.lean`）+ `OVERVIEW.md` + `docs/` 结构；Worker 测试节点 `worker-diag` 与 `worker-accept` 在各自单文件 `worker.yaml` 的 `runtime.offlineLocalToolchains` 中指向 `test/toolchain/`，由中央通过 `central.prepare_runtime` 下发完成就绪绑定，而 `worker-unready` 设 `runtime.autoProvision=false` 且不配置本地工具链以验证失败回执 `worker.runtime_failed` 与零误派。
- `setup_env.sh` 会在独立临时目录 `test/tmp-smoke/` 内实测一次 `lake build Main` + `lake env lean test/Test/AxiomAudit.lean`，提前确认独立工具链在本机可正常编译并审计通过（随后删除 `test/tmp-smoke/`）。

### 9.4 全面测试矩阵（UnitChecks + T1 ~ T14）

| 用例组 | 覆盖子系统 | 实际验证检查点（均须全量 `[PASS]`） |
| --- | --- | --- |
| **UnitChecks** | `SourceChecks`、`FileUtils`、`ContentAddressedStore`、`BlobCache`、`CardGraphValidator`、`SourceStore`、`ConfigLoader`、`BuildSeedCache`、`LeanImportsGenerator`、`ToolchainManager`、`LeanSourceIndexer`、`TelemetryStore`、`JobLogStore`、`CgroupGuard` | 验证注释/字符串掩码屏蔽伪禁用词、Lean 带撇标识符 `x'`/`axiom'` 不绕过 `sorry` 扫描、Lean 插值字符串 `s!"{sorry}"` 内代码精确检出与字面量掩码；`normalizeRelativePath` 路径遍历拦截与 `deleteRecursivelySafe` 安全处理目录及悬空符号链接不穿透外部文件；`ContentAddressedStore` 写入/读取/去重与非法 SHA-256 拦截，以及 `BlobCache.putVerified` 校验回环与篡改摘要拦截；`CardGraphValidator` 单汇点诱导子图、`GENESIS -> SPEC` 规则、成环/孤儿拦截、目录前缀路径互斥与目标禁用词检验；`SourceStore.computeRuntimeEnvHashCanonical` 忽略项目名/`[[lean_lib]]` 计算环境哈希，以及 `SourceStore.isLeanBuildPath`/`filterLeanBuildFiles` 精准剔除 `docs/*.pdf`/`OVERVIEW.md`/`notes/*.tex`；`ConfigLoader` 单文件 `central.yaml`/`worker.yaml` 生成与回环加载；`BuildSeedCache` 基于 manifest 的 `compatibilityKey`、传统及 Lean 4.16 `.lake/build/lib/lean/` 过期 `.olean` 清理、诊断回退至 `verified` 种子及并发 `restoreSeed`+`saveSeed`/prune 引用计数安全；`LeanImportsGenerator` Mathlib 模板与 5 库 `[[lean_lib]]` 校验；`ToolchainManager` 外部依赖 / Mathlib 缓存识别与 `lake-manifest.json` 兜底复制；`LeanSourceIndexer.indexLeanCached` 按 `(path, sha256)` LRU 缓存命中；`TelemetryStore.downsampleHistory` 3 指标（CPU/内存/磁盘）分桶均值降采样；`JobLogStore.alignUtf8Bounds` 多字节 UTF-8 分片/尾读与未终态半字符边界对齐（零 `U+FFFD`）；`CgroupGuard.isSandboxedAvailable()` 默认 `SUBPROCESS` 模式返回 `false`。 |
| **T1** | 双模式启动、单文件配置、10 表建表与空项目首启 | `non_java17_rejected`、`missing_mode_rejected`、`first_run_central_config_generation`（验证生成单文件 `central.yaml`，不生成旧 `config.yaml`/`configs/`）、`first_run_worker_config_generation`（验证生成单文件 `worker.yaml`）、`migrate_creates_10_tables_and_partial_index`（核对全部 10 张表：`users`, `projects`, `cards`, `card_splits`, `card_feedbacks`, `worker_nodes`, `sessions`, `session_files`, `jobs`, `revisions` 与 `ux_sessions_active_card`，确认不存在旧 `diagnostics`/`acceptances`/`worker_runtimes` 表）、`central_startup_and_empty_projects`。 |
| **T2** | 用户注册、邀请码、JWT/UUID 失效、能力字段与 ZIP 工作区 | `auth_register_login_and_capabilities`（校验 `canCreateCard`/`canSplitCard`/`canApproveTerminal`、改密 JWT 失效、重置 UUID 拦截）、`workspace_zip_extracted_and_usable`（验证 `workspace.zip` 含 `skills/*/SKILL.md` 与 `templates/*.example.json`，并运行 `vl.sh doctor` 检验 `GET /work/me`）。 |
| **T3** | 多项目固定布局创建、依赖校验、项目文件与 `docs/` 非 Lean 变更边界、自主建卡 | `multiproject_creation_and_fixed_layout`（创建 `demo`/`proj2` 并自动生成 `GENESIS` 与固定目录；校验非法自定义 `lakefileToml` 缺库或损坏 `lakeManifestJson` 返回 `400`；验证 `GET /api/admin/projects/demo/files` 全目录只读/可写边界仅 `docs/` 标记 `owned=true`、`docs/` multipart 上传 PDF 二进制且不推进 `projects.head_lean_revision_seq`、`GET/DELETE /api/admin/projects/demo/docs`、`docs/rename`、`vl.sh doc` 对二进制返回 `400` 及 `vl.sh download` 字节一致下载）、`agent_create_card_rbac_and_locked_targets`（开关用户权限、`POST /work/cards` 自主建卡、`403`/`400` 边界检查与管理员 `force_close`）。 |
| **T4** | 多项目路径隔离、虚拟工作区零磁盘拷贝、锁定目标写保护与不活动超时清理 | `multiproject_path_isolation_on_claim`、`locked_target_write_guard_timeout_and_force_close`（验证 `vl.sh docs/doc/start/ls/read/write/replace/delete`、写 `src/Targets/*.lean` 返回 `403`、**确认中央磁盘零 `projects/*/mainline` 与 `projects/*/workspaces` 目录**、短超时清空 `session_files` 与 `giveup`）。 |
| **T5** | 从属节点工具链自动供给、角色/槽位权限与断线重连 | `worker_auto_provision_ready_and_failed_envs`（`worker-diag`/`worker-accept` 自动就绪 `readyEnvs`，`worker-unready` 上报 `worker.runtime_failed` 并记录于 `failedEnvs`）、`worker_roles_and_slots_rbac`（含断线重连恢复与 `GET /api/workers/{id}/runtimes` JSONB 视图校验）。 |
| **T6** | 同步 `SOURCE` 预检、真实 Lean 4.16.0 诊断、终态清单回收与暖缓存命中 | `diagnostic_source_and_lean_file`（`SOURCE` 同步返回 HTTP `200` 且 `jobId=null`；`LEAN` 失败与修复通过，校验终态作业自动清空 `jobs.manifest_json` 为 `{}` 且 `GET /work/session/{id}/job/{jobId}/log` 正常分页）、`diagnostic_check_cold_and_warm_seed`（`CHECK` 冷构建后第二次命中暖缓存 `buildSeedUsed=true`，`worker-unready` 零作业）。 |
| **T7** | 笔记校验、`CHECK`/验收公理审计拦截、目标防篡改与并发虚拟叠加合并 | `T7a_notes_and_T7b_axiom_audit_enforced`（缺 `notes/<Code>.tex` 拒收、`sorry` 拦截、`sorryAx` 同时在 `CHECK` 诊断与 `ACCEPTANCE` 验收中被 `AxiomAudit.lean` 检出并置 `auditPassed=false`/`state=FAILED`，且会话状态无撕裂读地流转为 `VALIDATION_FAILED`）、`T7c_tamper_rejected_T7d_T7e_merge_passed`（写锁定 Target 报 `403`、`C01`/`C02`/`C03` 并发提交 + `refresh` 叠加通过，验证 `POST /api/admin/jobs/{id}/cancel`）。 |
| **T8** | 多项目 `camelCase` 面板接口、未登录隐私脱敏、ETag 预检、SSE、SQL 实时榜单与生产构建校验 | `panel_multiproject_monitor_and_static_ok`（校验 `/api/projects`、`GET /api/projects/{id}/cards`、`/api/snapshot` 与 `ETag` 预检 `304`、`/api/task`、`/api/document`、`/api/operations`、`/api/leaderboard` 实时 SQL 聚合与 `/api/leaderboard/{userId}/tasks` 懒加载分页、`/api/monitor`、`/api/queue-metrics`；验证未登录请求下 `/api/monitor` 脱敏 `ip`/`hostname` 且 `/api/snapshot`、`/api/operations`、`/api/leaderboard` 均隐藏用户 `email`；验证 `frontend/dist` 生产产物不含 `monitor/` 与 `*development*` chunk）。 |
| **T9** | `GENESIS → submit_terminal → 审批 → TERMINAL` 完成项目终态 | `genesis_to_terminal_approval_and_project_completed`（禁止 `GENESIS` 调 `/finish`；`/submit_terminal` 触发 `TERMINAL_TYPECHECK` 通过后生成 `PENDING_APPROVAL` 终极卡；管理员 `/api/cards/TERMINAL/approve` 批准锁定后完成证明，`e2e-flow` 项目状态自动置为 `COMPLETED`）。 |
| **T10** | 单汇 DAG `split`、临时 `stubFiles` 丢弃与异常拆卡拦截 | `split_single_sink_dag_typecheck_and_non_persisted_stubs`（拒绝双汇/成环/`Specs/` 含 `sorry`；合法 2 子卡含 `stubFiles` 通过 `SPLIT_TYPECHECK` 后父卡转 `BLOCKED`、主线发布 `Specs/` 且 `stubFiles` 未写入主线）。 |
| **T11** | 连续 3 次 `INVALID_STATEMENT` 树形回滚并保留已完成兄弟卡 | `invalid_statement_rollback_preserves_completed_siblings`（要求 ≥20 字符 `evidence`；子卡 A 先 `finish` 通过进入主线；兄弟子卡 B 由同用户不同会话连续 3 次报 `INVALID_STATEMENT` 后自动触发回滚，B 标 `ROLLED_BACK`、父卡 `SINK` 恢复 `READY` 且 `SINK` 目标保留、已完成子卡 A 及其 `src/Impl/` 实现完好保留在主线）。 |
| **T12** | 零算力节点排队告警、Lean-only 排队清单、活跃诊断免超时与 CLI 限时 `124` 退出 | `zero_worker_queue_warning_and_cli_exit_124`（下线全部 Worker 后提交 `CHECK`，校验排队中 `jobs.manifest_json` 含 `lean-toolchain`/`src/Impl/` 且严格剔除 `docs/keep.pdf` 与 `OVERVIEW.md`，响应附带 `warning` 且 `/api/operations` 展示告警；活跃 `QUEUED` 诊断会话跳过 `inactivityTimeout` 不被超时清理；`vl.sh log --follow --timeout 2` 以退出码 `124` 退出且服务端作业未被取消）。 |
| **T13** | `GENESIS → SPEC` 前置定义拆卡、审批代码上下文与闭环 | `genesis_spec_split_and_approval_context`（`GENESIS` 拆出 `kind=SPEC` 前置定义卡 `D01` 并使用 `src/Specs/` 临时 `stubFiles` 通过 `SPLIT_TYPECHECK`；`D01` 仅允许修改自身独占 `src/Specs/Defs.lean`、完成后 `GENESIS` 自动恢复 `READY` 并引用 `Specs.Defs` 提交 `TERMINAL`；检验 `/api/cards/TERMINAL/approval-context` 返回完整 `targetFile`、`specFiles` 与 `specCards` 且 `/api/admin/projects/{id}/files` 含虚拟 `src/Targets/TERMINAL.lean`；批准并证明 `TERMINAL` 后项目流转为 `COMPLETED`）。 |
| **T14** | 中央内置执行器（共享 `WorkerEngine` 零远程 Worker 自动诊断）、真实 UUID 监控不重影、强制 Giveup 与零连接泄漏校验 | `builtin_central_executor_and_force_giveup`（全部远程 Worker 下线后开启内置 `central` 节点 4 项开关，自动接管并完成 T12 排队中的 `CHECK` 诊断；校验 `/api/workers` 中 `central` 为 `isBuiltinCentral=true`、`ownerUserId=null`、不可删除、非管理员禁止改配置；校验 `/api/monitor` 仅存在唯一 `isBuiltinCentral=true` 真实 UUID 服务器卡片且含真实物理内存/磁盘指标、`/api/queue-metrics` 仅汇总单个 `central` 节点；校验管理员调用 `/api/admin/sessions/{id}/force_close` 强制 Giveup 会话恢复卡片为 `READY`；末尾断言中央磁盘零实体检出目录且 `pg_stat_activity` 中 `idle in transaction` 连接数为 `0`）。 |

### 9.5 本地运行与清理命令

```sh
# 1. 初始化隔离环境（Docker Compose PostgreSQL + 下载独立 Lean 4.16.0 至 test/toolchain + 构建固定布局样本工程）
bash test/scripts/setup_env.sh

# 2. 运行核心模块单元测试（直接基于 voirilean.jar 运行，不污染主工程）
java -cp backend/build/libs/voirilean.jar test/scripts/UnitChecks.java

# 3. 运行 T1~T14 端到端全功能自动化测试（自动拉起/销毁测试中央与从属进程，输出 test/logs/test-report.json）
python3 test/scripts/run_all_tests.py

# 4. 清理测试容器与残留进程（追加 --purge-runtime 可清除 pgdata 与临时 workDir，保留 toolchain 缓存）
bash test/scripts/teardown_env.sh
```
