# Voirilean 详细架构与接口设计方案（PLAN）

> 本文档是 **Voirilean** 平台的最新完整架构与接口设计规范（已并入并吸收 [PLAN_ext.md](./PLAN_ext.md) 的多项目固定布局、工具链协同供给与四项自治形式化机制），始终与实际代码、数据库 Schema、前端面板和 `test/` 隔离测试保持完全一致。
>
> **定位说明**：Voirilean 是一套独立、全新的 Lean 4 多项目自主协作形式化验证平台，吸收 `deformation-quantization` 在 **固定 Lean 工具链校验、只读依赖共享、暖构建种子缓存、显式全项目公理审计、隔离工作区与三方合并验收、Linux cgroup 资源隔离** 上的工程实践，并演进出 **零配置固定 `src/` / `test/` 目录契约、中央协同多版本工具链自动供给、`Targets/` 锁定签名与语义化 `Impl/` 解耦、独立 `notes/<CardCode>.tex` 数学笔记，以及 `GENESIS → TERMINAL → 单汇 DAG split → 连续命题错误回滚` 自治闭环**。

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
   - 唯一状态与源码权威：连接 PostgreSQL，管理用户能力权限（`canCreateCard`/`canSplitCard`/`canApproveTerminal`）、多项目定义、任务卡、会话、诊断记录、正式验收、拆卡谱系/反馈、工具链供给状态、从属节点配置与分项目主线版本链。
   - 在 `dataDir/projects/<slug>/` 下通过全局去重内容寻址对象库（`dataDir/objects/`）与分项目版本清单维护中央主线源码与隔离工作区，固定采用 `OVERVIEW.md` + `docs/` + `notes/<CardCode>.tex` + `src/{Specs,Targets,Impl,Main.lean}` + `test/{Test.lean,Test/AxiomAudit.lean}` 目录契约。
   - 暴露三类网络入口：
     - `/work/**`：供 Agent 调用的 HTTP 工作接口（`X-User-UUID` 鉴权，含无会话项目级探索、自主建卡、单汇 DAG `split`、`submit_terminal` 与结构化 `giveup`）。
     - `/api/**` 与 `/`：供面板前端使用的 REST / SSE 接口（JWT 鉴权）以及静态 SPA 托管。
     - `/ws/worker`：供从属计算节点接入的双向 WebSocket 信道（`X-User-UUID` 鉴权，支持多版本 `readyLocks` 状态同步与 `central.prepare_runtime` 自动供给指令）。
2. **从属服务器（Worker Mode，Kotlin + Ktor Client）**
   - 无数据库依赖，仅凭配置文件中的中央服务器地址/端口与所属用户 UUID，通过 WebSocket 主动连接中央服务器。
   - 通过 `ToolchainManager` 在本地隔离 `toolchainsDir` 与 `packagesDir` 中维护按 `leanToolchain` / `runtimeLockSha256` 隔离的多版本 Lean/Lake 工具链、只读 `.lake/packages`、内容寻址 Blob 缓存与暖构建种子缓存，不触碰宿主机 `~/.elan`。
   - 按槽位与项目锁命中（`runtimeLockSha256 in readyLocks`）并发执行中央派发的 **普通/桩类型预检诊断（`LEAN` / `CHECK` / `SOURCE` / `SPLIT_TYPECHECK`）** 与 **正式验收（Acceptance）** 任务，通过 Linux `systemd-run --user` + cgroup v2（可选 `bubblewrap`）实施内存/进程/超时硬隔离，并持续上报主机资源指标与增量日志。
3. **数据库（PostgreSQL）**
   - 使用 Exposed + HikariCP 管理 **11 张表**：`users`、`projects`、`cards`、`card_splits`、`card_feedbacks`、`worker_nodes`、`worker_runtimes`、`sessions`、`diagnostics`、`acceptances`、`revisions`。
4. **面板前端（React + Bun）与个人工作区工具包**
   - 适配并扩展 React 面板前端（移除原 Bun 服务端，统一接入 Kotlin 中央 `/api/**`），支持多项目切换、`OVERVIEW.md`「全项目计划」预览、登录/注册、个人工作区 ZIP 下载、`GENESIS`/`TERMINAL` 审批与回滚历史展示、多锁算力节点监控与工具链供给控制。
   - 用户从面板下载预配置好个人 `workUuid` 与服务器地址的工作区 ZIP 包，解压后本地无需维护 Git 副本，Agent 直接通过随包脚本调用中央 `/work/**` 接口完成探索、证明、拆卡与验收全流程。

### 1.2 系统拓扑

```mermaid
flowchart LR
    subgraph Client["协作者本地 / Agent 环境"]
        Browser["浏览器（React 面板）"]
        Agent["AI Agent + 个人工作区 ZIP\n(AGENTS.md + voirilean.py + credentials.json)"]
    end

    subgraph Central["中央服务器 (voirilean.jar center)"]
        KtorHTTP["Ktor Netty\n/api/** · /work/** · /"]
        KtorWS["Ktor WebSocket Hub\n/ws/worker"]
        SourceStore["Multi-Project SourceStore\n(dataDir/objects, projects/<slug>/{mainline,workspaces})"]
        AutoEngine["Autonomy & Provision\n(CardSplit · SplitRollback · RuntimeProvisionManager)"]
        Dispatcher["JobDispatcher & SessionSweeper\n(按 project.runtimeLockSha256 匹配 readyLocks)"]
    end

    PG[("PostgreSQL (11 Tables)\nusers · projects · cards · card_splits\ncard_feedbacks · sessions · diagnostics\nacceptances · revisions · worker_nodes · worker_runtimes")]

    subgraph Workers["从属执行节点群 (voirilean.jar worker)"]
        W1["Worker A (诊断 / 类型预检)\n多版本 toolchains/ + packages/ · cgroup v2"]
        W2["Worker B (正式验收节点)\nVerified Seed · 全量构建 + 公理审计 + Target SHA 校验"]
    end

    Browser -->|"HTTPS / JWT + SSE"| KtorHTTP
    Agent -->|"HTTPS / X-User-UUID"| KtorHTTP
    KtorHTTP --> PG
    KtorHTTP --> SourceStore
    KtorHTTP --> AutoEngine
    AutoEngine --> Dispatcher
    Dispatcher --> PG
    Dispatcher <--> KtorWS
    W1 <-->|"WSS / X-User-UUID\n作业派发·prepare_runtime·增量Blob·日志"| KtorWS
    W2 <-->|"WSS / X-User-UUID\n候选树·全量验收·审计回执"| KtorWS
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
| **配置系统** | `Loader.mergeConfigs` 合并 `application.yaml` 与外部 `config.yaml`；`ConfigLoader` + `by config("xxx.yml", default)` 托管 `configs/*.yml`（`kaml` `@YamlComment` 自动生成带注释默认配置） | 完全沿用；按启动模式（`central` / `worker`）仅初始化与生成当前模式对应的 `configs/*.yml` |
| **数据库访问** | `SqlDao<T : Table>` 基类 + `newSuspendedTransaction(Dispatchers.IO, database)` + `SqlDatabase` 自动 Koin 注册与 `SchemaUtils.createMissingTablesAndColumns` + `WrapColumnType` + `Query.asSlice(begin, count)` | 完全沿用；所有主键/外键均封装为 `@JvmInline value class`（`UserId`、`CardId`、`SessionId` 等） |
| **统一响应格式** | `HttpStatus(code, message, subStatus)` + `Response<T>(code, subStatus, message, data)` + `finishCall(...)` 抛 `CallFinish` 由 `StatusPages` 捕获写出 | 所有 JSON HTTP 接口（`/api/**`、`/work/**`）统一使用 `Response<T>`；分页接口统一使用 `Slice<T>(totalSize, begin, count, list)` |
| **认证与密码** | `JwtAuth`（HMAC512 + BCrypt 2B cost=12 + `lastPasswordChange` 失效校验）+ `plugin/Authentication.kt` | 保留 JWT Bearer（面板 `/api/**`），新增 `auth-agent`（`X-User-UUID` 请求头，用于 `/work/**`） |
| **日志与终端** | `VoirileanLogger` + `LogbackAppender` + `ToConsoleHandler` + `ToFileHandler`（`logs/latest.log` 自动轮转压缩 `.zip` 与过期清理）+ JLine `Console` 交互命令树 | 完全沿用；保留 `about/clear/color/config/help/logger/stop`，补充 `user/worker/card` 管理命令 |
| **并发与停机** | `Locks<K>` + `ReentrantLock`（协程可重入锁）+ `Power.shutdown` 优雅停机钩子 | 完全沿用；增加实例目录文件锁（防止同目录双开）与停机时取消后台调度/优雅断开 Worker |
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
| `-workDir` / `--work-dir` | `.` | 工作目录，存放 `config.yaml`、`configs/`、`logs/` |
| `-dataDir` / `--data-dir` | `<workDir>/data` | 数据目录（中央存源码与工作区，从属存 Blob 缓存、暖构建种子与作业目录） |
| `-config` / `--config` | `<workDir>/config.yaml` | 仅中央模式使用的 Ktor 与 PostgreSQL 主配置文件 |
| `-debug` / `--debug` | `false` | 开发调试模式（开启 pretty JSON、放宽 CORS `anyHost()` 等） |
| `-migrate` / `--migrate` | `false` | 仅中央模式：连接 PostgreSQL 初始化表结构后退出 |
| `-bootstrapAdmin` / `--bootstrap-admin` | 无 | 仅中央模式：引导创建或提升初始 `ADMIN` 账号后退出 |

### 3.2 中央模式配置文件

#### 1) `config.yaml`（由包内 `default_config.yaml` 首次自动生成）

```yaml
ktor:
  deployment:
    host: '0.0.0.0'
    port: 8080
    rootPath: ''

# 面板与 Agent 访问的公网基准地址（写入下载的个人工作区 credentials.json，末尾不带 /）
serverUrl:
  - 'https://voirilean.example.com'

# CORS 允许的前端域名（支持通配符，如 '*.example.com'；debug=true 时自动放行全部）
serverHost:
  - 'voirilean.example.com'
  - 'localhost:4173'

# JWT 签名密钥（留空时进程启动自动生成 32 字节高熵临时密钥并告警；生产环境务必设置为持久化高熵随机串）
jwt:
  secret: ''

database:
  sql:
    url: 'jdbc:postgresql://127.0.0.1:5432/voirilean'
    user: 'voirilean'
    password: 'CHANGE_ME'
    driver: null
    lazyInit: false
    poolSize: 10
```

#### 2) 中央模式 `configs/*.yml`（由 `ConfigLoader` 自动生成）

| 文件 | 配置类 | 核心字段与默认值 |
| --- | --- | --- |
| `configs/system.yml` | `SystemConfig` | `projectName: "Voirilean"`、`frontendDir: "../frontend/dist"`（静态面板目录，不存在时仅提供 API）、`workspaceTemplateDir: null`、`minAgentProtocol: 1`、`publicBaseUrl: "http://127.0.0.1:8080"`、`autoGenerateImports: true`、`defaultMaxChildrenPerSplit: 32`、`defaultMaxSplitDepth: 10`、`defaultInvalidStatementThreshold: 3`、`defaultDeduplicateInvalidBySameUser: false`、`defaultRequireTerminalApproval: true`、`defaultAutoRollbackGenesis: false`、`defaultRequireCardNotes: true`（已彻底移除可变 `leanLibraries`/`testLibraries`/`axiomAuditModule`） |
| `configs/auth.yml` | `AuthConfig` | `inviteCodeEnabled: true`、`inviteCode: "CHANGE_ME_INVITE"`、`inviteCodes: []`（额外可用邀请码列表，任一匹配即有效）、`tokenValidityDays: 30`、`publicDashboardRead: true`（是否允许未登录用户只读查看看板进度）、`allowSelfRegister: true` |
| `configs/sessions.yml` | `SessionConfig` | `inactivityTimeoutSeconds: 7200`（默认 2 小时无活动自动标记 `TIMED_OUT` 并删工作区）、`sweepIntervalSeconds: 30`、`maxActiveSessionsGlobal: 32`、`maxActiveSessionsPerUser: 4`、`allowConcurrentJobsPerSession: false`（同一会话同时最多 1 个在途诊断或验收） |
| `configs/jobs.yml` | `JobConfig` | `diagnosticTimeoutSeconds: 3600`、`splitTypecheckTimeoutSeconds: 600`、`acceptanceTimeoutSeconds: 7200`、`maxRebaseAttempts: 3`（验收期间主线前进时的自动重建重试次数）、`maxDiagnosticRetries: 2`（节点 `RESOURCE_FAILED` 自动重排次数）、`workerHeartbeatTimeoutSeconds: 45`、`blobChunkBytes: 262144`（256 KiB）、`allowedAxioms: ["propext", "Classical.choice", "Quot.sound"]`、`forbiddenTokens: ["sorry", "admit", "axiom", "native_decide", "implemented_by", "unsafe"]` |
| `configs/files.yml` | `FileConfig` | `maxWriteBytes: 2097152`（2 MiB）、`maxDocUploadBytes: 33554432`（32 MiB，含 PDF 等二进制参考文献）、`maxReadBytes: 1048576`（1 MiB）、`maxReadLines: 2000`、`maxListEntries: 2000`、`protectedPaths`（含 `lean-toolchain`、`lakefile.toml`、`lakefile.lean`、`lake-manifest.json`、`project.toml`、`OVERVIEW.md`、`docs/`、`src/Main.lean`、`test/Test.lean`、`test/Test/AxiomAudit.lean` 等；另有锁定前缀 `src/Targets/` 与 `src/Specs/` 禁止证明会话写入）、`scratchPrefix: "scratch/"` |
| `configs/local_executor.yml` | `LocalExecutorConfig` | 中央进程内置本地 Lean 执行器默认配置（无需另起 Worker 进程或绑定用户）：`enabled: true`、`allowDiagnostic: true`、`allowAcceptance: true`、`preferRemoteForDiagnostic: true`（有空闲远程诊断节点时优先派给远程）、`label: "中央服务器 (Central)"` |
| `configs/capacity.yml` | `CapacityConfig` | 中央内置本地执行器与从属节点共用的槽位/内存/磁盘/暖缓存配额配置（详见 3.3；中央内置模式自动额外保留 ≥1 核与 ≥2 GiB 主进程余量） |
| `configs/logger.yml` | `LoggerConfig` | 与 `SubQuiz` 一致：`matchers`、`whiteList`、`level`、`showLoggerName`、`color`、`effect`、`logFileSaveTime` |

### 3.3 从属模式配置文件

从属模式 **不读取** `config.yaml` 中的数据库配置，仅初始化 `configs/` 下的 4 个 YAML 文件：

| 文件 | 配置类 | 核心字段与默认值 |
| --- | --- | --- |
| `configs/worker.yml` | `WorkerConfig` | `centralHost: "127.0.0.1"`、`centralPort: 8080`、`useTls: false`、`wsPath: "/ws/worker"`、`userUuid: "00000000-0000-0000-0000-000000000000"`、`nodeName: "worker-1"`、`reconnectInitialMs: 1000`、`reconnectMaxMs: 30000`、`heartbeatIntervalSeconds: 15` |
| `configs/runtime.yml` | `RuntimeConfig` | `toolchainsDir: "./runtime/toolchains"`、`packagesDir: "./runtime/packages"`、`autoProvision: true`、`toolchainDownloadMirrors: ["https://releases.lean-lang.org/lean4", "https://github.com/leanprover/lean4/releases/download"]`（下载后强校验 `Content-Type` 与 `.tar.zst`/`.tar.gz` 魔数）、`packageDownloadTimeoutSeconds: 900`、`offlineLocalToolchains: {}`、`requireExactRuntimeLock: true`、`minFreeDiskBytesForProvision: 2 GiB`、`isolationMode: "SUBPROCESS"`（Linux 生产环境可设为 `SYSTEMD_CGROUP`）、`useBubblewrap: false`、`bwrapPath: "/usr/bin/bwrap"` |
| `configs/capacity.yml` | `CapacityConfig` | `defaultSlots: 0`（`0` 表示按硬件自动推荐：$\max(1, \min(\lfloor\text{availMem}/3\text{GiB}\rfloor, \lfloor\text{cpus}/2\rfloor, 8))$）、`hardwareMaxSlots: 8`、`memoryFraction: 0.90`、`hostMemoryFloorBytes: 536870912`（512 MiB）、`maxCpuCores: 0`（`0` 表示不额外限配额，按权重共享）、`minFreeDiskBytes: 3221225472`（3 GiB）、`maxJobDiskBytes: 21474836480`（20 GiB）、`maxJobSeconds: 7200`、`diagnosticCacheEntries: 3`、`diagnosticCacheMaxBytes: 4294967296`（4 GiB）、`verifiedSeedEntries: 2`、`verifiedSeedMaxBytes: 4294967296`、`blobCacheMaxBytes: 2147483648` |
| `configs/logger.yml` | `LoggerConfig` | 同上 |

### 3.4 磁盘数据目录布局与固定多项目源码结构

```text
# 中央服务器 dataDir/
central/data/
├── .central.lock                           # 文件排他锁，防止同目录重复启动中央实例
├── objects/<ab>/<sha256>                   # [全局共享] 内容寻址不可变文件对象（多项目去重只读存储）
└── projects/
    └── <projectId>/                        # 项目标识符（slug，^[a-z0-9][a-z0-9_-]{0,62}$）
        ├── runtime.lock                    # 该项目由 lean-toolchain + lakefile.toml + lake-manifest.json 计算的锁定指纹
        ├── source-store/
        │   ├── current.json                # {"revisionId":"...","seq":N,"treeHash":"..."}
        │   └── revisions/<revUuid>.json    # 该项目版本清单：relativePath -> {sha256, size}
        ├── mainline/                       # 该项目最新主线源码（固定布局见下方）
        │   ├── project.toml                # [受保护] 项目元数据与策略参数（无自定义库名）
        │   ├── OVERVIEW.md                 # [受保护] 项目总纲 Markdown（直连“全项目计划”）
        │   ├── docs/                       # [受保护] 参考论文与辅助文档，只读浏览
        │   ├── notes/<CardCode>.tex        # [卡所有区] 每张卡独立 LaTeX 数学笔记
        │   ├── lean-toolchain              # [受保护] 例如 leanprover/lean4:v4.16.0
        │   ├── lakefile.toml               # [受保护] 固定 5 库：Specs / Targets / Impl / Main (srcDir="src") + Test (srcDir="test")
        │   ├── lake-manifest.json          # [受保护] 依赖锁定清单
        │   ├── src/
        │   │   ├── Main.lean               # [自动生成·受保护] 聚合导入 Specs / Targets / Impl 全部模块
        │   │   ├── Specs/                  # [契约锁定] 语义化命名共享定义
        │   │   ├── Targets/<CardCode>.lean # [契约锁定] 每张卡的锁定验收目标签名（SHA-256 校验）
        │   │   └── Impl/                   # [卡所有区] 人类可读语义化路径实现代码（如 Impl/FeatureA.lean）
        │   └── test/
        │       ├── Test.lean               # [自动生成·受保护]
        │       └── Test/AxiomAudit.lean    # [自动生成·受保护] 对 Specs/Targets/Impl/Main 全声明执行 collectAxioms
        ├── workspaces/<sessionId>/         # 该项目活跃会话独立工作区（超时/giveup/split/finish 后立即清理）
        └── jobs/
            ├── diagnostics/<diagId>/       # 诊断 / SPLIT_TYPECHECK 冻结清单 manifest.json + 完整 output.log
            └── acceptances/<accId>/        # 三方合并候选树 manifest.json + output.log

# 从属服务器 workerDataDir/
worker/data/
├── .worker.lock                            # 文件排他锁
├── node-identity.json                      # 持久化 machineId 与注册后的 nodeId
├── blobs/<ab>/<sha256>                     # 本地内容寻址源码缓存（增量同步用）
├── toolchains/<sanitizedToolchain>/        # [ToolchainManager] 按工具链版本隔离解压目录（含 .ready 标记）
├── packages/<runtimeLockSha256>/           # [ToolchainManager] 按项目锁隔离的共享 .lake/packages + .ready.json
├── cache/
│   ├── diagnostic/<runtimeLockSha256>/<seedId>/ # 诊断暖构建缓存（cache.json + build/）
│   └── verified/<runtimeLockSha256>/<seedId>/   # 已通过正式验收的构建种子（verified.json + build/）
└── jobs/<jobId>/
    ├── job.json                            # 本地作业状态与槽位记录
    ├── work/                               # 本作业独立工作目录（.lake/packages 只读软链；.lake/build 独立拷贝）
    ├── tmp/                                # 隔离 TMPDIR
    └── output.log                          # 本机编译日志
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
├── tools/
│   └── create-runtime-lock.sh                  # 生成中央与节点共用的 runtime.lock 锁定文件
└── src/
    ├── main/
    │   ├── resources/
    │   │   ├── application.yaml                # Ktor 应用模块与 ${version} 占位
    │   │   ├── default_config.yaml             # 首次启动写出的中央 config.yaml 模板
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
    │       ├── Voirilean.kt                    # main() 命令行解析、双模式分发、Application.init()
    │       ├── Loader.kt                       # Jar 资源读取与 YAML 合并工具
    │       ├── JwtAuth.kt                      # JWT HS512 签发/校验 + BCrypt 2B 密码哈希
    │       │
    │       ├── config/
    │       │   ├── Config.kt                   # ConfigLoader 框架与 `by config(...)` 属性委托
    │       │   ├── LoggerConfig.kt             # configs/logger.yml
    │       │   ├── SystemConfig.kt             # configs/system.yml（中央）
    │       │   ├── AuthConfig.kt               # configs/auth.yml（中央：邀请码、JWT 有效期、公开读开关）
    │       │   ├── SessionConfig.kt            # configs/sessions.yml（中央：超时、并发上限）
    │       │   ├── JobConfig.kt                # configs/jobs.yml（中央：队列、公理白名单、禁用词）
    │       │   ├── FileConfig.kt               # configs/files.yml（中央：文件大小/路径保护）
    │       │   ├── WorkerConfig.kt             # configs/worker.yml（从属：中央地址、userUuid、nodeName）
    │       │   ├── RuntimeConfig.kt            # configs/runtime.yml（中央内置执行器 & 从属共用：Lean/Lake、隔离模式）
    │       │   ├── LocalExecutorConfig.kt      # configs/local_executor.yml（中央内置执行器开关与默认策略，4 项布尔默认 true）
    │       │   └── CapacityConfig.kt           # configs/capacity.yml（中央内置执行器 & 从属共用：槽位、内存/磁盘/缓存限额）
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
    │       │       ├── Config.kt               # 运行时 reload/查看 configs/*.yml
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
    │       │   ├── DoubleReceive.kt            # 允许多次读取请求体
    │       │   ├── Koin.kt                     # 中央与从属各自对应的 Koin 依赖注入模块
    │       │   ├── RateLimit.kt                # 登录/注册/提交检查/写文件限流规则
    │       │   ├── SSE.kt                      # Server-Sent Events 支持
    │       │   ├── StatusPages.kt              # CallFinish、异常兜底与标准错误状态码映射
    │       │   └── WebSockets.kt               # Ktor Server WebSockets（心跳、帧上限、JSON 转换器）
    │       │
    │       ├── dataClass/
    │       │   ├── Ids.kt                      # UserId、ProjectId、CardId、SplitId、SessionId、DiagnosticId、AcceptanceId、WorkerNodeId、RevisionId
    │       │   ├── Project.kt                  # ProjectId/ProjectRecord/ProjectStatus/ProjectPolicyConfig/ProjectDetail DTO
    │       │   ├── Permission.kt               # enum Permission { USER, ADMIN }
    │       │   ├── Slice.kt                    # 统一分页容器 Slice<T>
    │       │   ├── User.kt                     # UserRecord、AuthUser、UserProfile（含 canCreateCard/canSplitCard/canApproveTerminal）、注册/登录/改密 DTO
    │       │   ├── Card.kt                     # CardStatus（含 PENDING_APPROVAL/NEEDS_HUMAN_REVIEW/ROLLED_BACK）、CardKind（含 GENESIS/TERMINAL/SPEC）、Split/Approve/ApprovalContext/Rollback/Feedback DTO
    │       │   ├── Session.kt                  # SessionState、GiveUpReason（含 INVALID_STATEMENT）、SessionRecord、SessionStatusView
    │       │   ├── Diagnostic.kt               # DiagnosticKind（含 SPLIT_TYPECHECK）、DiagnosticState、DiagnosticRecord、CheckRequest/Response（含 warning）
    │       │   ├── Acceptance.kt               # AcceptanceState、AcceptanceRecord、FinishRequest/Response（含 warning）
    │       │   ├── WorkerNode.kt               # WorkerNodeRecord（含 readyLocks/preparingLocks/failedLocks/lockVersions）、WorkerRuntimeView
    │       │   ├── Revision.kt                 # RevisionRecord、FileEntry、TreeManifest
    │       │   ├── WorkApi.kt                  # list_files/read_file/write_file/delete_file/replace_file 请求与响应 DTO
    │       │   ├── Panel.kt                    # Snapshot/ProgressNode/LeanModule/OperationsSnapshot（含 warnings）/MonitorSnapshot
    │       │   └── WorkerProtocol.kt           # 中央↔从属 WebSocket sealed interface WorkerFrame（含 CentralPrepareRuntime 与 WorkerRuntime*）
    │       │
    │       ├── database/
    │       │   ├── SqlDatabase.kt              # SqlDao 基类、HikariCP、Exposed 建表、WrapColumnType 注册
    │       │   ├── Users.kt                    # users 表 DAO
    │       │   ├── Projects.kt                 # projects 表 DAO
    │       │   ├── Cards.kt                    # cards 表 DAO（复合 <slug>:<code> 主键）
    │       │   ├── CardSplits.kt               # card_splits 表 DAO（单汇 DAG 拆卡谱系）
    │       │   ├── CardFeedbacks.kt            # card_feedbacks 表 DAO（持久放弃/命题错误/回滚反馈）
    │       │   ├── Sessions.kt                 # sessions 表 DAO
    │       │   ├── Diagnostics.kt              # diagnostics 表 DAO
    │       │   ├── Acceptances.kt              # acceptances 表 DAO
    │       │   ├── WorkerNodes.kt              # worker_nodes 表 DAO
    │       │   ├── WorkerRuntimes.kt           # worker_runtimes 表 DAO（按节点+lockSha 记录供给状态）
    │       │   ├── Revisions.kt                # revisions 表 DAO（分项目版本链）
    │       │   └── utils/
    │       │       └── Utils.kt                # Query.asSlice、single/singleOrNull、WithQuery
    │       │
    │       ├── source/
    │       │   ├── SourceChecks.kt             # 词法级注释剥离、禁用词扫描、模块可达性及 Target 只读保护校验
    │       │   ├── SourceStore.kt              # 全局去重 objects/、分项目 revisions/mainline、初始化与原子发布
    │       │   ├── WorkspaceManager.kt         # 多项目隔离工作区检出（Targets 只读）、读写替换删除、无会话项目文档浏览
    │       │   ├── MergeEngine.kt              # 基线对比、所有权检查、三方合并（忽略 scratch/ 与锁定 Targets/）与冲突检测
    │       │   └── LeanImportsGenerator.kt     # 固定目录扫描生成 src/Main.lean、test/Test.lean 与 test/Test/AxiomAudit.lean
    │       │
    │       ├── jobs/
    │       │   ├── CardGraphValidator.kt       # 单汇点诱导子图 DAG 校验、环检测、并发 Impl 路径互斥与 Target 词法检验
    │       │   ├── CardSplitService.kt         # 单汇 DAG split、GENESIS submit_terminal、SPLIT_TYPECHECK 桩预检与落库
    │       │   ├── SplitRollbackService.kt     # 连续 INVALID_STATEMENT 树形回滚、保留已完成兄弟卡与撤回清单清理
    │       │   ├── SessionLifecycleService.kt  # 会话创建/续期/刷新/结构化放弃与超时回收（豁免 REVIEW 与活跃诊断）
    │       │   ├── DiagnosticService.kt        # 诊断冻结、入队（零在线节点 warning）、SPLIT_TYPECHECK 后置落库
    │       │   └── AcceptanceService.kt        # 正式验收三方合并、Target SHA 校验、笔记校验、TERMINAL 项目终态流转
    │       │
    │       ├── dispatch/
    │       │   ├── WorkerRegistry.kt           # 维护在线从属节点 WS 会话与内置中央直连通道、活跃槽位、readyLocks/preparingLocks 与实时状态
    │       │   ├── CentralLocalExecutor.kt     # 中央进程内置 Lean 执行器：免 WS / 免绑定用户，直读 SourceStore 并向 JobDispatcher 回传进度与结果
    │       │   ├── RuntimeProvisionManager.kt  # 中央协调多版本 Lean/Lake 工具链按需自动下发 central.prepare_runtime 与重试控制
    │       │   ├── JobDispatcher.kt            # 中央调度循环：按 runtimeLockSha256 in readyLocks、角色、preferRemoteForDiagnostic 与健康度派发
    │       │   └── TelemetryStore.kt           # 内存+环形缓冲存储各节点 3 天内 CPU/内存/磁盘/网络历史曲线（内置 central 与系统监控合一）
    │       │
    │       ├── worker/
    │       │   ├── WorkerRuntime.kt            # 从属模式主控入口、本地锁与生命周期管理
    │       │   ├── ToolchainManager.kt         # 隔离多版本 toolchains/ + packages/ 下载/镜像解压/离线绑定与 LRU 清理
    │       │   ├── WorkerWsClient.kt           # Ktor Client WebSocket 长连接、鉴权握手、runtime 进度上报、断线指数退避重连
    │       │   ├── BlobCache.kt                # 从属本地内容寻址文件缓存与分片重组
    │       │   ├── BuildSeedCache.kt           # 按 runtimeLockSha256 隔离的诊断暖缓存与已验收 Verified Seed 管理
    │       │   ├── LeanExecutor.kt             # 注入选中版本 bin PATH 与只读 packages 软链、执行编译、解析公理审计输出
    │       │   ├── CgroupGuard.kt              # Linux systemd-run --user + cgroup v2 + 可选 bwrap 隔离与 OOM 检测
    │       │   └── SystemSampler.kt            # 采集本机 CPU/内存/磁盘/网卡速率供心跳上报
    │       │
    │       ├── workspace/
    │       │   └── WorkspaceZipBuilder.kt      # 打包 agent-workspace 模板并动态替换 .voirilean/credentials.json
    │       │
    │       ├── dashboard/
    │       │   ├── LeanSourceIndexer.kt        # 移植 lean-index.ts 逻辑，索引主线 .lean 模块与声明签名
    │       │   ├── PanelSnapshotService.kt     # 生成 Snapshot / overviewSnapshot、ETag 与 SSE 变更广播
    │       │   └── OperationsService.kt        # 组装 OperationsSnapshot 与 MonitorSnapshot
    │       │
    │       ├── storage/
    │       │   └── StorageJanitor.kt           # 定期清理孤儿工作区、过期作业目录与日志归档
    │       │
    │       ├── route/
    │       │   ├── Router.kt                   # 总路由装配（/work、/ws/worker、/api、/ 静态前端）
    │       │   ├── Auth.kt                     # /api/auth/**（配置查询、注册、登录）
    │       │   ├── User.kt                     # /api/user/**（个人资料、改密、重置 UUID、下载 workspace.zip）
    │       │   ├── Work.kt                     # /work/**（企划全部 13 个 Agent 接口 + 配套 refresh/log 接口）
    │       │   ├── Panel.kt                    # /api/snapshot、task、module、module-search、document、operations、events(SSE)
    │       │   ├── Worker.kt                   # /api/workers/**（节点列表、修改槽位、管理员分配诊断/验收角色）
    │       │   ├── WorkerWs.kt                 # /ws/worker（从属服务器 WebSocket 端点）
    │       │   ├── Admin.kt                    # /api/admin/**（任务卡/攻坚/用户/会话/作业管理）
    │       │   ├── Monitor.kt                  # /api/monitor（节点硬件性能监控历史与当前状态）
    │       │   ├── Static.kt                   # 托管 frontend/dist 静态文件与 SPA index.html 回退
    │       │   └── utils/
    │       │       ├── CallFinish.kt           # CallFinish 异常与 finishCall* 快捷函数
    │       │       └── Utils.kt                # getPage()、loginUser、agentUser、requireAdmin、getRealIp
    │       │
    │       └── utils/
    │           ├── HttpStatus.kt               # HttpStatus 常量、Response<T>、respond 扩展函数
    │           ├── Locks.kt                    # 协程可重入锁 Locks<K> 与 ReentrantLock
    │           ├── Power.kt                    # Java 17 校验、优雅停机钩子、实例锁释放
    │           ├── FileUtils.kt                # SHA-256、原子写文件、安全相对路径规范化、目录大小统计
    │           ├── KtorClient.kt               # CIO HttpClient（启用 WebSockets 与 ContentNegotiation）
    │           └── Utils.kt                    # UUID/Enum 解析、getKoin()、LinePrintStream、suspendLazy
```

> **测试资产位置说明**：所有单元测试与端到端集成测试脚本、Docker Compose 配置及测试夹具均位于仓库根目录的 `Voirilean/test/` 下（见 [第 9 节](#9-本地隔离测试体系与端到端验证方案)），不在 `backend/src/test/` 内放置会依赖外部服务或污染仓库构建的测试文件。

### 4.2 关键包职责补充说明

- **`dev.voirilyn.voirilean` 根包**：与 `SubQuiz` 同构。`Voirilean.kt` 解析命令行并分流：`center` 合并 YAML 后启动 Netty `EngineMain` -> `Application.init()`；`worker` 直接启动 `WorkerRuntime.start()`（不加载 `SqlDatabase`、不监听 HTTP 端口）；未指定模式或参数非法则报错并退出（`exit 1`）。
- **`config/`**：沿用 `ConfigLoader` 弱/强注册表与 `reload()` 机制，修改 `configs/auth.yml`（例如开关邀请码、更换邀请码）或 `configs/sessions.yml` 可在控制台执行 `config reload` 热生效，无需重启。
- **`source/` 与 `jobs/`**：通过 `Locks<String>` 细粒度锁隔离并发操作：
  - `sessionLocks`（按 `sessionId`）：串行化同一会话的读写、刷新、诊断提交、验收提交与放弃/超时销毁。
  - `integrationLock(projectId)`（按 `ProjectId` 隔离的分项目可重入锁）：仅在**创建会话检查路径互斥**、**验收生成候选树/发布新主线**、**`SPLIT_TYPECHECK` 落盘子卡与 `Specs/`** 以及 **`SplitRollbackService` 撤回拆卡与清理目标契约** 几个短临界区内持有；各项目互不阻塞，且耗时的 Lean 编译与公理审计完全在锁外由从属节点执行。

---

## 5. PostgreSQL 数据库设计

### 5.1 表总览

PostgreSQL 共创建 **11 张表**（由 `SqlDatabase` 启动时通过 Exposed 自动建表）：

- **核心业务表**：`users`、`projects`、`cards`、`card_splits`、`card_feedbacks`、`sessions`、`diagnostics`、`acceptances`
- **运行与版本支撑表**：`worker_nodes`、`worker_runtimes`、`revisions`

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
| `id` | `VARCHAR(64)` | `PRIMARY KEY` | 项目唯一标识符（同 `slug`，对应 `ProjectId`） |
| `slug` | `VARCHAR(64)` | `NOT NULL UNIQUE` | 项目路径 slug（正则 `[a-z0-9][a-z0-9_-]{0,62}`） |
| `title` | `VARCHAR(256)` | `NOT NULL` | 项目标题 |
| `goal` | `TEXT` | `NOT NULL` | 项目总目标描述 |
| `overview_path` | `VARCHAR(256)` | `NOT NULL DEFAULT 'OVERVIEW.md'` | 项目总纲相对路径 |
| `status` | `VARCHAR(24)` | `NOT NULL DEFAULT 'ACTIVE'` | `ACTIVE` / `COMPLETED` / `ARCHIVED` |
| `lean_toolchain` | `VARCHAR(128)` | `NOT NULL` | 项目固定 `lean-toolchain` 内容（如 `leanprover/lean4:v4.16.0`） |
| `runtime_lock_sha256` | `CHAR(64)` | `NOT NULL` | 该项目依赖与工具链锁定 SHA-256 |
| `config` | `JSONB` | `NOT NULL` | `ProjectPolicyConfig`（`requireTerminalApproval`、`requireCardNotes`、`invalidStatementThreshold`、`deduplicateInvalidBySameUser`、`autoRollbackGenesis`、`maxSplitDepth`、`maxChildrenPerSplit`） |
| `genesis_card_id` | `VARCHAR(128)` | `NULL` | 关联的创世 `GENESIS` 卡片 ID（`<slug>:GENESIS`） |
| `terminal_card_id` | `VARCHAR(128)` | `NULL` | 已提交的终极 `TERMINAL` 卡片 ID |
| `created_by_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 创建管理员 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

#### 3) `cards` — 任务表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | `PRIMARY KEY` | 复合主键 `<projectId>:<code >`（对应 `CardId`） |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `code` | `VARCHAR(64)` | `NOT NULL` | 项目内卡片代号（`GENESIS`、`TERMINAL`、`C01` 等），唯一索引 `(project_id, code)` |
| `title` | `VARCHAR(256)` | `NOT NULL` | 任务标题 |
| `kind` | `VARCHAR(24)` | `NOT NULL DEFAULT 'PROOF'` | `GENESIS` / `TERMINAL` / `SPEC` / `PROOF` / `MATH` / `DESIGN` / `MAINTENANCE` |
| `group_code` | `VARCHAR(32)` | `NOT NULL DEFAULT 'G'` | 数学方向分组前缀（用于前端方向筛选与配色） |
| `status` | `VARCHAR(24)` | `NOT NULL DEFAULT 'READY'` | `PLANNED` / `PENDING_APPROVAL` / `READY` / `BLOCKED` / `ACTIVE` / `COMPLETED` / `PARTIAL` / `DESIGN` / `NEEDS_HUMAN_REVIEW` / `ROLLED_BACK` / `ARCHIVED` |
| `priority` | `INTEGER` | `NOT NULL DEFAULT 0` | 优先级（越大越优先） |
| `scope` | `TEXT` | `NOT NULL DEFAULT ''` | 目标与数学范围/假设摘要 |
| `description` | `TEXT` | `NOT NULL DEFAULT ''` | 完整任务卡 Markdown 正文 |
| `depends_on` | `JSONB` | `NOT NULL DEFAULT '[]'` | 前置依赖卡片代号列表 `List<String>` |
| `owned_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 允许修改的源码/笔记相对路径列表（`src/Impl/...`、`notes/<Code>.tex`） |
| `deliverables` | `JSONB` | `NOT NULL DEFAULT '[]'` | 验收必须存在的实质交付路径列表 `List<String>` |
| `notes_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 关联 LaTeX 数学笔记路径 `List<String>` |
| `target_path` | `VARCHAR(256)` | `NULL` | 锁定目标契约文件路径（`src/Targets/<Code>.lean`，`GENESIS` 为 `NULL`） |
| `target_code` | `TEXT` | `NULL` | 锁定目标 Lean 源码文本 |
| `target_sha256` | `CHAR(64)` | `NULL` | 锁定目标源码 SHA-256（正式验收强校验不可篡改） |
| `split_depth` | `INTEGER` | `NOT NULL DEFAULT 0` | 拆卡层级深度（由 `card.splitDepth <= project.maxSplitDepth` 约束） |
| `created_by_split_id` | `UUID` | `NULL` | 若由拆卡产生，记录对应的 `card_splits.id` |
| `created_by_session_id` | `UUID` | `NULL` | 创建该卡的会话 ID |
| `invalid_statement_streak` | `INTEGER` | `NOT NULL DEFAULT 0` | 连续报告 `INVALID_STATEMENT`（「命题错误」）次数（验收通过或成功 `split` 时清零） |
| `approved_by_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 批准 `TERMINAL` 卡的用户 |
| `approved_at` | `TIMESTAMPTZ` | `NULL` | 审批时间 |
| `rolled_back_at` | `TIMESTAMPTZ` | `NULL` | 被自动/手动回滚时间 |
| `review_summary` | `TEXT` | `NULL` | 最近一次通过验收的范围审查摘要 |
| `result_revision_id` | `UUID` | `NULL` | 集成发布的主线版本 UUID |
| `created_by` | `INTEGER` | `NULL REFERENCES users(id)` | 创建者 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

索引：`ux_cards_project_code (project_id, code)`、`idx_cards_project (project_id)`、`idx_cards_status (status)`。

> **状态计算约定**：`GENESIS` 提交 `TERMINAL` 后先进入 `PENDING_APPROVAL`（若 `requireTerminalApproval=true`）；前置依赖有未完成卡时呈现 `BLOCKED`；前置依赖全部完成且无活跃会话占用时为 `READY`；存在活跃会话（`ACTIVE`/`REVIEW`/`VALIDATION_FAILED`/`CONFLICT`）时为 `ACTIVE`；`TERMINAL` 卡片进入 `COMPLETED` 时自动标记所属 `projects.status = COMPLETED`；被回滚的分支卡置为 `ROLLED_BACK`。

#### 4) `card_splits` — 拆卡谱系记录表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 拆卡记录 UUID，对应 `SplitId` |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `parent_card_id` | `VARCHAR(128)` | `NOT NULL REFERENCES cards(id)` | 被拆分的父卡（也是该次拆卡子图的唯一汇点） |
| `by_session_id` | `UUID` | `NULL` | 执行本次拆卡的会话 ID |
| `by_user_id` | `INTEGER` | `NOT NULL REFERENCES users(id)` | 拆卡发起人 |
| `child_card_ids` | `JSONB` | `NOT NULL DEFAULT '[]'` | 本次生成的新前置子卡 ID 列表 |
| `spec_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 本次一并发布的 `src/Specs/**` 共享定义文件路径列表 |
| `parent_prev_depends_on` | `JSONB` | `NOT NULL DEFAULT '[]'` | 拆卡前父卡原有 `depends_on` 快照（供精确回滚） |
| `parent_prev_status` | `VARCHAR(24)` | `NOT NULL` | 拆卡前父卡状态 |
| `split_typecheck_job_id` | `UUID` | `NULL` | 关联的 `SPLIT_TYPECHECK` 诊断作业 ID |
| `status` | `VARCHAR(24)` | `NOT NULL DEFAULT 'PENDING_TYPECHECK'` | `PENDING_TYPECHECK` / `APPLIED` / `TYPECHECK_FAILED` / `ROLLED_BACK` |
| `rollback_reason` | `TEXT` | `NULL` | 回滚原因 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `applied_at` | `TIMESTAMPTZ` | `NULL` | 预检通过正式应用时间 |
| `rolled_back_at` | `TIMESTAMPTZ` | `NULL` | 触发回滚时间 |

#### 5) `card_feedbacks` — 卡片放弃原因、命题错误与回滚历史表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | `PRIMARY KEY` | 反馈记录 ID |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `card_id` | `VARCHAR(128)` | `NOT NULL REFERENCES cards(id)` | 关联任务卡 |
| `from_session_id` | `UUID` | `NULL` | 来源会话 ID |
| `by_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 提交用户 |
| `split_id` | `UUID` | `NULL` | 若因某次拆卡回滚产生，关联 `card_splits.id` |
| `kind` | `VARCHAR(32)` | `NOT NULL` | `GIVEUP` / `INVALID_STATEMENT` / `VALIDATION_FAILED` / `SPLIT_ROLLBACK` / `TERMINAL_REJECTED` |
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
| `state` | `VARCHAR(24)` | `NOT NULL DEFAULT 'ACTIVE'` | `ACTIVE` / `REVIEW` / `VALIDATION_FAILED` / `CONFLICT` / `COMPLETED` / `GIVEN_UP` / `TIMED_OUT` / `ROLLED_BACK` |
| `base_revision_id` | `UUID` | `NOT NULL` | 创建或最近一次 `refresh` 时的主线基线版本 UUID |
| `published_revision_id` | `UUID` | `NULL` | 正式验收或拆卡/终极提交发布后的版本 UUID |
| `workspace_path` | `VARCHAR(256)` | `NULL` | 相对 `dataDir` 的工作区路径（终态删除后置 `NULL`） |
| `last_activity_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 最后活动时间（任意 `/work/session/{id}/**` 调用自动刷新） |
| `expires_at` | `TIMESTAMPTZ` | `NOT NULL` | 超时截止时间（`last_activity_at + inactivityTimeoutSeconds`） |
| `failure_reason` | `TEXT` | `NULL` | 最近一次冲突/失败/超时原因 |
| `give_up_reason` | `VARCHAR(32)` | `NULL` | 结构化放弃原因：`TOO_HARD` / `NEED_SPLIT` / `INVALID_STATEMENT` / `OTHER` |
| `give_up_detail` | `TEXT` | `NULL` | 放弃说明文字 |
| `give_up_evidence` | `TEXT` | `NULL` | `INVALID_STATEMENT` 强制填写的反例或缺失前提证据（≥20 字符） |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |
| `finished_at` | `TIMESTAMPTZ` | `NULL` | 进入终态时间 |

约束与索引：
- **部分唯一索引**（PostgreSQL `CREATE UNIQUE INDEX`）：`ux_sessions_active_card ON sessions (card_id) WHERE state IN ('ACTIVE', 'REVIEW', 'VALIDATION_FAILED', 'CONFLICT')` —— 在数据库层兜底保证同一张任务卡同一时刻最多只有一个活跃会话！
- `idx_sessions_user_state (user_id, state)`、`idx_sessions_expires (expires_at)`、`idx_sessions_project (project_id)`。

#### 7) `diagnostics` — 诊断与类型预检表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 诊断作业 UUID，对应 `DiagnosticId` |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `session_id` | `UUID` | `NOT NULL REFERENCES sessions(id)` | 所属会话 |
| `card_id` | `VARCHAR(128)` | `NOT NULL REFERENCES cards(id)` | 冗余记录任务 ID 方便面板按任务筛选 |
| `user_id` | `INTEGER` | `NOT NULL REFERENCES users(id)` | 提交用户 |
| `split_id` | `UUID` | `NULL` | 若为拆卡预检，关联 `card_splits.id` |
| `kind` | `VARCHAR(24)` | `NOT NULL` | `LEAN`（单文件诊断）/ `CHECK`（全项目诊断）/ `SOURCE`（纯源码词法+导入检查）/ `SPLIT_TYPECHECK`（拆卡/终极卡含桩类型预检） |
| `target_path` | `VARCHAR(512)` | `NULL` | `kind=LEAN` 时的目标相对 `.lean` 路径（或 `src/Targets/TERMINAL.lean`） |
| `state` | `VARCHAR(24)` | `NOT NULL DEFAULT 'QUEUED'` | `QUEUED` / `DISPATCHING` / `RUNNING` / `PASSED` / `FAILED` / `RESOURCE_FAILED` / `CANCELLED` / `STALE` |
| `phase` | `VARCHAR(32)` | `NOT NULL DEFAULT 'QUEUED'` | 细粒度阶段：`QUEUED` / `SYNCING` / `SEEDING` / `SOURCE_CHECK` / `COMPILING` / `AUDITING` / `FINALIZING` / `FINISHED` |
| `worker_node_id` | `UUID` | `NULL REFERENCES worker_nodes(id)` | 分配到的从属节点 |
| `slot_index` | `INTEGER` | `NULL` | 占用的槽位编号（从 0 起） |
| `source_tree_hash` | `CHAR(64)` | `NOT NULL` | 冻结时刻源码树整体 SHA-256 |
| `manifest_path` | `VARCHAR(512)` | `NOT NULL` | 冻结清单路径（相对 `dataDir`） |
| `attempt` | `INTEGER` | `NOT NULL DEFAULT 1` | 执行尝试次数（资源失败重排递增） |
| `exit_code` | `INTEGER` | `NULL` | 进程退出码 |
| `failure_reason` | `TEXT` | `NULL` | 失败或资源错误说明 |
| `log_path` | `VARCHAR(512)` | `NOT NULL` | 完整日志路径（相对 `dataDir`） |
| `log_excerpt` | `TEXT` | `NOT NULL DEFAULT ''` | 最近 4 KiB 日志尾部摘要（直接嵌入 status 响应） |
| `build_seed_used` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否命中暖构建缓存 |
| `duration_ms` | `BIGINT` | `NULL` | 实际执行耗时（毫秒） |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 提交时间 |
| `started_at` | `TIMESTAMPTZ` | `NULL` | 节点开始执行时间 |
| `finished_at` | `TIMESTAMPTZ` | `NULL` | 结束时间 |

#### 8) `acceptances` — 正式验收表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 验收作业 UUID，对应 `AcceptanceId` |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `session_id` | `UUID` | `NOT NULL REFERENCES sessions(id)` | 所属会话 |
| `card_id` | `VARCHAR(128)` | `NOT NULL REFERENCES cards(id)` | 所属任务 |
| `user_id` | `INTEGER` | `NOT NULL REFERENCES users(id)` | 提交用户 |
| `state` | `VARCHAR(24)` | `NOT NULL DEFAULT 'QUEUED'` | `QUEUED` / `PREPARING` / `DISPATCHING` / `RUNNING` / `PUBLISHING` / `PASSED` / `FAILED` / `CONFLICT` / `RESOURCE_FAILED` / `CANCELLED` / `STALE` |
| `phase` | `VARCHAR(32)` | `NOT NULL DEFAULT 'QUEUED'` | 细粒度阶段：`QUEUED` / `MERGING` / `SYNCING` / `SEEDING` / `SOURCE_CHECK` / `FULL_BUILD` / `AXIOM_AUDIT` / `PUBLISHING` / `FINISHED` |
| `worker_node_id` | `UUID` | `NULL REFERENCES worker_nodes(id)` | 分配到的正式验收节点（必须满足 `allow_acceptance = TRUE` 且具备项目 `runtimeLockSha256`） |
| `slot_index` | `INTEGER` | `NULL` | 占用的槽位编号 |
| `base_revision_id` | `UUID` | `NOT NULL` | 会话当时的基线主线版本 |
| `target_mainline_revision_id` | `UUID` | `NOT NULL` | 叠加合并目标主线版本 |
| `candidate_tree_hash` | `CHAR(64)` | `NOT NULL` | 合并后候选树的整体 SHA-256 |
| `manifest_path` | `VARCHAR(512)` | `NOT NULL` | 候选树清单路径 |
| `published_revision_id` | `UUID` | `NULL` | 发布成功后生成的新主线版本 UUID |
| `review_text` | `TEXT` | `NOT NULL` | 提交的数学/范围审查文本 |
| `changed_files` | `JSONB` | `NOT NULL DEFAULT '[]'` | 本次提交变更的文件路径列表 `List<String>` |
| `conflict_files` | `JSONB` | `NOT NULL DEFAULT '[]'` | 若发生三方合并冲突，列出冲突路径列表 |
| `audit_passed` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 独立公理审计是否通过 |
| `audited_declarations` | `INTEGER` | `NOT NULL DEFAULT 0` | 独立公理审计核验的声明数量 |
| `rebase_attempt` | `INTEGER` | `NOT NULL DEFAULT 1` | 因并发主线推进触发的重建次数 |
| `attempt` | `INTEGER` | `NOT NULL DEFAULT 1` | 节点执行尝试次数 |
| `exit_code` | `INTEGER` | `NULL` | 退出码 |
| `failure_reason` | `TEXT` | `NULL` | 失败/冲突原因 |
| `log_path` | `VARCHAR(512)` | `NOT NULL` | 完整验收日志路径 |
| `log_excerpt` | `TEXT` | `NOT NULL DEFAULT ''` | 尾部 4 KiB 摘要 |
| `duration_ms` | `BIGINT` | `NULL` | 执行耗时（毫秒） |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 提交时间 |
| `started_at` | `TIMESTAMPTZ` | `NULL` | 开始时间 |
| `finished_at` | `TIMESTAMPTZ` | `NULL` | 结束时间 |

#### 9) `worker_nodes` — 计算节点表（含系统内置中央节点与从属节点）

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 节点 UUID，对应 `WorkerNodeId` |
| `owner_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 节点所属用户（系统内置 `central` 为 `NULL`；远程从属节点来自 `userUuid`） |
| `node_name` | `VARCHAR(64)` | `NOT NULL` | 节点名称（内置中央固定为 `"central"`；远程节点同一用户下 `UNIQUE(owner_user_id, node_name)`） |
| `label` | `VARCHAR(128)` | `NOT NULL` | 面板展示名称 |
| `is_builtin_central` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否为中央服务器内置系统算力节点（不可删除） |
| `enabled` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | 管理员可停用/启用 |
| `configured_slots` | `INTEGER` | `NOT NULL DEFAULT 1` | 面板可调槽位数（所有者与管理员均可修改，内置节点仅管理员可调，受 `hardware_max_slots` 约束） |
| `hardware_max_slots` | `INTEGER` | `NOT NULL DEFAULT 1` | 节点最近一次上报的硬件允许最大槽数 |
| `allow_diagnostic` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | 是否负责诊断（仅管理员可在面板修改） |
| `allow_acceptance` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否负责中央验收（内置节点默认读 `local_executor.yml`；远程默认 `FALSE`，仅管理员可在面板授权） |
| `prefer_remote_for_diagnostic` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | 内置中央节点专用策略：存在空闲远程诊断节点时优先派给远程 |
| `ready_locks` | `JSONB` | `NOT NULL DEFAULT '[]'` | 节点当前已完成工具链与依赖准备的 `runtimeLockSha256` 列表 |
| `preparing_locks` | `JSONB` | `NOT NULL DEFAULT '[]'` | 节点正在自动下载/解压准备的锁哈希列表 |
| `failed_locks` | `JSONB` | `NOT NULL DEFAULT '{}'` | 准备失败的锁哈希 -> 错误原因映射 |
| `lock_versions` | `JSONB` | `NOT NULL DEFAULT '{}'` | 锁哈希 -> `leanToolchain` 版本字符串映射 |
| `hostname` | `VARCHAR(128)` | `NULL` | 主机名 |
| `remote_address` | `VARCHAR(64)` | `NULL` | 最近连接来源 IP |
| `cpu_cores` | `INTEGER` | `NULL` | 逻辑核数 |
| `memory_total_bytes` | `BIGINT` | `NULL` | 总物理内存 |
| `disk_total_bytes` | `BIGINT` | `NULL` | 工作磁盘总容量 |
| `sandboxed` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否启用 cgroup v2 / bwrap 隔离 |
| `last_seen_at` | `TIMESTAMPTZ` | `NULL` | 最近心跳时间 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 首次注册时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

#### 10) `worker_runtimes` — 节点多版本工具链供给状态表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `worker_node_id` | `UUID` | `PK 1/2 REFERENCES worker_nodes(id)` | 节点 ID |
| `runtime_lock_sha256` | `CHAR(64)` | `PK 2/2` | 项目 `runtime.lock` 哈希 |
| `lean_toolchain` | `VARCHAR(128)` | `NOT NULL DEFAULT ''` | 对应 `lean-toolchain` 版本字符串 |
| `state` | `VARCHAR(24)` | `NOT NULL DEFAULT 'READY'` | `PREPARING` / `READY` / `FAILED` |
| `error_message` | `TEXT` | `NULL` | 最近一次供给失败详情 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

#### 11) `revisions` — 分项目主线版本链表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 版本 UUID，对应 `RevisionId` |
| `project_id` | `VARCHAR(64)` | `NOT NULL REFERENCES projects(id)` | 所属项目 ID |
| `seq` | `BIGSERIAL` | `NOT NULL UNIQUE` | 全局单调发布序号 |
| `parent_id` | `UUID` | `NULL REFERENCES revisions(id)` | 同项目上一个主线版本 |
| `card_id` | `VARCHAR(128)` | `NULL REFERENCES cards(id)` | 触发发布的任务卡 |
| `session_id` | `UUID` | `NULL REFERENCES sessions(id)` | 触发发布的会话 |
| `acceptance_id` | `UUID` | `NULL REFERENCES acceptances(id)` | 对应的验收记录 |
| `author_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 作者用户 |
| `tree_hash` | `CHAR(64)` | `NOT NULL` | 主线全量文件清单 SHA-256 |
| `manifest_path` | `VARCHAR(512)` | `NOT NULL` | 对应 `projects/<slug>/source-store/revisions/<id>.json` |
| `changed_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 相对父版本的新增/修改/删除路径 |
| `summary` | `TEXT` | `NOT NULL DEFAULT ''` | 发布摘要 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 发布时间 |

### 5.3 核心状态机

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: POST /work/session\n(创建 workspace)
    ACTIVE --> ACTIVE: heartbeat / 文件读写 / check / refresh
    ACTIVE --> REVIEW: POST /work/session/{id}/finish\n(三方合并生成候选树)
    REVIEW --> COMPLETED: 验收通过且主线发布成功\n(删除 workspace, 更新 card=COMPLETED)
    REVIEW --> VALIDATION_FAILED: 构建或公理审计失败\n(保留 workspace 供修复)
    REVIEW --> CONFLICT: 合并冲突或主线冲突\n(保留 workspace 供 refresh)
    VALIDATION_FAILED --> ACTIVE: 修改文件 / check / refresh
    CONFLICT --> ACTIVE: POST /work/session/{id}/refresh
    ACTIVE --> GIVEN_UP: POST /work/session/{id}/giveup\n(删除 workspace, 释放 card)
    VALIDATION_FAILED --> GIVEN_UP: giveup
    CONFLICT --> GIVEN_UP: giveup
    ACTIVE --> TIMED_OUT: 超过 inactivityTimeoutSeconds\n(自动删除 workspace, 释放 card)
    VALIDATION_FAILED --> TIMED_OUT: 超时自动回收
    CONFLICT --> TIMED_OUT: 超时自动回收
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
| 面板观测接口 | `/api/projects`, `/api/snapshot`, `/api/task`, `/api/module`, `/api/module-search`, `/api/document`, `/api/project/overview`, `/api/project/files`, `/api/project/docs`, `/api/project/doc/raw`, `/api/operations`, `/api/events`, `/api/monitor` | 可选 JWT（当 `auth.publicDashboardRead=false` 时强制 JWT；SSE 支持 `?token=<jwt>`；支持 `?projectId=<slug>`） | 多项目观测接口（`/api/project/files` 返回全项目文件与 DB `src/Targets/*.lean`；`/api/project/doc/raw` 支持回退读取虚拟 Target 代码） |
| Agent 工作接口 | `/work/**` | 请求头 `X-User-UUID: <uuid>`（可选 `X-Voirilean-Protocol: 1`） | 校验用户存在且未禁用；`/work/session/{id}/**` 额外校验 `session.userId == 当前用户` 并自动刷新会话活动时间 |
| 从属节点信道 | `/ws/worker` | 握手请求头 `X-User-UUID: <uuid>` + `X-Node-Name: <name>` | 校验所属用户存在且未禁用，首帧 `worker.hello` 完成注册 |

#### 4) 标准错误码与 `subStatus` 约定

| HTTP `code` | `subStatus` | 含义 | 典型场景 |
| --- | --- | --- | --- |
| `200` | `0` | 操作成功 | 查询、心跳、读写、状态更新 |
| `201` | `0` | 创建成功 | 注册、创建会话、创建任务卡 |
| `202` | `0` | 已受理入队 | 提交诊断 `check`、提交正式验收 `finish` |
| `400` | `0` / 细分子码 | 请求参数非法 | 路径包含 `..`、无效枚举、空 `review`、非法 `begin/count` |
| `401` | `1001` / `1002` / `1003` | 未认证或凭据无效 | 缺少/失效 JWT（1001）、缺少/无效 `X-User-UUID`（1002）、账号密码错误或已禁用（1003） |
| `403` | `2001` / `2002` / `2003` / `2004` | 权限不足 | 非 ADMIN 访问管理接口（2001）、访问他人会话/他人节点（2002）、写入或删除 `ownedPaths` 之外的文件（2003）、邀请码错误或未开放注册（2004） |
| `404` | `0` | 资源不存在 | 任务卡/会话/文件/节点/作业不存在 |
| `409` | `3001`..`3008` | 状态或并发冲突 | 用户名重复（3001）、任务卡已被占用或已完成（3002）、前置依赖未完成或文件路径与活跃会话重叠（3003）、会话已进入终态或非预期状态（3004）、同一会话存在未结束的诊断/验收作业（3005）、`replace_file` 匹配次数不符或 `expectedSha256` 过期（3006）、三方合并冲突（3007）、达到并发会话上限（3008） |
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
  - `displayName`、`email` 可选；当 `configs/auth.yml` 中 `inviteCodeEnabled = true` 时 `inviteCode` 必填且须匹配配置的邀请码。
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
- `GET /work/projects` — 分页/全量列出活跃项目摘要（`id`, `slug`, `title`, `status`, `leanToolchain`, `runtimeLockSha256`）。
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
- **Response (`200`)**：包含 `targetPath`、`targetCode`、`targetSha256`、`splitDepth`、`createdBySplitId`、`invalidStatementStreak`、`dependsOn`（含状态）、`ownedPaths`、`deliverables`、`notesPaths`、`feedbacks`（持久化放弃/命题错误/回滚记录列表）、`claimable`、`unclaimableReason`。
- **典型错误**：`404`（任务卡不存在）。

#### 3) `POST /work/session` — 创建新会话并初始化工作区
- **认证**：`X-User-UUID`
- **Request Body**：
```json
{
  "projectId": "demo",
  "cardId": "C01"
}
```
- **执行流程**：
  1. 校验 `X-User-UUID` 对应用户有效且未达 `maxActiveSessionsPerUser` / `maxActiveSessionsGlobal`。
  2. 在 `integrationLock(project.id)` 内检查：任务存在且状态为 `READY`；全部 `dependsOn` 均为 `COMPLETED`；无其他活跃会话占用同一 `cardId` 或与 `ownedPaths` 中 `src/Impl/` 文件重叠。
  3. 取该项目最新主线版本 `currentRevisionId`，插入 `sessions` 记录（`state = ACTIVE`），从 `SourceStore` 检出独立工作区到 `dataDir/projects/<slug>/workspaces/<sessionId>/`（已有的 `src/Targets/*.lean` 与 `src/Specs/**` 物化并 chmod 只读；缺失的 `src/Impl/...` 与 `notes/<Code>.tex` 自动创建初始占位提示模板），更新 `cards.status = ACTIVE`。
- **Response (`201`)**：返回 `sessionId`, `projectId`, `cardId`, `cardCode`, `cardKind`, `targetPath`, `baseRevisionId`, `ownedPaths`, `deliverables`, `inactivityTimeoutSeconds`, `lastActivityAt`, `expiresAt`。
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

#### 5) `GET /work/session/{id}/status` — 获取会话状态与诊断/验收列表
- **认证**：`X-User-UUID`（须为会话持有者；已终态的会话仍允许原持有者只读查询最终结果）
- **Query 参数**：`limit`（可选，`Int`，默认 `20`，最多 `100`，限制返回的 `diagnostics` 与 `acceptances` 最近条数）
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "sessionId": "550e8400-e29b-41d4-a716-446655440000",
    "cardId": "C02a",
    "cardTitle": "中心化法向球面闭包构造",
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
    "changedFiles": [
      "src/Impl/Config/NormalSphereClosure.lean"
    ],
    "lastActivityAt": "2026-12-03T16:00:00Z",
    "expiresAt": "2026-12-03T18:00:00Z",
    "remainingSeconds": 7200,
    "failureReason": null,
    "createdAt": "2026-12-03T15:30:00Z",
    "finishedAt": null,
    "diagnostics": [
      {
        "id": "d1000000-0000-4000-8000-000000000001",
        "kind": "LEAN",
        "targetPath": "src/Impl/Config/NormalSphereClosure.lean",
        "state": "PASSED",
        "phase": "FINISHED",
        "workerNodeId": "w1000000-0000-4000-8000-000000000001",
        "workerNodeName": "pc-ubuntu-01",
        "slotIndex": 0,
        "sourceTreeHash": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
        "attempt": 1,
        "exitCode": 0,
        "failureReason": null,
        "buildSeedUsed": true,
        "durationMs": 14230,
        "logExcerpt": "Build completed successfully.",
        "createdAt": "2026-12-03T15:40:00Z",
        "startedAt": "2026-12-03T15:40:02Z",
        "finishedAt": "2026-12-03T15:40:16Z"
      }
    ],
    "acceptances": [
      {
        "id": "a1000000-0000-4000-8000-000000000001",
        "state": "RUNNING",
        "phase": "FULL_BUILD",
        "workerNodeId": "w2000000-0000-4000-8000-000000000002",
        "workerNodeName": "central-verifier-01",
        "slotIndex": 0,
        "baseRevisionId": "a1b2c3d4-1111-4222-8333-444455556666",
        "targetMainlineRevisionId": "a1b2c3d4-1111-4222-8333-444455556666",
        "candidateTreeHash": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        "publishedRevisionId": null,
        "changedFiles": ["src/Impl/Config/NormalSphereClosure.lean"],
        "conflictFiles": [],
        "auditPassed": false,
        "auditedDeclarations": 0,
        "rebaseAttempt": 1,
        "attempt": 1,
        "exitCode": null,
        "failureReason": null,
        "durationMs": null,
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
  "reasonCategory": "INVALID_STATEMENT",
  "reason": "Missing non-degeneracy hypothesis on the Poisson tensor",
  "evidence": "Counterexample with zero bracket contradicts the goal conclusion"
}
```
  - `reasonCategory`：`TOO_HARD` / `NEED_SPLIT` / `INVALID_STATEMENT` / `OTHER`（默认 `TOO_HARD`）。当为 `INVALID_STATEMENT` 时必须提供 ≥20 字符 `evidence`（否则 `400`）。
- **执行流程**：取消该会话在途作业、更新 `sessions.state = GIVEN_UP`、删除工作区、持久化记录至 `card_feedbacks`；若为 `INVALID_STATEMENT` 则递增 `cards.invalid_statement_streak`，一旦达到项目 `invalidStatementThreshold` 即由 `SplitRollbackService` 自动触发树形拆卡回滚（或终极卡转 `NEEDS_HUMAN_REVIEW` / `GENESIS` 重开），并在响应返回 `rollbackTriggered: Boolean`、`rolledBackSplitId` 与 `invalidStatementStreak`。

#### 6a) `POST /work/session/{id}/split` — 单汇点 DAG 自主拆卡（返回 `202`）
- **认证**：`X-User-UUID`（须为会话持有者且具备 `canSplitCard` 或 `ADMIN`）
- **Request Body**：提交 `children`（每张含 `code`, `title`, `kind`, `groupCode`, `priority`, `dependsOn`, `ownedPaths`, `targetCode`）、`rewireParentDependsOn`、`specFiles`（`src/Specs/*.lean` 词法禁含禁用词，且不可与新 `SPEC` 子卡 `ownedPaths` 重叠）与 `stubFiles`（临时桩代码：`src/Impl/*.lean` 或对应新建 `SPEC` 子卡专属 `src/Specs/*.lean`）。
- **卡型与路径规则**：
  - `GENESIS` 允许拆卡，但子卡 `kind` **必须为 `SPEC`**（前置定义卡），且要求尚未生成活跃 `TERMINAL` 卡；
  - `SPEC` 父卡可继续拆出 `SPEC` / `PROOF` / `MATH` 子卡；非 `GENESIS`/`SPEC` 父卡不允许拆出 `SPEC` 子卡；
  - `SPEC` 卡必须在 `ownedPaths` 声明至少一个 `src/Specs/*.lean`（可选搭配 `src/Impl/` 辅助良定义性模块）；任何 `src/Specs/*.lean` 路径在全项目及主线中严格唯一且不可覆写已存在文件。
- **执行流程**：由 `CardGraphValidator` 校验规模上限（`maxChildrenPerSplit=32`, `maxSplitDepth=10`）、`Specs/` 全局唯一性、并发实现路径互斥与诱导单汇 DAG 无环性后，冻结含 `stubFiles` 的临时树提交 `DiagnosticKind.SPLIT_TYPECHECK` 作业（`JobDispatcher` 在预检阶段对 `stubFiles` 中的 `src/Impl/` 与对应 `src/Specs/` 临时桩豁免 `sorry`）。Worker 类型预检通过后自动写入 `specFiles`、`card_splits` 与子卡（`SPEC` 卡的 `deliverables` 含其 `src/Specs/*.lean`），将父卡更新为 `BLOCKED` 并完结原会话为 `COMPLETED`（**`stubFiles` 绝不入主线**）；待所有子卡完成后父卡（包括 `GENESIS`）自动恢复 `READY`；无在线匹配 Worker 时响应包含 `warning`。

#### 6b) `POST /work/session/{id}/submit_terminal` — 完成创世 `GENESIS` 并提交终极卡（返回 `202`）
- **认证**：`X-User-UUID`（仅允许 `kind == GENESIS` 会话持有者调用；禁止对 `GENESIS` 调 `/finish`）
- **Request Body**：提交 `title`, `description`, `ownedPaths`（`src/Impl/...`）、`specFiles`、`stubFiles`、`targetCode`（锁定目标 `src/Targets/TERMINAL.lean`）与 `review`。
- **执行流程**：通过 `SPLIT_TYPECHECK` 桩类型预检后提交 `Specs/`、创建 `kind = TERMINAL` 卡片（`requireTerminalApproval=true` 时初始为 `PENDING_APPROVAL`，否则为 `READY`）并标记 `GENESIS` 为 `COMPLETED`；无在线匹配 Worker 时响应附带 `warning`。

#### 7) `POST /work/session/{id}/check` — 发起一次诊断
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "kind": "LEAN",
  "path": "src/Impl/FeatureA.lean"
}
```
  - `kind`：可选，默认当提供 `path` 时为 `LEAN`，不提供 `path` 时为 `CHECK`；可选值：`LEAN`（单文件及导入闭包编译）、`CHECK`（完整构建 + 公理审计诊断，不发布主线）、`SOURCE`（仅词法禁用词 + 模块可达性检查）。
- **Response (`202`)**：若请求 `kind != SOURCE` 且当前无匹配该项目 `runtimeLockSha256` 的在线诊断节点，依然安全落库 `QUEUED` 返回 `202`，并在 `CheckResponse.warning` 返回明确的排队告警提示。

#### 8) `POST /work/session/{id}/finish` — 发起中央正式验收
- **认证**：`X-User-UUID`（须为会话持有者；禁止对 `GENESIS` 卡调用）
- **前置校验**：
  - 全部 `changedFiles` 必须位于 `card.ownedPaths` 内且不能修改 `src/Targets/**`、`src/Specs/**` 或 `protectedPaths`；
  - 若项目启用 `requireCardNotes`（默认 `true`），检查工作区内 `notes/<Code>.tex` 存在且非空；
  - 检查工作区与主线中目标卡 `src/Targets/<Code>.lean` 的 SHA-256 与数据库 `card.targetSha256` 严格一致；
  - `SourceChecks` 词法检查通过（禁含 `sorry`/`admit`/`axiom`/`native_decide`/`implemented_by`/`unsafe`）。
- **Response (`202`)**：合并生成候选树并派发至满足 `allowAcceptance == true && runtimeLockSha256 in readyLocks` 的从属节点（无在线匹配验收节点时 `FinishResponse.warning` 明确提示）；当 `kind == TERMINAL` 的卡片通过正式验收并发布时，自动将所属项目置为 `COMPLETED`。

#### 9) `POST /work/session/{id}/list_files` — 列出工作区指定目录文件
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "path": "src/Impl/Config",
  "recursive": false,
  "maxDepth": 2
}
```
  - `path`：可选，默认 `""`（工作区根目录）；禁止绝对路径、`..`、反斜杠与隐藏内部目录（`.git`、`.lake`）。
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

#### 10) `POST /work/session/{id}/read_file` — 读取工作区文件内容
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
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "path": "src/Impl/Config/NormalSphereClosure.lean",
    "content": "import Specs.Basic\n...",
    "startLine": 1,
    "endLine": 68,
    "totalLines": 68,
    "truncated": false,
    "size": 1204,
    "sha256": "4b227777d4dd1fc61c6f884f48641d02b4d121d3fd328cb08b5531fcacdabf8a",
    "owned": true
  }
}
```

#### 11) `POST /work/session/{id}/write_file` — 写入或创建工作区文件
- **认证**：`X-User-UUID`（须为会话持有者）
- **权限与状态检查**：
  - `path` 必须匹配当前任务 `ownedPaths` 或位于 `scratch/` 下，且不能命中 `protectedPaths`（否则返回 `403/2003`）。
  - 若会话处于 `REVIEW`（正在正式验收）则拒绝写入并返回 `409/3004`。
  - 若文件不存在自动创建所需父目录与文件；采用临时文件 + `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` 写入，确保不会污染内容对象库。
- **Request Body**：
```json
{
  "path": "src/Impl/Config/NormalSphereClosure.lean",
  "content": "import Specs.Basic\n\nnamespace Impl.Config.NormalSphereClosure\n...",
  "expectedSha256": null
}
```
  - `expectedSha256`：可选乐观锁；若提供且与当前文件不符（或文件不存在时传了非空值）则返回 `409/3006`。
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "path": "src/Impl/Config/NormalSphereClosure.lean",
    "created": false,
    "size": 1520,
    "totalLines": 82,
    "sha256": "ef2d127de37b942baad06145e54b0c619a1f22327b2ebbcfbec78f5564afe39d"
  }
}
```

#### 12) `POST /work/session/{id}/delete_file` — 删除工作区文件
- **认证**：`X-User-UUID`（须为会话持有者）
- **权限检查**：仅允许删除 `ownedPaths` 或 `scratch/` 下的普通文件，禁止删除目录、符号链接或未拥有文件。
- **Request Body**：
```json
{
  "path": "scratch/probe.lean",
  "expectedSha256": null
}
```
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "path": "scratch/probe.lean",
    "deleted": true
  }
}
```

#### 13) `POST /work/session/{id}/replace_file` — 精确替换文件内容
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "path": "src/Impl/Config/NormalSphereClosure.lean",
  "oldText": "sorry",
  "newText": "exact rfl",
  "replaceAll": false,
  "expectedOccurrences": 1,
  "expectedSha256": "ef2d127de37b942baad06145e54b0c619a1f22327b2ebbcfbec78f5564afe39d"
}
```
  - `oldText` 不能为空字符串；当 `replaceAll = false` 时默认要求全文恰好出现 `expectedOccurrences`（默认 `1`）次，若实际匹配次数为 `0` 或多于预期则返回 `409/3006` 并在 `data` 中返回实际 `actualOccurrences`，避免静默误改！
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "path": "src/Impl/Config/NormalSphereClosure.lean",
    "replacements": 1,
    "size": 1524,
    "totalLines": 82,
    "sha256": "7902699be42c8a8e46fbbb4501726517e86b22c56a189f7625a6da49081b2451"
  }
}
```

#### 14) 配套工作辅助接口（强烈推荐纳入首期实现）

| 接口 | 说明 | Request / Query | Response `data` |
| --- | --- | --- | --- |
| `POST /work/session/{id}/refresh` | 将工作区中**非本任务拥有**的文件同步至最新主线，保留作者在 `ownedPaths` 中的本地修改并更新 `baseRevisionId`；若最新主线修改了作者已改动的 `ownedPaths` 则返回 `409/3007` | 无 | `{ "baseRevisionId", "updatedFiles": [...], "removedFiles": [...] }` |
| `GET /work/session/{id}/diagnostic/{diagId}/log` | 按字节偏移分页读取诊断完整日志（解决 status 仅含 4 KiB 摘要的问题） | `?offset=0&limit=65536` | `{ "diagnosticId", "state", "offset", "nextOffset", "eof", "content" }` |
| `GET /work/session/{id}/acceptance/{accId}/log` | 按字节偏移分页读取正式验收完整日志 | `?offset=0&limit=65536` | `{ "acceptanceId", "state", "offset", "nextOffset", "eof", "content" }` |

---

### 6.4 面板只读观测与监控接口（`/api/**`，支持 `?projectId=<slug>` 多项目上下文）

| Method & Path | 认证 | 说明 | Response `data` 结构 |
| --- | --- | --- | --- |
| `GET /api/projects` | 依 `publicDashboardRead` | 获取全部可用项目摘要列表（通过 SQL `GROUP BY` 一次性汇总 `completedCards`/`totalCards`/`activeSessions` 与节点就绪数） | `List<ProjectSummary>` |
| `GET /api/snapshot?projectId=...&view=overview\|full` | 同上（支持 `ETag` / `If-None-Match -> 304`） | 分项目进度快照：仅加载活跃会话（不加载 500 条历史）、Lean 模块通过 `LeanSourceIndexer.indexLeanCached` 按 `(path, sha256)` 缓存解析、移除遗留 `campaign` 与 `review` 360 字符截断 | `Snapshot` |
| `GET /api/task?projectId=...&id={cardIdOrCode}` | 同上 | 按需直接查询数据库单张任务卡完整 `ProgressNode`（含反馈与活跃会话，不触发全量快照重建） | `{ "revision": "...", "node": ProgressNode }` |
| `GET /api/module?projectId=...&id={moduleId}` | 同上 | 按需从内容缓存索引单个 Lean 模块的全部声明签名（不触发全量快照重建） | `LeanModule` |
| `GET /api/module-search?projectId=...&q={query}` | 同上 | 基于 `indexLeanCached` 缓存搜索该项目主线 Lean 声明名称与签名 | `{ "revision": "...", "query": "...", "ids": [...] }` |
| `GET /api/document?projectId=...&path={relPath}&line={n}` | 同上（支持 `ETag`） | 只读阅读该项目主线源码中的 `.lean`/`.tex`/`.md`/`.json` 文件 | `{ "path", "kind", "content", "line", "totalLines", "fingerprint" }` |
| `GET /api/project/overview?projectId=...` | 同上 | 直接读取当前项目总纲 `OVERVIEW.md` 供前端「全项目计划」展示 | `{ "path", "kind", "content", ... }` |
| `GET /api/project/docs?projectId=...` | 同上 | 列出项目 `docs/`、`OVERVIEW.md` 与 `notes/` 文件列表 | `List<WorkspaceFileEntry>` |
| `GET /api/project/doc/raw?projectId=...&path=...&download=false` | 同上 | 按原始字节流读取或下载 `docs/` 内任意文件（支持前端 `<iframe>` 内联预览 PDF、图片与下载） | Binary / Text Stream |
| `GET /api/operations` | 同上 | 实时诊断/验收排队与最近记录（`formal_active`/`ordinary_active`/`formal_recent`/`ordinary_recent` 均含 `projectId`/`cardCode`）、全局活跃领取任务 `claims`（`ActiveClaimRow`）、节点负载及零算力告警 `warnings`（移除遗留 `agent_wip_limit`/`central_threads`） | `OperationsSnapshot` |
| `GET /api/events?projectId=...&updates=revision` | 同上（支持 `?token=<jwt>`） | SSE 事件流，基于轻量 `AtomicLong` 自增序列推送按 `projectId` 过滤的 `RevisionEvent` 与 25s keepalive（零全量快照重算） | `text/event-stream` |
| `GET /api/monitor?range=1h\|5h\|1d\|3d` | 同上 | 全局集群 CPU/内存/磁盘/网络监控历史曲线（`TelemetryStore.downsampleHistory` 按 `bucket` 分桶均值降采样、`computeNetworkTotals` 估算周期累计流量）、节点角色与多锁状态 | `MonitorSnapshot` |
| `GET /api/leaderboard?scope=project\|all&projectId=...` | 同上 | 实时向 PostgreSQL 汇总处于 `COMPLETED` / `DESIGN` 状态的卡片及完成者统计排名（支持按单项目或全平台聚合，移除旧 `head` 版本校验，不一次性下发任务明细） | `LeaderboardResponse` |
| `GET /api/leaderboard/{userId}/tasks?scope=...&projectId=...&page=1&pageSize=20` | 同上 | 懒加载分页查询指定协作者在当前项目或全平台下已完成的卡片清单与耗时明细 | `LeaderboardUserTasksResponse` |
| `GET /api/queue-observations` | 同上 | 使用 PostgreSQL `AVG` / `PERCENTILE_CONT(0.9)` 实时汇总 `acceptances` 与 `diagnostics` 排队及执行窗口统计 | `QueueView` |
| `GET /api/queue-performance` | 同上 | 统计验收基于实测落库的 `prepareMs`/`buildMs`/`auditMs` 分阶段真实耗时（无任何比例估算）、慢请求与按节点诊断表现 | `PerformanceReport` |
| `POST /api/cards/{id}/approve?projectId=...` | JWT（需 `canApproveTerminal` 或 `ADMIN`） | 审批或驳回 `PENDING_APPROVAL` 终极卡（批准锁定 `READY` 或驳回回滚重拟） | `CardDetail` |

---

### 6.5 从属服务器管理接口（`/api/workers/**`）

#### 1) `GET /api/workers` — 查询从属服务器列表
- **认证**：JWT Bearer（支持可选 `?projectId=<slug>` 计算节点是否具备该项目 `runtimeLockSha256` 的 `runtimeMatched` 标志）
- **可见范围**：
  - `ADMIN`：返回全部已注册从属节点（含所属用户信息、在线状态、硬件参数、`readyLocks`/`preparingLocks`/`failedLocks`/`lockVersions`、槽位占用与角色）。
  - `USER`：返回自己名下的全部节点完整信息 + 可选 `scope=all` 查看全局集群节点的脱敏只读概览（`editable = false`）。

#### 2) `GET /api/workers/{id}/runtimes` 与 `POST /api/workers/{id}/provision` — 工具链供给状态与手动触发
- `GET /api/workers/{id}/runtimes`：查看指定节点持久化记录的多版本 `worker_runtimes` 准备状态（`PREPARING` / `READY` / `FAILED` 与错误原因）。
- `POST /api/workers/{id}/provision`（`ADMIN` 或节点所有者）：指定 `projectId`（或默认全部活跃项目），通过 `RuntimeProvisionManager` 立即向该节点下发 `central.prepare_runtime`。

#### 3) `PATCH /api/workers/{id}/slots` — 修改从属服务器槽位数
- **认证**：JWT Bearer
- **权限**：**节点所有者（`worker.ownerUserId == loginUser.id`）或 `ADMIN`**（其他人返回 `403/2002`）。
- **Request Body**：
```json
{
  "configuredSlots": 3
}
```
  - 校验：`1 <= configuredSlots <= worker.hardwareMaxSlots`（若超限返回 `400`）。
  - 落库后若节点在线，中央立即通过 WebSocket 下发 `central.config_update`；正在运行的作业不受中断，新调度即刻采用新槽数。
- **Response (`200`)**：返回更新后的 `WorkerNodeView`。

#### 3) `PATCH /api/workers/{id}/roles` — 设置从属服务器诊断/验收角色与启停
- **认证**：JWT Bearer（**仅 `ADMIN`**）
- **Request Body**（所有字段可选，局部更新）：
```json
{
  "allowDiagnostic": true,
  "allowAcceptance": true,
  "enabled": true,
  "label": "官方正式验收节点 #1"
}
```
  - 业务说明：管理员通过此接口明确指定哪些节点负责普通诊断、哪些节点负责中央正式验收（同一节点可兼任，亦可专机专用）。落库后立即推送 `central.config_update`。
- **Response (`200`)**：返回更新后的 `WorkerNodeView`。

#### 4) `DELETE /api/workers/{id}` — 删除已下线从属节点记录
- **认证**：JWT Bearer（节点所有者或 `ADMIN`）
- **前置校验**：仅允许删除当前离线且无活跃作业的节点（否则返回 `409`）。
- **Response (`200`)**：`data = { "id": "...", "deleted": true }`。

---

### 6.6 管理员控制接口（`/api/admin/**`，全部仅限 `ADMIN`）

| Method & Path | 功能 | Request Body 示例 | Response `data` |
| --- | --- | --- | --- |
| `GET /api/admin/projects` / `POST /api/admin/projects` | 查询全部项目 / 初始化并创建新形式化项目（支持 `useMathlib`/`mathlibRev` 一键启用 Mathlib 或自定义 `lakefileToml`（校验含 `Specs`/`Targets`/`Impl`/`Main`/`Test` 五库）与 `lakeManifestJson`（校验合法 JSON），写 `Revision #1` 并自动创建 `GENESIS` 初始卡） | `{ "slug", "title", "goal", "leanToolchain", "useMathlib", "mathlibRev", "lakefileToml", "lakeManifestJson", "overviewMarkdown", "docs", "seedFiles", "config": {...} }` | `List<ProjectSummary>` / `ProjectSummary` (`201`) |
| `GET /api/admin/projects/{id}` / `PATCH /api/admin/projects/{id}/config` | 查询项目详情 / 修改项目自治策略（`requireTerminalApproval`、`requireCardNotes`、`invalidStatementThreshold`、`deduplicateInvalidBySameUser`、`autoRollbackGenesis`、`maxSplitDepth`、`maxChildrenPerSplit`） | `{ "requireTerminalApproval": true, ... }` | `ProjectDetail` |
| `PUT /api/admin/projects/{id}/overview` / `GET /api/admin/projects/{id}/files` / `GET/POST/DELETE /api/admin/projects/{id}/docs` | 更新项目 `OVERVIEW.md`、列出全项目文件树（含 `docs/`、`src/Specs/`、`src/Targets/`、`src/Impl/`、`notes/` 与 DB 虚拟目标，且仅 `docs/` 标记 `owned=true` 可写）、仅限 `docs/` 的上传/文本写入/删除（支持 `?recursive=true`）并推进主线 Revision | `{ "content": "..." }` / `{ "path", "content" }` | 全项目或 `docs/` 条目列表或 Revision 信息 |
| `POST /api/admin/projects/{id}/docs/{batch,upload,rename}` | 批量写入文本（`batch`）、`multipart/form-data` 二进制/拖拽上传（`upload`，支持 `.pdf`/图片等最大 32 MiB）、文件或目录无损重命名移动（`rename`） | Multipart / `{ "files": {...} }` / `{ "fromPath", "toPath" }` | 上传结果与 Revision 信息 |
| `POST /api/admin/cards` / `PUT /api/admin/cards/{id}` | 在指定项目创建/更新任务卡（非 `GENESIS` 卡须绑定 `src/Targets/<Code>.lean` `targetCode` 并计算锁定 `targetSha256`；`SPEC` 卡须声明独占 `src/Specs/*.lean`，普通卡须位于 `src/Impl/`；活跃卡禁改 `ownedPaths`） | `{ "projectId", "code", "title", "kind", "dependsOn", "ownedPaths", "deliverables", "targetCode" }` | `CardDetail` |
| `GET /api/cards/{id}/approval-context` / `POST /api/cards/{id}/approve` | `ADMIN` 或 `canApproveTerminal` 拉取审批上下文（含完整 `src/Targets/<Code>.lean`、全量 `src/Specs/*.lean`、`SPEC` 定义卡列表、`GENESIS` 审查摘要与 `feedbacks`）并审批或驳回 `PENDING_APPROVAL` 终极卡（管理台同调 `/api/admin/cards/{id}/approve`） | `{ "approved": true, "reason": "..." }` | `CardApprovalContextResponse` / `CardDetail` |
| `POST /api/admin/cards/{id}/rollback` / `POST /api/admin/splits/{splitId}/rollback` | 管理员按目标子卡或拆卡 ID 手动触发树形拆卡回滚（保留已完成兄弟卡，撤回未完成子树并清理其 `Targets/` 契约） | `{ "reason": "..." }` | `SplitRollbackResult` |
| `DELETE /api/admin/cards/{id}` | 归档任务卡（置 `status = ARCHIVED`，仅允许无活跃会话且未被未完成任务依赖的卡片） | 无 | `{ "id", "status": "ARCHIVED" }` |
| `GET /api/admin/users?begin=0&count=20` | 分页查看全部用户（含 `canCreateCard`、`canSplitCard`、`canApproveTerminal`） | Query | `Slice<AdminUserView>` |
| `PATCH /api/admin/users/{id}` | 修改用户角色、禁用/启用及 Agent 能力开关（禁止取消最后一个 `ADMIN` 的管理员权限） | `{ "permission": "USER", "disabled": false, "canCreateCard": true, "canSplitCard": true, "canApproveTerminal": false }` | `AdminUserView` |
| `POST /api/admin/sessions/{id}/force_close` | 强制关闭异常会话、取消作业、删除工作区并释放卡片 | `{ "reason": "管理员手动释放" }` | `{ "sessionId", "state": "GIVEN_UP" }` |
| `POST /api/admin/jobs/{category}/{id}/cancel` | 取消指定诊断（`diagnostic`）或验收（`acceptance`）作业 | `{ "reason": "..." }` | `{ "jobId", "state": "CANCELLED" }` |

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
上报多锁就绪集合：`readyLocks: List<String>`、`preparingLocks: List<String>`、`failedLocks: Map<String, String>`、`lockVersions: Map<String, String>`、`sandboxed`、`hardware`（含 `recommendedSlots`, `hardwareMaxSlots`）与 `runningJobs`。

**`central.welcome`（Central -> Worker）**：
下发 `nodeId`、`requiredLocks: List<RuntimeSourceSpec>`（各活跃项目 `runtimeLockSha256` + `leanToolchain` + `lakefileToml` + `lakeManifestJson`）、`enabled`、`configuredSlots`、`allowDiagnostic`、`allowAcceptance`、`heartbeatIntervalSeconds`、`blobChunkBytes`；Worker 对 `requiredLocks` 中缺失条目自动触发本地工具链检查/准备，中央同步调 `runtimeProvisionManager.provisionMissingForNode`。

##### A2. 中央协同工具链自动供给帧
- **`central.prepare_runtime`（Central -> Worker）**：携带 `RuntimeSourceSpec` 指示 Worker 在隔离目录 `toolchainsDir` + `packagesDir` 中下载/绑定 `leanToolchain` 并准备依赖包。
- **`worker.runtime_progress`（Worker -> Central）**：上报 `runtimeLockSha256`, `leanToolchain`, `stage`, `message`。
- **`worker.runtime_ready`（Worker -> Central）**：上报就绪锁哈希，中央持久化到 `worker_runtimes` 与 `worker_nodes.ready_locks` 并立刻唤醒 `JobDispatcher` 派单。
- **`worker.runtime_failed`（Worker -> Central）**：上报 `reason`，中央记录失败并防止频繁盲目重试。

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
    "diskTotalBytes": 536870912000,
    "rxBytesPerSec": 1048576.0,
    "txBytesPerSec": 262144.0
  },
  "busySlots": [0],
  "freeSlots": [1],
  "runningJobIds": ["d1000000-0000-4000-8000-000000000001"]
}
```

##### C. 作业派发与增量文件同步

**`central.job_assign`（Central -> Worker）**：
携带 `jobId`, `category` (`DIAGNOSTIC`/`ACCEPTANCE`), `kind`, `projectId`, `targetPath`, `checkTargetOnly`, `allowSorryPaths`（用于 `SPLIT_TYPECHECK` 允许 `stubFiles` 含 `sorry`）, `sourceTreeHash`, `runtimeLockSha256`, `leanToolchain`, `allowedAxioms`, `forbiddenTokens`, `maxSeconds`, `manifest`。
  - 当 `category = "ACCEPTANCE"` 时，`kind = "ACCEPTANCE_FULL"`，强制执行全流程（词法检查 + 模块可达性 + Verified Seed 恢复 + 完整 `lake build Main Test` + `lake env lean test/Test/AxiomAudit.lean`）。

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
  - 若节点因资源不足/槽满/运行时不匹配拒单，发送 `worker.job_rejected`（含 `jobId`, `retryable: true`, `reason`），中央立即改派其他节点。

**二进制 Blob 分片帧（Central -> Worker，WebSocket Binary Frame）**：
为避免 Base64 膨胀 33% 带宽，缺失文件采用紧凑二进制帧传输，帧头固定格式如下：
```text
[0..3]    Magic: "VLBL" (4 bytes)
[4..35]   SHA-256 raw digest (32 bytes)
[36..43]  Total file size (Int64 big-endian, 8 bytes)
[44..51]  Chunk byte offset (Int64 big-endian, 8 bytes)
[52..end] Raw file chunk payload (<= blobChunkBytes)
```
全部缺失 Blob 发送完成后，中央发送文本帧 `central.blobs_complete`：
```json
{
  "type": "central.blobs_complete",
  "ts": "2026-12-03T16:01:01Z",
  "jobId": "d1000000-0000-4000-8000-000000000001",
  "sentCount": 1
}
```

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
```json
{
  "type": "worker.job_result",
  "ts": "2026-12-03T16:01:16Z",
  "jobId": "d1000000-0000-4000-8000-000000000001",
  "category": "ACCEPTANCE",
  "state": "PASSED",
  "exitCode": 0,
  "sourceTreeHash": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
  "runtimeLockSha256": "3f9a...c210",
  "auditPassed": true,
  "auditedDeclarations": 1482,
  "buildSeedUsed": true,
  "oomKilled": false,
  "retryable": false,
  "durationMs": 14230,
  "reason": null
}
```

**`central.job_cancel`（Central -> Worker）与 `worker.cancel_ack`（Worker -> Central）**：
```json
{ "type": "central.job_cancel", "ts": "2026-12-03T16:02:00Z", "jobId": "...", "reason": "Session given up" }
{ "type": "worker.cancel_ack", "ts": "2026-12-03T16:02:01Z", "jobId": "...", "state": "CANCELLED" }
```

#### 3) 断线恢复与幂等保证
- Worker 进程与执行中的 cgroup 子进程解耦：短暂网络抖动（如 10 秒断网）**不会中止**节点正在编译的 Lean 作业；重连后通过 `worker.hello.runningJobs` 重新对齐状态并续传剩余日志与结果。
- 仅当节点离线超过 `workerHeartbeatTimeoutSeconds`（默认 45 秒）且未重连，中央才将在该节点上的未完成作业标记为 `RESOURCE_FAILED` 并按 `maxDiagnosticRetries` 自动重排至其他健康节点；若原节点随后重连并上报旧作业 ID，中央返回 `central.job_cancel` 清理孤儿任务，绝不重复发布。

---

## 7. 核心子系统设计细则

### 7.1 分项目内容寻址存储、固定目录契约、目标锁定与三方合并

1. **项目初始化（`SourceStore.initializeProject`）**：管理员通过 `POST /api/admin/projects` 创建项目时，生成或校验标准化固定目录结构：`OVERVIEW.md`、`project.toml`、`lean-toolchain`、`lakefile.toml`（固定 5 个库：`Specs`、`Targets`、`Impl`、`Main`（`srcDir="src"`）及 `Test`（`srcDir="test"`））、`lake-manifest.json`、`docs/`、`src/Specs/Basic.lean`、`src/Main.lean`、`test/Test.lean`、`test/Test/AxiomAudit.lean`。全部文件内容去重写入全局共享 `dataDir/objects/<ab>/<sha256>`，并在 `dataDir/projects/<slug>/` 建立 `Revision #1` 与唯一创世卡 `GENESIS`。
2. **工作区检出、锁定契约保护与写入边界**：
   - 创建会话时从该项目最新主线检出到 `dataDir/projects/<slug>/workspaces/<sessionId>/`（普通文件拷贝；`src/Targets/*.lean` 与 `src/Specs/**` 物化后置只读权限；按需为该卡生成缺失的 `src/Impl/...` 与 `notes/<Code>.tex` 占位模板）。
   - `WorkspaceManager.resolveSafePath()` 拒绝绝对路径、`..`、反斜杠、`NUL`、符号链接逃逸与 `.lake`/`.git` 等内部目录。
   - **工作区写入边界与安全防护**：写/改/删强制校验路径命中 `card.ownedPaths` 或 `scratch/`（`src/Impl/` 与 `src/Specs/` 仅允许 `.lean` 文件），严禁修改 `protectedPaths` 及锁定目录 `src/Targets/`；`src/Specs/` 仅允许 `kind == CardKind.SPEC` 的卡片修改其独占声明的 `src/Specs/*.lean` 文件，其余卡片写入 `src/Specs/` 一律返回 `403`。`SourceChecks` 在屏蔽 Lean 注释与字符串时正确区分标识符素号 `x'` 与单行字符字面量 `'a'`/`'\''`，防止以带撇标识符绕过禁用词扫描；`SourceStore`/`BlobCache` 严格校验 64 位十六进制 SHA-256；`FileUtils.deleteRecursivelySafe` 基于 `NOFOLLOW_LINKS` 安全删除目录与符号链接本身，绝不穿透删除共享缓存目标；面板只读/监控/SSE 路由统一执行 `publicDashboardRead` 鉴权，静态文件采用规范路径前缀防护，SVG 预览附带 `X-Content-Type-Options: nosniff` 与沙箱 `Content-Security-Policy`；`Locks<K>` 采用守护清理线程与引用恒等比对避免 GC 竞态。
3. **四项自治机制闭环（`CardSplitService` & `SplitRollbackService`）**：
   - **目标与实现解耦 + 笔记约束**：每张标准/终极卡绑定锁定文件 `src/Targets/<Code>.lean` 与数据库 SHA-256 指纹 `card.targetSha256`；普通卡实现代码统一放在语义化命名 `src/Impl/...` 下，而 `SPEC` 定义卡交付独占 `src/Specs/*.lean`（及可选辅助 `src/Impl/` 良定义性证明），并与个人数学笔记 `notes/<Code>.tex`（`requireCardNotes=true` 时提交验收校验非空）同属卡片所有区。
   - **创世 `GENESIS` → 前置 `SPEC` 定义卡（可选） → 终极卡 `TERMINAL`**：`GENESIS` 会话无目标锁定文件，在阅读 `OVERVIEW.md` / `docs/` 后，既可直接通过 `/submit_terminal` 提交 `src/Targets/TERMINAL.lean` 与 `Specs/`，也可先调用 `/split` 拆出 `kind == SPEC` 的前置定义卡 DAG 分治复杂定义与良定义性证明（`SPEC` 卡全部 `COMPLETED` 后 `GENESIS` 自动恢复 `READY` 再提交 `TERMINAL`）；`SPLIT_TYPECHECK` 预检通过后创建 `TERMINAL` 卡（`requireTerminalApproval=true` 时初始为 `PENDING_APPROVAL`，需具备 `canApproveTerminal` 或 `ADMIN` 在审阅全量目标与 `Specs/` 代码后批准为 `READY`）并完结 `GENESIS`。当 `TERMINAL` 卡最终通过正式验收时，所属项目自动流转为 `COMPLETED`。
   - **单汇点 DAG 拆卡（`CardGraphValidator`）**：子卡数量受 `maxChildrenPerSplit`（默认 `32`）、深度受 `maxSplitDepth`（默认 `10`）约束；同层并发未完成兄弟卡在 `src/Impl/` 上互斥；诱导子图 `G_split` 保证全图无环、全部新增子卡均存在有向路径抵达被拆父卡且唯一出度为 0 的汇点即父卡；临时 `stubFiles` 随 `SPLIT_TYPECHECK` 丢弃，绝不入主线。
   - **结构化放弃与连续「命题错误」回滚**：`giveup` 支持 `INVALID_STATEMENT`（强制 ≥20 字符 `evidence`）；默认 `deduplicateInvalidBySameUser=false`（允许同用户不同独立 AI 会话独立累计）；达到 `invalidStatementThreshold`（默认 `3`）时，由 `SplitRollbackService` 在 `integrationLock(projectId)` 内递归撤回生成该卡的那一次 `split`（将未完成子孙卡与会话置为 `ROLLED_BACK`，**保留主线中已 `COMPLETED` 的并发兄弟卡及实现模块**，提交新 Revision 清理被回滚卡对应的 `src/Targets/<Code>.lean` 并重建 `src/Main.lean` 与 `AxiomAudit.lean`，汇总证据写入父卡 `card_feedbacks` 恢复父卡状态）；终极卡触发时按 `autoRollbackGenesis` 转 `NEEDS_HUMAN_REVIEW` 或重开 `GENESIS`。
4. **三方合并与验收发布（`AcceptanceService`）**：
   - `MergeEngine.threeWayMerge` 在最新主线上叠加变更（忽略 `scratch/`、`LeanImportsGenerator.GENERATED_PATHS` 与锁定 `src/Targets/`）；合并后重建 `src/Main.lean`、`test/Test.lean`、`test/Test/AxiomAudit.lean`，并对工作区/候选树执行目标 SHA-256 防篡改校验、`SourceChecks` 词法校验与 `requireCardNotes` 检验。
   - 从属验收节点通过 `lake build Main Test` + `lake build Targets.<Mod>` + `lake env lean test/Test/AxiomAudit.lean`（`AxiomAudit.lean` 同时导入 `Targets.*` 并仅对 `JobPhase.AXIOM_AUDIT` 阶段输出执行公理扫描，缺失 `AxiomAudit.lean` 即判失败）后，中央在 `integrationLock(projectId)` 内复核候选树哈希与目标契约 SHA-256，发布新 Revision、删除工作区并广播 SSE（主线并发推进时最多自动 `maxRebaseAttempts = 3` 次）。

### 7.2 多版本 Lean 工具链自动供给（`ToolchainManager` & `RuntimeProvisionManager`）与资源隔离

1. **分项目工具链锁定与自动供给**：
   - 中央根据每个项目主线的 **`lean-toolchain` + `lakefile.toml` 中的 `[[require]]` 外部依赖块 + `lake-manifest.json` 中的 `"packages"` 规范化列表** 计算确定性 `runtimeLockSha256`（自动忽略项目 `name`、`version`、`defaultTargets`、`[[lean_lib]]`、`srcDir` 及 manifest 根项目 `"name"`），使得相同 Lean 版本与相同外部依赖的不同项目/重置后的新项目直接复用同一锁而不重复生成环境；而 `BuildSeedCache` 仍单独校验完整项目 `lakefile.toml` 以隔离 `.lake/build` 缓存。
   - 从属节点（含内置 `central`）启动时扫描本地 `toolchainsDir` 与 `packagesDir`，上报 `readyLocks`、`preparingLocks`、`failedLocks`、`lockVersions`。当收到 `central.welcome.requiredLocks` 或 `central.prepare_runtime`（且 `autoProvision=true`）时，优先匹配 `offlineLocalToolchains`（按精准字符串、去掉前缀或通配 `*`）或在完全隔离的 `toolchains/<sanitized>/` 目录从镜像下载解压 Lean Release 并准备 `packages/<lockSha>/` 依赖（含 `lake-manifest.json` 外部包时执行 `lake env true` 物化锁定包，否则含 `[[require]]` 时执行 `lake update --keep-toolchain` 解析依赖；检测到 `mathlib` 依赖或 `.lake/packages/mathlib` 时自动执行 `lake exe cache get` 拉取预编译 `.olean` 缓存），命令均隔离置空 `ELAN_HOME` 并重定向 `XDG_CACHE_HOME` 至 `packagesRoot/.cache`，默认 `packageDownloadTimeoutSeconds = 1800`，**严禁污染宿主机 `~/.elan` / `~/.lake` / `~/.cache`**。
   - **工作区依赖注入（`ToolchainManager.linkOrCopyPackagesFromRoot`）**：在作业工作区链接 `.lake/packages/*` 的同时，若工作区缺少 `lake-manifest.json` 而 `packages/<lockSha>/lake-manifest.json` 存在，则补充拷贝该 manifest（不覆盖已有 manifest），保证离线复用 `.olean` 缓存而不触发重解析。
2. **锁感知的执行隔离与暖缓存**：
   - `LeanExecutor` 根据 `assign.runtimeLockSha256` 与 `assign.leanToolchain` 精选对应版本的 `lean`/`lake` 二进制注入子进程 `PATH` 最前，并按 `runtimeLockSha256` 与诊断/验收用途隔离 `BuildSeedCache` 诊断暖缓存与验收 Verified Seed（独立拷贝 `.lake/build` 并在复用前清理已删 `Impl`/`Targets` 模块残留 `.olean`，绝不硬链接，且每次仍执行内容 trace 的 `lake build` 与 `AxiomAudit.lean`；进程取消时终止子进程树与 systemd unit 并确保清理作业临时目录）。
   - 支持 `allowSorryPaths` 在 `SPLIT_TYPECHECK` 时仅对临时 `stubFiles` 豁免 `sorry` 词法检测，而对其 `src/Targets/*.lean` 与 `src/Specs/**` 严格禁含禁用词。
3. **Linux cgroup v2 与防 OOM（`CgroupGuard`）**：
   - 生产环境使用缓存探测后的 `systemd-run --user`（传递 `--working-directory` 与 `--setenv`，限制 `MemoryMax`、`MemorySwapMax=0`、`TasksMax=4096`、`RuntimeMaxSec`）并可选结合 `bwrap --unshare-net` 绑定作业目录、工具链与依赖只读挂载；若检测到 `oom_kill` 或退出码 `137`，回传 `RESOURCE_FAILED` (`retryable=true`) 触发自动重排。

### 7.3 调度器（`JobDispatcher`）、零节点排队告警与超时豁免（`SessionLifecycleService`）

- **调度条件、故障恢复与安全校验**：验收队列优先于诊断队列，队内 FIFO；仅向满足 `online && enabled && runtimeLockSha256 in live.readyLocks && freeSlots.isNotEmpty()` 且角色匹配（`allowAcceptance` / `allowDiagnostic`）的节点派单。内置 `central` 执行器通过进程内 `CentralLocalExecutor` 直连 `JobDispatcher` 与 `SourceStore`（无需绑定用户、无需 WebSocket 与 Blob 传输），且在调度普通诊断时若启用 `preferRemoteForDiagnostic` 并存在空闲远程诊断节点则优先派往远程节点；`TelemetryStore` 与 `OperationsService` 将内置 `central` 与中央监控/性能看板合二为一，避免重影。中央启动时自动回收上次异常退出遗留的在途作业，Worker 断线/心跳超时/删除时立即 `handleWorkerDisconnected` 触发重试或失败，并设 30s `DISPATCHING` ACK 超时、`workerNodeId` 归属核验、异步 Blob 分片下发（校验 `missingBlobs` 归属当前 manifest）、单分片 256 KiB / 单日志 32 MiB 上限与 Worker 断线重连后待回传结果队列。
- **零在线算力节点安全排队**：当无匹配算力节点在线时，`check`（非 `SOURCE`）、`finish`、`split`、`submit_terminal` 均安全落库 `QUEUED` 返回 `202` 并在响应中附带 `warning`；`GET /api/operations` 的 `warnings` 实时汇总缺节点/供给中提示；待匹配 Worker 上线或工具链供给就绪并上报 `worker.runtime_ready` 后自动恢复派单。
- **活跃诊断与验收会话超时豁免**：`SessionLifecycleService.sweepExpiredSessions()` 除豁免 `REVIEW` 及存在未结束 `acceptances` 的会话外，同步豁免存在未结束 `diagnostics`（含 `SPLIT_TYPECHECK` 处于 `QUEUED`/`DISPATCHING`/`RUNNING`）的会话不被不活动超时误删工作区。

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
| `heartbeat` / `status` / `refresh` | 续期 / 状态轮询 / 从主线刷新非拥有文件 |
| `split --spec-file <split.json> [--wait] [--timeout S]` | `POST /work/session/{id}/split` —— 提交单汇 DAG 子卡与临时桩预检 |
| `submit-terminal --spec-file <term.json> [--wait] [--timeout S]` | `POST /work/session/{id}/submit_terminal` —— `GENESIS` 提交终极卡 |
| `giveup [--category INVALID_STATEMENT\|TOO_HARD\|NEED_SPLIT\|OTHER] --reason "..." [--evidence "..."]` | `POST /work/session/{id}/giveup` —— 结构化放弃并触发回滚检测 |
| `check [--kind LEAN\|CHECK\|SOURCE] [--path FILE] [--wait] [--timeout S]` | `POST /work/session/{id}/check` |
| `finish --review-file <path> [--wait] [--timeout S]` | `POST /work/session/{id}/finish` |
| `ls` / `read` / `write` / `delete` / `replace` | 工作区文件操作（修改 `src/Targets/**` 等由服务端返回 `403`） |
| `log --diagnostic <id> \| --acceptance <id> [--follow] [--timeout S]` | 分页/跟踪完整作业日志 |

- **单卡任务边界（One Session = One Card）与多会话并发隔离**：`AGENTS.md` / `CLAUDE.md` / `GEMINI.md` 与四大 `SKILL.md` 明确约定：**每次接到“领取并完成一个任务”指令时，始终领取一张新的 `READY` 卡片，严禁擅自接管同账号下的其他 `activeSessions`（除非用户明确给出 `--session <ID>`）**；遇到大型/多引理卡或复杂定义 `GENESIS` 时鼓励主动调用 `vl.sh split` 拆为单汇点子卡 DAG；一旦所领卡片达成任一终态（`finish` PASSED / `split` PASSED / `submit-terminal` PASSED / `giveup`），立即向用户汇报并硬停止，严禁自己认领拆出的子卡或第二张卡。`voirilean.py` 所有会话子命令均支持 `--session <ID>` 与 `VOIRILEAN_SESSION` 环境变量，避免并发多会话覆盖本地 `.voirilean/session.json`；结束清理仅在匹配当前 `sessionId` 时删除本地状态，并完整拉取终态日志尾部。
- **限时等待约定**：`check --wait` 与 `log --diagnostic --follow` 默认 `--timeout 600`（硬上限 `1800s`）；`finish --wait`、`split --wait`、`submit-terminal --wait` 与 `log --acceptance --follow` 默认 `--timeout 1200`（硬上限 `3600s`）。超时（`<=0` 报错，超过硬上限自动截断并在 `stderr` 提示）到达时 **不取消服务端后台作业**，打印 `jobId` 与恢复命令并以退出码 **`124`** 退出。

---

## 8. 面板前端复用与适配方案（`frontend/`）

以 React + TypeScript 面板（5 大观测视图 + 节点管理 + 系统管理）承载多项目自主形式化全链路可视化：

- **统一自定义表单控件（`FormControls.tsx`）与去遗留清理（`scope.ts`, `TaskHolders.tsx`）**：
  - 全站彻底移除浏览器原生 `<select>` 与原生 Checkbox，统一使用自定义深青色调组件 **`VlSelect`**（支持键盘方向键/回车/Esc 与无溢出遮挡弹出层）与 **`VlCheckbox`**；
  - 清除 `scope.ts` 中基于中文 `evidence` 魔术字判断、`campaign`/`horizon`/`P00` 遗留逻辑，直接依据 `CardStatus`/`CardKind` 分类；重写 `TaskHolders.tsx` 去除 Git Author/Committer 残留文案，直接展示 Voirilean 在线用户、会话状态与到期时间。
- **多项目上下文与「项目情况」局部项目切换**：移除顶栏全局项目选择器与遗留 `ViewScope`/`CampaignSummary`，将项目切换 **`VlSelect`** 仅放在「项目情况」页标题旁（仅「项目情况」挂载 `useSnapshot` 与带 `?projectId=` 的 SSE `/api/events`）；支持 `/?projectId=...&task=...` 与 `/?task=project:card` URL 深链接直达指定项目与卡片；「项目情况」页提供 **「全项目计划」** 按钮直连 `GET /api/project/overview` 打开 `OVERVIEW.md`，底部「项目说明」链接指向 `https://github.com/CyanTachyon/Voirilean`。
- **DAG 视图、锁定目标与反馈/回滚展示（`App.tsx`, `GraphView.tsx`, `DocumentViewer.tsx`, `scope.ts`）**：
  - 节点清晰展示 `GENESIS`、`TERMINAL`、`PENDING_APPROVAL`、`NEEDS_HUMAN_REVIEW` 与 `ROLLED_BACK`，通用分组标签（`ROOT`/`S`/`G`/`T`/`分组 X`）；模块视图按规范导入名匹配模块间 `imports` 依赖边与 `src/test` 声明链接，点击卡片或模块直接调用按需 `/api/task` 与 `/api/module`；支持浏览器前进/后退 `popstate` 同步、登录态失效（`401` 排除密码错 `1003`）事件驱动 SSE 重连与 `AbortController` 防竞态；
  - `DocumentViewer.tsx` 在切换文件/手动刷新时按需读取主线源码或文档，移除无条件 5 秒轮询；
  - 任务详情侧栏展示 `targetPath` 锁定目标签名预览、语义化 `src/Impl/` 交付文件、KaTeX 渲染的 `notes/<Code>.tex` 笔记、`createdBySplitId` / `invalidStatementStreak`、历史 `feedbacks` 记录以及具备权限用户的终极卡行内「审批通过 / 拒绝并退回 GENESIS」操作与管理员手动回滚触发。
- **算力节点、服务器与队列/性能观测（`WorkerManager.tsx`, `OperationsPanel.tsx`, `DashboardPages.tsx`, `QueueMetrics.tsx`, `PerformanceDetails.tsx`）**：
  - `OperationsPanel.tsx` 与「项目情况」完全解耦，单请求直连 `GET /api/operations` 展示告警、排队队列（`QueueRow.nodeId` 精准跳转服务器详情）与「领取中的任务」；「领取中的任务」右上角提供项目筛选 **`VlSelect`**（默认「全部项目」，全项目模式按 `project:card` 显示、单项目按 `card` 显示），且**仅在「领取中的任务」卡片上展示管理员 `强制 Giveup` 按钮**（队列不再显示）；
  - `DashboardPages.tsx` 与 `QueueMetrics.tsx` 全面对齐真实会话状态（`active`/`validation_failed`/`conflict`）与 `JobPhase` 阶段（`queued`/`syncing`/`source_check`/`seeding`/`compiling`/`full_build`/`axiom_audit`/`publishing`），双角色节点卡片同时显示诊断运行数与正式验收队列数，移除遗留 `ProjectTraffic`/`Credit` 死代码并修正多项目任务深链接；
  - `PerformanceDetails.tsx` 仅展示真实落库测量的 `prepare` / `build` / `audit` / `finish` 四阶段耗时，彻底删除虚假百分比、`between` 与旧 `extra` 阶段字段；
  - `WorkerManager.tsx` 将系统内置 **`中央服务器 (central)`** 纳入统一管理（标记「系统内置」、不可删除，仅 `ADMIN` 可修改槽位数与 4 项策略开关：`负责诊断`、`负责中央验收`、`启用调度`、`普通诊断优先远程`），右上角提供可选目标项目 **`VlSelect`** 检查 `runtimeMatched`，按 Lean 工具链版本对 `readyLocks` 聚合去重展示就绪徽章，支持手动下发 `POST /api/workers/{id}/provision`。
- **协作者榜单（`Leaderboard.tsx`）**：实时请求 `GET /api/leaderboard` 查询 PostgreSQL 中处于 `COMPLETED` / `DESIGN` 状态的卡片归属与类型/历时统计，右上角提供项目 **`VlSelect`** 下拉筛选（默认 **`全部项目`**）；默认仅展示统计排行与数量徽章，点击某位协作者行后再打开详情弹窗，通过 `GET /api/leaderboard/{userId}/tasks` 懒加载并分页展示其已完成卡片清单（支持直接跳转对应项目任务卡）。
- **管理员控制台与「项目文件」浏览器（`AdminPanel.tsx`, `ProjectDocsDrive.tsx`）**：
  - 采用两级清晰导航：默认展示「项目列表」卡片网格（右上角 **`+ 新建项目`** 弹窗支持勾选 **`启用 Mathlib 依赖`** 与 `rev` Tag，以及折叠区编辑/导入自定义 **`lakefile.toml`** 模板与 **`lake-manifest.json`**；移除冗余的「设为看板当前项目」按钮）与「用户与权限」顶层 Tab；点击任意项目进入单项目配置工作台，内设四个子页签：
    1. **`项目文件`**（`ProjectDocsDrive.tsx`）：支持浏览完整项目目录树（含 `docs/`、`src/Specs/`、`src/Targets/`、`src/Impl/`、`notes/` 与 `OVERVIEW.md`，带快捷目录胶囊、面包屑与行号只读代码查看器/下载），并严格限定**仅 `docs/` 目录允许上传/拖拽上传、新建文档/文件夹、重命名、文本编辑保存与删除**，`docs/` 之外所有目录与 Lean 源码均保持只读保护；
    2. **`任务卡与审批`**：针对 `PENDING_APPROVAL`（如 `TERMINAL`）与 `NEEDS_HUMAN_REVIEW` 卡片内置 **TCB 代码审阅面板**（自动拉取 `/api/cards/{id}/approval-context`，按标签页切换查看 `src/Targets/<Code>.lean` 锁定契约与全部 `src/Specs/*.lean` 公共定义、区分加载中与空上下文状态、展示前置 `SPEC` 定义卡、`GENESIS` 审查摘要、`feedbacks` 报错依据、审批备注输入以及「在项目文件中查看」直达跳转），同时支持 **`+ 创建独立任务卡`** 弹窗（含 `SPEC` 类型、内联错误提示、提交防重与 Esc 关闭）与项目卡片总览表；
    3. **`总纲 (OVERVIEW.md)`**：支持在线编辑与从本地导入 `.md` 保存（仅在切换项目 ID 时重载，避免后台刷新覆盖未保存编辑）；
    4. **`基本信息与自治策略`**：完整回显并编辑项目标题、状态（含 `INITIALIZING`/`ACTIVE`/`COMPLETED`/`ARCHIVED`）、Toolchain 与 7 项自治参数。
  - 用户管理表支持在线切换每用户的 `canCreateCard`、`canSplitCard`、`canApproveTerminal` 能力开关与管理员角色。

---

## 9. 本地隔离测试体系与端到端验证方案

> 所有测试基础设施、PostgreSQL 容器数据、独立下载的 Lean 工具链、临时工作目录、测试代码与运行日志**全部隔离保存在 `Voirilean/test/` 目录内部**（已在 `.gitignore` 中忽略），严禁修改或污染宿主机全局环境（包括 `~/.elan`、`~/.lake`、全局 PostgreSQL 或 Docker 全局命名卷）。

### 9.1 `test/` 目录完整结构

```text
Voirilean/test/
├── docker-compose.yml                  # 独立 PostgreSQL 16 容器编排（本地 bind mount ./pgdata，端口 127.0.0.1:15432）
├── pgdata/                             # [运行时生成] PostgreSQL 数据卷目录，完全落在 test/ 内
├── toolchain/                          # [脚本自动下载] 独立 Lean 4 发行包解压目录（如 lean-4.16.0-darwin_aarch64/）
├── sample-lean-project/                # 纯 Lean 4 固定布局测试工程（src/{Main.lean,Specs,Targets,Impl}, test/{Test.lean,Test/AxiomAudit.lean}, notes/, docs/, OVERVIEW.md, project.toml）
├── central/                            # 中央服务器测试 workDir（config.yaml、configs/*.yml、data/）
├── worker-diag/                        # 1 号诊断从属节点（配 offlineLocalToolchains 仅 allowDiagnostic）
├── worker-accept/                      # 2 号正式验收从属节点（配 offlineLocalToolchains，管理员授权 allowAcceptance=true）
├── worker-unready/                     # 3 号离线/未匹配节点（autoProvision=false 且无本地工具链，验证 runtime_failed 与零派单）
├── downloaded-workspace/               # 从 /api/user/workspace.zip 解压的开箱即用 Agent 工作区
├── scripts/
│   ├── setup_env.sh                    # 启动 Docker Compose PG、下载 Lean 4 到 test/toolchain/、构建并冒烟测试 sample-lean-project
│   ├── UnitChecks.java                 # 核心模块单元测试（SourceChecks、FileUtils、BlobBinaryCodec、MergeEngine、CardGraphValidator）
│   ├── run_all_tests.py                # 端到端全功能自动化测试主脚本（覆盖 T1~T12，异常即停并自动清理子进程）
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
- `test/sample-lean-project/` 采用平台统一的固定 `src/`（含 `Main.lean`、`Specs/Basic.lean`）+ `test/`（含 `Test.lean`、`Test/AxiomAudit.lean`）+ `OVERVIEW.md` + `docs/` 结构；Worker 测试节点 `worker-diag` 与 `worker-accept` 在 `configs/runtime.yml` 中配置 `offlineLocalToolchains` 指向 `test/toolchain/`，由中央通过 `central.prepare_runtime` 下发完成就绪绑定，而 `worker-unready` 设 `autoProvision=false` 且不配置本地工具链以验证失败回执 `worker.runtime_failed` 与零误派。
- `setup_env.sh` 会在独立临时目录 `test/tmp-smoke/` 内实测一次 `lake build Main` + `lake env lean test/Test/AxiomAudit.lean`，提前确认独立工具链在本机可正常编译并审计通过（随后删除 `test/tmp-smoke/`）。

### 9.4 全面测试矩阵（UnitChecks + T1 ~ T14）

| 用例组 | 覆盖子系统 | 实际验证检查点（均须全量 `[PASS]`） |
| --- | --- | --- |
| **UnitChecks** | `SourceChecks`、`MergeEngine`、`FileUtils`、`BlobBinaryCodec`、`BlobCache`、`CardGraphValidator`、`SourceStore`、`LeanImportsGenerator`、`ToolchainManager`、`LeanSourceIndexer`、`TelemetryStore`、`Locks` | 验证注释/字符串掩码屏蔽伪禁用词、Lean 带撇标识符 `x'` 不绕过 `sorry` 扫描并捕获真实 `sorry`/`axiom`；`normalizeRelativePath` 路径遍历拦截与 `deleteRecursivelySafe` 符号链接不穿透删除外部文件；`BlobBinaryCodec` 分片编解码与 `BlobCache` 重复分片组装及越界校验；`MergeEngine` 三方合并与 `scratch/` 忽略；`CardGraphValidator` 单汇点诱导子图、`GENESIS -> SPEC` 规则、成环/孤儿拦截、目录前缀路径互斥与目标禁用词检验；`SourceStore.computeRuntimeLockSha256Canonical` 忽略项目名/`[[lean_lib]]` 并按 Lean 版本与外部依赖计算锁哈希；`LeanImportsGenerator` Mathlib 模板与 5 库 `[[lean_lib]]` 校验；`ToolchainManager` 外部依赖 / Mathlib 缓存识别与 `lake-manifest.json` 兜底复制（不覆盖已有文件）；`LeanSourceIndexer.indexLeanCached` 按 `(path, sha256)` LRU 缓存命中不重复解析源码；`TelemetryStore.downsampleHistory` 与 `computeNetworkTotals` 分桶均值降采样与周期累计流量积分；`Locks<K>` 同键复用与异键隔离。 |
| **T1** | 双模式启动、11 表建表与空项目首启 | `non_java17_rejected`、`missing_mode_rejected`、`first_run_central_config_generation`、`first_run_worker_config_generation`、`migrate_creates_11_tables_and_partial_index`（核对全部 11 张表与 `ux_sessions_active_card`）、`central_startup_and_empty_projects`。 |
| **T2** | 用户注册、邀请码、JWT/UUID 失效、能力字段与 ZIP 工作区 | `auth_register_login_and_capabilities`（校验 `canCreateCard`/`canSplitCard`/`canApproveTerminal`、改密 JWT 失效、重置 UUID 拦截）、`workspace_zip_extracted_and_usable`（验证 `workspace.zip` 含 `skills/*/SKILL.md` 与 `templates/*.example.json`，并运行 `vl.sh doctor` 检验 `GET /work/me`）。 |
| **T3** | 多项目固定布局创建、依赖校验、项目文件与 docs/ 写边界、自主建卡 | `multiproject_creation_and_fixed_layout`（创建 `demo`/`proj2` 并自动生成 `GENESIS` 与固定目录；校验非法自定义 `lakefileToml` 缺库或损坏 `lakeManifestJson` 返回 `400`；验证 `GET /api/admin/projects/demo/files` 全目录只读/可写边界仅 `docs/` 标记 `owned=true`、`docs/` multipart 上传 PDF 二进制、`GET/DELETE /api/admin/projects/demo/docs`、`docs/rename`、`vl.sh doc` 对二进制返回 `400` 及 `vl.sh download` 字节一致下载）、`agent_create_card_rbac_and_locked_targets`（开关用户权限、`POST /work/cards` 自主建卡、`403`/`400` 边界检查与管理员 `force_close`）。 |
| **T4** | 多项目路径隔离、锁定目标写保护与不活动超时清理 | `multiproject_path_isolation_on_claim`、`locked_target_write_guard_timeout_and_force_close`（验证 `vl.sh docs/doc/start/ls/read/write/replace/delete`、写 `src/Targets/*.lean` 返回 `403`、短超时清理工作区与 `giveup`）。 |
| **T5** | 从属节点工具链自动供给、角色/槽位权限与断线重连 | `worker_auto_provision_ready_and_failed_locks`（`worker-diag`/`worker-accept` 自动就绪 `readyLocks`，`worker-unready` 上报 `worker.runtime_failed`）、`worker_roles_and_slots_rbac`（含断线重连恢复）。 |
| **T6** | 真实 Lean 4.16.0 诊断与多锁暖缓存命中 | `diagnostic_source_and_lean_file`（`SOURCE`、`LEAN` 失败与修复通过）、`diagnostic_check_cold_and_warm_seed`（`CHECK` 冷构建后第二次命中暖缓存 `buildSeedUsed=true`，`worker-unready` 零作业）。 |
| **T7** | 笔记校验、公理审计拦截、目标防篡改与并发三方合并 | `T7a_notes_and_T7b_axiom_audit_enforced`（缺 `notes/<Code>.tex` 拒收、`sorry` 拦截、`sorryAx` 由 `AxiomAudit.lean` 在 `worker-accept` 检出）、`T7c_tamper_rejected_T7d_T7e_merge_passed`（篡改工作区锁定 Target 报 `403`、`C01`/`C02`/`C03` 并发提交 + `refresh` 合并通过）。 |
| **T8** | 多项目面板只读接口、SSE、SQL 实时榜单与分页、监控与静态资源 | `panel_multiproject_monitor_and_static_ok`（校验 `/api/projects`、`/api/snapshot`、`ETag` 304、`/api/task`、`/api/document`、`/api/operations`、`/api/leaderboard` 实时 SQL 聚合（单项目与 `scope=all`，不含旧 `head`/`version`）、`/api/leaderboard/{userId}/tasks` 懒加载分页、`/api/monitor` 与前端静态页面）。 |
| **T9** | `GENESIS → submit_terminal → 审批 → TERMINAL` 完成项目终态 | `genesis_to_terminal_approval_and_project_completed`（禁止 `GENESIS` 调 `/finish`；`/submit_terminal` 触发 `SPLIT_TYPECHECK` 通过后生成 `PENDING_APPROVAL` 终极卡；管理员 `/api/cards/TERMINAL/approve` 批准锁定后完成证明，`e2e-flow` 项目状态自动置为 `COMPLETED`）。 |
| **T10** | 单汇 DAG `split`、临时 `stubFiles` 丢弃与异常拆卡拦截 | `split_single_sink_dag_typecheck_and_non_persisted_stubs`（拒绝双汇/成环/`Specs/` 含 `sorry`；合法 2 子卡含 `stubFiles` 通过 `SPLIT_TYPECHECK` 后父卡转 `BLOCKED`、主线发布 `Specs/` 且 `stubFiles` 未写入主线）。 |
| **T11** | 连续 3 次 `INVALID_STATEMENT` 树形回滚并保留已完成兄弟卡 | `invalid_statement_rollback_preserves_completed_siblings`（要求 ≥20 字符 `evidence`；子卡 A 先 `finish` 通过进入主线；兄弟子卡 B 由同用户不同会话连续 3 次报 `INVALID_STATEMENT` 后自动触发回滚，B 标 `ROLLED_BACK`、父卡 `SINK` 恢复 `READY` 且 `SINK` 目标保留、已完成子卡 A 及其 `src/Impl/` 实现完好保留在主线）。 |
| **T12** | 零算力节点排队告警、活跃诊断免超时与 CLI 限时 `124` 退出 | `zero_worker_queue_warning_and_cli_exit_124`（下线全部诊断 Worker 后提交 `check`，响应附带 `warning` 且 `/api/operations` 展示告警；活跃 `QUEUED` 诊断会话跳过 `inactivityTimeout` 不被超时清理；`vl.sh check --wait --timeout 2` 以退出码 `124` 退出且服务端作业未被取消，随后上线 `worker-diag` 自动完成排队诊断）。 |
| **T13** | `GENESIS → SPEC` 前置定义拆卡、审批代码上下文与闭环 | `genesis_spec_split_and_approval_context`（`GENESIS` 拆出 `kind=SPEC` 前置定义卡 `D01` 并使用 `src/Specs/` 临时 `stubFiles` 通过 `SPLIT_TYPECHECK`；`D01` 仅允许修改自身独占 `src/Specs/Defs.lean`、完成后 `GENESIS` 自动恢复 `READY` 并引用 `Specs.Defs` 提交 `TERMINAL`；检验 `/api/cards/TERMINAL/approval-context` 返回完整 `targetFile`、`specFiles` 与 `specCards` 且 `/api/admin/projects/{id}/files` 含虚拟 `src/Targets/TERMINAL.lean`；批准并证明 `TERMINAL` 后项目流转为 `COMPLETED`）。 |
| **T14** | 中央内置执行器（零远程 Worker 自动诊断）、监控/性能不重影与管理员强制 Giveup | `builtin_central_executor_and_force_giveup`（全部远程 Worker 下线后开启内置 `central` 节点 4 项开关，自动接管并完成 T12 排队中的 `CHECK` 诊断；校验 `/api/workers` 中 `central` 为 `isBuiltinCentral=true`、`ownerUserId=null`、不可删除、非管理员禁止改配置；校验 `/api/monitor` 仅存在唯一 `central` 服务器卡片且含真实物理内存/磁盘指标、`/api/queue-performance` 仅汇总单个 `central` 节点；校验管理员调用 `/api/admin/sessions/{id}/force_close` 强制 Giveup 会话恢复卡片为 `READY`）。 |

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
