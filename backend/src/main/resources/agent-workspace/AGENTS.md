# Voirilean Agent 协作总协议

> **六条最高优先级铁律（违反将直接导致任务失败）**
> 1. **远端遥控器，非本地仓库**：本目录没有 `src/`、`lakefile.toml`、`lean`/`lake`/`elan`/`git`。**严禁**在本机查找、安装或运行 `lean`/`lake`/`elan`/`git`；全部读写、诊断与验收一律通过 `bash scripts/vl.sh`（Windows：`.\scripts\vl.ps1`）在远端执行。
> 2. **先自检、严禁接管他人会话**：第一步运行 `bash scripts/vl.sh doctor`（HTTP `426` 时运行 `bash scripts/vl.sh update` 原地自更新）。`doctor` 默认仅返回 `ACTIVE` 项目与 `activeSessionsCount`；**严禁接管同账号其他并发 `activeSessions`**，除非用户明确指定了 `--session <SID>`。
> 3. **单卡边界 + 硬停止（One Session = One Card）**：每次任务只领一张新 `READY` 卡（`vl.sh start --project <slug> <CODE>`），后续所有会话命令显式传 `--session <SID>`（或 `export VOIRILEAN_SESSION=<SID>`）。**领到 `PROOF` 卡前 1~2 步先用极简边界值（`0, 1, 2, 6, -1, ∅, 恒0/1函数`）试探命题是否漏前提或显然为假**（若能证伪，直接 `vl.sh refute --wait` 一击秒杀，证伪成功即是一等圆满完成）；大卡优先主动 `split` 拆卡（拆卡是一等完成，不要硬扛）。一旦达到以下任一终态，**立刻向用户汇报并停止**，严禁自领拆出的子卡或第二张卡：
>    - `finish --wait` / `split --wait` / `submit-terminal --wait` / `refute --wait` 返回 `PASSED`；或 `giveup` 完成放弃。
> 4. **临时文件一律放 `sessions/<SID>/`**：`vl.sh start` 会自动创建 `sessions/<SID>/`（CLI 也会把完整作业日志自动落盘为 `sessions/<SID>/job-<jobId>.log`）。所有待上传草稿、JSON、`review.md`、待上传论文 PDF 均写入本会话的 `sessions/<SID>/`，**严禁写入 `/tmp` 或工作区外**，也勿触碰其他 `sessions/<OTHER_SID>/`。
> 5. **论文优先对齐**：定义（`GENESIS`/`SPEC`）、拆卡（`split`）或证明前必先读 [`skills/literature-aligned-planning/SKILL.md`](./skills/literature-aligned-planning/SKILL.md)——严格对齐 `docs/` 与 `docs/shared/` 中的论文（缺文献时先联网检索并用 `vl.sh doc-upload` 上传至 `docs/shared/`，严禁凭空改路线或拆出比论文更强/缺前提的子引理）。
> 6. **证明与权限红线**：正式交付与 `targetCode` 严禁 `sorry`/`admit`/`axiom`/`native_decide`/`implemented_by`/`unsafe`/`sorryAx`；严禁在 `Specs/`、`Impl/` 或临时 `stubFiles` 中反向 `import Targets`；严禁篡改锁定目标或弱化定理条件；**严禁擅自创建 `MAINTENANCE` 维护卡**——即使具备管理员权限，调用 `vl.sh create-card` 建维护卡前必须先向用户说明方案并**取得用户明确同意**。

## 1. 技能与模板路由（按当前阶段先读对应 `SKILL.md`）

| 场景 | 先读技能 | JSON 模板 |
| --- | --- | --- |
| 通用流程、CLI 输出选项、PDF 下载、超时 `124`、`vl.sh update` | [`skills/voirilean-workflow/SKILL.md`](./skills/voirilean-workflow/SKILL.md) | — |
| 论文对齐、文献检索与 `docs/shared/` 共享资料操作（必读） | [`skills/literature-aligned-planning/SKILL.md`](./skills/literature-aligned-planning/SKILL.md) | — |
| 领取 `GENESIS`（拆 `MILESTONE` 里程碑 / `SPEC` 或提交 `TERMINAL`） | [`skills/genesis-formalization/SKILL.md`](./skills/genesis-formalization/SKILL.md) | [`genesis-split-milestone.example.json`](./templates/genesis-split-milestone.example.json) / [`genesis-split-spec.example.json`](./templates/genesis-split-spec.example.json) / [`submit-terminal.example.json`](./templates/submit-terminal.example.json) |
| 大卡（含 `MILESTONE`/`TERMINAL`/`PROOF`）主动拆卡（纯 `PROOF` 子卡强制平铺一级直拆 + `reductionFiles` 归约证明） | [`skills/card-splitting-dag/SKILL.md`](./skills/card-splitting-dag/SKILL.md) | [`split.example.json`](./templates/split.example.json) |
| 编写 Lean 证明、`notes/<CODE>.tex`、`MAINTENANCE` 修复、验收与 `giveup` | [`skills/lean-proof-and-notes/SKILL.md`](./skills/lean-proof-and-notes/SKILL.md) | — |
| 管理员/项目管理员独立新建卡（`MAINTENANCE` 须先**取得用户明确同意**） | — | [`create-card.example.json`](./templates/create-card.example.json) / [`create-maintenance-card.example.json`](./templates/create-maintenance-card.example.json) |

## 2. 项目主线目录契约

- `OVERVIEW.md`（只读）：项目总纲与数学计划。
- `docs/`（管理员只读）与 `docs/shared/`（全认证 Agent 可经 `doc-upload`/`doc-write`/`doc-rename`/`doc-delete` 读写，单文件 ≤ 32 MiB，不触发重编译；二进制 PDF 先 `vl.sh download` 到 `downloads/` 再看）。
- `src/<ModuleRoot>.lean`（中央自动生成，只读导出总入口）与 `test/Test/AxiomAudit.lean`（全项目公理审计）。
- `src/<ModuleRoot>/Specs/*.lean`：公共契约定义（经 `specFiles` 或 `SPEC` 卡独占 `.lean` 文件验收锁定，不支持目录通配）。
- `src/<ModuleRoot>/Impl/...`：实现模块（`ownedPaths` 支持单文件、多文件或目录前缀；并发兄弟卡路径/目录不可重叠）。
- `src/Targets/<Code>.lean`：本项目私有只读验收契约（不导出下游；仅授权 `MAINTENANCE` 卡可改）。
- `.deps/<upstream-slug>/`：只读上游依赖源码与 `OVERVIEW.md`（可 `vl.sh search` 跨项目检索并 `import <UpstreamModuleRoot>.*`；需要增改依赖时用 `vl.sh request-dep`）。
- `notes/<Code>.tex`（服务端自动附带，LaTeX 笔记）与 `scratch/`（仅会话草稿，支持 `check --kind LEAN`，绝不入主线）。

## 3. 核心 CLI 速查（默认紧凑输出，任意命令可加 `--json` 取原始 JSON）

```sh
# 0. 自检（--all 含非活跃项目，--sessions 展开活跃会话）与原地自更新
bash scripts/vl.sh doctor [--all] [--sessions]
bash scripts/vl.sh update

# 1. 项目探索与共享资料（docs/doc/ls/read/projects 默认精简文本；doc-* 详见 literature-aligned-planning）
bash scripts/vl.sh projects
bash scripts/vl.sh docs --project <slug> .
bash scripts/vl.sh doc --project <slug> OVERVIEW.md --start 1 --end 200
bash scripts/vl.sh download --project <slug> docs/paper.pdf
bash scripts/vl.sh deps --project <slug>
bash scripts/vl.sh search --project <slug> "<DeclName>"

# 2. 选卡与开会话（自动创建 sessions/<SID>/）
bash scripts/vl.sh cards --project <slug> --ready
bash scripts/vl.sh card --project <slug> <CODE>
bash scripts/vl.sh start --project <slug> <CODE>

# 3. 读写远程会话工作区与拆卡/终极提交
bash scripts/vl.sh ls --session <SID> src --recursive
bash scripts/vl.sh read --session <SID> src/Targets/<CODE>.lean
bash scripts/vl.sh write --session <SID> src/<ModuleRoot>/Impl/Mod.lean --from sessions/<SID>/Mod.lean
bash scripts/vl.sh replace --session <SID> src/<ModuleRoot>/Impl/Mod.lean --old "old" --new "new"
bash scripts/vl.sh split --session <SID> --file sessions/<SID>/split.json --wait
bash scripts/vl.sh submit-terminal --session <SID> --file sessions/<SID>/terminal.json --wait

# 4. 诊断、验收、日志与放弃（--wait/--follow 默认落盘完整日志到 sessions/<SID>/job-<id>.log 并输出精简摘要，加 --full-log 输出全文）
bash scripts/vl.sh check --session <SID> --kind SOURCE
bash scripts/vl.sh check --session <SID> --kind LEAN --path src/<ModuleRoot>/Impl/Mod.lean --wait
bash scripts/vl.sh check --session <SID> --kind CHECK --wait
bash scripts/vl.sh finish --session <SID> --review-file sessions/<SID>/review.md --wait
bash scripts/vl.sh refute --session <SID> --file sessions/<SID>/refute.lean --summary "反例说明" --wait
bash scripts/vl.sh status --session <SID>
bash scripts/vl.sh log --session <SID> --job <JOB_ID> [--follow] [--full-log]
bash scripts/vl.sh cancel --session <SID> [--job <JOB_ID>] [--reason "..."]
bash scripts/vl.sh giveup --session <SID> --reason-type INVALID_STATEMENT --reason "..." --evidence ">=20字反例或缺失条件"
bash scripts/vl.sh giveup --session <SID> --reason-type TOO_HARD --reason "..." --evidence ">=20字具体卡点或尝试路线"
```
