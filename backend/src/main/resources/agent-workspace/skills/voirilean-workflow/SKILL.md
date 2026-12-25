---
name: voirilean-workflow
description: Voirilean 远程工作区通用操作规程：单卡决策树、CLI 输出与日志落盘选项、PDF 下载、排队超时 124 恢复及原地自更新。
---

# Voirilean 工作流与超时恢复速查

> 总铁律、单卡硬停止与 `sessions/<SID>/` 临时目录规程见 [`../../AGENTS.md`](../../AGENTS.md)。

## 1. 单卡路径决策
执行 `vl.sh doctor` → `vl.sh start --project <slug> <CODE>` → 按 [`../literature-aligned-planning/SKILL.md`](../literature-aligned-planning/SKILL.md) 核对 `OVERVIEW.md`、`docs/`（含 `docs/shared/`）与 `src/Targets/<CODE>.lean` 后选择唯一路径：
- **`GENESIS` 卡**：读 [`../genesis-formalization/SKILL.md`](../genesis-formalization/SKILL.md)，拆 `MILESTONE` 里程碑、`SPEC` 或直接 `submit-terminal`。
- **大型/多引理卡（含 `MILESTONE`/`TERMINAL`/`PROOF`）**：读 [`../card-splitting-dag/SKILL.md`](../card-splitting-dag/SKILL.md)，主动 `split` 拆成单汇点 DAG。
- **聚焦单卡**：读 [`../lean-proof-and-notes/SKILL.md`](../lean-proof-and-notes/SKILL.md)，写证明 + `notes/<CODE>.tex` + `finish`。
- **目标命题有误**：`giveup --session <SID> --reason-type INVALID_STATEMENT --reason "..." --evidence ">=20字反例或缺失前提"`。
- **上游项目依赖**：用 `vl.sh deps` / `vl.sh search` 查看与检索，需新增/升级/移除时用 `vl.sh request-dep --project <slug> --action ADD|UPGRADE|REMOVE --upstream <upstream-slug> --reason ">=10字理由"` 提交审批（可 `vl.sh cancel-dep-request <UUID>` 撤回）。
- **独立建卡（`create-card`）**：`vl.sh create-card --project <slug> --file sessions/<SID>/create-card.json` 支持创建 `PROOF` / `SPEC` / `MAINTENANCE` 卡（需全局或项目管理员权限）；**创建 `MAINTENANCE` 维护卡前必须先向用户说明原因与待改文件并取得明确同意**。

## 2. CLI 紧凑输出、日志落盘与二进制下载
- **紧凑默认 + `--json`**：`read`/`doc` 默认输出带行号原文与元信息头，`ls`/`docs`/`projects` 默认紧凑单行列表，其余命令默认输出去壳紧凑 JSON；任意命令传 `--json` 可输出格式化 JSON。`doctor` 默认仅列 `ACTIVE` 项目与 `activeSessionsCount`，需要排查时传 `--all` 或 `--sessions`。
- **作业日志自动归档**：`--wait` 与 `log --follow` 自动将完整原始日志写入 `sessions/<SID>/job-<jobId>.log`，超过 40 行时终端默认仅输出最后 40 行尾部摘要以保护上下文；如需全量流式输出可加 `--full-log`，或直接本地阅读归档日志。
- **二进制文献下载**：`.pdf`/图片等不可用 `vl.sh doc` 读取（返回 `400`），用 `bash scripts/vl.sh download --project <slug> docs/paper.pdf` 下载到 `downloads/<slug>/...` 后本地阅读；向 `docs/shared/` 上传论文或笔记见 [`../literature-aligned-planning/SKILL.md`](../literature-aligned-planning/SKILL.md)。

## 3. 排队告警、超时退出码 `124` 与主线叠加
- `check --kind SOURCE` 同步返回；异步 `--wait`/`--follow` 受 `--timeout` 上限保护：`check` 默认 `600s`（上限 `1800s`），`log --follow` 默认 `600s`（上限 `3600s`），`finish`/`split`/`submit-terminal` 默认 `1200s`（上限 `3600s`）。
- 遇到无匹配在线 Worker 或长期 `QUEUED`（节点预热工具链中）的 `[WARNING]` **不要放弃会话**；活跃作业享有不活动超时豁免。
- 超时退出码 **`124`** 不会取消后台作业，可用 `vl.sh status --session <SID>` 或 `vl.sh log --session <SID> --job <jobId> --follow --timeout 600` 续看，必要时用 `vl.sh cancel --session <SID> [--job <jobId>]` 取消。
- 虚拟工作区实时叠加在最新主线上，无需手动刷新即可看到他人已集成的新文件。

## 4. 工作区原地自更新（HTTP `426` 或刷新模板）
```sh
bash scripts/vl.sh update          # Windows: .\scripts\vl.ps1 update
```
- 使用 `.voirilean/credentials.json` 中的 `X-User-UUID` 拉取 `/work/workspace.zip`，校验 `Content-Length`、路径安全、必需文件与凭据 JSON 后，跳过字节未变文件并原子覆盖更新变更文件与新凭据，**严格保留本地 `sessions/`、`downloads/` 与 `.voirilean/session.json`**。
