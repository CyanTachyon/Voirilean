---
name: lean-proof-and-notes
description: 实现标准卡、SPEC 卡或 TERMINAL 卡时使用：读取锁定目标、迭代编写远程 Lean 证明与 notes/<Code>.tex、通过诊断与公理审计并完成验收或如实上报命题错误。
---

# Lean 证明实现、LaTeX 笔记与正式验收指南

## 1. 先查契约与论文路线，再决定直证或拆卡
领卡后先按 [`../literature-aligned-planning/SKILL.md`](../literature-aligned-planning/SKILL.md) 核对 `docs/` 与 `docs/shared/` 中的对应论文（若缺文献先上网检索并上传至 `docs/shared/`），再用 `--session <SID>` 查看 `status`、`read src/Targets/<CODE>.lean`、`ls src --recursive`：
- 严格遵循论文给出的证明路径与引理假设；若证明庞大，优先转用 [`../card-splitting-dag/SKILL.md`](../card-splitting-dag/SKILL.md) 按论文结构拆卡，严禁自行发明冲突路线或拆出比论文更强的子引理；
- `src/Targets/<CODE>.lean` 只读锁定（写即 `403`），编译通过且全项目公理审计通过是唯一验收标准；**严禁在 `src/<ModuleRoot>/Specs/**` 或 `src/<ModuleRoot>/Impl/**` 中 `import Targets.*`**。若当前领取的是 **`MAINTENANCE`（维护/修复卡）**（仅全局或项目管理员可创建；**Agent 如需通过 `vl.sh create-card` 创建维护卡，必须先行取得用户明确同意**），则可按 `ownedPaths` 授权编辑指定的 `src/Targets/<OtherCode>.lean`、`src/<ModuleRoot>/Specs/`、`src/<ModuleRoot>/Impl/` 或 `OVERVIEW.md`（且不强制写 `notes/<CODE>.tex`）；修复尚未完成卡片的 `src/Targets/<OtherCode>.lean` 时，若其依赖的 `src/<ModuleRoot>/Impl/*.lean` 尚未入主线，可在 `check` 与 `finish` 时附带 `--stubs-file <stubs.json>`（JSON 映射 `{"src/<ModuleRoot>/Impl/...lean": "..."}`，仅用于第二阶段 Lean 类型预检，**绝不写入主线**，且桩与目标文件同样严禁违规 import / `sorry` / `axiom`）。
- 可写区域：`ownedPaths`（可以是单个或多个 `src/<ModuleRoot>/Impl/*.lean` 文件，也可以是 `src/<ModuleRoot>/Impl/<Dir>` 目录前缀——目录前缀下可自由新建/拆分多个 `.lean` 子模块；`SPEC` 卡还含独占的 `src/<ModuleRoot>/Specs/*.lean`）、`notes/<CODE>.tex`（服务端自动附带）与不入主线的 `scratch/`。上游依赖源码位于只读 `.deps/<upstream-slug>/`，可 `vl.sh search` 检索并直接 `import <UpstreamModuleRoot>.*`。

## 2. 远程编辑与渐进式诊断
待上传的本地临时文件（`.lean`/`.tex` 草稿、`review.md`、`stubs.json` 等）一律放在 `start` 自动创建的 `sessions/<SID>/` 目录中，不要写入 `/tmp`：
```sh
bash scripts/vl.sh write --session <SID> src/<ModuleRoot>/Impl/Feature.lean --from sessions/<SID>/impl.lean
bash scripts/vl.sh replace --session <SID> src/<ModuleRoot>/Impl/Feature.lean --old "by sorry" --new "by exact ..."
bash scripts/vl.sh check --session <SID> --kind SOURCE
bash scripts/vl.sh check --session <SID> --kind LEAN --path src/<ModuleRoot>/Impl/Feature.lean --wait
bash scripts/vl.sh check --session <SID> --kind LEAN --path scratch/Exp.lean --wait   # 临时实验单文件诊断（同样禁含 sorry，不入主线）
bash scripts/vl.sh check --session <SID> --kind CHECK --wait
```
超时退出码 `124` 时用 `vl.sh log --session <SID> --job <jobId> --follow` 续看；若确认作业卡死或需中止重改，可用 `bash scripts/vl.sh cancel --session <SID> [--job <jobId>]` 立即取消在途作业（验收作业取消后会话自动退回 `ACTIVE`）。

## 3. 撰写数学笔记与正式验收
1. 写非空 `notes/<CODE>.tex`（列出对应的 `Targets.<CODE>` / `<ModuleRoot>.Impl.*` 声明、对应论文与定理/引理编号、关键引理与证明主线）并上传：`vl.sh write --session <SID> notes/<CODE>.tex --from sessions/<SID>/note.tex`。
2. 确认无任何 `sorry`/`admit`/`axiom`/`native_decide`/`implemented_by`/`unsafe`/`sorryAx`，写审查说明 `sessions/<SID>/review.md` 后提交：
   ```sh
   bash scripts/vl.sh finish --session <SID> --review-file sessions/<SID>/review.md --wait   # MAINTENANCE 卡修复未完成 target 时可加 --stubs-file sessions/<SID>/stubs.json
   ```
   - `PASSED`：中央原子集成并清除会话。**立刻汇报结果并停止，严禁再领下一张卡！**
   - 验收失败：会话自动退回 `ACTIVE` 并记录 `failureReason`，看日志修复后即可直接重验（未拥有文件已实时跟随最新主线）。

## 4. 命题有误时如实上报 (`INVALID_STATEMENT`)
严禁篡改目标或引入自定义公理绕过验收。确认缺少前提或存在反例时：
```sh
bash scripts/vl.sh giveup --session <SID> --reason-type INVALID_STATEMENT --reason "..." --evidence ">=20字反例或类型矛盾依据"
```
同一卡达阈值（默认 3 次）自动将该卡标记为 `ERROR`、同次拆卡其他未完成子卡标记为 `CANCELED`（保留已完成兄弟卡），原父卡自动恢复可领取。**`giveup` 成功后立刻汇报并停止。**
> 若当前账号具备全局或项目管理员权限且确实需要通过 `vl.sh create-card` 创建 `MAINTENANCE` 维护卡修复已锁定的 `src/Targets/`、`src/<ModuleRoot>/Specs/`、`src/<ModuleRoot>/Impl/` 或 `OVERVIEW.md`，**必须先行向用户说明问题与方案并取得用户明确同意**，严禁私自创建维护卡篡改目标。
