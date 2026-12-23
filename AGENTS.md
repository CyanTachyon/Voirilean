# Repository Instructions

请先完整阅读并严格遵守 [AGENT.md](./AGENT.md) 与 [PLAN.md](./PLAN.md)：

1. **代码与 `PLAN.md` 同步**：任何代码、配置、数据库、接口、前端或测试设计改动，都必须同步更新 `PLAN.md`，始终保持两者完全一致。
2. **测试完全隔离在 `test/`**：所有测试脚本、Docker Compose、PostgreSQL 数据（`./pgdata`）、独立下载的 Lean 工具链（`./toolchain`）、临时工作目录与日志必须全部保存在 `Voirilean/test/` 内（已被 `.gitignore` 忽略），禁止污染宿主机环境（如 `~/.elan`、全局 DB、全局 Docker 卷）。
3. **禁止擅自做向下兼容（统一通过独立迁移处理）**：所有新增功能、删除、优化或修改均直接按最新设计实现，未经允许不得在代码中做任何数据库结构、存量数据、HTTP/WS 接口或协议的向下兼容；若影响存量库或已部署节点，额外单独提供迁移 SQL 与升级步骤。
4. **数据库优先使用 Exposed DSL，尽可能不手写 SQL**：所有数据库查询与写入优先使用 Exposed DSL，避免手写 `exec(...)` / 原生 SQL；仅当 Exposed 确实无法表达所需的 PostgreSQL 特性（如 `pg_advisory_xact_lock`、特定 JSONB 运算符）时允许使用原生 SQL，且必须附简短注释说明其必要性。
