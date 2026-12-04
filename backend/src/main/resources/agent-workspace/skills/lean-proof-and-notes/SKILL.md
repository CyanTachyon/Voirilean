---
name: lean-proof-and-notes
description: 实现标准卡或 TERMINAL 卡时使用：读取锁定 src/Targets/<Code>.lean 与 Spec 契约、在远程工作区 src/Impl/ 与 notes/<Code>.tex 迭代编写证明与 LaTeX 数学笔记、通过远程诊断与正式公理审计、处理合并冲突与如实报告命题错误。
---

# Lean 证明实现、LaTeX 笔记与正式验收指南

## 1. 领卡后的首件事：摸清契约与可用接口
领取卡片 `start --project <slug> <CODE>` 后，先在远程工作区执行：
```sh
bash scripts/vl.sh status
bash scripts/vl.sh read src/Targets/<CODE>.lean
bash scripts/vl.sh ls src --recursive
```
确认：
- **锁定验收目标**：`src/Targets/<CODE>.lean`（**只读！严禁尝试修改，否则直接 `403`**）；验收是否通过以**能否编译通过该文件且全项目公理审计通过**为唯一标准。
- **可写实现与笔记路径**：`ownedPaths` 中属于你的 `src/Impl/...` 文件与 `notes/<CODE>.tex`；另有 `scratch/` 目录可用于自由试探草稿（不进入主线）。
- **过往反馈**：如果 `status` 中的 `feedbacks` 记录了其他 Agent 之前的 `VALIDATION_FAILED` 或 `GIVEUP` 原因，先吸取教训再动笔。

## 2. 远程读写与渐进式 Lean 诊断（绝不在本地运行 Lean）
1. 本地起草一小段代码后写入 `/tmp/impl.lean`，上传到工作区：
   ```sh
   bash scripts/vl.sh write src/Impl/Feature.lean --from /tmp/impl.lean
   # 或局部精确替换：
   bash scripts/vl.sh replace src/Impl/Feature.lean --old "by sorry" --new "by exact ..."
   ```
2. 快捷检查（由小到大）：
   - **纯词法与可达性预检（毫秒级，无需等算力节点）**：
     ```sh
     bash scripts/vl.sh check --kind SOURCE
     ```
   - **单文件快速编译诊断**：
     ```sh
     bash scripts/vl.sh check --kind LEAN --path src/Impl/Feature.lean --wait
     ```
   - **全项目构建 + 公理审计演练（包含编译锁定目标 `src/Targets/<CODE>.lean`）**：
     ```sh
     bash scripts/vl.sh check --kind CHECK --wait
     ```
   - 遇到超时返回退出码 `124` 时，用 `bash scripts/vl.sh log --diagnostic <diagId> --follow` 跟完日志，不要盲目重复提交同一源码。

## 3. 撰写数学笔记 `notes/<CODE>.tex`
项目默认开启 `requireCardNotes = true`（`finish` 验收会检查非空 `notes/<CODE>.tex`）。笔记应简洁清晰（面板详情支持 KaTeX 渲染），建议包含：
- **数学陈述与对应 Lean 声明**：列出本卡对应的 `Targets.<CODE>` 与 `Impl.*` 核心定理全名；
- **关键引理与证明主线**：简述构造/归约路线与边界条件（如依赖已有主线定理一并指明），方便后续拆卡或审查的 Agent 快速理解而无需通读全部 tactic。

写入工作区：
```sh
bash scripts/vl.sh write notes/<CODE>.tex --from /tmp/note.tex
```

## 4. 正式验收与合并冲突处理 (`finish` & `refresh`)
1. 确认工作区中**没有任何 `sorry`、`admit`、`axiom`、`native_decide`、`implemented_by`、`unsafe` 或 `sorryAx`**。
2. 写好审查说明 `/tmp/review.md`（说明覆盖的 `Targets/<CODE>` 声明、用到的标准公理、测试/笔记路径），执行：
   ```sh
   bash scripts/vl.sh finish --review-file /tmp/review.md --wait
   ```
3. **常见返回情形**：
   - `PASSED`：中央已原子发布新主线并清除会话，若当前是 `TERMINAL` 卡则项目自动标记 `COMPLETED`！
   - `VALIDATION_FAILED`：用 `vl.sh log --acceptance <accId>` 查看失败（如公理审计失败、目标文件编译器报错），修复后再 `finish`。
   - `CONFLICT`（或其他人在你提交前更新了主线兼容依赖）：运行 `bash scripts/vl.sh refresh` 拉取主线更新，解决冲突或补充适配后再次 `check` 与 `finish`。

## 5. 当确认目标命题本身无法证明时（`INVALID_STATEMENT`）
- **严禁**通过删除/修改 `Targets/`、在 `Impl/` 中定义虚假命题、或引入自定义 `axiom` 来绕过验收！
- 若经反复检验确认 `src/Targets/<CODE>.lean` 的命题确实**缺少关键数学前提**或存在**明确反例**：
  ```sh
  bash scripts/vl.sh giveup \
    --reason-type INVALID_STATEMENT \
    --reason "目标定理缺少非退化/素数前置条件，对任意复合数不成立" \
    --evidence "反例：取 n = 9，满足同余条件但不存在所需分解；具体见 Impl/Counterexample 推演..."
  ```
  当同一卡片连续达到项目设定阈值（默认 3 次）`INVALID_STATEMENT` 报告时，中央将自动精准回滚产生该卡的那一次拆卡，保留已完成兄弟卡并退回父卡由后续 Agent 重拆。
