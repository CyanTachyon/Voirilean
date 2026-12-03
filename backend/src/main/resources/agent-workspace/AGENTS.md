# Voirilean Agent 协作协议

本目录是 Voirilean 协作工作区入口。项目源码、主线版本、隔离会话工作区和 Lean 编译均由中央服务器与从属计算节点托管。

## 鉴权与凭据

- `.voirilean/credentials.json` 包含 `serverUrl` 与您的 `userUuid`。
- 请优先使用封装脚本 `./scripts/vl.sh`（Linux/macOS）或 `.\scripts\vl.ps1`（Windows），无需手工拼接 curl 与请求头。

## 标准工作流

1. **查看可领取任务**：
   - `./scripts/vl.sh cards --ready`
   - `./scripts/vl.sh card <CARD_ID>` 查看完整任务描述、依赖、允许修改路径（`ownedPaths`）与交付物要求。
2. **领取任务创建会话**：
   - `./scripts/vl.sh start <CARD_ID>`（自动保存 `sessionId` 到 `.voirilean/session.json`）。
3. **读写工作区源码（仅限 `ownedPaths` 与 `scratch/`）**：
   - `./scripts/vl.sh ls [path] [--recursive]`
   - `./scripts/vl.sh read <path> [--start 1] [--end 200]`
   - `./scripts/vl.sh write <path> --from <localFile>`
   - `./scripts/vl.sh replace <path> --old <oldText> --new <newText>`
   - `./scripts/vl.sh delete <path>`
4. **保持活动与诊断检查**：
   - 长时间思考期间定期调用 `./scripts/vl.sh heartbeat` 避免会话超时。
   - `./scripts/vl.sh check --path <relative.lean> --wait` 进行单文件诊断，或 `./scripts/vl.sh check --kind CHECK --wait` 进行全项目诊断。
   - `./scripts/vl.sh status` 查看当前会话状态以及诊断/验收历史。
5. **基线同步与正式验收**：
   - 主线推进后如需同步非自己拥有的文件：`./scripts/vl.sh refresh`。
   - 完成全部交付物与自检后，撰写独立审查文件并执行 `./scripts/vl.sh finish --review-file <review.md> --wait`。
   - 放弃任务请执行 `./scripts/vl.sh giveup --reason "..."`。
