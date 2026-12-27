---
name: genesis-formalization
description: 领取 GENESIS 创世卡时使用：规划纵向里程碑切片 (MILESTONE)、公共定义 (SPEC) 或最终终极目标 (TERMINAL)，通过 split / submit-terminal 后立刻停止。
---

# GENESIS 创世卡工作指南

`GENESIS` 禁止调用普通 `finish`，职责是忠实形式化项目总目标并推进至 `TERMINAL`：
- **路径 A（小型项目：直接 `submit-terminal`）**：定义适中、可一步到位时，直接写 `specFiles` + `targetCode` 提交 `TERMINAL`。
- **路径 B（中大型项目推荐：纵向里程碑切片 `MILESTONE`）**：用 `vl.sh split` 拆出 1+ 个 `kind = "MILESTONE"` 阶段验收卡（可混少量前置 `SPEC` 或内联 `specFiles`，见 [`../../templates/genesis-split-milestone.example.json`](../../templates/genesis-split-milestone.example.json)），每片自带独立阶段定理 `Targets/M01.lean`；`MILESTONE` 预检通过后**免人工审批**直接入池且完成后项目保持 `ACTIVE`，本波全部 `COMPLETED` 后 `GENESIS` 自动恢复 `READY`，由新会话滚动开启下一波 `MILESTONE` 或最终 `submit-terminal`。
- **路径 C（纯前置 `SPEC` 拆卡）**：仅在确需先立公共基础定义时使用（见 [`../../templates/genesis-split-spec.example.json`](../../templates/genesis-split-spec.example.json)）。

## 1. 核对目标与论文对齐
先按 [`../literature-aligned-planning/SKILL.md`](../literature-aligned-planning/SKILL.md) 核对 `OVERVIEW.md`、`docs/`（含 `docs/shared/`）及上游依赖 `.deps/<upstream-slug>/`（`vl.sh deps` / `vl.sh search`；缺上游依赖可用 `vl.sh request-dep`），确保 `Specs/` 定义与论文严格一致、不弱化命题、不遗漏假设。

## 2. 路径 A：`submit-terminal`
参考 [`../../templates/submit-terminal.example.json`](../../templates/submit-terminal.example.json)（替换 `MyProject` 为 `start` 返回的 `moduleRoot`），写入 `sessions/<SID>/terminal.json`：
- `ownedPaths`：语义化 `src/<ModuleRoot>/Impl/...` 文件或目录前缀（`notes/TERMINAL.tex` 自动附带）；
- `specFiles`：`src/<ModuleRoot>/Specs/*.lean`（禁禁用词、禁 `import Targets.*`）；
- `stubFiles`：仅预检用的 `src/<ModuleRoot>/Impl/...` 占位桩（允许 `sorry`，禁 `import Targets.*`，不入主线）；
- `targetCode`：`src/Targets/TERMINAL.lean` 锁定契约（禁禁用词）；`review`：说明与 `OVERVIEW.md`/论文一致性。

```sh
bash scripts/vl.sh submit-terminal --session <SID> --file sessions/<SID>/terminal.json --wait
```
`PASSED` 后**立刻汇报并停止，严禁等待审批或自领 `TERMINAL`**。

## 3. 路径 B / C：`GENESIS` 拆出 `MILESTONE` / `SPEC`
- 可混拆 `"MILESTONE"` 与 `"SPEC"`，`rewireParentDependsOn` 指向本波终末子卡：
  - `MILESTONE`：至少声明一条 `src/<ModuleRoot>/Impl/` 文件或目录前缀，内部可再拆局部 `SPEC` 与 `PROOF`；并发兄弟里程碑之间失败回退互相隔离；
  - `SPEC`：至少声明一条精确到 `.lean` 文件、互不重叠且不在主线的 `src/<ModuleRoot>/Specs/<Topic>.lean`（不支持目录通配，可搭 `Impl/`），并附无 `sorry` 的 `targetCode`。
- **工程建议与 `SPEC` 正反双见证**：小步 `SPEC` + 立刻由 `MILESTONE`/`PROOF` 消费，避免大批悬空 `SPEC`；并发多里程碑优先把专属定义留在里程碑内部再拆局部 `SPEC`。为防止定义写成空集（空真）或恒真水壳，每条核心 `SPEC` 谓词/结构体应在同文件或 `targetCode` 中给出无 `sorry` 的**正反双见证**：① **正例见证**（`example : ∃ x, MySpec x` 证明定义非空）；② **非平凡否定见证**（`example : ∃ x, ¬ MySpec x` 证明不是退化恒真壳）。
- `stubFiles` 可临时放置新建 `Specs/*.lean` 或 `Impl/*.lean` 桩（禁 `import Targets.*`，不入主线）。
- `bash scripts/vl.sh split --session <SID> --file sessions/<SID>/genesis-split.json --wait` 返回 `PASSED` 后**立刻汇报并停止，严禁自领子卡**。
