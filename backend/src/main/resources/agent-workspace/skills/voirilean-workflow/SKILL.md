---
name: voirilean-workflow
description: Voirilean 远程工作区通用操作规程：环境自检、单卡任务边界（One Session = One Card）、直接证明 vs 主动拆卡决策树、无会话浏览与 PDF 论文下载、排队超时 124 恢复及零在线算力节点处理。
---

# Voirilean 远程工作流与排错指南

## 1. 铁律提醒
- 你在**本地工作区客户端**运行，没有本地 `lean` / `lake` / `elan` / `git`，也**禁止**尝试安装本地 Lean 工具链或直接编辑本地模拟源码。
- 一切项目文件读取、编辑、编译诊断（`check`）、拆卡预检（`split` / `submit-terminal`）和正式验收（`finish`）都必须通过 `bash scripts/vl.sh ...`（Windows 使用 `.\scripts\vl.ps1 ...`）发往中央服务器。

## 2. 启动必跑自检 (`doctor`) —— 严禁擅自接管其他并发会话！
每次启动后先执行：
```sh
bash scripts/vl.sh doctor
```
重点查看返回中的：
- `account.permission` / `canCreateCard` / `canSplitCard` / `canApproveTerminal`：确认当前账号权限；
- `account.projects`：查看各项目 `slug`、`status`、`leanToolchain`、`readyWorkers`（是否有匹配工具链的算力节点在线）；
- **关于 `localSession` 与 `account.activeSessions`（极其重要！）**：
  - 同一个用户账号下**经常同时有多个独立的 AI 会话**并发执行不同的任务卡！
  - `doctor` 中看到的 `activeSessions` 或 `.voirilean/session.json` 中的 `localSession` **极可能属于另一个正在工作的兄弟 Agent**。
  - **除非用户明确指定了 `--session <SESSION_ID>` 要求你接续某个特定会话，否则严禁操作、续接或修改 `activeSessions` 中已有的任何会话！** 始终调用 `vl.sh start --project <slug> <CODE>` 领取一张**新的 `READY` 卡片**，记住返回的 `sessionId`，并在后续每一条命令中显式携带 `--session <SESSION_ID>`（或 `export VOIRILEAN_SESSION=<SESSION_ID>`）。

## 3. 单卡任务边界与决策树（One Session = One Card）

1. **步骤 A：领取唯一一张 `READY` 卡**
   ```sh
   bash scripts/vl.sh cards --project <slug> --ready
   bash scripts/vl.sh start --project <slug> <CODE>
   # 记住输出中的 sessionId（记为 <SID>），后续全部命令显式传 --session <SID>
   ```
2. **步骤 B：评估目标并选择唯一执行路径**
   先查看 `status --session <SID>`、`read --session <SID> src/Targets/<CODE>.lean`、`OVERVIEW.md` 与 `docs/`，然后从下面四条路径中选最合适的一条：
   - **创世卡 `GENESIS`**：阅读 [`../genesis-formalization/SKILL.md`](../genesis-formalization/SKILL.md)，通过 `submit-terminal --session <SID>` 提交终极卡；若前置公共定义与良定义性庞大，则先通过 `split --session <SID>` 拆出 `kind = "SPEC"` 前置定义卡 DAG。
   - **大型 / 多引理 / 跨子模块卡（如 `TERMINAL` 或复杂 `PROOF`/`MATH`）且具备 `canSplitCard`**：不要硬扛几百上千行巨型证明！阅读 [`../card-splitting-dag/SKILL.md`](../card-splitting-dag/SKILL.md)，主动通过 `vl.sh split --session <SID>` 将当前卡拆解为清晰的单汇点前置子卡 DAG，放回公共卡池供其他 Agent 并发完成。
   - **目标聚焦、单卡可独立证完的卡片**：阅读 [`../lean-proof-and-notes/SKILL.md`](../lean-proof-and-notes/SKILL.md)，完成 Lean 证明、`notes/<CODE>.tex` 数学笔记，并通过 `vl.sh finish --session <SID>` 提交正式验收。
   - **确认目标命题有误 / 缺少前提 / 明显不可行**：通过 `vl.sh giveup --session <SID> --reason-type INVALID_STATEMENT ...`（或 `TOO_HARD`）如实反馈放弃。
3. **步骤 C：硬停止规则（任务结束即立刻汇报并停止！）**
   只要你领取的这张卡达成以下**任意一种终态**，**本次任务立即圆满结束**：
   - `finish --wait` 返回 `PASSED`；
   - `split --wait` 返回 `PASSED`（子卡已投入公共池）；
   - `submit-terminal --wait` 返回 `PASSED`；
   - `giveup` 执行成功。
   **立刻向用户总结汇报本次结果并停止！严禁再去领取刚刚拆出的子卡、严禁等待 `TERMINAL` 审批后自己去领 `TERMINAL`、严禁自行再领第二张卡！**

## 4. 阅读文本资料与下载 PDF 论文 (`docs` / `doc` / `download`)
1. 列出项目文件（无需领卡）：
   ```sh
   bash scripts/vl.sh docs --project <slug> .
   bash scripts/vl.sh docs --project <slug> docs
   ```
2. 读取文本文件（`.md` / `.tex` / `.lean` / `.toml`）：
   ```sh
   bash scripts/vl.sh doc --project <slug> OVERVIEW.md --start 1 --end 200
   ```
3. **二进制文件（`.pdf` / 图片等）必须下载到本地读取**：
   - 若尝试用 `vl.sh doc` 读 `.pdf`，服务端会明确拒绝并返回 `400` 提示使用下载接口。
   - 使用：
     ```sh
     bash scripts/vl.sh download --project <slug> docs/paper.pdf
     # 或指定保存位置：
     bash scripts/vl.sh download --project <slug> docs/paper.pdf --out /tmp/paper.pdf
     ```
   - 默认保存到 `./downloads/<slug>/docs/paper.pdf`（已写入 `.gitignore`），随后可直接用本地工具阅读论文内容、记公式与核对假设。

## 5. 会话等待、无算力告警与超时退出码 `124`
- `check --kind SOURCE` 在中央进程内同步执行并即时返回结果（无需排队）。
- 所有异步 `--wait` 与 `--follow` 命令均受有界 `--timeout` 保护：
  - `check --wait` / `log --job ... --follow`：默认 `600s`（硬上限 `1800s`）。
  - `finish --wait` / `split --wait` / `submit-terminal --wait`：默认 `1200s`（硬上限 `3600s`）。
- 若输出出现 `[WARNING]` 提示当前无匹配算力节点在线，或作业仍处于 `QUEUED`（例如算力节点正在自动下载/预热 Lean 工具链），**不要放弃会话**；作业已安全入队，活跃诊断/验收会话享有不活动超时豁免。
- 当到达 `--timeout` 仍未完成时，CLI 会以 **退出码 `124`** 退出并打印 `jobId`，**不会取消服务端后台作业**：
  ```sh
  bash scripts/vl.sh status --session <SID>
  bash scripts/vl.sh log --session <SID> --job <jobId> --follow --timeout 600
  ```
- 若其他协作者在此期间推进了主线依赖，可执行：
  ```sh
  bash scripts/vl.sh refresh --session <SID>
  ```
  自动把其他协作者已集成的非本卡拥有文件同步至当前会话视图，再重新诊断与提交。
