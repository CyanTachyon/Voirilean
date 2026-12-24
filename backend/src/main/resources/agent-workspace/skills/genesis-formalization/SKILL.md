---
name: genesis-formalization
description: 领取 GENESIS 创世卡时使用：规划纵向里程碑切片 (MILESTONE)、公共定义 (SPEC) 或最终终极目标 (TERMINAL)，通过 split / submit-terminal 后立刻停止。
---

# GENESIS 创世卡工作指南

`GENESIS` 禁止调用普通 `finish`，职责是忠实形式化项目总目标并推进至 `TERMINAL`：
- **路径 A（小型项目：直接提交 `TERMINAL`）**：定义适中、可一步到位时，直接写 `specFiles` + `targetCode` 并调用 `submit-terminal`。
- **路径 B（中大型项目强烈推荐：纵向里程碑切片 `MILESTONE`）**：用 `vl.sh split` 拆出 1 个或多个 `kind = "MILESTONE"` 阶段验收卡（以及少量必要前置 `SPEC` 或内联 `specFiles`，模板 [`../../templates/genesis-split-milestone.example.json`](../../templates/genesis-split-milestone.example.json)），每片自带可独立验收的阶段性核心定理 `Targets/M01.lean`；`MILESTONE` 通过 `SPLIT_TYPECHECK` 后**免人工审批**直接进入任务池，且完成后项目保持 `ACTIVE`；当本波里程碑全部 `COMPLETED` 后 `GENESIS` 自动恢复 `READY`，由后续新会话检视真实已证代码，滚动开启下一波 `MILESTONE` 或最终 `submit-terminal`（自动关联全部已完成 `MILESTONE`）。
- **路径 C（纯前置 `SPEC` 拆卡）**：仅在极少数确实需要先建立公共基础定义时使用（模板 [`../../templates/genesis-split-spec.example.json`](../../templates/genesis-split-spec.example.json)）。

## 1. 核对完整数学命题并严格对齐论文（严禁弱化或另起炉灶）
先读 [`../literature-aligned-planning/SKILL.md`](../literature-aligned-planning/SKILL.md)：读 `OVERVIEW.md`，用 `vl.sh deps` / `vl.sh search` 查阅上游项目依赖（如有）的 `.deps/<upstream-slug>/` 导出定义，并用 `vl.sh docs` / `vl.sh download` 核对 `docs/` 与 `docs/shared/` 中的论文原文（若尚未收录相关论文，先上网检索并用 `vl.sh doc-upload` 上传至 `docs/shared/`），确保 `src/<ModuleRoot>/Specs/*.lean` 中的核心定义、归一化因子、参数范围与论文严格一致，未遗漏前提假设、未把存在量词/结构等式替换为平凡命题、也不要另造与论文路线脱节的替代定义。若发现需依赖其他已有项目但尚未配置，可随时运行 `vl.sh request-dep` 向管理员提交依赖申请。

## 2. 路径 A：`submit-terminal`
参考 [`../../templates/submit-terminal.example.json`](../../templates/submit-terminal.example.json)（将模板中的 `MyProject` 替换为 `start` 返回的 `moduleRoot`）：
- `ownedPaths`：为 `TERMINAL` 分配语义化 `src/<ModuleRoot>/Impl/...` 路径（可为一个或多个 `.lean` 文件，或整个 `src/<ModuleRoot>/Impl/<Topic>` 目录前缀；`notes/TERMINAL.tex` 由服务端自动附带）；
- `specFiles`：`src/<ModuleRoot>/Specs/*.lean`（**严禁 `sorry`/`axiom` 等禁用词，严禁 `import Targets.*`**）；
- `stubFiles`：仅在类型预检阶段存在的 `src/<ModuleRoot>/Impl/...` 占位桩（允许 `sorry`，**严禁 `import Targets.*`**，**绝不进入主线**）；
- `targetCode`：`src/Targets/TERMINAL.lean` 最终锁定契约（**严禁禁用词**）；
- `review`：说明与 `OVERVIEW.md`/论文的一致性。

（请将待提交 JSON 文件写入 `start` 自动创建的 `sessions/<SID>/` 目录中，不要写入 `/tmp`。）
```sh
bash scripts/vl.sh submit-terminal --session <SID> --file sessions/<SID>/terminal.json --wait
```
失败按 Lean 报错修改重提；`PASSED` 即完成 `GENESIS` 并创建 `TERMINAL`。**立刻汇报并停止，严禁等待审批或自己领取 `TERMINAL`！**

## 3. 路径 B / C：`GENESIS` 拆出 `MILESTONE` 或 `SPEC` 子卡
- 子卡 `kind` 可为 `"MILESTONE"`（推荐）或 `"SPEC"`，两者可混拆（例如先 1 张公共 `SPEC`，再拆 1 个或多个依赖它的 `MILESTONE`，`rewireParentDependsOn` 指向本波终末里程碑）：
  - `MILESTONE` 须声明至少一条 `src/<ModuleRoot>/Impl/` 下的文件或目录前缀（`notes/<CODE>.tex` 自动附带），内部可再拆出局部 `SPEC` 与 `PROOF`；并发兄弟里程碑之间失败回退互相隔离，不会误杀正在推进的其他里程碑；
  - `SPEC` 须至少声明一条精确到 `.lean` 文件、互不重叠且不在主线的 `src/<ModuleRoot>/Specs/<Topic>.lean`（`Specs/` 不支持目录通配，可额外搭配 `Impl/` 路径），并附无 `sorry` 的接口 `targetCode`。
- **工程实践软建议**：
  - 尽量按「小步 `SPEC` + 立刻由 `MILESTONE`/`PROOF` 消费」的节奏纵向推进，避免在尚未验证定义可用性前一次性拆出大批无人消费的悬空 `SPEC`；
  - 并发启动多个独立里程碑 `[M03, M04]` 时，优先把各自专属的复杂定义留在里程碑内部再拆局部 `SPEC`，减少跨分支耦合；
  - 编写 `SPEC` 的 `targetCode` 时尽量附带具体非平凡构造性实例（防空真）与关键性质断言（防退化），避免仅写几行 `rfl`。
- `stubFiles` 可临时放置对应 `src/<ModuleRoot>/Specs/*.lean` 或 `src/<ModuleRoot>/Impl/*.lean` 占位桩（仅用于 `SPLIT_TYPECHECK`，严禁 `import Targets.*`，不入主线）。
- `vl.sh split --session <SID> --file sessions/<SID>/genesis-split.json --wait` 返回 `PASSED` 后**立刻汇报并停止，严禁自领拆出的任何子卡**。
