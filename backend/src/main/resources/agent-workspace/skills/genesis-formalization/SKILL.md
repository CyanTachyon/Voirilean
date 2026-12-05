---
name: genesis-formalization
description: 领取 GENESIS 创世卡时使用：完整阅读项目 OVERVIEW.md 与 docs/ 论文（含下载 PDF），无弱化地形式化公共定义 (src/Specs/*.lean) 与终极验收目标 (src/Targets/TERMINAL.lean)，提交 submit-terminal 或拆出 SPEC 子卡后立刻结束本次任务。
---

# GENESIS 创世卡工作指南

`GENESIS` 是每个项目创建时自动生成的唯一创世初始卡。它**没有**自己的 `Targets/` 验收文件，职责是：**忠实形式化项目总目标并提交 `TERMINAL` 终极卡**（禁止对 `GENESIS` 调用普通 `finish`）：
- **路径 A（简单/中等论文）**：定义简单时，直接在 `GENESIS` 会话内写好 `specFiles` 与 `targetCode`，调用 `submit-terminal` 提交 `TERMINAL`。
- **路径 B（复杂论文 / 分层定义）**：当目标命题依赖大量前置数学定义或需要**良定义性证明（well-definedness）**时，应主动从 `GENESIS` 调用 `vl.sh split` 拆出 `kind = "SPEC"` 的前置定义卡 DAG（参考 [`../../templates/genesis-split-spec.example.json`](../../templates/genesis-split-spec.example.json)），让各 `SPEC` 卡放入公共池由其他会话分别完成 `src/Specs/*.lean`（与可选良定义性 `src/Impl/`）并通过正式验收；全部完成后 `GENESIS` 会自动恢复 `READY`，届时由后续新会话再领取 `GENESIS` 并 `import Specs.*` 提交 `TERMINAL`。

## 1. 严禁数学失真 / 弱化前提
在写下任何一行 Lean 代码之前，先核对完整命题：
- 运行 `vl.sh doc --project <slug> OVERVIEW.md`；
- 运行 `vl.sh docs --project <slug> docs` 列出所有参考文献；对 `.pdf` 使用 `vl.sh download --project <slug> <path>` 下载到本地核对原文定理条件、作用域与精确结论；
- 核对清单：
  1. 是否遗漏了前提假设（例如素数条件、维数条件、有限性、可微/光滑假设、非退化条件）？
  2. 是否把真实存在量词或结构相等替换成了平凡结论（如 `True` 或无关弱界）？
  3. 关键数学结构（例如代数、图、流形、有限集概念）应放入锁定公共契约 `src/Specs/*.lean` 中，保证后续所有子卡都围绕**同一套精确定义**证明，而无法通过篡改定义作弊。

## 2. 领卡并准备 `submit-terminal` JSON 请求
1. 领取 `GENESIS`（记住返回的 `sessionId`，后续全部命令显式传 `--session <SID>`）：
   ```sh
   bash scripts/vl.sh start --project <slug> GENESIS
   ```
2. 参考 [`../../templates/submit-terminal.example.json`](../../templates/submit-terminal.example.json) 构造提交体（建议写入 `/tmp/terminal.json`）：
   - `title`: 终极卡标题；
   - `description`: 完整陈述目标定理、符号对应与参考文献页码；
   - `ownedPaths`: 为后续 `TERMINAL` 分配语义化实现路径，如 `["src/Impl/MainTheorem.lean"]`；
   - `specFiles`: 公共数学定义文件字典（路径必须在 `src/Specs/` 下，严禁含 `sorry`/`admit`/`axiom`/`native_decide`/`implemented_by`/`unsafe`）；
   - `stubFiles`: 仅用于 `SPLIT_TYPECHECK` 预检的临时桩代码（放在 `src/Impl/...` 下，内部用 `by sorry` 占位验证类型与 `import` 对齐；**此字段绝不会进入主线**！）；
   - `targetCode`: 写入 `src/Targets/TERMINAL.lean` 的最终锁定契约，通过 `import Specs.*` 与 `import Impl.*` 把终极定理接在一起（同样**严禁出现 `sorry` 等禁用词**）；
   - `review`: 说明 `TERMINAL` 命题与 `OVERVIEW.md` / 论文的一致性。

## 3. 提交并等待类型预检 (`SPLIT_TYPECHECK`) —— 通过即任务结束！
```sh
bash scripts/vl.sh submit-terminal --session <SID> --file /tmp/terminal.json --wait
```
- 远端算力节点会在隔离沙箱中把你的 `specFiles`、`targetCode` 与临时 `stubFiles` 合并并运行完整 Lean 类型检查（仅对 `stubFiles` 放行 `sorry`）。
- 若类型检查失败：读取错误输出修正 `specFiles` / `stubFiles` / `targetCode` 后再次提交（会话保持活跃，不会丢）；
- 若通过（`PASSED`）：中央原子提交 `specFiles` 到主线、创建 `TERMINAL` 卡片并完结 `GENESIS`（本地 `session.json` 自动清空）。若项目开启 `requireTerminalApproval = true`，`TERMINAL` 会进入 `PENDING_APPROVAL` 状态等待管理员审批。
- **【硬停止规则】`submit-terminal` 通过后，`GENESIS` 任务至此已圆满结束！请立刻向用户汇报所提交的 `Specs/` 与 `TERMINAL` 目标契约并停止；严禁等待管理员审批、严禁自行领取 `TERMINAL` 或其他任何卡片！**

## 4. 复杂论文备选路径：`GENESIS` 拆出前置 `SPEC` 定义卡（方案 A1）
如果 `TERMINAL` 需要数十上百行公共定义或良定义性定理，**不要**硬塞进单次 `submit-terminal`，主动拆出 `SPEC` 定义卡：
1. 参考 [`../../templates/genesis-split-spec.example.json`](../../templates/genesis-split-spec.example.json) 构造拆卡 JSON，注意：
   - `GENESIS` 拆出的子卡 **必须**为 `"kind": "SPEC"`；
   - 每张 `SPEC` 卡必须在 `ownedPaths` 中声明至少一个互不重叠的 `src/Specs/<Topic>.lean`（严禁覆盖主线已有 `Specs/`，如须良定义性辅助证明可再配 `src/Impl/...`）；
   - 每张 `SPEC` 卡必须带锁定的 `targetCode`（接口签名 + 非退化公理/小例子 sanity check，**禁止 `sorry`**）；
   - `stubFiles` 允许临时放对应 `src/Specs/*.lean` 或 `src/Impl/*.lean` 占位桩（`sorry` 仅在 `SPLIT_TYPECHECK` 放行，不会写入主线！）。
2. 提交 `bash scripts/vl.sh split --session <SID> --file /tmp/genesis-split.json --wait`：通过后 `GENESIS` 自动转为 `BLOCKED`，各前置 `SPEC` 子卡投入公共任务池等待其他会话认领。
   - **【硬停止规则】本次任务至此已圆满结束！请立刻向用户汇报拆出的 `SPEC` 子卡清单并停止；严禁自己去领取这些 `SPEC` 子卡或其它卡片！**
3. 如某个 `SPEC` 卡接口本身有误，后续会话上报 `INVALID_STATEMENT` 达阈值后会自动回退到 `GENESIS` 重拆。
