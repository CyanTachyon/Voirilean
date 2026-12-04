# Voirilean 演进架构与详细改造方案（PLAN_ext）

> **文档状态**：**已实现并合并入 [PLAN.md](./PLAN.md)**（架构改造、多项目隔离、中央协同工具链自动供给、四项自治形式化机制、前端交互与 `UnitChecks` / `T1`–`T12` 隔离测试均已按定稿约束落地）。
>
> **目标定位**：将 Voirilean 演进为 **固定 `src/` / `test/` / `Main.lean` 约定结构 + 多项目隔离 + 中央协同 Lean 工具链自动供给 + `Targets/` 与语义化 `Impl/` 解耦 + 独立 `notes/<CardCode>.tex` + 四机制驱动的自治形式化平台**。项目尚在早期开发阶段，本次改造**不保留旧版单项目兼容层与数据库迁移包袱**，采用最干净的全新设计。

---

## 目录

1. [引言与架构演进总览](#1-引言与架构演进总览)
2. [固定多项目目录契约（`projects/<slug>/` + `src/` / `test/`）](#2-固定多项目目录契约projectsslug--src--test)
3. [中央协同的 Lean 工具链自动管理（Toolchain Auto-Provisioning）](#3-中央协同的-lean-工具链自动管理toolchain-auto-provisioning)
4. [四项自治形式化机制与 LaTeX 数学笔记](#4-四项自治形式化机制与-latex-数学笔记)
5. [PostgreSQL 数据库 Schema 变更设计](#5-postgresql-数据库-schema-变更设计)
6. [HTTP API、WebSocket 与 Agent CLI 变更设计](#6-http-apiwebsocket-与-agent-cli-变更设计)
7. [前端面板改造设计](#7-前端面板改造设计)
8. [源码改动清单、隔离测试扩展与分阶段实施计划](#8-源码改动清单隔离测试扩展与分阶段实施计划)
9. [已确认的设计约束汇总](#9-已确认的设计约束汇总)

---

## 1. 引言与架构演进总览

### 1.1 现状痛点与演进目标

| 维度 | 当前实现（基线 `PLAN.md`） | 本次演进目标（`PLAN_ext.md`） |
| --- | --- | --- |
| **项目组织** | 单体 `dataDir/mainline/`；需在 `system.yml` 手工填 `leanLibraries` / `testLibraries` / `axiomAuditModule` | 固定多项目目录 `dataDir/projects/<slug>/` + **统一 `src/`（含 `Main.lean`、`Specs/`、`Targets/`、`Impl/`）、`test/`、`docs/`、`notes/`、`OVERVIEW.md`**，彻底取消可变的库名配置 |
| **源码命名与防弱化** | 仅管理员可在后台创建普通卡；缺乏强制的目标签名与实现解耦 | **`src/Targets/<CardCode>.lean` 只读锁定目标签名，`src/Impl/<语义化路径>.lean` 按数学含义正常命名**；配合 `notes/<CardCode>.tex` 沉淀证明思路 |
| **工具链管理** | `RuntimeConfig` 绑定单一 `leanPath`/`lakePath`/`toolchainFile` 与共享 `packagesDir`；换版本须停机重配 | Worker 转型为隔离多版本 `toolchains/` + `packages/` 缓存池，中央按项目 `runtime.lock` 匹配或下发 `central.prepare_runtime` 自动下载准备 |
| **自治形式化闭环** | 缺拆卡回滚与项目终态模型 | **四机制闭环**：`GENESIS` 初始卡 → 产出锁定目标的 `TERMINAL` 终极卡 → 单汇点 DAG 拆卡（含桩类型预检）→ 验收 + 公理审计 → 连续「命题错误」自动树形回滚 |
| **演进约束** | —— | 处于开发阶段，**不做老库数据迁移与旧单项目兼容包袱**，直接构建简洁一致的新 Schema 与项目前缀路由 |

### 1.2 演进后系统总览

```mermaid
flowchart LR
    subgraph AdminOrInit["项目初始化（Admin / 仓库导入）"]
        PInit["POST /api/admin/projects\n导入 OVERVIEW.md + docs/ + lakefile.toml + lean-toolchain"]
    end

    subgraph Central["中央服务器 (voirilean.jar center)"]
        Projects["Multi-Project SourceStore\ndataDir/projects/<slug>/mainline/{src,test,docs,notes}"]
        DAGEngine["4-Mechanism DAG Engine\nGenesis · Terminal · Split · Rollback"]
        Provision["RuntimeProvisionManager\n按 runtimeLockSha256 协调准备工具链"]
        Dispatcher["JobDispatcher\n按 readyLocks 与角色派单"]
    end

    subgraph Workers["从属计算节点池 (voirilean.jar worker)"]
        TC["dataDir/toolchains/<leanVer>/\n隔离 Lean Release 缓存"]
        PK["dataDir/packages/<lockSha>/\n按锁隔离依赖包池"]
        Exec["LeanExecutor + BuildSeedCache\nSPLIT_TYPECHECK · CHECK · ACCEPTANCE"]
    end

    PInit -->|"Revision #1 + 自动生成 GENESIS 卡"| Projects
    Projects --> DAGEngine
    DAGEngine -->|"作业入队（绑定 project.runtimeLockSha256）"| Dispatcher
    Dispatcher <-->|"无匹配节点时下发 central.prepare_runtime"| Provision
    Provision -->|"WebSocket 下载并校验"| TC
    Provision --> PK
    Dispatcher -->|"readyLocks 命中后派单"| Exec
```

---

## 2. 固定多项目目录契约（`projects/<slug>/` + `src/` / `test/`）

### 2.1 取消可变库名配置，全部项目采用同一固定名称空间

每个形式化项目在 Voirilean 中本身就是独立的目录、独立的主线版本链和独立的 Lean 包，完全没有必要再让用户配置变量式的库名：
- 从 [SystemConfig.kt](file:///Users/cyan/me/Projects/Voirilean/backend/src/main/kotlin/dev/voirilyn/voirilean/config/SystemConfig.kt) 中**彻底删除** `leanLibraries`、`testLibraries`、`axiomAuditModule`。
- 不在 `project.toml` 或数据库中引入任何自定义根库名字段；**全平台所有项目统一使用 Lake `srcDir = "src"` 与 `srcDir = "test"`**，固定 5 个库目标：
  - `Specs`（公共数学定义与结构体契约）
  - `Targets`（每张卡的锁定验收目标文件）
  - `Impl`（人类可读语义路径的正式实现代码）
  - `Main`（自动生成并聚合全部源码模块的入口根库 `src/Main.lean`）
  - `Test`（位于 `test/` 下，`test/Test.lean` 与 `test/Test/AxiomAudit.lean` 由中央自动生成）

这样项目内部全部 Lean import 都简洁统一，例如 `import Specs.PoissonAlgebra`、`import Impl.Algebra.StarProduct`、`import Targets.C01`。

### 2.2 中央服务器磁盘布局

```text
dataDir/
├── objects/                              # [全局共享] 内容寻址 Blob 池 objects/<ab>/<sha256>（多项目公共文件天然去重）
└── projects/
    └── <slug>/                           # 小写字母/数字/连字符，^[a-z0-9][a-z0-9_-]{1,47}$
        ├── runtime.lock                  # 由该项目的 lean-toolchain + lakefile.toml + lake-manifest.json 计算并写入
        ├── source-store/
        │   ├── current.json              # 该项目当前主线指针 { revisionId, seq, treeHash }
        │   └── revisions/<revId>.json    # 该项目不可变版本清单
        ├── mainline/                     # 该项目当前主线检出目录（结构见 2.3）
        ├── workspaces/<sessionId>/       # 该项目活跃会话独立工作区
        └── jobs/<jobId>/                 # 验收候选清单与合并临时目录
```

### 2.3 项目内部固定目录结构（Zero-Config Layout）

```text
<projectRoot>/
├── project.toml                          # [受保护] 项目元数据与策略参数（无自定义库名）
├── OVERVIEW.md                           # [受保护] 项目总纲 Markdown（直连前端“全项目计划”按钮）
├── docs/                                 # [受保护] 论文原文（推荐 .md/.tex）与参考文献，Prover 会话只读
├── notes/                                # [卡所有区] 每张卡独立数学笔记 notes/<CardCode>.tex
├── lean-toolchain                        # [受保护] 如 leanprover/lean4:v4.16.0
├── lakefile.toml                         # [受保护] 标准化模板：Specs / Targets / Impl / Main (srcDir="src") + Test (srcDir="test")
├── lake-manifest.json                    # [受保护] 依赖锁定清单
├── src/
│   ├── Main.lean                         # [自动生成·受保护] 聚合导入 Specs / Targets / Impl 全部模块
│   ├── Specs/                            # [契约锁定] 语义化命名的共享定义（如 Specs/PoissonGeometry.lean）
│   ├── Targets/                          # [契约锁定] 每张卡的锁定验收目标文件 src/Targets/<CardCode>.lean
│   └── Impl/                             # [卡所有区] 正常语义化命名的 Lean 证明代码（如 Impl/Algebra/StarProduct.lean）
└── test/
    ├── Test.lean                         # [自动生成·受保护]
    └── Test/
        └── AxiomAudit.lean               # [自动生成·受保护] 遍历 Specs / Targets / Impl / Main 全部声明执行 collectAxioms
```

#### 标准 `lakefile.toml` 与 `project.toml` 规范示例

```toml
# lakefile.toml（项目导入或创建时由中央校验必需库存在，或自动生成默认模板）
name = "voirilean-project"
version = "0.1.0"
defaultTargets = ["Main", "Test"]

[[lean_lib]]
name = "Specs"
srcDir = "src"

[[lean_lib]]
name = "Targets"
srcDir = "src"

[[lean_lib]]
name = "Impl"
srcDir = "src"

[[lean_lib]]
name = "Main"
srcDir = "src"

[[lean_lib]]
name = "Test"
srcDir = "test"
```

```toml
# project.toml
schema_version = 1
slug = "kontsevich-formality"
name = "Kontsevich Formality"
description = "Formalize Kontsevich's formality theorem from docs/paper.md"

[autonomy]
require_terminal_approval = true
require_card_notes = true
invalid_statement_threshold = 3
deduplicate_invalid_by_same_user = false
max_split_depth = 10
max_children_per_split = 32
```

### 2.4 分层路径保护与写入边界

| 路径类别 | 写入主体 | 规则说明 |
| --- | --- | --- |
| `lean-toolchain`、`lakefile.toml`、`lake-manifest.json`、`project.toml` | 仅管理员（通过项目管理接口） | 所有 Agent 工作区会话（含 `GENESIS`）均禁止写/改/删 |
| `OVERVIEW.md`、`docs/**` | 管理员（可配置允许 `GENESIS` 补充 `OVERVIEW.md`） | 标准与终极卡 Prover 会话完全只读；所有有效 Agent 可通过无会话只读接口浏览 |
| `src/Main.lean`、`test/Test.lean`、`test/Test/AxiomAudit.lean` | 中央自动生成 | [LeanImportsGenerator.kt](file:///Users/cyan/me/Projects/Voirilean/backend/src/main/kotlin/dev/voirilyn/voirilean/source/LeanImportsGenerator.kt) 每次发布时固定扫描 `src/` 与 `test/` 自动生成，严禁手工或 Agent 修改 |
| `src/Specs/**`、`src/Targets/**` | **仅 `split` / `submit_terminal` 事务原子写入** | 一旦创建并绑定卡即永久只读锁定；**任何证明会话写/改/删命中即返回 `403`**，验收期间还校验所有已有契约文件 SHA-256 与 DB 记录完全一致 |
| `src/Impl/<语义路径>.lean` 与 `notes/<CardCode>.tex` | 持有该卡会话的 Agent | 作为该卡唯二允许修改的 `ownedPaths`；`src/Impl/**` 按数学语义命名，`notes/<CardCode>.tex` 按卡片编号隔离，互不冲突 |
| `scratch/**` | 会话内部自由使用 | 实验草稿，绝不合入主线，验收与三方合并自动忽略 |

---

## 3. 中央协同的 Lean 工具链自动管理（Toolchain Auto-Provisioning）

### 3.1 设计思想

取消 Worker 手工配置单一 `leanPath`/`lakePath`/`toolchainFile` 的硬绑定，将 Worker 转化为**可按需自动扩充的多版本 Lean 工具链与依赖包执行节点**：
- **中央**：负责解析每个项目的 `lean-toolchain`、`lakefile.toml`、`lake-manifest.json`，生成标准化的 `runtime.lock` 及 `runtimeLockSha256`，并统筹判断「哪个锁缺节点、指派哪台节点下载准备」。
- **从属节点**：完全隔离地在自己的 `dataDir` 下管理 `toolchains/` 与 `packages/`，**严禁读写宿主机 `~/.elan`、`~/.lake` 或全局工具链**。

### 3.2 Worker 本地隔离存储布局与配置变更

```text
workerDataDir/
├── toolchains/
│   ├── v4.16.0/                          # 从 leanprover/lean4:v4.16.0 解压的独立发行版
│   │   ├── bin/{lean,lake}
│   │   └── .ready                        # SHA-256 校验通过后落盘标记
│   └── v4.18.0/...
├── packages/
│   └── <runtimeLockSha256>/              # 对应项目锁的只读共享 .lake/packages（含 mathlib 等）
│       ├── packages/...
│       └── .ready                        # 包含 manifest 校验与最后使用时间戳
├── cache/
│   ├── diagnostic/<runtimeLockSha256>/   # 既有 BuildSeedCache 诊断暖缓存
│   └── verified/<runtimeLockSha256>/     # 既有 BuildSeedCache 验收种子缓存
└── jobs/<jobId>/
```

[RuntimeConfig.kt](file:///Users/cyan/me/Projects/Voirilean/backend/src/main/kotlin/dev/voirilyn/voirilean/config/RuntimeConfig.kt) 改造为多工具链管理器配置：

| 字段名 | 默认值 | 说明 |
| --- | --- | --- |
| `autoProvision` | `true` | 是否接受中央 `central.prepare_runtime` 指令自动下载新工具链与依赖 |
| `toolchainsDir` | `"./runtime/toolchains"` | 多版本 Lean 解压根目录（按 `workDir` 相对或绝对解析） |
| `packagesRootDir` | `"./runtime/packages"` | 按 `runtimeLockSha256` 分目录存放依赖包的根目录 |
| `leanReleaseMirrorBase` | `"https://releases.lean-lang.org/lean4"` | Lean Release 下载基址（可配镜像源或内网制品库） |
| `lakeCacheGetEnabled` | `true` | 若依赖含 Mathlib，是否在隔离环境中尝试 `lake exe cache get` 拉取预编译 `.olean` |
| `maxToolchainsDiskBytes` | `32 GiB` | 工具链与依赖包总磁盘上限（超限时按 LRU 清理未活跃项目的冷缓存） |
| `prepareTimeoutSeconds` | `1800` | 单次工具链 + 依赖准备最长超时 |
| `offlineLocalToolchains` | `emptyList()` | 可选离线测试/受限环境固定工具链路径列表（如隔离测试直接注册 `test/toolchain/`） |

### 3.3 WebSocket 协议扩展（`WorkerProtocol.kt`）

1. **`worker.hello` 与 `worker.heartbeat` 扩展字段**：
   - `worker.hello` 上报 `os`、`arch`、`autoProvision`、`readyLocks: List<PreparedRuntimeInfo>`、`preparingLocks: List<String>`、`failedLocks: Map<String, String>`；
   - `worker.heartbeat` 同步携带 `readyLocks: List<String>` 与 `preparingLocks: List<String>`，确保异步准备完成状态幂等对齐。
2. **新增工具链协同控制帧**：

| 帧类型 | 方向 | 核心字段 | 语义 |
| --- | --- | --- | --- |
| `central.prepare_runtime` | Central → Worker | `requestId`, `projectId`, `runtimeLockSha256`, `leanToolchain`, `lakefileToml`, `lakeManifestJson`, `timeoutSeconds` | 指派节点准备指定 `runtimeLockSha256` 对应的 Lean 与依赖包 |
| `worker.runtime_progress` | Worker → Central | `requestId`, `runtimeLockSha256`, `stage`（`DOWNLOADING_LEAN` / `FETCHING_PKGS` / `CACHE_GET` / `VERIFYING`）, `message` | 实时汇报下载与构建进度，供面板展示与防止超时误判 |
| `worker.runtime_ready` | Worker → Central | `requestId`, `runtimeLockSha256`, `leanVersion`, `diskUsedBytes` | 工具链与依赖包就绪并校验通过，中央将其加入节点 `readyLocks` 并立刻恢复调度 |
| `worker.runtime_failed` | Worker → Central | `requestId`, `runtimeLockSha256`, `error`, `retryAfterSeconds` | 准备失败并清理半成品；该节点进入冷却退避窗口 |

### 3.4 中央 `RuntimeProvisionManager` 与路由策略

1. **锁感知调度（[JobDispatcher.kt](file:///Users/cyan/me/Projects/Voirilean/backend/src/main/kotlin/dev/voirilyn/voirilean/dispatch/JobDispatcher.kt)）**：
   - 派单条件改为：**`job.runtimeLockSha256 in worker.readyLocks`**。
   - [LeanExecutor.kt](file:///Users/cyan/me/Projects/Voirilean/backend/src/main/kotlin/dev/voirilyn/voirilean/worker/LeanExecutor.kt) 执行前，依据 `assign.runtimeLockSha256` 与 `assign.leanToolchain` 精确将 `toolchains/<ver>/bin` 置于 `PATH` 最前，并将 `workDir/.lake/packages` 软链接到 `packages/<lockSha>/`。
2. **自动按需准备**：
   - 调度器发现某项目有排队作业、且在线适配节点中既无 `readyLocks` 命中该项目锁也无 `preparingLocks` 正在准备时，`RuntimeProvisionManager` 从 `autoProvision=true` 且磁盘余量充足的在线节点择优下发 `central.prepare_runtime`（同一锁默认并发准备数 1，连续失败 3 次暂停自动重试并告警到面板，支持管理员一键重触发）。
3. **零在线算力节点时的安全排队与会话保护**：
   - **提交响应与面板告警**：提交异步 Lean 作业（非 `SOURCE` 的 `check`、`finish`、`split`、`submit_terminal`）时，若当前没有任何满足角色且 `readyLocks` 命中的在线 Worker，作业依然安全落库排队返回 `202 Accepted`（一旦后续有匹配 Worker 上线即在 1.5s 内自动派单），同时在接口响应中附带 `warning: String?` 明确告知当前无在线算力节点；`GET /api/projects/{slug}/operations` 的 `warnings: List<String>` 也实时汇总「缺少在线诊断节点 / 缺少在线验收节点 / 工具链正在准备中」告警并在前端高亮展示。
   - **会话不活动超时豁免**：`SessionLifecycleService.sweepExpiredSessions()` 除豁免 `REVIEW` 与存在活跃 `acceptances` 的会话外，同步豁免存在活跃 `diagnostics`（含 `SPLIT_TYPECHECK` 处于 `QUEUED`/`DISPATCHING`/`RUNNING`）的会话不被不活动超时回收，避免无 Worker 长时间排队期间误删工作区、释放卡位或强行取消诊断作业（仍保留管理员 `force_close` 与 `jobs/{cat}/{id}/cancel` 强制清理手段）。

---

## 4. 四项自治形式化机制与 LaTeX 数学笔记

四项机制共同构建一个 **“从总纲出发 → 锁定终极目标 → 递归单汇点 DAG 拆卡 → 锁定契约下语义化实现、数学笔记与内核验收 → 连续命题报错逐层回滚”** 的全自动系统：

```mermaid
flowchart TB
    G["GENESIS 初始卡\n（项目创建时自动生成，无 Target 文件）\n阅读 OVERVIEW.md + docs/"]
    T["TERMINAL 终极卡 (FINAL)\n契约: src/Targets/FINAL.lean (锁定)\n实现: src/Impl/... + notes/FINAL.tex"]
    S1["前置子卡 C01\n契约: src/Targets/C01.lean (锁定)\n实现: src/Impl/Algebra/StarProduct.lean + notes/C01.tex"]
    S2["前置子卡 C02\n契约: src/Targets/C02.lean (锁定)\n实现: src/Impl/Graph/Weights.lean + notes/C02.tex"]
    S11["子卡 C01a\n契约: src/Targets/C01a.lean (锁定)\n实现: src/Impl/Algebra/Hochschild.lean + notes/C01a.tex"]

    G -->|"submit_terminal"| T
    S1 -->|"split (唯一汇点=T)"| T
    S2 -->|"split (唯一汇点=T)"| T
    S11 -->|"split (唯一汇点=C01)"| S1

    S11 -.->|"连续 N 次命题错误 → 仅回滚 C01 的拆分"| S1
    S1 -.->|"连续 N 次命题错误 → 回滚 FINAL 的拆分"| T
```

### 4.1 机制 1：锁定目标 `Targets/<CardCode>.lean` 与语义化 `Impl/` 解耦 + 数学笔记 `notes/<CardCode>.tex`

#### 1) 为什么 `Targets` 按 `CardCode` 命名，而 `Impl` 采用正常语义化文件名？
- **`src/Targets/<CardCode>.lean` 按卡片编号命名**：每张卡精确绑定唯一一份锁定契约文件，结构清晰、SHA-256 防篡改校验和回滚清理零歧义。
- **`src/Impl/<语义路径>.lean` 正常命名**：整个项目的真正数学代码库保持高可读性，不再充斥一堆无意义的 `Impl/C01a.lean`！例如 `C01` 在拆卡时直接声明其实现路径为 `src/Impl/Algebra/StarProduct.lean`（由 `Targets/C01.lean` 通过 `import Impl.Algebra.StarProduct` 导入）：

```lean
-- src/Targets/C01.lean（创建/拆卡时原子锁定，任何证明会话禁止修改）
import Targets.C00
import Specs.PoissonGeometry
import Impl.Algebra.StarProduct

namespace Targets.C01

/-- 卡片 C01 必须达成的精确 Lean 目标（引用语义化模块 Impl.Algebra.StarProduct 中的定理） -/
theorem formal_goal (A : Type*) [Specs.PoissonAlgebra A] :
    ∃ ★ : A → A → A, Impl.Algebra.StarProduct.IsAssociativeStar ★ :=
  Impl.Algebra.StarProduct.star_product_exists A

end Targets.C01
```

#### 2) 语义化 `Impl/` 路径的两条并发与复用护栏
允许 `Impl/` 自由语义化命名后，必须守住两条简单边界才能并发无冲突：
1. **并发互斥边界**：同一时刻处于未完成状态（`READY` / `ACTIVE` / `BLOCKED` / `PENDING_APPROVAL`）且无前后依赖关系的兄弟卡片，在提交 `split` 时校对其 `ownedPaths`（`src/Impl/**` 集合）互不重叠，从源头杜绝并行修改同一实现文件；
2. **依赖后继扩充**：如果后继卡 $B$ 显式 `dependsOn` 已 `COMPLETED` 的前驱卡 $A$，且拆卡时确实需要在已有 `Impl/...` 文件上追加引理，允许把该文件列入 $B$ 的 `ownedPaths`；因为正式验收会运行全项目 `lake build`（包含重新编译 `Targets/A.lean`），所以不会破坏 $A$ 已经证完的契约。

#### 3) 独立卡片数学笔记 `notes/<CardCode>.tex`
保留并规范化 `deformation-quantization` 的独立数学笔记实践：
- 每张 `STANDARD` 与 `TERMINAL` 卡在创建/拆分时，除 `src/Impl/...` 外自动将 `notes/<CardCode>.tex` 纳入其 `ownedPaths`（各卡完全隔离，零冲突）；
- 项目策略支持 `require_card_notes`（默认 `true`）：正式 `finish` 提交时若启用该项，检查工作区中 `notes/<CardCode>.tex` 存在且非空（要求简洁记述本卡用到的定义对应、证明主线、边界条件，并指向本卡实际完成的 Lean 声明）；
- [PanelSnapshotService.kt](file:///Users/cyan/me/Projects/Voirilean/backend/src/main/kotlin/dev/voirilyn/voirilean/dashboard/PanelSnapshotService.kt) 自动将 `notes/<CardCode>.tex` 填入 `ProgressNode.notes`，前端详情抽屉中的 KaTeX 渲染器（[DocumentViewer.tsx](file:///Users/cyan/me/Projects/Voirilean/frontend/client/DocumentViewer.tsx)）可直接阅读，后续接手或拆卡的 Agent 也能优先读简明数学笔记而非在长段 tactic 代码中摸索。

#### 4) 验收门禁（[AcceptanceService.kt](file:///Users/cyan/me/Projects/Voirilean/backend/src/main/kotlin/dev/voirilyn/voirilean/jobs/AcceptanceService.kt) + Worker）
- 合并候选树后，中央额外校验 **全项目全部已有 `src/Targets/*.lean` 与 `src/Specs/*.lean` 的 SHA-256 与数据库记录完全一致**；
- Worker 必须编译目标文件 `src/Targets/<CardCode>.lean` 及全库（严格内容 trace 的 `lake build`）；
- `test/Test/AxiomAudit.lean` 对 `Specs` / `Targets` / `Impl` / `Main` 全部声明递归执行 `collectAxioms`，确保无 `sorryAx` 与未批准公理；启用 `require_card_notes` 时核对 `notes/<CardCode>.tex` 非空。

### 4.2 机制 2：单汇点 DAG 拆卡（`POST /work/session/{id}/split`）

当持有某张卡 $C$（`role` 为 `STANDARD` 或 `TERMINAL`）的 Agent 发现需要前置分解时，调用拆卡接口提交：
- `children`: $1 \dots k$ 张新前置子卡列表（每张含 `code`、`title`、`kind`、`scope`、`description`、`ownedImplPaths`（至少一条 `src/Impl/...`）、`targetLeanCode`（写入 `src/Targets/<Code>.lean`）、`specs`（可选新共享定义）、`dependsOn`（指向同批次兄弟卡或项目内已存在的非后代卡））；
- `stubFiles`: 用于拆卡预检的临时 `src/Impl/...` 最小桩文件（`Path -> Lean stub 源码`，确保能定义与 `targetLeanCode` 所 import 匹配的占位项/引理签名，**预检后即丢弃，绝不入主线**）；
- `updatedParentDependsOn`: 被拆卡 $C$ 新增的前置依赖边；
- `rationale`: 拆分数学思路说明（写入 `card_splits` 与 `card_feedback`）。

#### 中央 6 道强制校验（任一不通过即拒绝 `400`/`403`/`409`）

1. **权限与状态门**：会话属于请求用户、状态可操作（`ACTIVE`/`VALIDATION_FAILED`）、用户具备 `canSplitCards == true`（或 `ADMIN`）、$C.\text{role} \neq \text{GENESIS}$。
2. **规模与路径规范**：$1 \le k \le \text{project.maxChildrenPerSplit}$（默认 **`32`**，适配高层对大论文一次切分 10~30+ 个模块），`child.splitDepth = parent.splitDepth + 1 <= project.maxSplitDepth`（默认 **`10`**）；所有 `ownedImplPaths` 必须落在 `src/Impl/` 下且与并发未完成兄弟卡互斥；系统自动为每张子卡追加 `notes/<ChildCode>.tex` 到 `ownedPaths`。
3. **单汇点诱导子图 + 全局无环（DAG + Unique Sink）校验**：
   - 有向边方向为 **前置依赖 → 后继目标**（若 $B$ 的 `dependsOn` 包含 $A$，则 $A \to B$）。
   - 在诱导子图 $G_{\text{split}} = (S \cup \{C\}, E_{\text{internal}})$ 中（$S$ 为本次新增子卡集合）：
     - 禁止 $C$ 成为任何 $v \in S$ 的前置；
     - 全项目合并新边后必须拓扑排序无环；
     - **每个新增子卡 $v \in S$ 在 $G_{\text{split}}$ 中的出度 $\ge 1$，且存在有向路径 $v \leadsto C$**——确保全图没有任何无出度的废卡/孤儿分支，**$G_{\text{split}}$ 唯一出度为 0 的汇点即被拆卡 $C$**；
     - 允许 $v \in S$ 依赖项目中已存在的非后代老卡（跨边界复用现有成果）。
4. **词法安全校验**：对每张新子卡的 `targetLeanCode`（及 `specs`）运行 `SourceChecks`，严禁契约中出现 `sorry`、`admit`、`axiom`、`native_decide`、`implemented_by`、`unsafe`。
5. **拆卡目标类型自洽预检（`SPLIT_TYPECHECK`）**：
   - 在临时作业树中放入新增 `src/Targets/*.lean`（与可选 `Specs/`）以及请求提供的临时 `stubFiles`（自动放于 `src/Impl/...`，仅本次编译可见），调度 Worker 跑一次诊断类型检查（允许桩文件里存在 `sorry`）；
   - 通过即保证：全部新 `Targets/` 之间 import 正确、类型签名完全自洽、上下游接口衔接无误；**`stubFiles` 随预检作业一起丢弃，绝不入主线**，主线只原子写入 `src/Targets/<Code>.lean` 与 `Specs/`。若类型检查失败，拒绝本次拆卡并将 Lean 编译器错误直接返回给 Agent 修正。
6. **原子落盘**：在项目 `integrationLock` + 数据库事务内写入 `card_splits`、批量创建子卡、更新 $C.\text{dependsOn}$ 并置 $C.\text{status} = \text{BLOCKED}$、原会话置为 `SPLIT_COMPLETED` 并删除工作区。

### 4.3 机制 3：带原因放弃与连续「命题错误」拆卡回滚

1. **结构化放弃接口（`POST /work/session/{id}/giveup`）**：
   - 新增 `category: GiveUpCategory`（`TOO_HARD` / `NEED_SPLIT` / `INVALID_STATEMENT` / `OTHER`）与 `evidence`；
   - 当 `category == INVALID_STATEMENT`（「命题错误」）时，**强制填写非空 `evidence`**（如缺失前提说明或反例构造，至少 20 字符）；
   - 放弃时将原因与证据持久化至 `card_feedback`（不随工作区删除），供后续接手者与管理员查看。
2. **连续「命题错误」计数与可选同用户去重**：
   - 卡记录维护 `consecutiveInvalidCount` 与 `lastInvalidByUserId`；
   - 默认 **`project.deduplicateInvalidBySameUser = false`**：因为同一用户下完全可以并发运行多个独立 Agent 实例（例如 3 个 AI 独立领卡试证后均认定命题错误），因此默认按**不同会话**直接累计 `consecutiveInvalidCount`；若个别项目需要防单用户刷次数，可在项目设置中把 `deduplicate_invalid_by_same_user` 改为 `true`。
   - 当某张卡最终 `finish` 验收通过，或在当前卡上成功提交 `split` 时，重置 `consecutiveInvalidCount = 0`。
3. **自动撤回拆卡（`SplitRollbackService`）状态机**：
   - 当 `consecutiveInvalidCount >= project.invalidStatementThreshold`（默认 **`3`**）：
     - **情形 A：拆卡生成的子卡（`card.createdBySplitId != null`）**：
       - **只撤回生成本卡的那一次拆卡（最内层子树回溯）**；
       - 在项目级 `integrationLock` + DB 事务内：
         1. 定位该 `splitRecord`（父卡 $C$，该次拆出的子卡 $S$）及 $S$ 向下递归拆出的未完成子孙卡 $D_{\text{desc}}$；
         2. 对 $S \cup D_{\text{desc}}$ 中所有未 `COMPLETED` 的卡：强制终止活跃会话（`GIVEN_UP`）、取消排队作业、状态置为 `ROLLED_BACK`；
         3. **保留主线中已 `COMPLETED` 的并发兄弟卡**：不重写主线 Revision 历史；已完成的语义化 `src/Impl/...` 模块与 `Targets/...` 保留在主线中，方便后续新拆法直接依赖复用；
         4. **主线契约清理**：提交一条新 Revision，仅删除本次被标为 `ROLLED_BACK` 的卡对应的 `src/Targets/<Code>.lean`（及未被已完成卡引用的孤立 `Specs/`）并重建 `src/Main.lean` 与 `AxiomAudit.lean`；
         5. **恢复父卡 $C$**：从 $C.\text{dependsOn}$ 移除该拆卡添加的边，将各子卡的 `INVALID_STATEMENT` 证据与失败原因汇总写入 $C$ 的 `card_feedback`（类型 `SPLIT_ROLLBACK`），清零 $C.\text{consecutiveInvalidCount}$，按剩余依赖将 $C$ 恢复为 `READY` 或 `BLOCKED`；
         6. 更新 `card_splits.status = ROLLED_BACK`。
     - **情形 B：如果是「终极卡」（`role == TERMINAL`）连续报「命题错误」**：
       - 默认 `autoRollbackGenesis = false`：转为 `NEEDS_HUMAN_REVIEW` 并在面板高亮告警，等待人工决定打回 `GENESIS` 重拟还是人工修定主定理签名；
       - 若项目显式配置 `autoRollbackGenesis = true`：作废当前终极卡并重新激活 `GENESIS`（附带驳回证据）以重新形式化项目总目标。

### 4.4 机制 4：创世初始卡（`GENESIS`）→ 终极卡（`TERMINAL`）与项目终态

1. **创世初始卡（`GENESIS`）**：
   - 项目建立 `Revision #1` 时自动生成唯一 `GENESIS` 卡（固定 `code = "GENESIS"`、`role = GENESIS`、`status = READY`、`targetPath = null`）；
   - 无锁定 `Targets/` 验证文件，唯二能做的事是：阅读项目 `OVERVIEW.md` / `docs/` 论文材料，并在完成总目标形式化后调用 `POST /work/session/{id}/submit_terminal`（禁止对 `GENESIS` 调普通 `finish` 或 `split`）。
2. **提交终极卡与唯一信任根开关**：
   - `submit_terminal` 提交 `src/Targets/FINAL.lean`（及可选公共定义 `src/Specs/*.lean`、`ownedImplPaths`、临时 `stubFiles` 和 `notes/FINAL.tex` 初始摘要或占位）；
   - 中央执行词法检查与 Worker 桩类型检查（`SPLIT_TYPECHECK`），通过后写入主线并创建 `FINAL` 卡（`role = TERMINAL`），同时置 `GENESIS` 为 `COMPLETED`；
   - **默认启用人工复核门禁（`require_terminal_approval = true`，已确认）**：`FINAL` 卡先处于 **`PENDING_APPROVAL`**，管理员在面板核对几十行核心终极陈述后一键批准锁定（转 `READY`），此后全项目即可脱离人工放手自治运行；若项目明确关闭该开关，则直接进入 `READY`。
3. **项目终态（Done Definition）**：
   - 当项目中 `role == TERMINAL` 的卡片 `FINAL` 通过全部前置依赖、完整 `lake build` 与全库显式 `AxiomAudit` 正式流转为 **`COMPLETED`** 时，系统自动将 `projects.status` 更新为 `COMPLETED`。

### 4.5 卡片完整状态流转

```mermaid
stateDiagram-v2
    [*] --> PENDING_APPROVAL : GENESIS submit_terminal\n(requireTerminalApproval=true)
    [*] --> READY : 无前置依赖 / GENESIS 自动创建 /\nsubmit_terminal (无需人工审批)
    [*] --> BLOCKED : split 产生且依赖未全部 COMPLETED
    PENDING_APPROVAL --> READY : Admin 批准并锁定目标签名
    PENDING_APPROVAL --> ROLLED_BACK : Admin 驳回重拟 GENESIS
    BLOCKED --> READY : 所有前置依赖 COMPLETED 或 split 回滚移除边
    READY --> ACTIVE : Agent start 领卡
    ACTIVE --> READY : 普通 giveup / 超时回收
    ACTIVE --> BLOCKED : POST split 成功\n(挂载新前置子卡，会话终结为 SPLIT_COMPLETED)
    ACTIVE --> COMPLETED : Worker 验收 + 公理审计 + Target SHA 校验全部通过
    ACTIVE --> READY : giveup(INVALID_STATEMENT) 未达回滚阈值
    READY --> ROLLED_BACK : 所属 split 触发连环 INVALID_STATEMENT 回滚
    ACTIVE --> ROLLED_BACK : 所属 split 被迫回滚
    BLOCKED --> ROLLED_BACK : 所属 split 被迫回滚
    READY --> NEEDS_HUMAN_REVIEW : TERMINAL 卡连环 INVALID_STATEMENT\n(autoRollbackGenesis=false)
    COMPLETED --> [*]
    ROLLED_BACK --> [*]
```

---

## 5. PostgreSQL 数据库 Schema 变更设计

由于项目处于早期开发阶段，**不做老版本数据兼容和过渡迁移脚本**，全部表结构按以下洁净多项目模型一次建齐（`cards.id` 为内部全局唯一主键 `<projectSlug>:<cardCode>`，对外展示与接口均按项目 + `code` 操作）。

### 5.1 新增 4 张表

1. **`projects`**
   - `id` (`VARCHAR(64)` PK，对应 `slug`）
   - `name` (`VARCHAR(128)`)、`description` (`TEXT`)
   - `status` (`VARCHAR(24)`：`INITIALIZING` / `GENESIS` / `ACTIVE` / `COMPLETED` / `ARCHIVED`)
   - `runtime_lock_sha256` (`CHAR(64)` NULL)、`lean_toolchain` (`VARCHAR(128)` NULL)
   - `require_terminal_approval` (`BOOLEAN` DEFAULT `true`)
   - `require_card_notes` (`BOOLEAN` DEFAULT `true`)
   - `invalid_statement_threshold` (`INT` DEFAULT `3`)
   - `deduplicate_invalid_by_same_user` (`BOOLEAN` DEFAULT `false`)
   - `auto_rollback_genesis` (`BOOLEAN` DEFAULT `false`)
   - `max_split_depth` (`INT` DEFAULT `10`)、`max_children_per_split` (`INT` DEFAULT `32`)
   - `created_at`、`updated_at`
2. **`card_splits`**
   - `id` (`UUID` PK)、`project_id` (`VARCHAR(64)` FK → `projects.id`)
   - `parent_card_id` (`VARCHAR(128)` FK → `cards.id`)
   - `session_id` (`UUID` FK → `sessions.id`)、`author_user_id` (`BIGINT` FK → `users.id`)
   - `child_card_ids` (`JSONB`：`List<String>`)、`added_parent_deps` (`JSONB`：`List<String>`)
   - `rationale` (`TEXT`)
   - `status` (`VARCHAR(24)`：`ACTIVE` / `ROLLED_BACK`)
   - `rollback_reason` (`TEXT` NULL)、`rolled_back_at` (`TIMESTAMP` NULL)、`created_at`
3. **`card_feedback`**
   - `id` (`BIGSERIAL` PK)、`project_id` (`VARCHAR(64)` FK → `projects.id`)、`card_id` (`VARCHAR(128)` FK → `cards.id`, INDEX)
   - `session_id` (`UUID` NULL)、`user_id` (`BIGINT` NULL)
   - `source_type` (`VARCHAR(32)`：`GIVEUP` / `VALIDATION_FAILED` / `SPLIT_ROLLBACK` / `HUMAN_REVIEW`)
   - `category` (`VARCHAR(32)`：`TOO_HARD` / `NEED_SPLIT` / `INVALID_STATEMENT` / `OTHER` / `ROLLBACK_SUMMARY`)
   - `reason` (`TEXT`)、`evidence` (`TEXT` NULL)、`created_at`
4. **`worker_runtimes`**
   - 复合主键 `(worker_node_id, runtime_lock_sha256)`
   - `lean_toolchain` (`VARCHAR(128)`)、`status` (`VARCHAR(24)`：`PREPARING` / `READY` / `FAILED`)
   - `last_error` (`TEXT` NULL)、`disk_used_bytes` (`BIGINT` NULL)、`updated_at`

### 5.2 既有表字段调整

| 表名 | 变更字段 | 说明 |
| --- | --- | --- |
| **`users`** | `can_create_cards` (`BOOLEAN` DEFAULT `false`)<br>`can_split_cards` (`BOOLEAN` DEFAULT `true`)<br>`can_claim_genesis` (`BOOLEAN` DEFAULT `false`) | Agent 自主拆卡/建卡/领创世卡权限开关；`ADMIN` 默认放行 |
| **`cards`** | `project_id` (`VARCHAR(64)` FK → `projects.id`, INDEX)<br>`code` (`VARCHAR(64)`，唯一索引 `(project_id, code)`)<br>`role` (`VARCHAR(24)`：`GENESIS` / `TERMINAL` / `STANDARD`)<br>`target_path` (`VARCHAR(256)` NULL)<br>`target_sha256` (`CHAR(64)` NULL)<br>`created_by_split_id` (`UUID` NULL FK → `card_splits.id`)<br>`split_depth` (`INT` DEFAULT `0`)<br>`consecutive_invalid_count` (`INT` DEFAULT `0`)<br>`last_invalid_user_id` (`BIGINT` NULL) | 状态枚举扩充：`PENDING_APPROVAL`、`ROLLED_BACK`、`NEEDS_HUMAN_REVIEW` |
| **`sessions`** | `project_id` (`VARCHAR(64)` FK → `projects.id`, INDEX) | 状态枚举扩充：`SPLIT_COMPLETED` |
| **`revisions`** | `project_id` (`VARCHAR(64)` FK → `projects.id`, INDEX) | `seq` 按项目递增，唯一索引 `(project_id, seq)` |
| **`campaigns`** | `project_id` (`VARCHAR(64)` FK → `projects.id`, INDEX) | 项目内子范围聚焦仍可配合使用 |
| **`diagnostics` / `acceptances`** | `project_id` (`VARCHAR(64)` FK → `projects.id`, INDEX)<br>`runtime_lock_sha256` (`CHAR(64)` NULL) | `DiagnosticKind` 新增 `SPLIT_TYPECHECK` |

---

## 6. HTTP API、WebSocket 与 Agent CLI 变更设计

由于不做历史单项目兼容，公共面板接口与 Agent `/work/**` 接口统一采用清晰的**项目前缀风格**。

### 6.1 管理员接口（`/api/admin/**`）

| Method & Path | 说明 | Request Body | Response `data` |
| --- | --- | --- | --- |
| `POST /api/admin/projects` | 导入/创建项目（自动校验或生成 `lakefile.toml`，写入 `Revision #1` 与 `GENESIS` 卡） | `{ "slug", "name", "description", "importFromDir" \| "archiveBase64" \| "filesMap", "requireTerminalApproval": true, "requireCardNotes": true, "invalidStatementThreshold": 3, "deduplicateInvalidBySameUser": false }` | `ProjectDetail` (`201`) |
| `GET /api/admin/projects` / `PATCH /api/admin/projects/{slug}` | 查询/修改项目自治参数 | `{ "requireTerminalApproval", "requireCardNotes", "invalidStatementThreshold", "deduplicateInvalidBySameUser", "maxSplitDepth", "maxChildrenPerSplit" }` | `ProjectDetail` |
| `POST /api/admin/projects/{slug}/cards/{code}/approve` | 管理员审批或驳回 `PENDING_APPROVAL` 终极卡 | `{ "approved": true, "comment": "..." }` | `CardDetail` |
| `POST /api/admin/projects/{slug}/splits/{splitId}/rollback` | 手动回滚指定拆卡 | `{ "reason": "..." }` | `SplitRollbackResult` |
| `POST /api/admin/projects/{slug}/runtime/prepare` | 手动向指定或首选 Worker 下发 `central.prepare_runtime` | `{ "workerNodeId": "..." }` | `{ "dispatched": true }` |
| `PATCH /api/admin/users/{id}` | 开关用户 `canCreateCards` / `canSplitCards` / `canClaimGenesis` | `{ "canCreateCards": true, "canSplitCards": true, "canClaimGenesis": true }` | `AdminUserView` |

### 6.2 面板只读投影接口（`/api/projects/**`）

- `GET /api/projects`：返回项目列表及各项目摘要（`slug`, `name`, `status`, `leanToolchain`, `runtimeLockSha256`, `terminalCardCode`）；
- 项目维度观测路由：
  - `GET /api/projects/{slug}/snapshot?view=overview|full`
  - `GET /api/projects/{slug}/overview`（直接返回项目 `OVERVIEW.md` 内容，对接前端「全项目计划」）
  - `GET /api/projects/{slug}/task?id={cardCode}`（包含 `role`、`targetPath`、`targetSha256`、`notesPaths`、`createdBySplitId`、`feedbacks`）
  - `GET /api/projects/{slug}/module`、`module-search`、`document`、`operations`、`leaderboard`、`queue-observations`、`queue-performance`、`events`（SSE 携带项目上下文及 `split_rollback`、`runtime_ready` 事件）

### 6.3 Agent 工作与自主拆卡接口（`/work/**`，`X-User-UUID` 鉴权）

| Method & Path | 权限要求 | 核心设计 |
| --- | --- | --- |
| `GET /work/projects` | 任意有效 `X-User-UUID` | 获取项目列表与核心元数据 |
| `POST /work/projects/{slug}/list_files`<br>`POST /work/projects/{slug}/read_file` | 任意有效 `X-User-UUID` | **无会话项目级只读探索**：冷启动浏览 `OVERVIEW.md`、`docs/` 论文、`src/Specs/`、`src/Targets/`、`src/Impl/`、`notes/` |
| `GET /work/projects/{slug}/card/list`<br>`GET /work/projects/{slug}/card/{code}` | 任意有效 `X-User-UUID` | 分页筛选任务卡；详情包含完整 `feedbacks`、`targetPath` 与语义化 `ownedPaths` |
| `POST /work/projects/{slug}/session` | 有效用户（`GENESIS` 需 `canClaimGenesis`） | 创建会话；自动按卡 `ownedPaths` 在工作区初始化缺失的 `src/Impl/...` 与 `notes/<Code>.tex` 模板（`Targets/` 仅只读检出） |
| `POST /work/projects/{slug}/cards` | `user.canCreateCards \|\| ADMIN` | 直接新建规划卡（受 DAG、路径隔离、目标编译预检与配额校验） |
| `POST /work/session/{id}/split` | 会话持有者 + (`canSplitCards \|\| ADMIN`) | 提交子卡集合、`targetLeanCode`、语义化 `ownedImplPaths`、临时 `stubFiles` 与依赖边，触发 `SPLIT_TYPECHECK` 预检后原子建卡并置父卡 `BLOCKED`（无匹配在线节点时响应附带 `warning`） |
| `POST /work/session/{id}/submit_terminal` | `GENESIS` 会话持有者 | 提交 `src/Targets/FINAL.lean`（及可选 `src/Specs/`、语义化 `ownedImplPaths`、临时 `stubFiles`），预检通过后创建 `TERMINAL` 卡并完结 `GENESIS`（无匹配在线节点时响应附带 `warning`） |
| `POST /work/session/{id}/giveup` | 会话持有者 | Body 扩充 `category`（`TOO_HARD`/`NEED_SPLIT`/`INVALID_STATEMENT`/`OTHER`）与 `evidence`；写入 `card_feedback` 并在达阈值时自动触发拆卡回滚 |

> **排队告警一致性**：既有的 `POST /work/session/{id}/check` 与 `POST /work/session/{id}/finish` 在无匹配在线 Worker 时同样保持 `202 Accepted` 持久化入队，并在 `CheckResponse` / `FinishResponse` 中新增可选 `warning: String?` 字段提示当前无可用算力节点。

### 6.4 Agent CLI（`vl.sh` / `voirilean.py`）新增命令与 `--wait` 限时规范

- `vl.sh projects` —— 查看项目列表
- `vl.sh tree [--project <slug>] [path]` —— 无会话只读目录浏览
- `vl.sh read-project [--project <slug>] <path> [--start 1] [--end 200]` —— 无会话只读文件阅读
- `vl.sh split --spec-file <split.json> [--wait] [--timeout S]` —— 提交结构化拆卡定义（子卡 + `src/Targets/*.lean` + `stubFiles`）
- `vl.sh submit-terminal --spec-file <terminal.json> [--wait] [--timeout S]` —— 仅 `GENESIS` 会话使用，提交终极卡声明
- `vl.sh giveup --category <INVALID_STATEMENT|NEED_SPLIT|TOO_HARD|OTHER> --reason "..." [--evidence "..."]`
- **所有 `--wait` / `--follow` 命令统一限时（消除无限阻塞）**：
  - `check --wait` / `log --diagnostic ... --follow`：**默认 `--timeout 600`（10 分钟），硬上限 `1800` 秒（30 分钟）**；
  - `finish --wait` / `split --wait` / `submit-terminal --wait` / `log --acceptance ... --follow`：**默认 `--timeout 1200`（20 分钟），硬上限 `3600` 秒（60 分钟）**；
  - 传入 `--timeout <= 0` 直接报参数错误退出；传入超过硬上限的值自动截断至硬上限并在 `stderr` 提示；
  - **无算力排队提示与超时退出约定**：若提交返回 `warning` 或作业停留 `QUEUED` 超过 `30s`，向 `stderr` 打印排队提示（含 `jobId` 与当前节点状态）；到达 `--timeout` 仍未结束时，**绝不自动取消服务端作业**（作业继续留在队列/节点运行），而是向 `stderr` 输出 `jobId` 与后续恢复命令（`vl.sh status`、`vl.sh log ... --follow`），并以退出码 **`124`** 退出。

---

## 7. 前端面板改造设计

1. **多项目上下文与「全项目计划」回归**
   - 顶栏集成当前项目选择器（只有一个项目时简洁显示当前项目名称，多个项目时切换 `?project=<slug>`）；
   - 「项目情况」页恢复 **「全项目计划」** 按钮：点击即通过 `DocumentViewer` 打开当前项目的 `OVERVIEW.md`（若项目存在 `OVERVIEW.md` 则展示）。
2. **依赖图（`GraphView`）与详情抽屉（`App.tsx`）增强**
   - 节点展示角色标识：`GENESIS`（创世）、`TERMINAL`（终极）、`PENDING_APPROVAL`（待批）、`NEEDS_HUMAN_REVIEW`（需复核），并提供「显示已回滚（`ROLLED_BACK`）试错节点」筛选开关（默认隐藏）；
   - 任务详情侧栏展示：锁定目标文件（`src/Targets/<Code>.lean` + SHA-256 锁定徽章）、关联的语义实现文件列表（`src/Impl/...`）、自动绑定的 `notes/<Code>.tex` KaTeX 数学笔记入口、拆卡来源谱系，以及**持久化 `card_feedback` 与回滚记录**。
3. **管理员控制台（[AdminPanel.tsx](file:///Users/cyan/me/Projects/Voirilean/frontend/client/AdminPanel.tsx)）增强**
   - **「项目管理」面板**：创建/导入新项目、配置自治策略参数、预览并一键审批/驳回 `PENDING_APPROVAL` 终极卡的 Lean 代码签名；
   - **用户能力开关**：在用户表中一键切换 `canCreateCards`、`canSplitCards`、`canClaimGenesis`。
4. **算力节点页（[WorkerManager.tsx](file:///Users/cyan/me/Projects/Voirilean/frontend/client/WorkerManager.tsx)）增强**
   - 展示每台 Worker 的 `readyLocks`、`preparingLocks` 实时阶段与 `failedLocks`，支持管理员手动向节点下发/清理指定项目的工具链缓存。

---

## 8. 源码改动清单、隔离测试扩展与分阶段实施计划

### 8.1 预计改动与新增源码清单（暂未执行）

| 区域 | 文件 | 变更类型 | 职责 |
| --- | --- | --- | --- |
| **Backend 配置** | `config/SystemConfig.kt`, `config/RuntimeConfig.kt`, `config/JobConfig.kt` | 修改 | 清理旧全局库配置；Worker 多工具链池配置；拆卡深度/子卡上限配置 |
| **Backend 数据模型** | `dataClass/Project.kt` (新), `dataClass/Card.kt`, `dataClass/Panel.kt`, `dataClass/WorkApi.kt`, `dataClass/WorkerProtocol.kt` | 新增 + 修改 | `ProjectRecord`、`CardRole`、`GiveUpCategory`、`SplitRequest`、`CentralPrepareRuntime` 等 |
| **Backend DAO** | `database/Projects.kt` (新), `database/CardSplits.kt` (新), `database/CardFeedbacks.kt` (新), `database/WorkerRuntimes.kt` (新), `database/{Users,Cards,Sessions,Revisions,Campaigns,Diagnostics,Acceptances,SqlDatabase}.kt` | 新增 + 修改 | 新增 4 张表与全新洁净多项目 Schema |
| **Backend 源码与工作区** | `source/SourceStore.kt`, `source/LeanImportsGenerator.kt`, `source/WorkspaceManager.kt` | 修改 | `projects/<slug>/mainline/{src,test,docs,notes}`；固定生成 `src/Main.lean`、`test/Test.lean`、`test/Test/AxiomAudit.lean`；`Targets/` 与 `Specs/` 全项目防篡改 |
| **Backend 核心机制** | `jobs/CardSplitService.kt` (新), `jobs/SplitRollbackService.kt` (新), `jobs/SplitTypecheckService.kt` (新), `jobs/DiagnosticService.kt`, `jobs/AcceptanceService.kt`, `jobs/SessionLifecycleService.kt` | 新增 + 修改 | 单汇点 DAG 校验、`stubFiles` 类型预检、目标签名校验、LaTeX 笔记核查、连续 `INVALID_STATEMENT` 树形回滚、`GENESIS → TERMINAL` |
| **Backend 工具链协同** | `dispatch/RuntimeProvisionManager.kt` (新), `worker/ToolchainManager.kt` (新), `dispatch/JobDispatcher.kt`, `dispatch/WorkerRegistry.kt`, `worker/LeanExecutor.kt`, `worker/WorkerWsClient.kt` | 新增 + 修改 | `readyLocks` 路由、`central.prepare_runtime` 下发与孤立多版本下载解压 |
| **Backend 路由** | `route/Admin.kt`, `route/Panel.kt`, `route/Work.kt`, `route/WorkerWs.kt`, `Voirilean.kt` | 修改 | 项目前缀 API、无会话探索、`split`、`submit_terminal`、审批与 `provision` |
| **Agent CLI** | `resources/agent-workspace/scripts/voirilean.py`, `resources/agent-workspace/AGENTS.md` | 修改 | 新增 `projects`/`tree`/`read-project`/`split`/`submit-terminal`/`giveup --category`；为全部 `--wait`/`--follow` 命令增加默认与最大 `--timeout` 限制（超时退出 `124` 不取消服务端作业） |
| **Frontend** | `frontend/client/{api,schema,scope,App,AdminPanel,WorkerManager,GraphView,DocumentViewer}.tsx` | 修改 | 多项目选择、`OVERVIEW.md` 全项目计划、终极卡审批、反馈历史、`readyLocks` 观测 |
| **Isolated Tests** | `test/scripts/run_all_tests.py`, `test/scripts/UnitChecks.java`, `test/sample-lean-project/` | 修改 | 按 `src/` + `test/` 改造样本工程；新增 DAG 单汇单元测试与 `T9`~`T12`（严格隔离在 `Voirilean/test/`） |

### 8.2 分阶段实施路线与验证判据

| 阶段 | 核心交付 | 独立验证标准（`Voirilean/test/` 内） |
| --- | --- | --- |
| **Phase 1：固定结构多项目骨架与只读探索** | 新建 `projects` 等表 + 固定 `src/`/`test/`/`Main.lean` + 动态 `AxiomAudit` + `OVERVIEW.md` 接入 + 项目级无会话只读接口 | **T9**：同时导入两个独立测试项目并自动生成各自 `GENESIS` 卡；未领卡用 `vl.sh tree`/`read-project` 读取 `OVERVIEW.md` 与 `docs/`；旧项目完全隔离 |
| **Phase 2：四项自治机制与 LaTeX 笔记闭环** | `Targets/<Code>.lean` vs 语义化 `Impl/` 锁定校验、`notes/<Code>.tex` 笔记检查与渲染、`GENESIS → submit_terminal`（含审批）、单汇 DAG `split` + `SPLIT_TYPECHECK` 桩预检、连续 3 次 `INVALID_STATEMENT` 自动树形回滚 | **UnitChecks** 覆盖单汇诱导子图 DAG 校验；**T10** 验证修改 `Targets/*.lean` 即遭 `403`；**T11** 验证 `split`、`stubFiles` 不入主线、`sorry`/假签名被预检拦回、连续 3 次不同 AI 会话（同用户）报 `INVALID_STATEMENT` 精准回滚且**已 `COMPLETED` 兄弟卡语义实现与代码留在主线**、以及 `TERMINAL` 完成自动置项目为 `COMPLETED` |
| **Phase 3：中央协同工具链自动供给与零节点弹性** | `RuntimeProvisionManager` + `ToolchainManager` + `central.prepare_runtime` WebSocket 协议与隔离多版本池 + 无在线 Worker 告警/会话超时豁免与 CLI `--wait --timeout` 上限 | **T12**：① 先在 0 在线 Worker 下提交诊断并验证返回 `warning`、`/operations` 显示告警、活跃诊断会话不被超时误杀、`vl.sh check --wait --timeout 5` 返回 `124` 且排队作业仍保留；② 随后以空工具链池启动 Worker，中央下发 `central.prepare_runtime` 解压校验上报 `worker.runtime_ready`，此前积压作业自动派单完成（零污染 `~/.elan`） |
| **Phase 4：前端交互完善、既有测试迁移与文档收口** | 前端多项目与审批/回滚 UI；将 `T1`~`T8` 迁移至新固定目录规范；把 `PLAN_ext.md` 定稿合入 [PLAN.md](./PLAN.md) | `bun run typecheck && bun run build` + 全量 `UnitChecks` + `T1`~`T12` 全通过 |

---

## 9. 已确认的设计约束汇总

以下全部核心约定已在方案评审中确认，作为后续编码实现的唯一准则：

1. **固定包布局**：放弃可变库名，所有项目统一 `src/{Main.lean, Specs/, Targets/, Impl/}`、`test/{Test.lean, Test/AxiomAudit.lean}`、`notes/`、`docs/`、`OVERVIEW.md` 与 `project.toml`。
2. **契约与实现解耦 + 语义命名**：`src/Targets/<CardCode>.lean` 按卡号绑定且创建后永久只读锁定，直接 `import Impl.<语义化模块路径>`；`src/Impl/**` 采用正常数学命名（同层并发卡互斥，依赖卡可依需扩展前驱实现），拆卡时由临时 `stubFiles` 完成 `SPLIT_TYPECHECK` 后丢弃，**绝不让占位代码进入主线**。
3. **独立数学笔记**：支持 `notes/<CardCode>.tex`（项目配置 `require_card_notes` 默认 `true`），纳入卡片所有权并在面板与详情抽屉直接以 KaTeX 渲染。
4. **终极卡人工信任根开关**：`require_terminal_approval` 默认 `true`（仅在 `GENESIS` 提交 `FINAL` 终极卡时人工确认一次签名锁定），亦可按项目关闭实现 100% 无人值守。
5. **高自由度拆分上限与同用户独立计数**：默认 `max_children_per_split = 32`、`max_split_depth = 10`；默认 `deduplicate_invalid_by_same_user = false`（同一用户派出的多个独立 AI 会话报错均各自计数，保留开关按项目可调）。
6. **洁净重构**：不保留旧单项目兼容路径与老库平滑迁移代码，直接落地干净清晰的新 Schema 与全套隔离测试（`T1`~`T12`）。
7. **无在线 Worker 弹性与有限等待**：0 在线算力节点时作业继续安全入队并在提交响应与 `/operations` 返回明确 `warning`；存在活跃诊断作业的会话与 `REVIEW` 一样豁免不活动超时回收；`vl.sh --wait` / `--follow` 强制绑定默认与硬上限 `--timeout`（诊断 `600s / 1800s`，验收与拆卡 `1200s / 3600s`），超时返回退出码 `124` 且不取消后台排队作业。
