# Voirilean 详细架构与接口设计方案（PLAN）

> 本文档依据 [企划.md](./企划.md) 编写，结合了对 `/Users/cyan/me/Projects/deformation-quantization`（含线上中央服务器 `ecs-user@47.116.190.251:/srv/deformation-quantization` 运行形态与 React 面板前端）以及参考后端项目 `/Users/cyan/me/Projects/SSubitOBackend`、`/Users/cyan/me/Projects/SubQuiz` 的深入调研结果。
>
> **定位说明**：Voirilean 是一套独立、全新的 Lean 4 协作开发与形式化验证平台，不要求兼容 `deformation-quantization` 的旧文件布局或旧脚本协议；仅吸收其在 **固定 Lean 工具链校验、只读依赖共享、暖构建种子缓存、显式全项目公理审计、隔离工作区与三方合并验收、Linux cgroup 资源隔离** 上的工程实践，并复用其 React 面板前端做轻量适配。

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
   - 唯一状态与源码权威：连接 PostgreSQL，管理用户、任务卡、会话、诊断记录、验收记录、从属节点配置与主线版本链。
   - 在 `dataDir/` 下通过内容寻址存储（Content-Addressed Source Store）维护中央主线源码与各活跃会话的隔离工作区。
   - 暴露三类网络入口：
     - `/work/**`：供 Agent 调用的 HTTP 工作接口（通过 `X-User-UUID` 鉴权）。
     - `/api/**` 与 `/`：供面板前端使用的 REST / SSE 接口（JWT 鉴权）以及静态 SPA 托管。
     - `/ws/worker`：供从属计算节点接入的双向 WebSocket 信道（通过 `X-User-UUID` 鉴权）。
2. **从属服务器（Worker Mode，Kotlin + Ktor Client）**
   - 无数据库依赖，仅凭配置文件中的中央服务器地址/端口与所属用户 UUID，通过 WebSocket 主动连接中央服务器。
   - 维护本机固定 Lean/Lake 工具链、只读 `.lake/packages`、内容寻址源码 Blob 缓存与暖构建种子缓存。
   - 按槽位并发执行中央派发的 **诊断（Diagnostic）** 与 **正式验收（Acceptance）** 任务，通过 Linux `systemd-run --user` + cgroup v2（可选 `bubblewrap`）实施内存/进程/超时硬隔离，并持续上报主机资源指标与增量日志。
3. **数据库（PostgreSQL）**
   - 使用 Exposed + HikariCP 管理核心业务表：`users`、`cards`、`sessions`、`diagnostics`、`acceptances`，以及支撑持久化与面板投影的 `worker_nodes`、`revisions`、`campaigns`（共 8 张表）。
4. **面板前端（React + Bun）与个人工作区工具包**
   - 复用 `deformation-quantization/dashboard` 的 React 前端（移除其原 Bun 服务端，统一接入 Kotlin 中央 API），新增登录/注册、个人工作区 ZIP 下载、计算节点槽位/角色管理与管理员操作面板。
   - 用户从面板下载预配置好个人 `workUuid` 与服务器地址的工作区 ZIP 包，解压后本地无需维护 Git 副本，Agent 直接通过随包脚本调用中央 `/work/**` 接口完成全部协作流程。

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
        SourceStore["SourceStore & Workspaces\n(dataDir/source-store, mainline, workspaces)"]
        Dispatcher["JobDispatcher & SessionSweeper"]
    end

    PG[("PostgreSQL\nusers · cards · sessions\ndiagnostics · acceptances\nworker_nodes · revisions · campaigns")]

    subgraph Workers["从属执行节点群 (voirilean.jar worker)"]
        W1["Worker A (诊断节点)\n多槽位 · 暖缓存 · cgroup v2"]
        W2["Worker B (正式验收节点)\nVerified Seed · 全量构建 + 公理审计"]
    end

    Browser -->|"HTTPS / JWT + SSE"| KtorHTTP
    Agent -->|"HTTPS / X-User-UUID"| KtorHTTP
    KtorHTTP --> PG
    KtorHTTP --> SourceStore
    KtorHTTP --> Dispatcher
    Dispatcher --> PG
    Dispatcher <--> KtorWS
    W1 <-->|"WSS / X-User-UUID\n作业派发·增量Blob·日志·心跳"| KtorWS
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

# JWT 签名密钥（留空或首次未改时警告；生产环境务必设置为高熵随机串）
jwt:
  secret: 'CHANGE_ME_TO_A_LONG_RANDOM_SECRET'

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
| `configs/system.yml` | `SystemConfig` | `projectName: "Voirilean"`、`frontendDir: "../frontend/dist"`（静态面板目录，不存在时仅提供 API）、`workspaceTemplateDir: null`（可选覆盖内置工作区模板）、`minAgentProtocol: 1`、`publicBaseUrl: "http://127.0.0.1:8080"`、`leanLibraries: ["DeformationQuantization"]`、`testLibraries: ["DeformationQuantizationTest"]`、`axiomAuditModule: "DeformationQuantizationTest/AxiomAudit.lean"`、`autoGenerateImports: true` |
| `configs/auth.yml` | `AuthConfig` | `inviteCodeEnabled: true`、`inviteCode: "CHANGE_ME_INVITE"`、`inviteCodes: []`（额外可用邀请码列表，任一匹配即有效）、`tokenValidityDays: 30`、`publicDashboardRead: true`（是否允许未登录用户只读查看看板进度）、`allowSelfRegister: true` |
| `configs/sessions.yml` | `SessionConfig` | `inactivityTimeoutSeconds: 7200`（默认 2 小时无活动自动标记 `TIMED_OUT` 并删工作区）、`sweepIntervalSeconds: 30`、`maxActiveSessionsGlobal: 32`、`maxActiveSessionsPerUser: 4`、`allowConcurrentJobsPerSession: false`（同一会话同时最多 1 个在途诊断或验收） |
| `configs/jobs.yml` | `JobConfig` | `diagnosticTimeoutSeconds: 3600`、`acceptanceTimeoutSeconds: 7200`、`maxRebaseAttempts: 3`（验收期间主线前进时的自动重建重试次数）、`maxDiagnosticRetries: 2`（节点 `RESOURCE_FAILED` 自动重排次数）、`workerHeartbeatTimeoutSeconds: 45`、`blobChunkBytes: 262144`（256 KiB）、`allowedAxioms: ["propext", "Classical.choice", "Quot.sound"]`、`forbiddenTokens: ["sorry", "admit", "axiom", "native_decide", "implemented_by", "unsafe"]` |
| `configs/files.yml` | `FileConfig` | `maxWriteBytes: 2097152`（2 MiB）、`maxReadBytes: 1048576`（1 MiB）、`maxReadLines: 2000`、`maxListEntries: 2000`、`protectedPaths: ["lean-toolchain", "lakefile.toml", "lakefile.lean", "lake-manifest.json"]`、`scratchPrefix: "scratch/"` |
| `configs/logger.yml` | `LoggerConfig` | 与 `SubQuiz` 一致：`matchers`、`whiteList`、`level`、`showLoggerName`、`color`、`effect`、`logFileSaveTime` |

### 3.3 从属模式配置文件

从属模式 **不读取** `config.yaml` 中的数据库配置，仅初始化 `configs/` 下的 4 个 YAML 文件：

| 文件 | 配置类 | 核心字段与默认值 |
| --- | --- | --- |
| `configs/worker.yml` | `WorkerConfig` | `centralHost: "127.0.0.1"`、`centralPort: 8080`、`useTls: false`、`wsPath: "/ws/worker"`、`userUuid: "00000000-0000-0000-0000-000000000000"`、`nodeName: "worker-1"`、`reconnectInitialMs: 1000`、`reconnectMaxMs: 30000`、`heartbeatIntervalSeconds: 15` |
| `configs/runtime.yml` | `RuntimeConfig` | `toolchainFile: "./runtime.lock"`、`lakePath: "lake"`、`leanPath: "lean"`、`packagesDir: "./runtime/packages"`、`isolationMode: "SUBPROCESS"`（Linux 生产环境可设为 `SYSTEMD_CGROUP`；上述相对路径均相对于从属 `workDir` 解析）、`useBubblewrap: false`、`bwrapPath: "/usr/bin/bwrap"` |
| `configs/capacity.yml` | `CapacityConfig` | `defaultSlots: 0`（`0` 表示按硬件自动推荐：$\max(1, \min(\lfloor\text{availMem}/3\text{GiB}\rfloor, \lfloor\text{cpus}/2\rfloor, 8))$）、`hardwareMaxSlots: 8`、`memoryFraction: 0.90`、`hostMemoryFloorBytes: 536870912`（512 MiB）、`maxCpuCores: 0`（`0` 表示不额外限配额，按权重共享）、`minFreeDiskBytes: 3221225472`（3 GiB）、`maxJobDiskBytes: 21474836480`（20 GiB）、`maxJobSeconds: 7200`、`diagnosticCacheEntries: 3`、`diagnosticCacheMaxBytes: 4294967296`（4 GiB）、`verifiedSeedEntries: 2`、`verifiedSeedMaxBytes: 4294967296`、`blobCacheMaxBytes: 2147483648` |
| `configs/logger.yml` | `LoggerConfig` | 同上 |

### 3.4 磁盘数据目录布局

```text
# 中央服务器 dataDir/
central/data/
├── .central.lock                   # 文件排他锁，防止同目录重复启动中央实例
├── runtime.lock                    # 固定的 Lean 工具链 + lake-manifest + lakefile 锁定清单
├── mainline/                       # 当前最新主线源码的物化目录（首次启动从此处导入 Revision #1）
├── source-store/
│   ├── current.json                # {"revisionId":"...","seq":42,"treeHash":"..."}
│   ├── objects/<ab>/<sha256>       # 内容寻址不可变文件对象（去重存储，只读）
│   └── revisions/<revUuid>.json    # 版本清单：relativePath -> {sha256, size}
├── workspaces/
│   └── <sessionId>/                # 活跃会话独立工作区（超时/giveup/finish 成功后立即 rm -rf）
└── jobs/
    ├── diagnostics/<diagId>/
    │   ├── manifest.json           # 冻结时刻的文件哈希表（指向 objects/）
    │   └── output.log              # 从属节点流式回传的完整编译日志
    └── acceptances/<accId>/
        ├── manifest.json           # 三方合并后候选树的文件哈希表
        └── output.log              # 完整构建 + 独立公理审计日志

# 从属服务器 workerDataDir/
worker/data/
├── .worker.lock                    # 文件排他锁
├── node-identity.json              # 持久化 machineId 与注册后的 nodeId
├── blobs/<ab>/<sha256>             # 本地内容寻址源码缓存（增量同步用）
├── cache/
│   ├── diagnostic/<seedId>/        # 诊断暖构建缓存（cache.json + build/）
│   └── verified/<seedId>/          # 已通过正式验收的构建种子（verified.json + build/）
└── jobs/<jobId>/
    ├── job.json                    # 本地作业状态与槽位记录
    ├── work/                       # 本作业独立工作目录（.lake/packages 只读挂载/软链；.lake/build 独立拷贝）
    ├── tmp/                        # 隔离 TMPDIR
    └── output.log                  # 本机编译日志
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
    │   │       ├── AGENTS.md                   # Agent 协作协议与脚本用法说明
    │   │       ├── CLAUDE.md                   # 指向 AGENTS.md 的精简入口
    │   │       ├── GEMINI.md                   # 指向 AGENTS.md 的精简入口
    │   │       ├── README.md                   # 用户快速上手与凭据保管提示
    │   │       ├── gitignore.template          # ZIP 中输出为 .gitignore（忽略 .voirilean/credentials.json 与 session.json）
    │   │       ├── .voirilean/
    │   │       │   └── credentials.json        # 占位模板（每次下载动态替换为当前用户 UUID）
    │   │       └── scripts/
    │   │           ├── voirilean.py            # 零依赖 Python 3 CLI，封装全部 /work/** 接口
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
    │       │   ├── RuntimeConfig.kt            # configs/runtime.yml（从属：Lean/Lake、隔离模式）
    │       │   └── CapacityConfig.kt           # configs/capacity.yml（从属：槽位、内存/磁盘/缓存限额）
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
    │       │   ├── Ids.kt                      # UserId、CardId、SessionId、DiagnosticId、AcceptanceId、WorkerNodeId、RevisionId
    │       │   ├── Permission.kt               # enum Permission { USER, ADMIN }
    │       │   ├── Slice.kt                    # 统一分页容器 Slice<T>
    │       │   ├── User.kt                     # UserRecord、AuthUser、UserProfile、注册/登录/改密 DTO
    │       │   ├── Card.kt                     # CardStatus、CardKind、CardSummary、CardDetail、AdminCardRequest
    │       │   ├── Session.kt                  # SessionState、SessionRecord、SessionStatusView、CreateSessionRequest
    │       │   ├── Diagnostic.kt               # DiagnosticKind、DiagnosticState、DiagnosticRecord、CheckRequest
    │       │   ├── Acceptance.kt               # AcceptanceState、AcceptanceRecord、FinishRequest
    │       │   ├── WorkerNode.kt               # WorkerNodeRecord、WorkerNodeView、UpdateSlotsRequest、UpdateRolesRequest
    │       │   ├── Revision.kt                 # RevisionRecord、FileEntry、TreeManifest
    │       │   ├── WorkApi.kt                  # list_files/read_file/write_file/delete_file/replace_file 请求与响应 DTO
    │       │   ├── Panel.kt                    # 适配 React 前端的 Snapshot/ProgressNode/LeanModule/OperationsSnapshot/MonitorSnapshot/CampaignDto/AdminCampaignRequest
    │       │   └── WorkerProtocol.kt           # 中央↔从属 WebSocket 全部 sealed class 帧定义
    │       │
    │       ├── database/
    │       │   ├── SqlDatabase.kt              # SqlDao 基类、HikariCP、Exposed 建表、WrapColumnType 注册
    │       │   ├── Users.kt                    # users 表 DAO
    │       │   ├── Cards.kt                    # cards 表 DAO
    │       │   ├── Sessions.kt                 # sessions 表 DAO
    │       │   ├── Diagnostics.kt              # diagnostics 表 DAO
    │       │   ├── Acceptances.kt              # acceptances 表 DAO
    │       │   ├── WorkerNodes.kt              # worker_nodes 表 DAO
    │       │   ├── Revisions.kt                # revisions 表 DAO
    │       │   ├── Campaigns.kt                # campaigns 表 DAO
    │       │   └── utils/
    │       │       └── Utils.kt                # Query.asSlice、single/singleOrNull、WithQuery
    │       │
    │       ├── source/
    │       │   ├── SourceStore.kt              # 内容寻址对象库、版本链、初始导入与原子发布
    │       │   ├── WorkspaceManager.kt         # 隔离工作区创建、安全路径校验、读写替换删除、销毁
    │       │   ├── MergeEngine.kt              # 基线对比、所有权检查、三方合并与冲突检测
    │       │   └── LeanImportsGenerator.kt     # 自动生成项目根导入文件与 AxiomAudit.lean
    │       │
    │       ├── jobs/
    │       │   ├── SourceChecks.kt             # 词法级注释剥离、禁用词扫描、模块可达性检查
    │       │   ├── SessionLifecycleService.kt  # 会话创建/续期/刷新/放弃与超时自动清理后台协程
    │       │   ├── DiagnosticService.kt        # 诊断冻结、入队、日志追写与终态落库
    │       │   └── AcceptanceService.kt        # 正式验收三方合并、入队、结果核对、rebase 重试与主线发布
    │       │
    │       ├── dispatch/
    │       │   ├── WorkerRegistry.kt           # 维护在线从属节点的 WS 会话、活跃槽位与实时状态
    │       │   ├── JobDispatcher.kt            # 中央调度循环：按角色/健康度/缓存亲和度派发作业、流式传输 Blob、故障重排
    │       │   └── TelemetryStore.kt           # 内存+环形缓冲存储各节点 3 天内 CPU/内存/磁盘/网络历史曲线
    │       │
    │       ├── worker/
    │       │   ├── WorkerRuntime.kt            # 从属模式主控入口、本地锁、运行时校验与生命周期管理
    │       │   ├── WorkerWsClient.kt           # Ktor Client WebSocket 长连接、鉴权握手、断线指数退避重连
    │       │   ├── BlobCache.kt                # 从属本地内容寻址文件缓存与分片重组
    │       │   ├── BuildSeedCache.kt           # 诊断暖缓存与已验收 Verified Seed 管理（独立拷贝 + LRU 裁剪）
    │       │   ├── LeanExecutor.kt             # 构造固定 Lake/Lean 命令、流式回传日志、解析公理审计输出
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
  - `integrationLock`（全局单一可重入锁）：仅在**创建会话检查路径互斥**、**验收生成候选树读取基线**、**验收通过后原子发布新主线**三个短临界区内持有；耗时的 Lean 编译与公理审计完全在锁外执行，且在从属节点上运行。

---

## 5. PostgreSQL 数据库设计

### 5.1 表总览

PostgreSQL 共创建 8 张表（由 `SqlDatabase` 启动时通过 Exposed 自动建表）：

- **5 张企划核心表**：`users`、`cards`、`sessions`、`diagnostics`、`acceptances`
- **3 张运行支撑表**：`worker_nodes`（持久化节点槽位与诊断/验收角色）、`revisions`（不可变主线版本链）、`campaigns`（攻坚范围与决策门配置）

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
| `work_uuid` | `UUID` | `NOT NULL UNIQUE` | 用户专属工作凭据 UUID（Agent 请求头与 Worker 配置使用） |
| `disabled` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否被管理员禁用 |
| `last_password_change` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 修改密码时更新，早于此时间签发的 JWT 自动失效 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

索引：`idx_users_work_uuid (work_uuid)`、`idx_users_username (username)`。

#### 2) `cards` — 任务表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | `PRIMARY KEY` | 任务编号（如 `C02a`、`P04c1`，对应 `CardId`） |
| `title` | `VARCHAR(256)` | `NOT NULL` | 任务标题 |
| `kind` | `VARCHAR(24)` | `NOT NULL DEFAULT 'PROOF'` | `PROOF` / `MATH` / `DESIGN` / `MAINTENANCE` |
| `group_code` | `VARCHAR(32)` | `NOT NULL DEFAULT 'G'` | 数学方向分组前缀（用于前端方向筛选与配色） |
| `status` | `VARCHAR(24)` | `NOT NULL DEFAULT 'READY'` | `PLANNED` / `READY` / `BLOCKED` / `ACTIVE` / `COMPLETED` / `PARTIAL` / `DESIGN` / `ARCHIVED` |
| `priority` | `INTEGER` | `NOT NULL DEFAULT 0` | 优先级（越大越优先） |
| `campaign_id` | `VARCHAR(64)` | `NULL` | 可选关联攻坚目标 ID |
| `scope` | `TEXT` | `NOT NULL DEFAULT ''` | 目标与数学范围/假设摘要 |
| `description` | `TEXT` | `NOT NULL DEFAULT ''` | 完整任务卡 Markdown 正文 |
| `depends_on` | `JSONB` | `NOT NULL DEFAULT '[]'` | 前置依赖任务 ID 列表 `List<String>` |
| `owned_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 允许本任务修改的源码/文档相对路径列表 `List<String>` |
| `deliverables` | `JSONB` | `NOT NULL DEFAULT '[]'` | 验收必须存在的实质交付路径列表 `List<String>` |
| `notes_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 关联 LaTeX/Markdown 笔记路径 `List<String>` |
| `review_summary` | `TEXT` | `NULL` | 最近一次通过验收的范围审查摘要 |
| `result_revision_id` | `UUID` | `NULL` | 集成发布的主线版本 UUID |
| `created_by` | `INTEGER` | `NULL REFERENCES users(id)` | 创建者 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

索引：`idx_cards_status (status)`、`idx_cards_campaign (campaign_id)`、`idx_cards_priority (priority DESC, id ASC)`。

> **状态计算约定**：当任务依赖中有未 `COMPLETED` 的前置任务时，任务呈现 `BLOCKED`；前置依赖全部 `COMPLETED` 且无活跃会话占用时为 `READY`；存在活跃会话（`ACTIVE`/`REVIEW`/`VALIDATION_FAILED`/`CONFLICT`）时为 `ACTIVE`；验收发布后更新为 `COMPLETED`（设计类为 `DESIGN`）并自动将下游新满足依赖的 `BLOCKED` 卡片刷新为 `READY`。

#### 3) `sessions` — 会话表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 会话 UUID，对应 `SessionId` |
| `card_id` | `VARCHAR(64)` | `NOT NULL REFERENCES cards(id)` | 关联任务卡 |
| `user_id` | `INTEGER` | `NOT NULL REFERENCES users(id)` | 持有用户（通过 `X-User-UUID` 绑定） |
| `state` | `VARCHAR(24)` | `NOT NULL DEFAULT 'ACTIVE'` | `ACTIVE`（进行中）/ `REVIEW`（验收中）/ `VALIDATION_FAILED`（验收失败待修复）/ `CONFLICT`（合并冲突待刷新）/ `COMPLETED`（已集成完成）/ `GIVEN_UP`（已放弃）/ `TIMED_OUT`（已超时） |
| `base_revision_id` | `UUID` | `NOT NULL` | 创建或最近一次 `refresh` 时的主线基线版本 UUID |
| `published_revision_id` | `UUID` | `NULL` | 正式验收通过并发布后的主线版本 UUID |
| `workspace_path` | `VARCHAR(256)` | `NULL` | 相对 `dataDir` 的工作区路径（终态删除后置 `NULL`） |
| `last_activity_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 最后活动时间（任意 `/work/session/{id}/**` 调用自动刷新） |
| `expires_at` | `TIMESTAMPTZ` | `NOT NULL` | 超时截止时间（`last_activity_at + inactivityTimeoutSeconds`） |
| `failure_reason` | `TEXT` | `NULL` | 最近一次冲突/失败/超时原因 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |
| `finished_at` | `TIMESTAMPTZ` | `NULL` | 进入终态时间 |

约束与索引：
- **部分唯一索引**（PostgreSQL `CREATE UNIQUE INDEX`）：`ux_sessions_active_card ON sessions (card_id) WHERE state IN ('ACTIVE', 'REVIEW', 'VALIDATION_FAILED', 'CONFLICT')` —— 在数据库层兜底保证同一张任务卡同一时刻最多只有一个活跃会话！
- `idx_sessions_user_state (user_id, state)`、`idx_sessions_expires (expires_at)`。

#### 4) `diagnostics` — 诊断表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 诊断作业 UUID，对应 `DiagnosticId` |
| `session_id` | `UUID` | `NOT NULL REFERENCES sessions(id)` | 所属会话 |
| `card_id` | `VARCHAR(64)` | `NOT NULL REFERENCES cards(id)` | 冗余记录任务 ID 方便面板按任务筛选 |
| `user_id` | `INTEGER` | `NOT NULL REFERENCES users(id)` | 提交用户 |
| `kind` | `VARCHAR(24)` | `NOT NULL` | `LEAN`（单文件诊断）/ `CHECK`（全项目诊断）/ `SOURCE`（纯源码词法+导入检查） |
| `target_path` | `VARCHAR(512)` | `NULL` | `kind=LEAN` 时的目标相对 `.lean` 路径 |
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

索引：`idx_diagnostics_session (session_id, created_at DESC)`、`idx_diagnostics_state (state, created_at ASC)`、`idx_diagnostics_card (card_id, created_at DESC)`。

#### 5) `acceptances` — 验收表

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 验收作业 UUID，对应 `AcceptanceId` |
| `session_id` | `UUID` | `NOT NULL REFERENCES sessions(id)` | 所属会话 |
| `card_id` | `VARCHAR(64)` | `NOT NULL REFERENCES cards(id)` | 所属任务 |
| `user_id` | `INTEGER` | `NOT NULL REFERENCES users(id)` | 提交用户 |
| `state` | `VARCHAR(24)` | `NOT NULL DEFAULT 'QUEUED'` | `QUEUED` / `PREPARING` / `DISPATCHING` / `RUNNING` / `PUBLISHING` / `PASSED` / `FAILED` / `CONFLICT` / `RESOURCE_FAILED` / `CANCELLED` / `STALE` |
| `phase` | `VARCHAR(32)` | `NOT NULL DEFAULT 'QUEUED'` | 细粒度阶段：`QUEUED` / `MERGING` / `SYNCING` / `SEEDING` / `SOURCE_CHECK` / `FULL_BUILD` / `AXIOM_AUDIT` / `PUBLISHING` / `FINISHED` |
| `worker_node_id` | `UUID` | `NULL REFERENCES worker_nodes(id)` | 分配到的正式验收节点（必须满足 `allow_acceptance = TRUE`） |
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

索引：`idx_acceptances_session (session_id, created_at DESC)`、`idx_acceptances_state (state, created_at ASC)`、`idx_acceptances_card (card_id, created_at DESC)`。

#### 6) `worker_nodes` — 从属服务器表（运行支撑）

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 节点 UUID，对应 `WorkerNodeId` |
| `owner_user_id` | `INTEGER` | `NOT NULL REFERENCES users(id)` | 节点所属用户（来自节点配置的 `userUuid`） |
| `node_name` | `VARCHAR(64)` | `NOT NULL` | 节点名称（同一用户下唯一：`UNIQUE(owner_user_id, node_name)`） |
| `label` | `VARCHAR(128)` | `NOT NULL` | 面板展示名称 |
| `enabled` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | 管理员可停用/启用 |
| `configured_slots` | `INTEGER` | `NOT NULL DEFAULT 1` | **面板可调槽位数**（所有者与管理员均可修改，受 `hardware_max_slots` 约束） |
| `hardware_max_slots` | `INTEGER` | `NOT NULL DEFAULT 1` | 节点最近一次上报的硬件允许最大槽数 |
| `allow_diagnostic` | `BOOLEAN` | `NOT NULL DEFAULT TRUE` | **是否负责诊断**（仅管理员可在面板修改） |
| `allow_acceptance` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | **是否负责中央验收**（默认 `FALSE`，仅管理员可在面板授权） |
| `runtime_lock_sha256` | `CHAR(64)` | `NULL` | 节点当前上报的 `runtime.lock` SHA-256 |
| `lean_version` | `VARCHAR(128)` | `NULL` | 节点 Lean 版本字符串 |
| `hostname` | `VARCHAR(128)` | `NULL` | 主机名 |
| `remote_address` | `VARCHAR(64)` | `NULL` | 最近连接来源 IP |
| `cpu_cores` | `INTEGER` | `NULL` | 逻辑核数 |
| `memory_total_bytes` | `BIGINT` | `NULL` | 总物理内存 |
| `disk_total_bytes` | `BIGINT` | `NULL` | 工作磁盘总容量 |
| `sandboxed` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否启用 cgroup v2 / bwrap 隔离 |
| `last_seen_at` | `TIMESTAMPTZ` | `NULL` | 最近心跳时间 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 首次注册时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

#### 7) `revisions` — 主线版本链表（运行支撑）

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `UUID` | `PRIMARY KEY` | 版本 UUID，对应 `RevisionId` |
| `seq` | `BIGSERIAL` | `NOT NULL UNIQUE` | 单调递增发布序号（#1 为初始导入版本） |
| `parent_id` | `UUID` | `NULL REFERENCES revisions(id)` | 上一个主线版本 |
| `card_id` | `VARCHAR(64)` | `NULL REFERENCES cards(id)` | 触发发布的任务卡 |
| `session_id` | `UUID` | `NULL REFERENCES sessions(id)` | 触发发布的会话 |
| `acceptance_id` | `UUID` | `NULL REFERENCES acceptances(id)` | 对应的验收记录 |
| `author_user_id` | `INTEGER` | `NULL REFERENCES users(id)` | 作者用户 |
| `tree_hash` | `CHAR(64)` | `NOT NULL` | 主线全量文件清单 SHA-256 |
| `manifest_path` | `VARCHAR(512)` | `NOT NULL` | 对应 `source-store/revisions/<id>.json` |
| `changed_paths` | `JSONB` | `NOT NULL DEFAULT '[]'` | 相对父版本的新增/修改/删除路径 |
| `summary` | `TEXT` | `NOT NULL DEFAULT ''` | 发布摘要 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 发布时间 |

#### 8) `campaigns` — 攻坚与里程碑配置表（运行支撑，服务前端路线/范围切换）

| 列名 | PostgreSQL 类型 | 约束 / 默认值 | 说明 |
| --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | `PRIMARY KEY` | 攻坚 ID（如 `Q03`） |
| `title` | `VARCHAR(256)` | `NOT NULL` | 攻坚标题 |
| `goal` | `TEXT` | `NOT NULL` | 攻坚目标描述 |
| `document_path` | `VARCHAR(512)` | `NULL` | 主线源码中对应的说明文档路径 |
| `root_card_ids` | `JSONB` | `NOT NULL DEFAULT '[]'` | 攻坚根任务 ID 集合（自动闭包计算前置依赖） |
| `gates` | `JSONB` | `NOT NULL DEFAULT '[]'` | 决策门列表 `List<CampaignGate>` |
| `is_current` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否为当前默认攻坚 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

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
| 面板与管理接口 | `/api/user/**`, `/api/workers/**`, `/api/admin/**` | `Authorization: Bearer <jwt>` | 登录用户的 JWT；`/api/admin/**` 额外要求 `permission == ADMIN` |
| 面板观测接口 | `/api/snapshot`, `/api/task`, `/api/module`, `/api/module-search`, `/api/document`, `/api/operations`, `/api/events`, `/api/monitor` | 可选 JWT（当 `auth.publicDashboardRead=false` 时强制 JWT；SSE 支持 `?token=<jwt>`） | 与原 React 前端路径一致 |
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
- **内容**：静态模板文件（`AGENTS.md`、`CLAUDE.md`、`GEMINI.md`、`README.md`、`.gitignore`、`scripts/voirilean.py`、`scripts/vl.sh`、`scripts/vl.ps1`）+ 动态实时生成的 `.voirilean/credentials.json`（含当前用户 `workUuid` 与中央 `publicBaseUrl`）。

---

### 6.3 Agent 工作接口（`/work/**`）

> 所有 `/work/**` 接口必须在请求头携带 `X-User-UUID: <uuid>`；推荐携带 `X-Voirilean-Protocol: 1`。
> 所有 `/work/session/{id}/**` 接口成功通过鉴权且会话处于活跃状态时，自动更新 `sessions.last_activity_at = NOW()` 和 `sessions.expires_at = NOW() + inactivityTimeout`。

#### 1) `GET /work/card/list` — 分页获取任务列表（摘要）
- **认证**：`X-User-UUID`
- **Query 参数**：
  - `status`（可选，可逗号分隔多值，如 `READY,ACTIVE`）：按任务状态过滤
  - `kind`（可选）：`PROOF` / `MATH` / `DESIGN` / `MAINTENANCE`
  - `group`（可选）：按 `groupCode` 过滤
  - `campaign`（可选）：按 `campaignId` 过滤（传 `current` 过滤当前默认攻坚）
  - `readyOnly`（可选，`Boolean`，默认 `false`）：仅返回可立即领取的任务（依赖全完成且无活跃会话且无路径冲突）
  - `q`（可选，最长 100 字符）：按 `id` 或 `title` 模糊搜索
  - `begin`（可选，`Long`，默认 `0`）、`count`（可选，`Int`，默认 `20`，最大 `100`）
- **Response (`200`)**（不返回完整 Markdown 正文 `description`）：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "totalSize": 42,
    "begin": 0,
    "count": 2,
    "list": [
      {
        "id": "C02a",
        "title": "中心化法向球面闭包构造",
        "kind": "PROOF",
        "groupCode": "C",
        "status": "READY",
        "priority": 100,
        "campaignId": "Q03",
        "dependsOn": ["C01r"],
        "ownedPaths": [
          "DeformationQuantization/Config/NormalSphereClosure.lean",
          "DeformationQuantizationTest/ConfigNormalSphereClosure.lean",
          "notes/C02a.tex"
        ],
        "claimable": true,
        "activeSession": null,
        "updatedAt": "2026-12-03T12:00:00Z"
      }
    ]
  }
}
```

#### 2) `GET /work/card/{id}` — 获取指定任务的详细信息
- **认证**：`X-User-UUID`
- **Path 参数**：`id`（任务卡 ID）
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "id": "C02a",
    "title": "中心化法向球面闭包构造",
    "kind": "PROOF",
    "groupCode": "C",
    "status": "READY",
    "priority": 100,
    "campaignId": "Q03",
    "scope": "在欧氏空间开集上建立中心化法向球面紧化闭包...",
    "description": "# C02a — 中心化法向球面闭包构造\n\n## 目标\n...",
    "dependsOn": [
      { "id": "C01r", "title": "配置空间基底", "status": "COMPLETED" }
    ],
    "ownedPaths": [
      "DeformationQuantization/Config/NormalSphereClosure.lean",
      "DeformationQuantizationTest/ConfigNormalSphereClosure.lean",
      "notes/C02a.tex"
    ],
    "deliverables": [
      "DeformationQuantization/Config/NormalSphereClosure.lean",
      "DeformationQuantizationTest/ConfigNormalSphereClosure.lean"
    ],
    "notesPaths": ["notes/C02a.tex"],
    "claimable": true,
    "unclaimableReason": null,
    "activeSession": null,
    "reviewSummary": null,
    "resultRevisionId": null,
    "createdAt": "2026-12-01T08:00:00Z",
    "updatedAt": "2026-12-03T12:00:00Z"
  }
}
```
- **典型错误**：`404`（任务卡不存在）。

#### 3) `POST /work/session` — 创建新会话并初始化工作区
- **认证**：`X-User-UUID`
- **Request Body**：
```json
{
  "cardId": "C02a"
}
```
- **执行流程**：
  1. 校验 `X-User-UUID` 对应用户有效且未达 `maxActiveSessionsPerUser` / `maxActiveSessionsGlobal`。
  2. 在 `integrationLock` 内检查：任务存在且状态为 `READY`；全部 `dependsOn` 均为 `COMPLETED`；无其他活跃会话占用同一 `cardId` 或与 `ownedPaths` 重叠的路径。
  3. 取当前最新主线版本 `currentRevisionId`，插入 `sessions` 记录（`state = ACTIVE`），从 `SourceStore` 检出独立工作区到 `dataDir/workspaces/<sessionId>/`，更新 `cards.status = ACTIVE`。
- **Response (`201`)**：
```json
{
  "code": 201,
  "subStatus": 0,
  "message": "创建成功",
  "data": {
    "sessionId": "550e8400-e29b-41d4-a716-446655440000",
    "cardId": "C02a",
    "cardTitle": "中心化法向球面闭包构造",
    "userId": 2,
    "username": "alice",
    "state": "ACTIVE",
    "baseRevisionId": "a1b2c3d4-1111-4222-8333-444455556666",
    "ownedPaths": [
      "DeformationQuantization/Config/NormalSphereClosure.lean",
      "DeformationQuantizationTest/ConfigNormalSphereClosure.lean",
      "notes/C02a.tex"
    ],
    "deliverables": [
      "DeformationQuantization/Config/NormalSphereClosure.lean",
      "DeformationQuantizationTest/ConfigNormalSphereClosure.lean"
    ],
    "inactivityTimeoutSeconds": 7200,
    "lastActivityAt": "2026-12-03T15:30:00Z",
    "expiresAt": "2026-12-03T17:30:00Z",
    "createdAt": "2026-12-03T15:30:00Z"
  }
}
```
- **典型错误**：`404`（任务不存在）、`409/3002`（任务已占用或已完成）、`409/3003`（前置依赖未完成或路径与活跃会话重叠）、`409/3008`（超过并发上限）。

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
      "DeformationQuantization/Config/NormalSphereClosure.lean",
      "DeformationQuantizationTest/ConfigNormalSphereClosure.lean",
      "notes/C02a.tex"
    ],
    "changedFiles": [
      "DeformationQuantization/Config/NormalSphereClosure.lean"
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
        "targetPath": "DeformationQuantization/Config/NormalSphereClosure.lean",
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
        "changedFiles": ["DeformationQuantization/Config/NormalSphereClosure.lean"],
        "conflictFiles": [],
        "auditPassed": false,
        "auditedDeclarations": 0,
        "rebaseAttempt": 1,
        "attempt": 1,
        "exitCode": null,
        "failureReason": null,
        "durationMs": null,
        "logExcerpt": "[142/180] Building DeformationQuantization.Config.NormalSphereClosure",
        "createdAt": "2026-12-03T15:55:00Z",
        "startedAt": "2026-12-03T15:55:03Z",
        "finishedAt": null
      }
    ]
  }
}
```

#### 6) `POST /work/session/{id}/giveup` — 放弃会话
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**（可选）：
```json
{
  "reason": "拆分策略调整，释放给其他协作者"
}
```
- **执行流程**：取消该会话在途的所有诊断与验收作业（向对应 Worker 发送 `central.job_cancel`），更新 `sessions.state = GIVEN_UP` 与 `finished_at`，删除 `dataDir/workspaces/{id}/`，将任务卡重新释放为 `READY`。
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": {
    "sessionId": "550e8400-e29b-41d4-a716-446655440000",
    "cardId": "C02a",
    "state": "GIVEN_UP",
    "workspaceDeleted": true,
    "cancelledJobs": 1,
    "finishedAt": "2026-12-03T16:10:00Z"
  }
}
```

#### 7) `POST /work/session/{id}/check` — 发起一次诊断
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "kind": "LEAN",
  "path": "DeformationQuantization/Config/NormalSphereClosure.lean"
}
```
  - `kind`：可选，默认当提供 `path` 时为 `LEAN`，不提供 `path` 时为 `CHECK`；可选值：`LEAN`（单文件及导入闭包编译）、`CHECK`（完整构建 + 公理审计诊断，不发布主线）、`SOURCE`（仅词法禁用词 + 模块可达性检查）。
  - `path`：`kind = LEAN` 时必填，须为工作区内已存在的 `.lean` 相对路径。
- **执行流程**：
  1. 校验会话处于 `ACTIVE` 或 `VALIDATION_FAILED`（若存在未结束诊断且 `allowConcurrentJobsPerSession = false` 则返回 `409/3005`）。
  2. 对工作区当前文件计算 SHA-256 并写入 `SourceStore` 对象库（如有新内容），在 `autoGenerateImports=true` 时于冻结快照中自动更新根导入与 `AxiomAudit.lean`（不回写用户工作区），生成 `manifest.json`。
  3. 写入 `diagnostics` 记录（`state = QUEUED`），唤醒 `JobDispatcher` 派发至任一 `enabled=true && allowDiagnostic=true` 的健康从属节点。
- **Response (`202`)**：
```json
{
  "code": 202,
  "subStatus": 0,
  "message": "已提交诊断队列",
  "data": {
    "diagnosticId": "d1000000-0000-4000-8000-000000000001",
    "sessionId": "550e8400-e29b-41d4-a716-446655440000",
    "kind": "LEAN",
    "targetPath": "DeformationQuantization/Config/NormalSphereClosure.lean",
    "state": "QUEUED",
    "sourceTreeHash": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
    "queuePosition": 1,
    "createdAt": "2026-12-03T15:40:00Z"
  }
}
```

#### 8) `POST /work/session/{id}/finish` — 发起中央正式验收
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "review": "Contract-Coverage: complete\nDeclarations: normalSphereClosure, normalSphereClosure_compact\nAssumptions: standard Lean axioms only\nTests: DeformationQuantizationTest/ConfigNormalSphereClosure.lean"
}
```
  - `review`：必填非空字符串（证明类任务默认校验包含非空交付说明，且不允许存在占位声明或禁用词）。
- **执行流程**：
  1. 校验会话处于 `ACTIVE` / `VALIDATION_FAILED`，且无在途验收作业。
  2. 在 `integrationLock` 内对比 `baseRevisionId` 与当前工作区提取变更集 `changedFiles`：
     - 校验全部 `changedFiles` 均位于 `card.ownedPaths` 内（排除自动生成的根导入与审计文件）；
     - 校验 `card.deliverables` 全部存在且至少有一项实质变更；
     - 校验 `card.dependsOn` 仍全部为 `COMPLETED`；
     - 在最新主线 `currentRevision` 上执行三方合并；若发生冲突则直接标记 `sessions.state = CONFLICT` 并返回 `409/3007`（附 `conflictFiles`）；
     - 重新生成根导入与 `AxiomAudit.lean`，执行 `SourceChecks` 预检，固化不可变 `candidateManifest` 与 `candidateTreeHash`。
  3. 将 `sessions.state` 置为 `REVIEW`，写入 `acceptances` 记录（`state = QUEUED`），派发至 `enabled=true && allowAcceptance=true` 的从属节点执行完整构建与独立公理审计。
  4. **异步收尾**：验收通过并由中央复核发布成功后，自动将主线推进到 `publishedRevisionId`，更新 `cards.status = COMPLETED`、`sessions.state = COMPLETED`、删除 `workspaces/{id}/`。Agent 通过 `GET /work/session/{id}/status` 轮询获取最终结果。
- **Response (`202`)**：
```json
{
  "code": 202,
  "subStatus": 0,
  "message": "已提交中央验收队列",
  "data": {
    "acceptanceId": "a1000000-0000-4000-8000-000000000001",
    "sessionId": "550e8400-e29b-41d4-a716-446655440000",
    "state": "QUEUED",
    "baseRevisionId": "a1b2c3d4-1111-4222-8333-444455556666",
    "targetMainlineRevisionId": "a1b2c3d4-1111-4222-8333-444455556666",
    "candidateTreeHash": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
    "changedFiles": [
      "DeformationQuantization/Config/NormalSphereClosure.lean",
      "DeformationQuantizationTest/ConfigNormalSphereClosure.lean"
    ],
    "queuePosition": 1,
    "createdAt": "2026-12-03T15:55:00Z"
  }
}
```
- **合并冲突响应 (`409`, `subStatus = 3007`)**：
```json
{
  "code": 409,
  "subStatus": 3007,
  "message": "主线与当前会话修改存在冲突，请执行 refresh 后解决冲突再提交",
  "data": {
    "conflictFiles": ["DeformationQuantization/Config/NormalSphereClosure.lean"]
  }
}
```

#### 9) `POST /work/session/{id}/list_files` — 列出工作区指定目录文件
- **认证**：`X-User-UUID`（须为会话持有者）
- **Request Body**：
```json
{
  "path": "DeformationQuantization/Config",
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
    "path": "DeformationQuantization/Config",
    "truncated": false,
    "entries": [
      {
        "path": "DeformationQuantization/Config/Basic.lean",
        "name": "Basic.lean",
        "type": "FILE",
        "size": 4821,
        "owned": false
      },
      {
        "path": "DeformationQuantization/Config/NormalSphereClosure.lean",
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
  "path": "DeformationQuantization/Config/NormalSphereClosure.lean",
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
    "path": "DeformationQuantization/Config/NormalSphereClosure.lean",
    "content": "import Mathlib\n...",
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
  "path": "DeformationQuantization/Config/NormalSphereClosure.lean",
  "content": "import Mathlib\n\nnamespace DeformationQuantization\n...",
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
    "path": "DeformationQuantization/Config/NormalSphereClosure.lean",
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
  "path": "DeformationQuantization/Config/NormalSphereClosure.lean",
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
    "path": "DeformationQuantization/Config/NormalSphereClosure.lean",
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

### 6.4 面板只读观测与监控接口（适配复用 React 前端）

为最小化前端改造，保留 `deformation-quantization/dashboard` 既有端点路径，统一返回 `Response<T>`（SSE 除外），前端仅通过统一 `api.ts` 解包 `data` 即可复用全部可视化组件。

| Method & Path | 认证 | 说明 | Response `data` 结构 |
| --- | --- | --- | --- |
| `GET /api/snapshot?view=overview\|full` | 依 `publicDashboardRead`（支持 `ETag` / `If-None-Match -> 304`） | 面板全量/精简进度快照（路线里程碑、任务依赖图、`ProgressNode.cardKind` 卡片类型、Lean 模块摘要、活跃与历史会话、当前攻坚 `campaign`） | 兼容原 `Snapshot` 类型（`version`, `fingerprint`, `generatedAt`, `project`, `consistency`, `stats`, `nodes`, `edges`, `modules`, `sessions`, `events`, `warnings`, `campaign`） |
| `GET /api/task?id={cardId}` | 同上 | 获取单个任务的完整 `ProgressNode`（含 `cardKind` 与完整 `review`） | `{ "revision": "...", "node": ProgressNode }` |
| `GET /api/module?id={moduleId}` | 同上（支持 `ETag`） | 获取单个 Lean 模块的全部声明签名列表 | `LeanModule` |
| `GET /api/module-search?q={query}` | 同上 | 在所有主线 Lean 声明名称与签名中搜索 | `{ "revision": "...", "query": "...", "ids": [...] }` |
| `GET /api/document?path={relPath}&line={n}` | 同上（支持 `ETag`） | 只读阅读主线源码中的 `.lean`/`.tex`/`.md`/`.json` 文件 | `{ "path", "kind", "content", "line", "totalLines", "fingerprint" }` |
| `GET /api/operations` | 同上 | 实时领取、诊断队列、正式验收排队与节点负载 | 兼容原 `OperationsSnapshot` 类型（适配为 `diagnostics` / `acceptances` / `workers` 映射） |
| `GET /api/events?updates=revision` | 同上（支持 `?token=<jwt>`） | SSE 事件流，推送 `event: revision`（`{"revision":"<fingerprint>"}`）与 30s keepalive | `text/event-stream` |
| `GET /api/monitor?range=1h\|5h\|1d\|3d` | 同上 | 替代原独立 Python monitor 服务，汇总中央与全部在线从属节点历史 CPU/内存/磁盘/网络曲线、`role` 与关联作业 | `{ "now", "range", "bucket", "nodes": [...], "operations": OperationsSnapshot }` |
| `GET /api/leaderboard` | 同上 | 基于数据库已完成任务与 `revisions`/`sessions` 记录生成协作者贡献榜单与耗时统计 | `ContributionReport`（`version`, `head`, `generatedAt`, `completed`, `contributions`） |
| `GET /api/queue-observations` | 同上 | 实时汇总 `acceptances`（`formal`）与 `diagnostics`（`ordinary`）活动请求、最近历史及 1h/24h/7d 窗口均值/P90 | `QueueView`（`at`, `historyAt`, `formal`, `ordinary`） |
| `GET /api/queue-performance` | 同上 | 统计验收阶段耗时分解（准备/构建/审计/收尾）、慢请求排行与按节点分组的诊断表现 | `PerformanceReport`（`version`, `at`, `windows`） |

---

### 6.5 从属服务器管理接口（`/api/workers/**`）

#### 1) `GET /api/workers` — 查询从属服务器列表
- **认证**：JWT Bearer
- **可见范围**：
  - `ADMIN`：返回全部已注册从属节点（含所属用户信息、在线状态、硬件参数、槽位占用与角色）。
  - `USER`：返回自己名下的全部节点完整信息 + 可选 `scope=all` 查看全局集群节点的脱敏只读概览（`editable = false`）。
- **Response (`200`)**：
```json
{
  "code": 200,
  "subStatus": 0,
  "message": "操作成功",
  "data": [
    {
      "id": "w1000000-0000-4000-8000-000000000001",
      "ownerUserId": 2,
      "ownerUsername": "alice",
      "nodeName": "pc-ubuntu-01",
      "label": "Alice Ubuntu 工作站",
      "online": true,
      "enabled": true,
      "configuredSlots": 2,
      "hardwareMaxSlots": 4,
      "busySlots": 1,
      "allowDiagnostic": true,
      "allowAcceptance": false,
      "runtimeMatched": true,
      "leanVersion": "4.35.0-rc3",
      "sandboxed": true,
      "cpuCores": 12,
      "memoryTotalBytes": 34359738368,
      "diskTotalBytes": 536870912000,
      "canEditSlots": true,
      "canEditRoles": false,
      "lastSeenAt": "2026-12-03T16:00:00Z"
    }
  ]
}
```

#### 2) `PATCH /api/workers/{id}/slots` — 修改从属服务器槽位数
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
| `POST /api/admin/cards` | 创建新任务卡（校验依赖存在且不成环、路径不命中受保护文件） | `{ "id": "C02b", "title": "...", "kind": "PROOF", "groupCode": "C", "priority": 80, "campaignId": "Q03", "scope": "...", "description": "...", "dependsOn": ["C02a"], "ownedPaths": [...], "deliverables": [...], "notesPaths": [...] }` | `CardDetail` (`201`) |
| `PUT /api/admin/cards/{id}` | 更新任务卡标题、正文、依赖、优先级、归属路径等（若该卡正被活跃会话占用，禁止修改 `ownedPaths`） | 同上（不含 `id`） | `CardDetail` (`200`) |
| `DELETE /api/admin/cards/{id}` | 归档任务卡（置 `status = ARCHIVED`，仅允许无活跃会话且未被未完成任务依赖的卡片） | 无 | `{ "id", "status": "ARCHIVED" }` |
| `POST /api/admin/campaigns` / `PUT /api/admin/campaigns/{id}` | 创建/更新攻坚目标与决策门 | `{ "id": "Q03", "title": "...", "goal": "...", "documentPath": "docs/Q03_CAMPAIGN.md", "rootCardIds": [...], "gates": [...], "isCurrent": true }` | `AdminCampaignView` |
| `GET /api/admin/campaigns` | 查看全部攻坚目标列表（当前主目标置顶） | 无 | `List<AdminCampaignView>` |
| `DELETE /api/admin/campaigns/{id}` | 删除指定攻坚目标 | 无 | `{ "id", "deleted": true }` |
| `GET /api/admin/users?begin=0&count=20` | 分页查看全部用户 | Query | `Slice<AdminUserView>` |
| `PATCH /api/admin/users/{id}` | 修改用户权限（`USER`/`ADMIN`）或禁用/启用（禁止管理员取消最后一个 `ADMIN` 的权限） | `{ "permission": "ADMIN", "disabled": false }` | `AdminUserView` |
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
```json
{
  "type": "worker.hello",
  "ts": "2026-12-03T16:00:00Z",
  "protocolVersion": 1,
  "machineId": "a9c8e7f6d5b4a3c2...",
  "nodeName": "pc-ubuntu-01",
  "hostname": "ubuntu-ws-01",
  "runtimeLockSha256": "3f9a...c210",
  "leanVersion": "Lean (version 4.35.0-rc3, x86_64-unknown-linux-gnu)",
  "lakeVersion": "Lake version 5.0.0 (Lean version 4.35.0-rc3)",
  "sandboxed": true,
  "hardware": {
    "cpuCores": 12,
    "memoryTotalBytes": 34359738368,
    "diskTotalBytes": 536870912000,
    "recommendedSlots": 4,
    "hardwareMaxSlots": 8
  },
  "runningJobs": [
    { "jobId": "d1000000-0000-4000-8000-000000000001", "slotIndex": 0, "phase": "COMPILING" }
  ]
}
```

**`central.welcome`（Central -> Worker）**：
```json
{
  "type": "central.welcome",
  "ts": "2026-12-03T16:00:00Z",
  "nodeId": "w1000000-0000-4000-8000-000000000001",
  "expectedRuntimeLockSha256": "3f9a...c210",
  "runtimeMatched": true,
  "enabled": true,
  "configuredSlots": 2,
  "allowDiagnostic": true,
  "allowAcceptance": false,
  "heartbeatIntervalSeconds": 15,
  "blobChunkBytes": 262144
}
```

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
```json
{
  "type": "central.job_assign",
  "ts": "2026-12-03T16:01:00Z",
  "jobId": "d1000000-0000-4000-8000-000000000001",
  "category": "DIAGNOSTIC",
  "kind": "LEAN",
  "targetPath": "DeformationQuantization/Config/NormalSphereClosure.lean",
  "sourceTreeHash": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
  "runtimeLockSha256": "3f9a...c210",
  "libraries": ["DeformationQuantization", "DeformationQuantizationTest"],
  "axiomAuditModule": "DeformationQuantizationTest/AxiomAudit.lean",
  "allowedAxioms": ["propext", "Classical.choice", "Quot.sound"],
  "forbiddenTokens": ["sorry", "admit", "axiom", "native_decide", "implemented_by", "unsafe"],
  "maxSeconds": 3600,
  "manifest": {
    "lean-toolchain": { "sha256": "aaa1...", "size": 29 },
    "lakefile.toml": { "sha256": "bbb2...", "size": 572 },
    "lake-manifest.json": { "sha256": "ccc3...", "size": 3170 },
    "DeformationQuantization/Config/NormalSphereClosure.lean": { "sha256": "4b22...", "size": 1204 }
  }
}
```
  - 当 `category = "ACCEPTANCE"` 时，`kind = "ACCEPTANCE_FULL"`，强制执行全流程（词法检查 + 模块可达性 + Verified Seed 恢复 + 完整 `lake build` + 独立公理审计）。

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
  "logChunk": "Building DeformationQuantization.Config.NormalSphereClosure\n"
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

### 7.1 内容寻址源码存储、工作区与三方合并

1. **首次初始化**：中央启动检查 `dataDir/source-store/current.json`；若不存在，扫描 `dataDir/mainline/`（忽略 `.git`、`.lake`、临时文件）将所有文件按 SHA-256 写入 `objects/<ab>/<sha256>`，生成 `Revision #1` 并写入 `revisions` 表与 `current.json`。
2. **工作区检出与写入安全**：
   - 创建会话时从 `currentRevision` 检出到 `workspaces/<sessionId>/`（普通文件拷贝，禁止符号链接）。
   - 所有文件操作接口通过 `WorkspaceManager.resolveSafePath()` 强制规范化路径：拒绝绝对路径、`..`、反斜杠、`NUL`、符号链接逃逸与 `.lake`/`.git` 等内部目录。
   - 写/改/删强制校验路径命中 `card.ownedPaths`（精确匹配或目录前缀匹配）或 `scratch/`，且绝不允许修改 `protectedPaths`。
   - `scratch/` 目录仅作为会话内部实验区：正式验收统计改动集、校验 `ownedPaths` 与执行三方合并时会自动忽略 `scratch/` 前缀，确保草稿文件绝不进入主线 `Revision`。
3. **三方合并与发布（`AcceptanceService`）**：
   - 设 $B$ 为会话基线清单（`baseRevisionId`），$W$ 为会话当前工作区清单，$M$ 为最新主线清单（`currentRevisionId`）。
   - 对每条改动路径 $p \in \Delta(B, W)$：
     - 若 $M[p] = B[p]$（主线未动此文件），直接采用 $W[p]$ 叠加到 $M$。
     - 若 $M[p] = W[p]$（主线已有完全相同改动），视为无冲突。
     - 若 $M[p] \neq B[p]$ 且 $M[p] \neq W[p]$，记录冲突路径 $p$ 并立即终止合并返回 `CONFLICT`。
   - 合并后由 `LeanImportsGenerator` 按 `system.yml` 的库配置自动重建根导入文件与 `AxiomAudit.lean`。
   - 从属验收节点返回 `PASSED` 后，中央在 `integrationLock` 内验证：
     - 节点确实具备 `allowAcceptance = true` 且 `runtimeLockSha256` 与中央一致；
     - 回执中的 `sourceTreeHash == acceptance.candidateTreeHash`、`auditPassed == true`、`auditedDeclarations > 0`；
     - 若当前主线仍为 `targetMainlineRevisionId`：原子写入新 `Revision`、更新 `current.json`、原子同步 `dataDir/mainline/`、事务更新 PostgreSQL（`revisions`、`acceptances`、`sessions`、`cards` 及下游就绪卡片）、删除 `workspaces/<sessionId>/` 并广播面板 SSE 更新。
     - 若验收期间主线已推进：自动在最新主线上重新三方合并并重新入队验收（最多 `maxRebaseAttempts = 3` 次），若新主线引发冲突则置会话为 `CONFLICT` 交回作者 `refresh`。

### 7.2 Lean 编译、缓存、公理审计与资源隔离（参考 `deformation-quantization`）

1. **固定工具链锁定（`runtime.lock`）**：
   - 使用 `backend/tools/create-runtime-lock.sh` 生成 JSON 锁定清单，记录 `leanToolchain`、`lakeManifestSha256`、`lakefileSha256`、各依赖包 Git commit 与审计策略。
   - 中央加载 `dataDir/runtime.lock`，节点加载 `runtime.yml` 指向的 `toolchainFile`；两者 SHA-256 不一致时，节点虽可连接并在面板标红提示 `runtimeMatched = false`，但**绝不分配 Lean 作业**。
2. **只读共享依赖池**：
   - 节点在本地一次性准备好 `.lake/packages`（如 `mathlib` 预构建产物），每次执行将 `jobWorkDir/.lake/packages` 只读链接/挂载到共享目录，严禁作业运行 `lake update` / `lake cache` / `lake clean`。
3. **暖构建种子缓存（`BuildSeedCache`）**：
   - 维护两套隔离缓存目录：`cache/diagnostic/`（诊断暖缓存，按 `(runtimeLockSha256, arch)` 命名空间 + `.lean` 文件哈希重合度打分择优）与 `cache/verified/`（仅保存完整验收通过并记录全部产出文件哈希的构建种子）。
   - 每次作业启动前**独立复制** `.lake/build`（严禁硬链接，杜绝多槽位并发写损坏）。
   - **永不跳过内核校验**：无论是否命中种子，均执行标准内容 trace 的 `lake build`（禁止 `--old`）；正式验收额外显式执行 `lake env lean <AxiomAudit.lean>`，确认仅依赖 `allowedAxioms` 且声明数 $> 0$。
   - **独立工具链环境变量注入**：`LeanExecutor` 启动 `lake`/`lean` 子进程前自动将 `runtime.yml` 中配置的可执行文件所在 `bin` 目录置于子进程 `PATH` 最前，同时将 `runtimeConfig.toolchainFile` 与 `packagesDir` 按 `workDir` 相对解析，避免受宿主机 `~/.elan` 或全局环境影响。
4. **词法与结构预检（`SourceChecks`）**：
   - 剥离嵌套块注释 `/- ... -/`、行注释 `-- ...` 与字符串字面量，扫描违禁词（`sorry`, `admit`, `axiom`, `native_decide`, `implemented_by`, `unsafe`），并校验全部库模块（`systemConfig.leanLibraries + systemConfig.testLibraries`）均从根文件可达；从属节点词法检查同样仅扫描项目库目录下的 `.lean` 文件，不误伤 `scratch/` 草稿或 `lakefile.lean`。
5. **隔离执行与防 OOM（`CgroupGuard`）**：
   - Linux 生产环境使用 `systemd-run --user --quiet --collect --property=KillMode=control-group --property=MemoryMax=<slotMem> --property=MemorySwapMax=0 --property=TasksMax=4096 --property=RuntimeMaxSec=<maxSec>` 启动编译子进程；可选套一层 `bwrap --unshare-net` 屏蔽网络与宿主机文件系统。
   - 按槽位静态切分可用内存：$\text{slotMem} = \lfloor\min(\text{memTotal} \cdot \text{fraction}, \text{memTotal} - \text{hostFloor}) / \text{activeSlots}\rfloor$；线程数自动随内存预算收敛（借鉴 `fleet_worker.py`：`targetThreads = max(1, min(cores, (slotMem - 1GiB) / 512MiB))`）。
   - 作业异常退出后检查 cgroup `memory.events` 中的 `oom_kill` 计数：若触发 OOM，上报 `state = RESOURCE_FAILED, oomKilled = true, retryable = true`，避免误判为证明错误。

### 7.3 调度器（`JobDispatcher`）与超时回收（`SessionLifecycleService`）

- **调度优先级**：验收队列（`acceptances`）优先于诊断队列（`diagnostics`），队内 FIFO；筛选满足 `online && enabled && runtimeMatched && freeSlots.isNotEmpty()` 且角色匹配（`allowAcceptance` / `allowDiagnostic`）的节点，优先选择空闲槽位比例高、近期失败率低的节点。
- **单会话不活动超时回收**：后台协程每 `sweepIntervalSeconds`（30 秒）扫描 `state IN ('ACTIVE', 'VALIDATION_FAILED', 'CONFLICT') AND expires_at < NOW()` 的会话，在 `sessionLock` 内取消挂起作业、标记 `TIMED_OUT`、释放任务卡并删除 `workspaces/<sessionId>/`。（处于 `REVIEW` 正在跑正式验收的会话，在验收运行期间自动视为活跃不予误杀；验收若失败进入 `VALIDATION_FAILED` 后重新按 `inactivityTimeoutSeconds` 计时。）

### 7.4 个人工作区 ZIP 包与 `voirilean.py` 设计

用户从面板点击“下载工作区”时，`WorkspaceZipBuilder` 将内置（或覆盖目录的）模板实时打成 ZIP 流，仅将 `.voirilean/credentials.json` 替换为当前用户专属内容：

```json
{
  "protocolVersion": 1,
  "serverUrl": "https://voirilean.example.com",
  "userUuid": "8d4c7a90-2b3f-4e1a-9f6b-1c8e7d6a5b4c",
  "username": "alice",
  "generatedAt": "2026-12-03T16:00:00Z"
}
```

内置 `scripts/voirilean.py`（纯 Python 3 标准库 `urllib.request`，跨 Windows/macOS/Linux 零依赖）自动加载 `.voirilean/credentials.json` 与当前活跃会话 `.voirilean/session.json`，并封装全部接口：

| CLI 命令（`./scripts/vl.sh ...` 或 `.\scripts\vl.ps1 ...`） | 调用的中央 HTTP 接口 |
| --- | --- |
| `cards [--status READY] [--ready] [--q KEY] [--begin 0] [--count 20]` | `GET /work/card/list` |
| `card <cardId>` | `GET /work/card/{id}` |
| `start <cardId>`（自动写入 `.voirilean/session.json`） | `POST /work/session` |
| `heartbeat [--session ID]` | `POST /work/session/{id}/heartbeat` |
| `status [--session ID]` | `GET /work/session/{id}/status` |
| `giveup [--reason TEXT]`（成功后清除本地 `session.json`） | `POST /work/session/{id}/giveup` |
| `check [--kind LEAN\|CHECK\|SOURCE] [--path FILE] [--wait]` | `POST /work/session/{id}/check`（`--wait` 时轮询 status 并输出日志） |
| `finish --review-file <path> [--wait]` | `POST /work/session/{id}/finish` |
| `refresh` | `POST /work/session/{id}/refresh` |
| `ls [path] [--recursive] [--max-depth N]` | `POST /work/session/{id}/list_files` |
| `read <path> [--start 1] [--end 200]` | `POST /work/session/{id}/read_file` |
| `write <path> --from <localFile> \| --stdin` | `POST /work/session/{id}/write_file` |
| `delete <path>` | `POST /work/session/{id}/delete_file` |
| `replace <path> --old <str> --new <str> [--all]` | `POST /work/session/{id}/replace_file` |
| `log --diagnostic <id> \| --acceptance <id> [--follow]` | `GET /work/session/{id}/(diagnostic\|acceptance)/{jobId}/log` |

---

## 8. 面板前端复用与适配方案（`frontend/`）

以线上服务器 `ecs-user@47.116.190.251:/srv/deformation-quantization/dashboard` 最新运行版（含 5 大视图：`项目情况`、`任务与计算`、`协作者榜单`、`服务器监控`、`性能监控`）为基底复制到 `Voirilean/frontend/`，坚持**最少修改原则**：

### 8.1 保留与移除清单
- **直接复用**：`client/DashboardPages.tsx`、`client/dashboard-pages.css`、`client/QueueMetrics.tsx`、`client/PerformanceDetails.tsx`、`client/performance-details.css`、`client/GraphView.tsx`、`client/graph-layout.ts`、`client/graph-layout.worker.ts`、`client/DocumentViewer.tsx`、`client/math.ts`、`client/TaskHolders.tsx`、`client/Leaderboard.tsx`、`client/OperationsPanel.tsx`、`client/scope.ts`、全部 `.css` 样式与 `build.ts` / `index.html`。
- **移除与接口对齐**：移除原 Bun 服务端 `server/index.ts`、`server/indexer.ts`、`server/lean-index.ts`、`start.ts`；将 `server/schema.ts` 移至 `client/schema.ts` 并补充 `ProgressNode.cardKind`；`client/scope.ts` 的 `deliveryKind()` 优先依据卡片实际 `cardKind`（`PROOF`/`MATH` -> 数学、`DESIGN` -> 设计、`MAINTENANCE` -> 维护）分类，去除硬编码 `DeformationQuantization/` 路径限制；移除 DQ 专用的阿里云积分校正与隧道流量静态 JSON 请求，将监控、榜单、队列观测与性能分析统一改接 Kotlin 中央 `/api/monitor`、`/api/leaderboard`、`/api/queue-observations`、`/api/queue-performance` 并通过 `apiFetch` 解包 `Response<T>.data`。
- **监控页整合**：原 `monitor/monitor.js` 改接 `GET /api/monitor?range=...` 并解包 `Response<T>.data`，移除阿里云积分手动校正表单。

### 8.2 新增的最小适配文件（仅 5 个文件）

```text
frontend/client/
├── api.ts                 # 封装 fetch：自动附带 Bearer JWT、解包 Response<T>.data、统一 401 处理
├── AuthModal.tsx          # 登录 / 注册（自动根据 /api/auth/config 显隐邀请码输入框）/ 改密弹窗
├── WorkspaceModal.tsx     # 查看/复制/重置个人 workUuid + 一键下载 /api/user/workspace.zip
├── WorkerManager.tsx      # 侧栏“计算节点”视图：
│                          #   - 普通用户：查看并修改自己名下从属节点的槽位数
│                          #   - 管理员：查看全部节点、修改所有节点槽位数、开关“诊断/中央验收”角色与启停
└── AdminPanel.tsx         # 仅 ADMIN 可见的轻量管理标签：攻坚目标（Campaign）增删改与“设为当前”、任务卡新建（可选关联攻坚）、用户权限管理
```

- `App.tsx` 与 `DashboardPages.tsx` 做轻量接线：
  1. 顶栏右侧增加“登录 / 注册”、当前用户名、`下载工作区` 与退出登录按钮；
  2. 保留新版 5 个观测页面入口（无当前攻坚目标时不渲染「攻坚」范围切换按钮），并在侧栏导航按权限增加“计算节点”（登录后可见）与“系统管理”（仅 `ADMIN` 可见）共 7 个视图；
  3. 品牌文案改为 `Voirilean / 协作观测台`，`OperationsPanel.tsx` 中原 SSH 模式切换提示替换为“管理计算节点与槽位”入口；侧栏底部“项目说明”外链至 `https://github.com/CyanTachyon/Voirilean`，并移除遗留的 `docs/TASK_POOL.md`、`docs/PROJECT_PLAN.md`、`docs/ROADMAP.md` 与 `docs/STATUS.md` 硬编码按钮（“攻坚计划”仅在存在 `campaign.document` 时展示）；
  4. `styles.css` 为 `AuthModal`、`WorkspaceModal`、`WorkerManager` 与 `AdminPanel` 提供完整 `.vl-*` 作用域深色主题样式，并将两个弹窗挂载在 `.app` 外层且支持点击遮罩与 `Esc` 关闭，保证在包含 `operations-viewport` 在内的全部 7 个视图中浮层居中和表单交互正常。

---

## 9. 本地隔离测试体系与端到端验证方案

> 所有测试基础设施、PostgreSQL 容器数据、独立下载的 Lean 工具链、临时工作目录、测试代码与运行日志**全部隔离保存在 `Voirilean/test/` 目录内部**（已在 `.gitignore` 中忽略），严禁修改或污染宿主机全局环境（包括 `~/.elan`、`~/.lake`、全局 PostgreSQL 或 Docker 全局命名卷）。

### 9.1 `test/` 目录完整结构

```text
Voirilean/test/
├── docker-compose.yml                  # 独立 PostgreSQL 16 容器编排（本地 bind mount ./pgdata，端口 127.0.0.1:15432）
├── pgdata/                             # [运行时生成] PostgreSQL 数据卷目录，完全落在 test/ 内
├── toolchain/                          # [脚本自动下载] 独立 Lean 4 发行包解压目录（如 lean-4.16.0-darwin_aarch64/）
├── sample-lean-project/                # 纯 Lean 4 测试工程（无 mathlib 外网依赖，含 SampleLib / SampleLibTest / AxiomAudit / docs）
│   ├── lean-toolchain                  # leanprover/lean4:v4.16.0
│   ├── lakefile.toml                   # 定义 SampleLib 与 SampleLibTest 两个 lean_lib
│   ├── lake-manifest.json
│   ├── runtime.lock                    # 由 backend/tools/create-runtime-lock.sh 生成
│   ├── SampleLib.lean
│   ├── SampleLib/Basic.lean
│   ├── SampleLibTest.lean
│   ├── SampleLibTest/Smoke.lean
│   ├── SampleLibTest/AxiomAudit.lean
│   └── docs/README.md
├── central/                            # 中央服务器测试 workDir（config.yaml、configs/*.yml、data/）
├── worker-diag/                        # 1 号诊断从属节点 workDir（匹配 runtime.lock，仅 allowDiagnostic）
├── worker-accept/                      # 2 号正式验收从属节点 workDir（匹配 runtime.lock，allowAcceptance=true）
├── worker-badlock/                     # 3 号工具链不匹配节点 workDir（用于验证 runtimeMatched=false 拒派单）
├── downloaded-workspace/               # 从 /api/user/workspace.zip 解压的开箱即用 Agent 工作区
├── scripts/
│   ├── setup_env.sh                    # 启动 Docker Compose PG、下载 Lean 4 到 test/toolchain/、初始化样本工程与 runtime.lock
│   ├── UnitChecks.java                 # 直接基于 voirilean.jar 类路径运行的核心模块单元测试（源码掩码、三方合并、路径安全、Blob 编解码）
│   ├── run_all_tests.py                # 端到端全功能自动化测试主脚本（覆盖 T1~T8 全部用例，异常即停并自动清理子进程）
│   └── teardown_env.sh                 # 停止测试 JVM 进程并执行 docker compose down（可选 --purge-runtime 清理运行态目录）
└── logs/
    ├── central.log
    ├── worker-diag.log
    ├── worker-accept.log
    ├── worker-badlock.log
    └── test-report.json                # 自动化测试详细断言与耗时报告
```

### 9.2 Docker Compose（PostgreSQL 完全隔离）

`test/docker-compose.yml` 规范：
- 使用镜像 `postgres:16-alpine`，容器名 `voirilean-test-pg`；
- 仅绑定回环端口 `127.0.0.1:15432:5432`，不与宿主机 5432 端口冲突；
- 使用相对路径绑定挂载 `./pgdata:/var/lib/postgresql/data`，不使用 Docker 全局命名卷；
- 配置 `pg_isready -U voirilean -d voirilean` 健康检查，配合 `docker compose up -d --wait` 确保数据库就绪后再启动中央服务；
- 凭据固定为测试专用库：`POSTGRES_DB=voirilean`、`POSTGRES_USER=voirilean`、`POSTGRES_PASSWORD=voirilean_test_pw`。

### 9.3 独立 Lean 4 工具链与样本工程

- `setup_env.sh` 根据宿主机 OS/架构从 Lean 4 官方 Release 下载独立压缩包至 `test/toolchain/`（例如 macOS ARM64 为 `lean-4.16.0-darwin_aarch64.tar.zst`；已下载时复用缓存），使用 `zstd`/`tar` 原地解压，不调用全局 `elan`，运行测试时固定将 `ELAN_HOME` 置空并在 Worker `configs/runtime.yml` 中将 `lakePath` 与 `leanPath` 显式指向 `test/toolchain/<release>/bin/{lake,lean}`。
- `test/sample-lean-project/` 不依赖任何外部包：
  - 主库为 `SampleLib`（测试中 `system.yml` 将 `leanLibraries` 设为 `["SampleLib"]`、`testLibraries` 设为 `["SampleLibTest"]`、`axiomAuditModule` 设为 `"SampleLibTest/AxiomAudit.lean"`）；
  - 通过 `backend/tools/create-runtime-lock.sh` 生成 `runtime.lock`，复制到 `test/central/data/runtime.lock`、`test/worker-diag/runtime.lock` 与 `test/worker-accept/runtime.lock`；`test/worker-badlock/runtime.lock` 故意修改哈希值模拟工具链版本漂移；
  - `setup_env.sh` 会在独立临时目录 `test/tmp-smoke/` 内实测一次 `lake build` + `lake env lean SampleLibTest/AxiomAudit.lean`，提前确认独立工具链在本机可正常编译并审计通过（随后删除 `test/tmp-smoke/`）。

### 9.4 全面测试矩阵（UnitChecks + T1 ~ T8）

| 用例组 | 覆盖子系统 | 验证点与通过判据 |
| --- | --- | --- |
| **UnitChecks** | `SourceChecks`、`MergeEngine`、`FileUtils`、`BlobBinaryCodec` | 通过 `java -cp backend/build/libs/voirilean.jar test/scripts/UnitChecks.java` 验证：嵌套块注释 `/- /- ... -/ -/`、行注释与字符串掩码正确屏蔽伪禁用词并捕获真实 `sorry`/`axiom`、未闭合注释抛出异常、未引用模块报错；`MergeEngine` 独立路径合并成功、同文件不同改法精准报 `Conflict`、同内容不冲突、`scratch/` 被正确忽略；`normalizeRelativePath` 拒绝 `..`、绝对路径、反斜杠、`NUL`；`BlobBinaryCodec` 分片封包往返字节全等。 |
| **T1** | 双模式配置、数据库迁移与首启 | 非 Java 17 环境及缺失/非法位置模式（必须传入 `center` 或 `worker`）启动均直接报错并退出（`exit 1` 且不生成目录/配置）；首次运行 `center` 与 `worker` 均自动生成 `config.yaml` / `configs/*.yml` 后退出；修改配置后执行 `-migrate=true` 验证创建全部 8 张表及 `ux_sessions_active_card` 部分唯一索引；`-bootstrapAdmin=admin` 创建管理员；正式启动中央后 `data/source-store/current.json` 初始化出 `Revision #1` 并包含全部主线文件。 |
| **T2** | 认证、邀请码、JWT 失效与工作区 ZIP | `GET /api/auth/config` 正确反映开关状态；开启 `inviteCodeEnabled=true` 时错误邀请码返回 `403`（`subStatus=2004`）、正确邀请码注册成功；关闭邀请码并控制台/配置文件重载后免邀请码注册 `bob` 成功；登录返回 JWT；`POST /api/user/password` 改密后旧 JWT 立即返回 `401`；`POST /api/user/uuid/reset` 后旧 `workUuid` 调用 `/work/**` 返回 `401`、新 `workUuid` 正常；`GET /api/user/workspace.zip` 下载后检查压缩包内 `.voirilean/credentials.json` 已精准注入当前用户 `userUuid` 与 `serverUrl`。 |
| **T3** | 管理员 RBAC、任务卡与管控操作 | 普通用户访问 `/api/admin/**` 全部返回 `403`；管理员创建攻坚 `Campaign`（含 `GET/POST/PUT/DELETE /api/admin/campaigns` 查询、更新与删除验证）与任务卡 `C01`、`C02`（就绪）、`C03`（依赖 `C01` 自动标为 `BLOCKED`）；将 `lean-toolchain` 设为 `ownedPaths` 被拒绝（`400`）；尝试降级/禁用唯一管理员被拒绝（`409`）；验证 `force_close` 与 `jobs/{cat}/{id}/cancel` 能强制清理测试会话及挂起作业。 |
| **T4** | 零改解压 `vl.sh` CLI 与 13 个 `/work/**` 接口及超时清理 | 将下载的 `workspace.zip` 解压至 `test/downloaded-workspace/`，不改任何文件直接执行 `./scripts/vl.sh cards --ready`、`vl.sh card C01`、`vl.sh start C01`；覆盖全部 13 个 `/work/**` 接口：`ls`、`read`（行切片与 `totalLines`）、`write`（及 `expectedSha256` 乐观锁冲突 `409`）、`replace`（含 `replaceAll`）、`delete`、越权修改 `C02` 路径或 `lean-toolchain` 返回 `403`（`subStatus=2003`）、`..` 路径遍历拦截 `400`、`scratch/notes.md` 允许读写、`heartbeat` 续期与 `status`；验证短超时（配 `inactivityTimeoutSeconds=6`、`sweepIntervalSeconds=5`）自动将不活跃会话置 `TIMED_OUT` 并物理删除 `workspaces/<id>`；验证 `giveup` 立即释放卡片并清理工作区。 |
| **T5** | 从属 WebSocket 握手、权限边界与故障恢复 | 同时启动 `worker-diag`（2 槽）、`worker-accept`（2 槽）、`worker-badlock`（工具链不匹配）；验证 `/api/workers` 展示在线状态、`hardwareMaxSlots`、`runtimeMatched`（`badlock` 为 `false`）；普通用户修改自己节点槽位数返回 `200` 且向节点推送 `central.config_update`，普通用户修改他人节点或调用 `PATCH /roles` 返回 `403`；管理员开启 `worker-accept` 的 `allowAcceptance=true`；对在线节点执行 `DELETE` 返回 `409`，停机下线后删除成功；模拟节点断线重连后任务可继续正常派发。 |
| **T6** | 真实 Lean 4.16.0 诊断与暖缓存命中 | 提交 `kind=SOURCE` 即时通过；在 `C01` 工作区先写入带错误的文件并提交 `vl.sh check --path SampleLib/FailTmp.lean --wait` 返回 `FAILED` 且可流式读取 `diagnostic/{id}/log`；修复后提交 `vl.sh check --path SampleLib/FeatureA.lean --wait` 返回 `PASSED`；再执行两次 `vl.sh check --kind CHECK --wait`，验证第一次冷构建成功、第二次命中 `worker-diag/data/cache/diagnostic/` 并返回 `buildSeedUsed=true`；核查 `worker-badlock` 始终零作业派发。 |
| **T7** | 正式验收全闭环、公理审计拦截与并发三方合并 | **T7a（词法拦截）**：工作区含未注释 `sorry` 时 `POST /finish` 立即返回 `400`。<br>**T7b（公理审计拦截）**：使用绕过关键词的 `sorryAx False false`，确认只派发到 `allowAcceptance=true` 的 `worker-accept`，`lake build` 通过但 `AxiomAudit.lean` 报错退出，结果回流为 `FAILED`、会话转 `VALIDATION_FAILED`、工作区保留且主线 Revision 不变。<br>**T7c（正常发布）**：修复为合法证明并保留 `scratch/notes.md`，`vl.sh finish --review-file ... --wait` 在 `worker-accept` 通过（`auditPassed=true`、`auditedDeclarations > 0`）后发布 `Revision #2`；验证主线自动重建了 `SampleLib.lean` 与 `AxiomAudit.lean`、`scratch/notes.md` 未进入主线、`workspaces/<id>` 已删除、`C01` 变为 `COMPLETED`、依赖 `C01` 的 `C03` 自动由 `BLOCKED` 解锁为 `READY`。<br>**T7d（并发无冲突三方合并）**：`alice` 领 `C02` 与 `bob` 领 `C03`（同基线）分别写各自 `ownedPaths` 文件；`alice` 先 `finish` 发布新主线版本，`bob` 执行 `refresh` 或直接 `finish` 自动在最新主线上三方合并并通过验收，最终主线同时保留两份成果。 |
| **T8** | 面板只读投影、SSE 实时推送、监控与前端静态托管 | 校验 `GET /api/snapshot`（及 `ETag`/`304 Not Modified`）、`?view=overview`、`GET /api/task?id=C01`、`GET /api/module`、`GET /api/module-search`（命中新发布的 Lean 声明）、`GET /api/document?path=docs/README.md`、`GET /api/operations`、`GET /api/leaderboard`（含 `C01`/`C02`/`C03` 集成归属，且 `leaderboard.head == snapshot.project.head`）、`GET /api/queue-observations`、`GET /api/queue-performance`、`GET /api/monitor?range=1h`（含 `central` 与在线从属节点 `role`、CPU/内存/磁盘历史点）；建立 `/api/events` SSE 连接并验证发布操作触发 `event: revision` 实时推送；验证静态前端 `/`（`index.html`）、`/monitor` 与 `/chunks/*.js`（及 `.css`）返回 `200` 及正确 MIME 类型。 |

### 9.5 本地运行与清理命令

```sh
# 1. 初始化隔离环境（Docker Compose PostgreSQL + 下载独立 Lean 4.16.0 至 test/toolchain + 构建样本工程与 runtime.lock）
bash test/scripts/setup_env.sh

# 2. 运行核心模块单元测试（直接基于 voirilean.jar 运行，不污染主工程）
java -cp backend/build/libs/voirilean.jar test/scripts/UnitChecks.java

# 3. 运行 T1~T8 端到端全功能自动化测试（自动拉起/销毁测试中央与从属进程，输出 test/logs/test-report.json）
python3 test/scripts/run_all_tests.py

# 4. 清理测试容器与残留进程（追加 --purge-runtime 可清除 pgdata 与临时 workDir，保留 toolchain 缓存）
bash test/scripts/teardown_env.sh
```
