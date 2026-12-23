# Repository Instructions

请先完整阅读并严格遵守 [AGENT.md](./AGENT.md) 与 [PLAN.md](./PLAN.md)：

1. **代码与 `PLAN.md` 同步**：任何代码、配置、数据库、接口、前端或测试设计改动，都必须同步更新 `PLAN.md`，始终保持两者完全一致。
2. **三层测试架构与 `test/` 运行态隔离**：后端单元测试置于 `backend/src/test/`（`./gradlew test`）、前端单元测试置于 `frontend/test/`（`bun run test`），均纳入 Git 与 CI；跨栈隔离 E2E 编排与脚本位于 `test/docker-compose.yml` 与 `test/scripts/`（纳入 Git），其全部运行态产物（`./pgdata`、`./toolchain`、`./central`、`./worker-*`、`./sample-lean-project`、`./downloaded-workspace`、`./logs` 等）严格保存在 `Voirilean/test/` 内并被 `.gitignore` 忽略，禁止污染宿主机环境（如 `~/.elan`、全局 DB、全局 Docker 卷）。
3. **禁止擅自做向下兼容（统一通过独立迁移处理）**：所有新增功能、删除、优化或修改均直接按最新设计实现，未经允许不得在代码中做任何数据库结构、存量数据、HTTP/WS 接口或协议的向下兼容；若影响存量库或已部署节点，额外单独提供迁移 SQL 与升级步骤。
4. **数据库优先使用 Exposed DSL，尽可能不手写 SQL**：所有数据库查询与写入优先使用 Exposed DSL，避免手写 `exec(...)` / 原生 SQL；仅当 Exposed 确实无法表达所需的 PostgreSQL 特性（如 `pg_advisory_xact_lock`、特定 JSONB 运算符）时允许使用原生 SQL，且必须附简短注释说明其必要性。
