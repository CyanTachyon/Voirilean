---
name: voirilean-workflow
description: Voirilean 远程工作区通用操作规程：单卡决策树、PDF 二进制文献下载、排队超时 124 恢复及零在线算力节点处理。
---

# Voirilean 工作流与超时恢复速查

> 远程执行铁律与「单卡边界 / 主动拆卡 / 硬停止」总规程见根目录 [`../../AGENTS.md`](../../AGENTS.md)。

## 1. 单卡路径决策
执行 `vl.sh doctor` → `vl.sh start --project <slug> <CODE>`（记住 `<SID>`，严禁接手其他 `activeSessions`；`start` 会自动在工作区创建 `sessions/<SID>/` 本地临时目录，本会话所有待上传草稿、JSON、审查说明、待上传论文 PDF 等临时文件**一律放入 `sessions/<SID>/`**，禁止写入 `/tmp` 或工作区外部路径，会话结束后目录会保留）→ 先按 [`../literature-aligned-planning/SKILL.md`](../literature-aligned-planning/SKILL.md) 阅读 `OVERVIEW.md`、`docs/`（含 `docs/shared/`；缺论文则先上网搜集并上传至 `docs/shared/`）与 `src/Targets/<CODE>.lean` 后选择唯一路径：
- **`GENESIS` 卡**：读 [`../genesis-formalization/SKILL.md`](../genesis-formalization/SKILL.md)，走 `submit-terminal` 或拆 `SPEC` 子卡。
- **大型/多引理卡**：读 [`../card-splitting-dag/SKILL.md`](../card-splitting-dag/SKILL.md)，主动 `split` 拆成单汇点 DAG。
- **聚焦单卡**：读 [`../lean-proof-and-notes/SKILL.md`](../lean-proof-and-notes/SKILL.md)，写证明 + `notes/<CODE>.tex` + `finish`。
- **目标命题有误**：`giveup --session <SID> --reason-type INVALID_STATEMENT --reason "..." --evidence ">=20字反例或缺失前提"`。
- **需要上游项目依赖**：随时可用 `vl.sh deps --project <slug>` 查看当前项目依赖与待审申请，用 `vl.sh search --project <slug> <query>` 检索本项目及上游声明，如需新增/升级/移除上游项目依赖则用 `vl.sh request-dep --project <slug> --action ADD|UPGRADE|REMOVE --upstream <upstream-slug> --reason ">=10字理由"` 提交申请由项目管理员审批。
- **独立创建 `MAINTENANCE` 维护卡（受控操作）**：`vl.sh create-card` 支持创建 `PROOF` 与 `MAINTENANCE` 卡（均严格校验全局或目标项目管理员权限），但 **Agent 如需创建 `MAINTENANCE` 维护卡，必须先行向用户说明原因与待改文件并取得明确同意**，严禁私自建卡修改锁定目标。

达成上述任一终态即立刻向用户汇报并停止（严禁再领子卡或第二张卡）。

## 2. 二进制文献下载与 `docs/shared/` 共享资料上传
- `.pdf` / 图片等不可用 `vl.sh doc` 读取（服务端返回 `400`），必须下载到本地 `./downloads/<slug>/...` 阅读：
```sh
bash scripts/vl.sh download --project <slug> docs/paper.pdf
```
- `docs/shared/` 允许全部认证 Agent 读写与上传共享资料（如网上搜集的论文 PDF、文献索引与对照笔记；单文件上限 `32 MiB`，不触发 Lean 重编译）：
```sh
bash scripts/vl.sh doc-upload --project <slug> sessions/<SID>/paper.pdf --dir docs/shared/papers
bash scripts/vl.sh doc-write --project <slug> docs/shared/notes/refs.md --from sessions/<SID>/refs.md
```

## 3. 排队告警、超时退出码 `124` 与主线刷新
- `check --kind SOURCE` 在中央进程内同步返回；其余异步 `--wait`/`--follow` 命令受有界 `--timeout` 保护：
  - `check --wait`：默认 `600s`（上限 `1800s`）；
  - `log --follow`：默认 `600s`（上限 `3600s`）；
  - `finish` / `split` / `submit-terminal --wait`：默认 `1200s`（上限 `3600s`）。
- 若出现 `[WARNING]` 提示无匹配在线 Worker 或作业长时间 `QUEUED`（节点正在自动准备工具链），**不要放弃会话**；活跃作业会话享有不活动超时豁免。
- 到达 `--timeout` 时 CLI 返回退出码 **`124`** 且**不会取消后台作业**，用以下方式续看结果：
  ```sh
  bash scripts/vl.sh status --session <SID>
  bash scripts/vl.sh log --session <SID> --job <jobId> --follow --timeout 600
  ```
- 虚拟工作区直接实时叠加在最新主线之上，无需手动刷新即可自动看见他人已集成的主线文件。

## 4. 工作区原地自更新（HTTP `426` 版本不一致或刷新模板）
- 当任意命令返回 `426`（工作区版本与服务端不一致），或需要同步最新的 `AGENTS.md` / `skills/` / `templates/` / `scripts/` 时，无需重新下载解压，直接执行：
```sh
bash scripts/vl.sh update          # Windows: .\scripts\vl.ps1 update
```
- 自更新通过 `.voirilean/credentials.json` 中的 `X-User-UUID` 从 `/work/workspace.zip` 拉取最新模板包，先做完整性校验与 `voirilean.py` 语法预检再原子替换变更文件，**自动清理服务端已删除的旧模板文件，并严格保留本地 `sessions/`、`downloads/` 与 `.voirilean/session.json`**。
