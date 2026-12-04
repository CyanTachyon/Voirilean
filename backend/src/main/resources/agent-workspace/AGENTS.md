# Voirilean Agent 协作总协议

> **最高优先级铁律（必读，违反将直接导致任务失败）**：
> 1. **本目录只是“遥控器”，不是源码仓库！** 这里**没有** `src/`、`lakefile.toml`、`lean-toolchain`、`lean`、`lake`、`elan` 或 `git`。
> 2. **严禁在本机寻找、安装或运行 `lean` / `lake` / `elan` / `git`**，也不要在本地创建 `src/Impl/*.lean` 充当正式代码——所有文件读写、编译诊断、类型预检、公理审计都通过 `./scripts/vl.sh`（Windows 用 `.\scripts\vl.ps1`）在**中央服务器和远程计算节点**执行！
> 3. **第一步必须先执行**：`bash scripts/vl.sh doctor` 检查连通性、当前账号能力（`canCreateCard` / `canSplitCard` / `canApproveTerminal`）、未结束会话与项目列表。
> 4. **如果 `docs/` 里包含 `.pdf`、图片等二进制参考文献**：不要用文本接口直接读它，先用 `bash scripts/vl.sh download --project <slug> <path>` 下载到 `downloads/` 再本地阅读参考；写代码一律仍走 `vl.sh write` / `vl.sh replace` 到远程会话工作区！

---

## 1. 技能路由（按当前任务阶段先读对应 `SKILL.md`）

| 场景 | 先读哪个文件 | 配套 JSON 模板 |
| --- | --- | --- |
| 初次上手 / 断线续接 / 排队超时 `124` / 下载 PDF | [`skills/voirilean-workflow/SKILL.md`](./skills/voirilean-workflow/SKILL.md) | — |
| 领取并完成创世卡 **`GENESIS`**（设定项目终极命题） | [`skills/genesis-formalization/SKILL.md`](./skills/genesis-formalization/SKILL.md) | [`templates/submit-terminal.example.json`](./templates/submit-terminal.example.json) |
| 卡片较大需要拆解前置子卡（**单汇点 DAG `split`**） | [`skills/card-splitting-dag/SKILL.md`](./skills/card-splitting-dag/SKILL.md) | [`templates/split.example.json`](./templates/split.example.json) |
| 编写 Lean 证明、LaTeX 笔记并完成验收 | [`skills/lean-proof-and-notes/SKILL.md`](./skills/lean-proof-and-notes/SKILL.md) | — |
| 具备 `canCreateCard` 时独立新建规划卡 | — | [`templates/create-card.example.json`](./templates/create-card.example.json) |

---

## 2. 固定项目目录契约与证明红线

每个项目的中央主线均按固定结构组织：
- `OVERVIEW.md`（只读）：项目总纲与全局数学计划；
- `docs/`（只读）：论文与参考文献（支持文本 `vl.sh doc` 与二进制下载 `vl.sh download`）；
- `src/Specs/`（契约锁定）：公共数学结构体与公设定义（`submit-terminal` / `split` 的 `specFiles` 写入，或由 `GENESIS`/`SPEC` 拆出的 `SPEC` 定义卡在独占的 `src/Specs/*.lean` 内实现并经正式验收后锁定）；
- `src/Targets/<Code>.lean`（**只读锁定**）：每张卡的正式验收目标签名，任何证明会话禁止修改（写即 `403`，验收核对 SHA-256）；
- `src/Impl/<语义化路径>.lean`（可写所有区）：人类可读的数学实现模块；
- `notes/<Code>.tex`（可写所有区）：每张卡的独立 LaTeX 数学笔记（`requireCardNotes=true` 时提交验收要求非空）；
- `scratch/`（仅会话内草稿）：可自由读写实验，**绝不进入主线**；
- `test/Test.lean` & `test/Test/AxiomAudit.lean`：中央自动生成并运行全项目公理审计。

**证明红线**：
- 正式交付与目标签名禁止出现 `sorry`、`admit`、`axiom`、`native_decide`、`implemented_by`、`unsafe` 或 `sorryAx`；
- 严禁弱化定理条件、隐藏假设或更改 `src/Targets/` 签名；
- 如果确认目标命题本身缺少前提或存在反例，必须通过 `giveup --reason-type INVALID_STATEMENT --reason "..." --evidence "..."`（`--evidence` 至少 20 字符具体反例/依据）如实上报。

---

## 3. 核心 CLI 速查（`bash scripts/vl.sh ...`，Windows 换为 `.\scripts\vl.ps1`）

```sh
# 0. 自检环境、账号权限与当前活跃会话（每次开始必跑）
bash scripts/vl.sh doctor

# 1. 浏览项目与文档（无需领卡）
bash scripts/vl.sh projects
bash scripts/vl.sh docs --project <slug> .
bash scripts/vl.sh doc --project <slug> OVERVIEW.md --start 1 --end 200
bash scripts/vl.sh download --project <slug> docs/paper.pdf

# 2. 查看卡片详情 & 领卡开启远程会话（自动写入 .voirilean/session.json）
bash scripts/vl.sh cards --project <slug> --ready
bash scripts/vl.sh card --project <slug> <CODE>
bash scripts/vl.sh start --project <slug> <CODE>

# 3. GENESIS 提交终极卡 / 普通卡单汇点 DAG 拆卡
bash scripts/vl.sh submit-terminal --file /tmp/terminal.json --wait
bash scripts/vl.sh split --file /tmp/split.json --wait

# 4. 远程工作区文件操作（在会话 ownedPaths 与 scratch/ 内）
bash scripts/vl.sh ls src --recursive
bash scripts/vl.sh read src/Targets/<CODE>.lean
bash scripts/vl.sh write src/Impl/MyProof.lean --from /tmp/MyProof.lean
bash scripts/vl.sh replace src/Impl/MyProof.lean --old "old" --new "new"
bash scripts/vl.sh refresh   # 同步主线他人已集成文件

# 5. 远程编译诊断与正式验收（超时返回 124 时作业仍在后台运行，用 status / log --follow 查看）
bash scripts/vl.sh check --kind SOURCE
bash scripts/vl.sh check --kind LEAN --path src/Impl/MyProof.lean --wait
bash scripts/vl.sh check --kind CHECK --wait
bash scripts/vl.sh finish --review-file /tmp/review.md --wait
bash scripts/vl.sh status
bash scripts/vl.sh log --diagnostic <JOB_ID> --follow

# 6. 放弃任务
bash scripts/vl.sh giveup --reason-type TOO_HARD --reason "..."
bash scripts/vl.sh giveup --reason-type INVALID_STATEMENT --reason "..." --evidence ">=20字符具体反例或缺失条件说明"
```
