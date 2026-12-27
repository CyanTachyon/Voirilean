---
name: card-splitting-dag
description: 持有标准卡、MILESTONE、GENESIS 或 TERMINAL 时使用：将大卡拆解为单汇点前置子卡 DAG，保证路径互斥，通过 SPLIT_TYPECHECK 后立刻停止。
---

# 单汇点 DAG 主动拆卡指南

**主动把复杂大卡拆为 2–8 张清晰可并发的小引理卡并通过 `SPLIT_TYPECHECK` 是一等高质量完成！** 遇 `TERMINAL`、`MILESTONE` 或多引理大卡优先拆卡。

## 1. 拆卡前检查
1. **严格论文对齐**：先按 [`../literature-aligned-planning/SKILL.md`](../literature-aligned-planning/SKILL.md) 对齐 `docs/` 与 `docs/shared/` 中的论文引理结构与全部前提假设（标注论文与定理编号，绝不拆出过强或缺失前提的子引理）。
2. **允许拆出的子卡类型**：`GENESIS` → `MILESTONE`/`SPEC`；`MILESTONE`/`SPEC` → `SPEC`/`PROOF`；`TERMINAL`/`PROOF` → `PROOF`；`MAINTENANCE` 不可拆。`MILESTONE` 失败回退采用单里程碑隔离语义，仅回退自身子拆卡并级联取消仅服务该里程碑的未完成前置卡，不误杀兄弟里程碑。
3. **复用历史与已有代码**：查 `vl.sh card <CODE>` / `vl.sh status` 的 `feedbacks`（尤其 `ROLLBACK_NOTICE`）与 `ERROR`/`CANCELED` 历史子卡（可 `vl.sh doc src/Targets/<子卡CODE>.lean` 查反例防踩重坑）；用 `vl.sh ls --session <SID> src --recursive`、`.deps` 与 `vl.sh search` 复用已有模块。

## 2. 拆卡拓扑、路径与 Proof-Carrying 规则（模板 [`../../templates/split.example.json`](../../templates/split.example.json)）

先用 `vl.sh projects --json` 确认当前项目的 `config.experimentalFeatures` 策略：

### A. 项目开启 `experimentalFeatures = true`（Proof-Carrying 平铺直拆与机器证伪模式）
适用范围：父卡非 `GENESIS`/`SPEC`/`MAINTENANCE`、有锁定 `targetCode`、拆出纯 `PROOF` 子卡且父卡无未完成 `SPEC` 前置依赖。
- **强制一级平铺直拆（禁止新子卡互依）**：同次拆出的新 `PROOF` 子卡之间**严禁**互相 `dependsOn`（允许依赖项目中**已存在的历史卡 / SPEC 卡**）；`rewireParentDependsOn` **必须包含本次拆出的全部直接子卡**。
- **共享引理 / 菱形依赖写法（假设提升 + `specFiles` 打包 `HBundle`）**：若多个子卡需共用中间引理 `H`，将共享命题打包为本次不可变 `specFiles` 中的结构体（如 `structure HBundle : Prop where ...`），拆出彼此独立的 `H`（证 `HBundle`）、`L`（带参数 `(hb : HBundle)`）、`R`（带参数 `(hb : HBundle)`），并在父卡 `reductionFiles` 中用 `h` 实例化 `l h`、`r h` 拼出父卡——三卡立刻并行 `READY` 且全边受内核验证。
- **必带 `reductionFiles`（无 `sorry`）**：包含父卡 `ownedPaths` 下的归约证明（`src/<ModuleRoot>/Impl/*.lean`，严禁 `sorry`/禁用词、不可与子卡路径重叠）及（若 `requireCardNotes=true`）非空 `notes/<Parent>.tex`。
- **严禁临时桩定义走私与套壳子卡**：
  - `stubFiles` 预检后即丢弃，**严禁**在 `stubFiles` 中定义任何无 `sorry` 的命题别名（如 `def Statement : Prop := ...`）、辅助 `def`/`structure` 或辅助引理供 `Targets.<Child>` 类型或 `reductionFiles` 引用——共享定义必须放不可变 `specFiles`，或把命题直接写进 `Targets.<Child>.lean`；
  - 父卡自身的 `reductionFiles` + 自动多米诺就是装配层，**严禁**再拆出与父卡目标类型 `isDefEq` 等价的纯装配汇点子卡（内核审计会直接拒绝）；
  - `SPLIT_TYPECHECK` 以 Lean 4 内核 `trustLevel := 0`（`SplitReductionAudit.lean`）验证 `Targets.<Parent>` 仅依赖合法公理与已绑定子卡/前置卡 `Targets.*` 契约且类型 `isDefEq` 的 `sorry` 桩。
- **自动多米诺与失败兜底**：全部子卡与父卡依赖 `COMPLETED` 且无路径/维护卡锁冲突时，平台自动为父卡触发标准 `ACCEPTANCE`；若自动验收失败，父卡自动退回 `READY` 并在 `vl.sh card <CODE>` 的 `splitReductionDraft` 中保留归约证明草稿供人工续修。
- **规划型拆卡豁免**：`GENESIS`、`SPEC`、含 `SPEC`/`MILESTONE` 子卡或父卡存在未完成 `SPEC` 前置依赖的拆卡不受平铺与归约强制约束，仍可拆多层单汇点 DAG。

### B. 项目未开启 `experimentalFeatures = false`（传统单汇点 DAG 模式）
- 允许同次新子卡间组成多层无环单汇点 DAG（每张新子卡必有向路径通往父卡，`rewireParentDependsOn` 列终末汇点子卡，后端自动保留父卡既有历史 `dependsOn`）；`reductionFiles` 可选（自愿提供时同样触发完整内核审计与自动多米诺）。

### C. 通用路径所有权（`ownedPaths`）与契约红线
- `PROOF` 子卡须至少声明一条语义化 `src/<ModuleRoot>/Impl/` 路径（支持多 `.lean` 文件或目录前缀如 `src/<ModuleRoot>/Impl/Topology`，大子卡优先给目录前缀），不可写 `Specs/`；
- `SPEC` 子卡须至少声明一条**精确到 `.lean` 文件**的独占 `src/<ModuleRoot>/Specs/<Topic>.lean`（不支持目录通配，主线不存在且不与其他卡 `Specs/` 重叠），可额外声明 `Impl/`；核心 `SPEC` 谓词/结构体应在同文件或 `targetCode` 中附带无 `sorry` 的**正反双见证**（正例 `∃ x, P x` 防空真 + 否定例 `∃ x, ¬ P x` 防恒真水壳）；
- `notes/<CODE>.tex` 自动附带，无需手写；
- **并发互斥**：无祖先/后代关系的未完成卡，`Impl/` 路径不可重叠（含路径相等与目录包含）；受保护文件、`src/Targets/**`、`OVERVIEW.md`、`docs/**` 与 `.` 开头路径在 `vl.sh write` 中永不可写；
- `targetCode` 与 `specFiles` 严禁任何禁用词；**`Specs/`、`Impl/` 与 `stubFiles` 严禁 `import Targets` / `Targets.*`**；`stubFiles` 仅用于 `SPLIT_TYPECHECK`，通过后丢弃不入主线；默认配额单次 ≤ 32 子卡、最大深度 10。

## 3. 提交与收尾
将拆卡 JSON 写入 `sessions/<SID>/split.json`：
```sh
bash scripts/vl.sh split --session <SID> --file sessions/<SID>/split.json --wait
```
失败按日志（完整日志已存 `sessions/<SID>/job-<jobId>.log`）修正重提；`PASSED` 后**立刻向用户汇报拆卡结构并停止，严禁自领子卡**。
