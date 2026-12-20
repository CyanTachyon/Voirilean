---
name: genesis-formalization
description: 领取 GENESIS 创世卡时使用：无弱化形式化公共定义 (src/<ModuleRoot>/Specs/*.lean) 与终极目标 (src/Targets/TERMINAL.lean)，提交 submit-terminal 或拆出 SPEC 子卡后立刻停止。
---

# GENESIS 创世卡工作指南

`GENESIS` 禁止调用普通 `finish`，职责是忠实形式化项目总目标并交付 `TERMINAL`：
- **路径 A（直接提交）**：定义适中时直接写 `specFiles` + `targetCode` 并调用 `submit-terminal`。
- **路径 B（拆 `SPEC` 前置卡）**：当公共定义庞大或需要良定义性证明时，先用 `vl.sh split` 拆出 `kind = "SPEC"` 前置子卡 DAG（模板 [`../../templates/genesis-split-spec.example.json`](../../templates/genesis-split-spec.example.json)），待他人完成后由后续新会话再领 `GENESIS` 提交 `TERMINAL`。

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

## 3. 路径 B：`GENESIS` 拆出 `SPEC` 前置卡
- 子卡 `kind` 必须为 `"SPEC"`，每张须至少声明一条精确到 `.lean` 文件、互不重叠且不在主线的 `src/<ModuleRoot>/Specs/<Topic>.lean`（可列多个 `.lean` 文件，但 `Specs/` 不支持目录通配；可额外搭配 `src/<ModuleRoot>/Impl/` 下的单文件、多文件或目录前缀，`notes/<CODE>.tex` 自动附带），并附无 `sorry` 的接口 `targetCode`；
- `stubFiles` 可临时放置对应 `src/<ModuleRoot>/Specs/*.lean` 或 `src/<ModuleRoot>/Impl/*.lean` 占位桩（仅用于 `SPLIT_TYPECHECK`，严禁 `import Targets.*`，不入主线）。
- `vl.sh split --session <SID> --file sessions/<SID>/genesis-split.json --wait` 返回 `PASSED` 后**立刻汇报并停止，严禁自领 `SPEC` 子卡**。
