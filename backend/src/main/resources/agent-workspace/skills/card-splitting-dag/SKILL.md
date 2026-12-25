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

## 2. 单汇点 DAG 与路径规则（模板 [`../../templates/split.example.json`](../../templates/split.example.json)）
- **唯一汇点**：每张新子卡必有向路径通往父卡（无孤儿、无环、不依赖父卡）；`rewireParentDependsOn` 列汇入父卡的终末子卡（后端自动保留父卡既有历史 `dependsOn`）。
- **路径所有权（`ownedPaths`）与并发互斥**：
  - `PROOF` 子卡须至少声明一条语义化 `src/<ModuleRoot>/Impl/` 路径（支持多 `.lean` 文件或目录前缀如 `src/<ModuleRoot>/Impl/Topology`，大子卡优先给目录前缀），不可写 `Specs/`；
  - `SPEC` 子卡须至少声明一条**精确到 `.lean` 文件**的独占 `src/<ModuleRoot>/Specs/<Topic>.lean`（不支持目录通配，主线不存在且不与其他卡 `Specs/` 重叠），可额外声明 `Impl/`；
  - `notes/<CODE>.tex` 自动附带，无需手写；
  - **并发互斥**：无祖先/后代关系的未完成卡，`Impl/` 路径不可重叠（含路径相等与目录包含）；受保护文件、`src/Targets/**`、`OVERVIEW.md`、`docs/**` 与 `.` 开头路径在 `vl.sh write` 中永不可写。
- **契约与临时桩**：
  - `targetCode` 与 `specFiles` 严禁任何禁用词；
  - **`Specs/`、`Impl/` 与 `stubFiles` 严禁 `import Targets` / `Targets.*`**（子卡间复用请直接 `import <ModuleRoot>.Impl.<Mod>`）；
  - `stubFiles` 提供带 `:= by sorry` 的临时桩，仅用于 `SPLIT_TYPECHECK`，通过后丢弃不入主线。
- **配额**：默认单次 ≤ 32 子卡、最大深度 10。

## 3. 提交与收尾
将拆卡 JSON 写入 `sessions/<SID>/split.json`：
```sh
bash scripts/vl.sh split --session <SID> --file sessions/<SID>/split.json --wait
```
失败按日志（完整日志已存 `sessions/<SID>/job-<jobId>.log`）修正重提；`PASSED` 后**立刻向用户汇报拆卡结构并停止，严禁自领子卡**。
