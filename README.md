# Voirilean

Voirilean 是面向 Lean 4 的多项目自主协作形式化验证平台。协作者在面板下载个人工作区工具包，AI Agent 通过 HTTP 在中央服务器的虚拟叠加会话中读写源码；中央服务器统一维护 PostgreSQL 状态、内容寻址源码对象库与作业队列，内置执行器及远程从属节点通过共享 `WorkerEngine` 执行诊断、拆卡预检与正式验收。

## 架构概览

- **中央服务器（Central Mode）**：以 PostgreSQL ACID 事务（11 张表）为唯一状态权威，维护用户与分项目管理员权限、多项目定义、任务卡 DAG、活跃会话、虚拟叠加文件（`session_files`）、统一作业队列（`jobs`）、从属节点配置及每项目单行主线清单（`project_manifests`）。中央磁盘仅在 `dataDir/source-store/objects/` 下保存 SHA-256 去重内容对象、在 `dataDir/jobs/` 下保存作业流式日志，不落盘物理工作区副本。
- **固定项目布局**：每个项目统一采用 `OVERVIEW.md`、`docs/`、`notes/<CardCode>.tex`、`src/{Specs,Targets,Impl,Main.lean}`、`test/Test/AxiomAudit.lean` 结构；支持通过 `lakefile.toml` 与 `lake-manifest.json` 接入 Mathlib 等外部依赖，并按 `runtimeEnvHash` 跨项目复用预编译环境。
- **从属计算节点（Worker Mode）**：无数据库依赖，通过单文件 `worker.yaml` 以 WebSocket 接入中央 `/ws/worker`，按需通过授权 HTTP Blob Pull 拉取 Lean 编译所需文件，利用 `ToolchainManager` 隔离准备多版本 Lean/Lake 工具链与 Mathlib 缓存，利用 `BuildSeedCache` 复用真实 `.olean` 暖构建种子，并在 Linux 上默认通过 `bubblewrap` / `systemd-run --user` cgroup v2 实施资源与网络隔离。
- **面板与工作区工具包**：React + Bun 前端提供多项目依赖图谱、任务与计算、协作者榜单、服务器与性能监控、算力节点管理与系统管理；登录用户可在「参与协作」弹窗一键下载预配置个人 `workUuid` 的工作区 ZIP（含 `AGENTS.md`、`skills/*/SKILL.md` 与零依赖 `scripts/voirilean.py`）以及分平台免装 Java 的算力节点 ZIP。

## 工作接口与作业流程

Agent 在请求头携带 `X-User-UUID` 与 `X-Voirilean-Protocol: 1`，通过 `scripts/vl.sh`（或 `scripts/vl.ps1`）调用 `/work/**` 接口：

| 请求 | 说明 |
| --- | --- |
| `POST /work/session` | 领取 `READY` 任务卡并创建虚拟叠加会话 |
| `POST /work/session/{id}/check` | 执行 `SOURCE`（同步词法预检）或异步 `LEAN` / `CHECK` 诊断作业 |
| `POST /work/session/{id}/split` | 提交单汇 DAG 子卡与 `src/Specs/` 变更，经 `SPLIT_TYPECHECK` 预检后入库 |
| `POST /work/session/{id}/submit_terminal` | `GENESIS` 卡提交终极目标卡并执行 `TERMINAL_TYPECHECK` |
| `POST /work/session/{id}/finish` | 提交正式验收（同项目严格串行、派发前自动刷新最新主线、完整 `lake build` 与显式全项目公理审计） |
| `GET /work/session/{id}/status` | 查询会话状态、变更文件与统一 `jobs` 历史（兼作会话续期） |

## 代码入口

| 模块 | 源码 |
| --- | --- |
| 双模式入口、配置模型与鉴权 | [Voirilean.kt](backend/src/main/kotlin/dev/voirilyn/voirilean/Voirilean.kt)、[config/](backend/src/main/kotlin/dev/voirilyn/voirilean/config/)、[JwtAuth.kt](backend/src/main/kotlin/dev/voirilyn/voirilean/JwtAuth.kt) |
| HTTP / WebSocket 路由与 Ktor 插件 | [Router.kt](backend/src/main/kotlin/dev/voirilyn/voirilean/route/Router.kt)、[route/](backend/src/main/kotlin/dev/voirilyn/voirilean/route/)、[plugin/](backend/src/main/kotlin/dev/voirilyn/voirilean/plugin/) |
| PostgreSQL 11 表模型与 DAO | [SqlDatabase.kt](backend/src/main/kotlin/dev/voirilyn/voirilean/database/SqlDatabase.kt)、[database/](backend/src/main/kotlin/dev/voirilyn/voirilean/database/) |
| 内容寻址源码库、词法检查与自动导入 | [source/](backend/src/main/kotlin/dev/voirilyn/voirilean/source/) |
| 任务卡、拆卡回滚、会话与作业编排 | [jobs/](backend/src/main/kotlin/dev/voirilyn/voirilean/jobs/) |
| 作业调度、内置与远程执行引擎、日志与回收 | [dispatch/](backend/src/main/kotlin/dev/voirilyn/voirilean/dispatch/)、[worker/](backend/src/main/kotlin/dev/voirilyn/voirilean/worker/)、[storage/](backend/src/main/kotlin/dev/voirilyn/voirilean/storage/) |
| 工作区与算力节点一键打包 | [workspace/](backend/src/main/kotlin/dev/voirilyn/voirilean/workspace/)、[agent-workspace/](backend/src/main/resources/agent-workspace/) |
| 面板只读投影与前端源码 | [dashboard/](backend/src/main/kotlin/dev/voirilyn/voirilean/dashboard/)、[Panel.kt](backend/src/main/kotlin/dev/voirilyn/voirilean/dataClass/Panel.kt)、[frontend/client/](frontend/client/) |

完整架构、数据库 Schema、HTTP/WS 协议与测试矩阵见 [PLAN.md](PLAN.md)；开发与隔离测试约定见 [AGENT.md](AGENT.md)。

## 构建与启动

后端严格要求 **Java 17**；前端使用 **Bun** 构建：

```sh
cd frontend && bun install --frozen-lockfile && bun run typecheck && bun run build
cd ../backend && ./gradlew buildFatJar -x test
```

后端产物位于 `backend/build/libs/voirilean.jar`，前端静态产物位于 `frontend/dist/`。启动时必须在首位置参数显式指定 `center` 或 `worker`；首次运行会在工作目录生成单文件 `central.yaml` 或 `worker.yaml` 后退出供配置填写：

```sh
java -jar voirilean.jar center --work-dir ./central
java -jar voirilean.jar worker --work-dir ./worker
```

- **中央配置（`central.yaml`）**：配置 Ktor 监听地址/端口、`jwt.secret`、`database.sql`（PostgreSQL 连接）、`system`（`frontendDir`、`publicBaseUrl`、`workerBundle`、默认项目策略）、`auth`、`sessions`、`jobs`、`files`、`localExecutor`、`runtime`、`capacity` 与 `logger`。
- **节点配置（`worker.yaml`）**：仅配置 `worker`（`serverUrl`、`userUuid`、`nodeName`）、`runtime`（隔离工具链/依赖目录与 `isolationMode: AUTO`）、`capacity` 与 `logger`，无需 PostgreSQL 凭据。

配置完成并准备好 PostgreSQL 后，可执行单独建表检查或引导初始全局管理员，再正式启动：

```sh
java -jar voirilean.jar center --work-dir ./central --migrate
VOIRILEAN_ADMIN_PASSWORD='StrongPassword!' java -jar voirilean.jar center --work-dir ./central --bootstrap-admin admin
java -jar voirilean.jar center --work-dir ./central
```

从属节点启动后会自动与中央协同准备活跃项目所需的 Lean 工具链与预编译依赖缓存；管理员可在面板分配各节点的诊断/正式验收角色，节点所有者可按硬件上限调整并发槽位数。
