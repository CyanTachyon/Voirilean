---
name: lean-proof-and-notes
description: 实现标准卡、SPEC 卡或 TERMINAL 卡时使用：读取锁定目标、迭代编写远程 Lean 证明与 notes/<Code>.tex、通过诊断与公理审计并完成验收或如实上报命题错误。
---

# Lean 证明实现、LaTeX 笔记与正式验收指南

## 1. 先查契约，再决定直证或拆卡
领卡后用 `--session <SID>` 查看 `status`、`read src/Targets/<CODE>.lean`、`ls src --recursive`：
- 若证明庞大且具备 `canSplitCard`，优先转用 [`../card-splitting-dag/SKILL.md`](../card-splitting-dag/SKILL.md) 拆卡；
- `src/Targets/<CODE>.lean` 只读锁定（写即 `403`），编译通过且全项目公理审计通过是唯一验收标准；
- 可写区域：`ownedPaths`（`src/Impl/...`、`SPEC` 卡含独占 `src/Specs/...`）、`notes/<CODE>.tex` 与不入主线的 `scratch/`。

## 2. 远程编辑与渐进式诊断
```sh
bash scripts/vl.sh write --session <SID> src/Impl/Feature.lean --from /tmp/impl.lean
bash scripts/vl.sh replace --session <SID> src/Impl/Feature.lean --old "by sorry" --new "by exact ..."
bash scripts/vl.sh check --session <SID> --kind SOURCE
bash scripts/vl.sh check --session <SID> --kind LEAN --path src/Impl/Feature.lean --wait
bash scripts/vl.sh check --session <SID> --kind CHECK --wait
```
超时退出码 `124` 时用 `vl.sh log --session <SID> --job <jobId> --follow` 续看。

## 3. 撰写数学笔记与正式验收
1. 写非空 `notes/<CODE>.tex`（列出对应的 `Targets.<CODE>` / `Impl.*` 声明、关键引理与证明主线）并上传：`vl.sh write --session <SID> notes/<CODE>.tex --from /tmp/note.tex`。
2. 确认无任何 `sorry`/`admit`/`axiom`/`native_decide`/`implemented_by`/`unsafe`/`sorryAx`，写审查说明 `/tmp/review.md` 后提交：
   ```sh
   bash scripts/vl.sh finish --session <SID> --review-file /tmp/review.md --wait
   ```
   - `PASSED`：中央原子集成并清除会话。**立刻汇报结果并停止，严禁再领下一张卡！**
   - `VALIDATION_FAILED`：看日志修复；若主线更新依赖先跑 `vl.sh refresh --session <SID>` 再重验。

## 4. 命题有误时如实上报 (`INVALID_STATEMENT`)
严禁篡改目标或引入自定义公理绕过验收。确认缺少前提或存在反例时：
```sh
bash scripts/vl.sh giveup --session <SID> --reason-type INVALID_STATEMENT --reason "..." --evidence ">=20字反例或类型矛盾依据"
```
同一卡达阈值（默认 3 次）自动回滚父拆卡并保留已完成兄弟卡。**`giveup` 成功后立刻汇报并停止。**
