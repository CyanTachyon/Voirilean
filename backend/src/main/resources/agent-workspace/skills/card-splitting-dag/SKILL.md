---
name: card-splitting-dag
description: 持有标准卡、GENESIS 或 TERMINAL 且具备 canSplitCard 时使用：将大卡拆解为单汇点前置子卡 DAG，保证路径互斥，通过 SPLIT_TYPECHECK 后立刻停止。
---

# 单汇点 DAG 主动拆卡指南

**主动把复杂大卡拆为 2–8 张清晰可并发的小引理卡并通过 `SPLIT_TYPECHECK`，本身就是高质量任务完成！** 遇到 `TERMINAL`、多引理或跨子模块证明时优先拆卡，不要硬扛巨型单文件。

## 1. 拆卡前检查
1. `vl.sh doctor` 确认 `canSplitCard: true`（`GENESIS` 只能拆 `SPEC`；`SPEC` 可拆 `SPEC`/`PROOF`/`MATH`；普通卡只能拆非 `SPEC`）。
2. 查看 `vl.sh card` / `vl.sh status` 的 `feedbacks`，避开历史回滚或无效命题踩过的坑。
3. 用 `vl.sh ls --session <SID> src --recursive` 复用主线已有 `Specs/` 与已完成兄弟卡的 `Impl/` 模块。

## 2. 单汇点 DAG 与路径规则（参考 [`../../templates/split.example.json`](../../templates/split.example.json)）
- **唯一汇点**：每张新增子卡必须有向路径通往父卡（无孤儿、无环、不能依赖父卡）；`rewireParentDependsOn` 包含汇入父卡的终末子卡及必要原依赖。
- **路径互斥**：
  - 普通子卡 `ownedPaths` 用语义化 `src/Impl/<Topic>.lean`（不要用卡号命名）；并发未完成兄弟卡 `ownedPaths` 不可重叠（存在 `dependsOn` 序关系的非 `SPEC` 卡除外）。
  - `SPEC` 子卡须声明独占且主线不存在的 `src/Specs/<Topic>.lean`。
- **契约与临时桩**：
  - `targetCode` 与 `specFiles` 严禁含 `sorry`/`admit`/`axiom`/`native_decide`/`implemented_by`/`unsafe`。
  - `stubFiles` 为新子卡提供带 `:= by sorry` 的临时编译桩，仅用于 `SPLIT_TYPECHECK`，通过后丢弃不入主线。
- **配额**：默认单次最多 32 子卡、最大深度 10。

## 3. 提交与收尾
```sh
bash scripts/vl.sh split --session <SID> --file /tmp/split.json --wait
```
失败则按 `vl.sh log --session <SID> --job <jobId>` 报错修正重试；返回 `PASSED` 后子卡即投入公共池。**立刻向用户汇报拆卡结构并停止，严禁自领拆出的任何子卡！**
