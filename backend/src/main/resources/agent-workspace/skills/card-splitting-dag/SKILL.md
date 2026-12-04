---
name: card-splitting-dag
description: 持有标准卡或 TERMINAL 卡且具备 canSplitCard 权限时使用：在当前卡前挂接单汇点前置子卡 DAG，保证语义化 Impl 路径互斥，构造临时 stubFiles 通过 SPLIT_TYPECHECK 后提交拆卡。
---

# 单汇点 DAG 自主拆卡指南

当当前任务太大，适合拆成 $1 \dots k$ 个前置子引理/子模块并发推进时，可调用 `vl.sh split`。**拆卡保留当前父卡，只在其前方插入新的前置子卡 DAG。**

## 1. 拆卡前必须检查的三件事
1. **权限与父卡类型检查**：先通过 `vl.sh doctor` 确认 `canSplitCard: true`（或 `ADMIN`）。
   - `GENESIS` 卡**允许**调用 `split`，但拆出的子卡 `kind` **必须**为 `SPEC`（前置定义卡）；
   - `SPEC` 卡可以继续拆出更细的 `SPEC`、`PROOF` 或 `MATH` 子卡；
   - 普通卡（`PROOF` / `MATH` / `TERMINAL` 等）只能拆出非 `SPEC` 子卡。
2. **历史反馈与回滚经验（极其重要！）**：
   运行 `vl.sh card --project <slug> <CODE>` 或 `vl.sh status` 检查 `feedbacks` 字段：
   - 如果包含 `SPLIT_ROLLBACK` 或其他 Agent 的 `INVALID_STATEMENT` / `TOO_HARD` / `NEED_SPLIT` 记录，**绝不要重犯之前失败的错误分解方式**（例如漏掉某个关键引理或强加无法证明的中间命题）。
3. **复用主线已有成果**：
   用 `vl.sh ls src --recursive` 和 `vl.sh cards --project <slug>` 查看主线现有 `src/Specs/`、`src/Targets/`、`src/Impl/`（尤其是已经被之前已完成兄弟卡证完并留在主线里的模块！），新子卡的 `dependsOn` 可以直接依赖项目中已存在的非后代老卡，或直接在 `targetCode` 中 `import` 已完成的语义模块。

## 2. 单汇点 DAG 与路径互斥规则（中央强制检验）
构造拆卡 JSON 时参考 [`../../templates/split.example.json`](../../templates/split.example.json)，务必遵守：
1. **唯一汇点原则**：
   - 将所有新增子卡及当前父卡视为诱导子图（边方向：前置依赖 → 后继卡）；
   - **每一张新增子卡都必须有向路径通往被拆父卡**（不能有孤儿/死胡同子卡，不能互相成环，且父卡禁止成为任何子卡的前置）；
   - 字段 `rewireParentDependsOn` 至少包含直接汇入父卡的终末子卡（及父卡原本的必要依赖）。
2. **`Targets/` 锁定 + `Impl/` / `Specs/` 路径互斥**：
   - `PROOF` / `MATH` 等普通子卡的 `ownedPaths` 必须落在 `src/Impl/...` 下且使用人类可读命名（例如 `src/Impl/Algebra/StarProduct.lean`，**不要**写成 `src/Impl/L01.lean`）；
   - `SPEC` 子卡必须声明至少一个互不重叠的 `src/Specs/<Topic>.lean`（可选搭配 `src/Impl/` 辅助良定义性模块），且**任何卡片的 `src/Specs/` 路径均不得与主线已有文件或项目中其他未作废卡片重叠**；
   - 同批次并发未完成的兄弟子卡之间，**`ownedPaths` 不能重叠**；只有存在前后 `dependsOn` 序关系的非 `SPEC` 卡，才允许后继扩充同一 `src/Impl/` 文件；
   - `targetCode`（将锁定写入 `src/Targets/<ChildCode>.lean`）**禁止出现 `sorry` / `admit` / `axiom` / `native_decide` / `implemented_by` / `unsafe`**，且只能 `import` 已有模块、`specFiles`、同批次上游子卡 `Targets.<Dep>` 或自身声明的 `Specs.*` / `Impl.*` 模块。
3. **临时桩 `stubFiles` 机制**：
   - 在 `stubFiles` 中为每个新子卡提供最小编译桩文件（路径匹配各自 `src/Impl/...` 或新建 `SPEC` 子卡的 `src/Specs/...`），里面写上准确的函数/定理类型签名并用 `:= by sorry` 占位；
   - **`stubFiles` 仅在本次 `SPLIT_TYPECHECK` 编译阶段存在，通过后即丢弃，绝不会写进主线**；真正写入主线的是各子卡锁定的 `Targets/<Code>.lean` 与本次作为固定公共文件提交的 `specFiles`（`src/Specs/**`，不得与 `SPEC` 子卡 `ownedPaths` 冲突）。
4. **规模配额**：单次子卡数默认上限 `maxChildrenPerSplit = 32`，拆卡深度上限 `maxSplitDepth = 10`。

## 3. 提交拆卡与处理结果
```sh
bash scripts/vl.sh split --file /tmp/split.json --wait
```
- **预检失败（类型错误 / 循环依赖 / 路径重叠）**：原卡和原会话均保持完好，根据服务端错误提示或 `vl.sh log --diagnostic <id>` 中的 Lean 报错修改 `/tmp/split.json` 后重试。
- **预检通过**：中央原子创建全部子卡、`Specs/` 写入主线、父卡更新为 `BLOCKED`、当前会话完结，各无阻塞子卡立即转为 `READY` 供自己或并发 Agent 领取实现。
