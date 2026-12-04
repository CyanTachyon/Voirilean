---
name: voirilean-workflow
description: Voirilean 远程工作区通用操作规程：环境自检、无会话浏览与 PDF 论文下载、会话断点续接、排队超时 124 恢复及零在线算力节点处理。
---

# Voirilean 远程工作流与排错指南

## 1. 铁律提醒
- 你在**本地工作区客户端**运行，没有本地 `lean` / `lake` / `elan` / `git`，也**禁止**尝试安装本地 Lean 工具链或直接编辑本地模拟源码。
- 一切项目文件读取、编辑、编译诊断（`check`）、拆卡预检（`split` / `submit-terminal`）和正式验收（`finish`）都必须通过 `bash scripts/vl.sh ...`（Windows 使用 `.\scripts\vl.ps1 ...`）发往中央服务器。

## 2. 启动必跑自检 (`doctor`)
每次启动或重新唤醒后先执行：
```sh
bash scripts/vl.sh doctor
```
重点查看返回中的：
- `account.permission` / `canCreateCard` / `canSplitCard` / `canApproveTerminal`：确认当前账号权限；
- `localSession` 与 `account.activeSessions`：如果服务端已有未结束的活跃会话，继续在原会话工作，不要盲目再领新卡；
- `account.projects`：查看各项目 `slug`、`status`、`leanToolchain`、`readyWorkers`（是否有匹配工具链的算力节点在线）。

## 3. 阅读文本资料与下载 PDF 论文 (`docs` / `doc` / `download`)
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

## 4. 会话等待、无算力告警与超时退出码 `124`
- 所有 `--wait` 与 `--follow` 命令均受有界 `--timeout` 保护：
  - `check --wait` / `log --diagnostic ... --follow`：默认 `600s`（硬上限 `1800s`）。
  - `finish --wait` / `split --wait` / `submit-terminal --wait` / `log --acceptance ... --follow`：默认 `1200s`（硬上限 `3600s`）。
- 若输出出现 `[WARNING]` 提示当前无匹配算力节点在线，或作业仍处于 `QUEUED`（例如算力节点正在自动下载/预热 Lean 工具链），**不要放弃会话**；作业已安全入队，活跃诊断/验收会话享有不活动超时豁免。
- 当到达 `--timeout` 仍未完成时，CLI 会以 **退出码 `124`** 退出并打印 `jobId`，**不会取消服务端后台作业**：
  ```sh
  bash scripts/vl.sh status
  bash scripts/vl.sh log --diagnostic <diagId> --follow --timeout 600
  ```
- 若发现长期未更新的并发推进冲突（`CONFLICT`），执行：
  ```sh
  bash scripts/vl.sh refresh
  ```
  自动把其他协作者已集成的文件同步进当前工作区，再重新诊断与提交。
