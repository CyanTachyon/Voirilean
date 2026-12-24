---
name: card-splitting-dag
description: 持有标准卡、GENESIS 或 TERMINAL 时使用：将大卡拆解为单汇点前置子卡 DAG，保证路径互斥，通过 SPLIT_TYPECHECK 后立刻停止。
---

# 单汇点 DAG 主动拆卡指南

**主动把复杂大卡拆为 2–8 张清晰可并发的小引理卡并通过 `SPLIT_TYPECHECK`，本身就是高质量任务完成！** 遇到 `TERMINAL`、多引理或跨子模块证明时优先拆卡，不要硬扛巨型单文件。

## 1. 拆卡前检查
1. **先读 [`../literature-aligned-planning/SKILL.md`](../literature-aligned-planning/SKILL.md)，严格对齐论文路线（最高优先级）**：
   - 先检查 `docs/` 与 `docs/shared/` 已有论文；若相关论文已在其中，**拆卡 DAG、子卡划分与每条引理的定义/假设必须严格按论文路线对齐**（标注对应论文与定理/引理编号），**严禁凭空自行规划冲突路线或拆出比论文中更强、缺失前提假设的子引理**；
   - 若 `docs/` 与 `docs/shared/` 尚无相关论文，先上网检索公开权威论文并用 `vl.sh doc-upload` 上传至 `docs/shared/`，再严格按该论文拆卡；**只有穷尽检索仍找不到任何现有参考时，才允许自行设计证明路线**。
2. 明确当前卡片允许拆出的子卡类型（所有协作者均可拆卡：`GENESIS` 可拆 `MILESTONE` / `SPEC`；`MILESTONE` 与 `SPEC` 可拆 `SPEC` / `PROOF`；`TERMINAL` 与 `PROOF` 只允许拆 `PROOF`；`MAINTENANCE` 不可拆）。注意：`MILESTONE` 的失败回退（达到 `INVALID_STATEMENT` 阈值或管理员标记）采用单里程碑隔离语义，仅回退自身子拆卡并级联取消仅服务该里程碑的未完成前置卡，绝不误杀并发兄弟里程碑。
3. 查看 `vl.sh card <CODE>` / `vl.sh status` 的 `feedbacks`（特别是 `ROLLBACK_NOTICE`）以及 `dependsOn` 中标记为 `ERROR` / `CANCELED` 的历史失败子卡——可用 `vl.sh card <子卡CODE>` 或 `vl.sh doc src/Targets/<子卡CODE>.lean` 查阅其完整目标契约与 `INVALID_STATEMENT` 反例，避免重复拆出已证伪的不可实现子卡。
4. 用 `vl.sh ls --session <SID> src --recursive`、`vl.sh ls --session <SID> .deps --recursive` 与 `vl.sh search --project <slug> <query>` 复用主线已有 `<ModuleRoot>.Specs.*`、已完成兄弟卡的 `<ModuleRoot>.Impl.*` 以及上游项目依赖导出的模块。

## 2. 单汇点 DAG 与路径规则（参考 [`../../templates/split.example.json`](../../templates/split.example.json)，替换 `MyProject` 为当前项目 `moduleRoot`）
- **唯一汇点**：每张新增子卡必须有向路径通往父卡（无孤儿、无环、不能依赖父卡）；`rewireParentDependsOn` 包含汇入父卡的终末子卡（后端会自动保留父卡既有的 `dependsOn`，含历史已完成与 `ERROR`/`CANCELED` 拆卡子卡，二次拆卡不会断开原有连接）。
- **路径所有权（`ownedPaths`）与互斥规则**：
  - `ownedPaths` 是路径列表，**不限于单个文件**：既可列多个具体 `.lean` 文件（如 `["src/<ModuleRoot>/Impl/Topo/A.lean", "src/<ModuleRoot>/Impl/Topo/B.lean"]`），也可对 `src/<ModuleRoot>/Impl/` 使用**目录前缀**（如 `["src/<ModuleRoot>/Impl/Topology"]` 或 `["src/<ModuleRoot>/Impl/Topology/"]`；以 `/` 结尾或不以 `.lean`/`.tex`/`.md` 结尾即按目录前缀匹配，领卡者可在该目录下自由新建和编辑任意层级的 `.lean` 子模块）。对于需要拆出辅助子模块的较大子卡，建议优先分配专属子目录而非强塞进单文件。
  - 普通 `PROOF` 子卡须至少声明一条 `src/<ModuleRoot>/Impl/` 下的语义化路径（不要用卡号命名），不可写 `src/<ModuleRoot>/Specs/`。
  - `SPEC` 子卡须至少声明一条**精确到 `.lean` 文件**的独占路径（`src/<ModuleRoot>/Specs/<Topic>.lean`，支持列多个 `.lean` 文件，**不可**使用目录通配；且主线不存在、不与其他任何卡的 `Specs/` 重叠），同时可额外声明 `src/<ModuleRoot>/Impl/` 下的文件或目录前缀。
  - `notes/<CODE>.tex` 由后端自动追加到 `ownedPaths`，拆卡时无需手写。
  - **并发重叠判定**：两张没有 `dependsOn` 祖先/后代关系的未完成卡，`src/<ModuleRoot>/Impl/` 路径不可重叠——重叠同时包含**路径相等**与**目录包含**（例如 `src/<ModuleRoot>/Impl/Topo` 与 `src/<ModuleRoot>/Impl/Topo/A.lean` 视为重叠）；`Impl/` 与 `Specs/` 内实际写入时均仅允许合法 `.lean` 文件，受保护文件（含 `src/<ModuleRoot>.lean`）、`src/Targets/**`、`OVERVIEW.md`、`docs/**` 与 `.` 开头路径（含 `.deps/`）在会话工作区 `vl.sh write` 中永不可写（上传共享论文/参考资料请改用 `vl.sh doc-upload` / `vl.sh doc-write` 写入 `docs/shared/`）。
- **契约与临时桩（严禁反向引用 `Targets.*`）**：
  - `targetCode` 与 `specFiles` 严禁含 `sorry`/`admit`/`axiom`/`native_decide`/`implemented_by`/`unsafe`。
  - **`Specs/` 与 `Impl/`（含所有 `stubFiles`）严禁 `import Targets` 或 `import Targets.*`！** 子卡 L02 如需复用 L01 的引理，请直接 `import <ModuleRoot>.Impl.L01Module`，不要引用 `Targets.L01`。
  - `stubFiles` 为新子卡提供带 `:= by sorry` 的临时编译桩，仅用于 `SPLIT_TYPECHECK`，通过后丢弃不入主线。
- **配额**：默认单次最多 32 子卡、最大深度 10。

## 3. 提交与收尾
将拆卡 JSON 写入 `start` 自动创建的 `sessions/<SID>/` 目录（不要写入 `/tmp`）：
```sh
bash scripts/vl.sh split --session <SID> --file sessions/<SID>/split.json --wait
```
失败则按 `vl.sh log --session <SID> --job <jobId>` 报错修正重试；返回 `PASSED` 后子卡即投入公共池。**立刻向用户汇报拆卡结构并停止，严禁自领拆出的任何子卡！**
