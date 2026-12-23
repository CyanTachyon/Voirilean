# Voirilean Agent 开发与测试约定

本文件定义在 `/Users/cyan/me/Projects/Voirilean` 仓库中开展任何研发、重构、配置与测试工作时必须遵守的工程协议。

---

## 1. 代码与 `PLAN.md` 强制同步原则

**所有代码实现与 [PLAN.md](./PLAN.md) 设计文档必须严格保持同步与一致，不得出现“代码已改而 PLAN 未更新”或“PLAN 约定与代码实现不一致”的情况。**

以下任意一项发生变更时，必须在同一轮提交/修改中同步更新 `PLAN.md` 对应章节：
1. **目录与文件结构**：新增、删除、重命名或移动后端 Kotlin 文件、前端文件、工作区模板文件或工具脚本（同步更新 `PLAN.md` §1.3、§4.1、§8.2）。
2. **配置项与命令行参数**：新增或修改 CLI 参数、`central.yaml` / `worker.yaml` 的字段名、类型、默认值或路径解析规则（同步更新 `PLAN.md` §3）。
3. **数据库 Schema 与状态机**：修改 Exposed 表字段、枚举值、索引、约束或状态流转逻辑（同步更新 `PLAN.md` §5）。
4. **HTTP 与 WebSocket 协议**：修改路由路径、鉴权方式、请求/响应 JSON 字段、错误码或 WS 帧结构（同步更新 `PLAN.md` §6）。
5. **核心子系统行为**：调整源码存储、虚拟叠加发布、`LeanImportsGenerator`、`SourceChecks`、调度选点、缓存策略、cgroup 隔离或工作区 ZIP 模板行为（同步更新 `PLAN.md` §7）。
6. **测试体系与验证矩阵**：新增、修改或废弃 `test/` 下的测试脚本、夹具结构、Docker Compose 服务或测试覆盖项（同步更新 `PLAN.md` §9）。

> 修改 `PLAN.md` 中的约定或接口时，也必须同步审查并修改对应前后端代码，确保编译与测试验证通过。

---

## 2. 三层测试架构与 `test/` 运行态完全隔离原则

**后端单元测试位于 `backend/src/test/`（标准 Gradle `test`），前端单元测试位于 `frontend/test/`（`bun run test`），跨栈端到端（E2E）编排与脚本位于 `test/docker-compose.yml` 与 `test/scripts/`——三者均纳入 Git 版本管理（前两项同时接入 GitHub Actions CI）。与此同时，E2E 测试的全部依赖运行时、数据库容器数据与临时产物必须严格局限在 `Voirilean/test/` 目录内部并被 `.gitignore` 忽略，严禁污染宿主机全局环境。**

- **PostgreSQL 隔离**：
  - 使用 `test/docker-compose.yml` 启动独立 `postgres:16-alpine` 容器；
  - 数据卷必须使用本地绑定挂载 `./pgdata:/var/lib/postgresql/data`（即落在 `Voirilean/test/pgdata/`），**禁止使用 Docker 全局命名卷**；
  - 端口绑定仅暴露 `127.0.0.1:15432:5432`，避免与宿主机本机 PostgreSQL 冲突。
- **Lean 工具链隔离**：
  - 所有 E2E 测试所需的 `lean` / `lake` 工具链直接下载并解压至 `Voirilean/test/toolchain/`；
  - 调用或配置 Worker 执行测试时，必须显式清除/覆盖 `ELAN_HOME` 并使用 `test/toolchain/<release>/bin` 下的绝对路径，**禁止修改或依赖用户全局 `~/.elan`、`~/.lake` 或全局 `PATH` 中的工具链**。
- **服务与工作区运行态隔离**：
  - 测试用样本 Lean 工程（`test/sample-lean-project/`）、中央目录（`test/central/`）、各从属节点目录（`test/worker-*`）、下载解压的工作区（`test/downloaded-workspace/`）及日志/报告（`test/logs/`）全部放在 `test/` 下并被 `.gitignore` 忽略；
  - 测试脚本应具备完整的 `teardown` 能力，在测试结束后清理测试启动的中央/从属 JVM 进程与 Docker Compose 容器。

---

## 3. 代码与构建约定

1. **后端（`backend/`）**：
   - 统一包名为 `dev.voirilyn.voirilean`；**禁止引入 Swagger / OpenAPI 依赖与代码**。
   - 纯后端单元测试置于标准 `backend/src/test/kotlin/`（不依赖外部 PostgreSQL 容器或全局工具链，通过 `./gradlew test` 运行）；依赖 Docker PostgreSQL 与独立 Lean 工具链的跨栈 E2E 测试保留在 `Voirilean/test/scripts/`。
   - 构建与单测命令：`cd backend && ./gradlew compileKotlin buildFatJar test`，产物为 `backend/build/libs/voirilean.jar`。
2. **前端（`frontend/`）**：
   - 使用 Bun 管理、构建与单测：`cd frontend && bun install --frozen-lockfile && bun run typecheck && bun run build && bun run test`，产物为 `frontend/dist/`，单测脚本位于 `frontend/test/`。
3. **形式化证明与验收边界**：
   - 正式源码及测试模块严禁包含 `sorry`、`admit`、未授权 `axiom`、`native_decide`、`implemented_by`、`unsafe`。
   - 验收节点必须先通过词法/可达性预检，再执行不带 `--old` 的完整 `lake build` 与显式全项目公理审计（`AxiomAudit.lean`），且声明审计数必须大于 0。
   - `scratch/` 目录仅用于协作者草稿实验，不参与正式验收差异、虚拟叠加或主线发布。

---

## 4. 禁止擅自做向下兼容（统一通过独立迁移处理）

**所有新增功能、删除、优化或修改均直接按最新设计一步到位实现；未经允许不得在代码中做任何数据库结构、存量数据、HTTP/WS 接口或协议的向下兼容，如有需要则额外提供独立迁移方案。**

- **全层级一步到位**：调整数据库表/列、JSONB 载荷、HTTP/WS 协议帧、请求/响应结构、DTO 或前端消费逻辑时，直接删除废弃定义并切换为新契约，严禁未经允许在生产代码中保留废弃字段、双轨回退分支、静默默认值兜底或针对已移除结构的兼容垫片。
- **迁移与运行代码解耦**：若改动会影响既有生产数据库（如删除旧列、清理历史 JSONB 键、重建约束）或已部署的远端节点/客户端，**不在运行代码中嵌入旧结构兼容逻辑**，而是在改动完成后单独给出清晰的一次性迁移 SQL、验证查询与升级部署步骤。
- **边界说明**：通用的基础设施升级机制（如 `configVersion` 配置升级、Worker 自动更新）不属于针对特定已移除结构的向下兼容，保持按需演进。

---

## 5. 数据库优先使用 Exposed DSL，尽可能不手写 SQL

**所有数据库查询与写入必须优先使用 Exposed DSL，尽可能不手写原生 SQL（`exec(...)` / 原始 SQL 字符串）。**

- 仅当 Exposed DSL 确实无法表达所需的 PostgreSQL 特性（例如 `pg_advisory_xact_lock`、特定 JSONB 运算符等）时，才允许使用原生 SQL。
- 每一处保留的原生 SQL 调用必须在紧邻位置用简短注释说明其必要性（为何无法用 Exposed DSL 表达）。
