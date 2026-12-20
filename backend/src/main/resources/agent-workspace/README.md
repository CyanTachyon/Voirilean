# Voirilean 个人工作区

本目录为中央服务器实时打包的个人远端 CLI 工作区（凭据位于 `.voirilean/credentials.json`，切勿外泄）。所有源码读写、Lean 编译与公理审计均通过 `scripts/vl.sh`（Windows：`scripts/vl.ps1`）在远端执行。

- 协作铁律与单卡边界：[`AGENTS.md`](./AGENTS.md)
- 分场景操作技能：[`skills/`](./skills/)
- JSON 请求模板：[`templates/`](./templates/)
- 下载的二进制文献：`downloads/`
- 各会话本地临时目录：`sessions/<SESSION_ID>/`（执行 `vl.sh start` 时自动创建，用于存放待上传草稿、JSON 与审查说明，会话结束后保留）

```sh
bash scripts/vl.sh doctor
bash scripts/vl.sh update   # 原地从中央自更新脚本/技能/文档与凭据（保留 sessions/、downloads/ 与当前会话）
bash scripts/vl.sh cards --project <slug> --ready
bash scripts/vl.sh start --project <slug> <CODE>
```
