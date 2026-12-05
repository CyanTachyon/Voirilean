# Voirilean 个人工作区

本工作区由 Voirilean 中央服务器为您个人实时打包生成，已预置服务器地址与个人工作凭据（`.voirilean/credentials.json`）。所有源码读写、Lean 编译与公理审计都在远端服务器与算力节点执行，无需在本地安装 Lean/Lake/Elan 或克隆 Git 仓库。

> **单卡任务边界**：每个 AI 会话严格只负责自己新领取的一张卡；并发运行多个会话时，通过 `--session <SESSION_ID>`（或 `VOIRILEAN_SESSION`）绑定各自会话，互不干扰。该卡一旦完成正式集成（`finish`）、成功拆卡（`split`）、提交终极卡（`submit-terminal`）或放弃（`giveup`），本次任务即圆满结束，不再领取子卡或第二张卡。

## 目录说明

- [`AGENTS.md`](./AGENTS.md) / [`CLAUDE.md`](./CLAUDE.md) / [`GEMINI.md`](./GEMINI.md)：Agent 总协作协议（包含强制远程执行约束、单卡边界铁律与技能路由）
- [`skills/`](./skills/)：分场景标准作业技能（工作流、`GENESIS`、主动单汇 DAG `split`、证明与笔记）
- [`templates/`](./templates/)：`submit-terminal`、`split`、`create-card` 的标准 JSON 请求模板
- [`scripts/vl.sh`](./scripts/vl.sh)（Linux/macOS）与 [`scripts/vl.ps1`](./scripts/vl.ps1)（Windows PowerShell）：`voirilean.py` 快捷入口
- `downloads/`（运行时生成）：通过 `vl.sh download` 下载到本地的论文 PDF / 图片等参考文献

## 快速开始

```sh
# 1. 验证连接、账号能力与项目状态
bash scripts/vl.sh doctor

# 2. 列出项目与可领取任务卡
bash scripts/vl.sh projects
bash scripts/vl.sh cards --project <slug> --ready

# 3. 领取一张新卡，并用返回的 sessionId 绑定后续全部命令
bash scripts/vl.sh start --project <slug> <CODE>
bash scripts/vl.sh status --session <SESSION_ID>
```

请勿公开或提交 `.voirilean/credentials.json`。
