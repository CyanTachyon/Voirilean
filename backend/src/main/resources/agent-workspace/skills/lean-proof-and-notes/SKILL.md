---
name: lean-proof-and-notes
description: 实现 PROOF/MILESTONE/SPEC/TERMINAL/MAINTENANCE 卡时使用：读取锁定目标、迭代编写远程 Lean 证明与 notes/<Code>.tex、通过诊断与公理审计并完成验收或如实上报命题错误。
---

# Lean 证明实现、LaTeX 笔记与正式验收指南

## 1. 先核对契约与论文，再决定直证或拆卡
按 [`../literature-aligned-planning/SKILL.md`](../literature-aligned-planning/SKILL.md) 核对论文后，用 `--session <SID>` 查 `status`、`read src/Targets/<CODE>.lean`、`ls src --recursive`（以及 `vl.sh card <CODE>` 查是否有前序自动多米诺留下的 `splitReductionDraft` 草稿可直接续修）：
- 若证明庞大，优先转 [`../card-splitting-dag/SKILL.md`](../card-splitting-dag/SKILL.md) 按论文拆卡；
- `src/Targets/<CODE>.lean` 只读锁定（写即 `403`），**严禁在 `Specs/` 或 `Impl/` 中 `import Targets.*`**；
- 可写区：`ownedPaths`（单/多 `.lean` 文件或 `Impl/` 目录前缀；`SPEC` 含独占 `Specs/*.lean`）、`notes/<CODE>.tex` 与不入主线的 `scratch/`；上游依赖位于只读 `.deps/<upstream-slug>/`，可 `vl.sh search` 并直接 `import <UpstreamModuleRoot>.*`。
- **`MAINTENANCE` 维护卡**：仅管理员/项目管理员可建（**Agent 通过 `vl.sh create-card` 创建前必须先说明方案并取得用户明确同意**），按 `ownedPaths` 授权修改指定 `src/Targets/<OtherCode>.lean`、`Specs/`、`Impl/` 或 `OVERVIEW.md`（不强制 `notes/<CODE>.tex`）。若修复未完成卡的 target 且其 `Impl` 尚未入主线，可在 `check`/`finish` 传 `--stubs-file sessions/<SID>/stubs.json`（JSON 映射 `Impl/*.lean -> source`，仅第二阶段类型预检，绝不入主线，目标与桩均禁违规 import / 禁用词）。

## 2. 远程编辑与渐进式诊断
本地草稿与参数文件均放 `sessions/<SID>/`：
```sh
bash scripts/vl.sh write --session <SID> src/<ModuleRoot>/Impl/Feature.lean --from sessions/<SID>/impl.lean
bash scripts/vl.sh replace --session <SID> src/<ModuleRoot>/Impl/Feature.lean --old "by sorry" --new "by exact ..."
bash scripts/vl.sh check --session <SID> --kind SOURCE
bash scripts/vl.sh check --session <SID> --kind LEAN --path src/<ModuleRoot>/Impl/Feature.lean --wait
bash scripts/vl.sh check --session <SID> --kind LEAN --path scratch/Exp.lean --wait   # 临时实验（禁含 sorry，不入主线）
bash scripts/vl.sh check --session <SID> --kind CHECK --wait
```
超时 `124` 用 `vl.sh log --session <SID> --job <jobId> --follow` 续看（完整日志自动存 `sessions/<SID>/job-<jobId>.log`）；卡住可 `vl.sh cancel --session <SID> [--job <jobId>]`（验收取消后会话退回 `ACTIVE`）。

## 3. 数学笔记与正式验收
1. 写非空 `notes/<CODE>.tex`（列出对应声明、论文定理/引理编号与证明主线）并 `vl.sh write --session <SID> notes/<CODE>.tex --from sessions/<SID>/note.tex`。
2. 确认零禁用词后写 `sessions/<SID>/review.md` 提交：
   ```sh
   bash scripts/vl.sh finish --session <SID> --review-file sessions/<SID>/review.md --wait   # MAINTENANCE 可加 --stubs-file
   ```
   - `PASSED`：原子集成并清会话，**立刻汇报并停止，严禁再领下一张卡**。
   - 失败：会话自动退回 `ACTIVE` 并记录 `failureReason`，按日志修复重验即可。

## 4. 命题有误时如实上报（`INVALID_STATEMENT`）
确认缺少前提或存在反例时严禁篡改目标或加公理，应立即上报并停止：
```sh
bash scripts/vl.sh giveup --session <SID> --reason-type INVALID_STATEMENT --reason "..." --evidence ">=20字反例或类型矛盾依据"
```
达阈值（默认 3 次）自动标记 `ERROR`、同次拆卡其他未完成子卡标记 `CANCELED`（保留已完成兄弟卡），父卡恢复可领取。
