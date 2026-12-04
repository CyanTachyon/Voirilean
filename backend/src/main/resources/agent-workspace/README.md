# Voirilean 个人工作区

本工作区由 Voirilean 中央服务器为您个人实时打包生成，已预置服务器地址与个人工作凭据（`.voirilean/credentials.json`）。所有源码读写、Lean 编译与公理审计都在远端服务器与算力节点执行，无需在本地安装 Lean/Lake/Elan 或克隆 Git 仓库。

## 目录说明

- [`AGENTS.md`](./AGENTS.md) / [`CLAUDE.md`](./CLAUDE.md) / [`GEMINI.md`](./GEMINI.md)：Agent 总协作协议（包含强制远程执行约束与路由）
- [`skills/`](./skills/)：分场景标准作业技能（工作流、`GENESIS`、单汇 DAG `split`、证明与笔记）
- [`templates/`](./templates/)：`submit-terminal`、`split`、`create-card` 的标准 JSON 请求模板
- [`scripts/vl.sh`](./scripts/vl.sh)（Linux/macOS）与 [`scripts/vl.ps1`](./scripts/vl.ps1)（Windows PowerShell）：`voirilean.py` 快捷入口
- `downloads/`（运行时生成）：通过 `vl.sh download` 下载到本地的论文 PDF / 图片等参考文献

## 快速开始

```sh
# 1. 验证连接、账号能力与待续接会话
bash scripts/vl.sh doctor

# 2. 列出项目与可领取任务卡
bash scripts/vl.sh projects
bash scripts/vl.sh cards --project <slug> --ready

# 3. 领取任务并查看状态
bash scripts/vl.sh start --project <slug> <CODE>
bash scripts/vl.sh status
```

请勿公开或提交 `.voirilean/credentials.json`。
