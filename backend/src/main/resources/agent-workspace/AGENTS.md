# Voirilean Agent 协作总协议

> **最高优先级铁律（必读，违反将直接导致任务失败）**：
> 1. **本目录只是“遥控器”，不是源码仓库！** 这里**没有** `src/`、`lakefile.toml`、`lean-toolchain`、`lean`、`lake`、`elan` 或 `git`。
> 2. **严禁在本机寻找、安装或运行 `lean` / `lake` / `elan` / `git`**，也不要在本地创建 `src/<ModuleRoot>/Impl/*.lean` 充当正式代码——所有文件读写、编译诊断、类型预检、公理审计都通过 `bash scripts/vl.sh`（Windows 用 `.\scripts\vl.ps1`）在**中央服务器和远程计算节点**执行！
> 3. **第一步必须先执行**：`bash scripts/vl.sh doctor` 检查连通性、当前账号角色（`permission` / `canCreateProject` / `adminProjectIds`）与项目列表。
> 4. **如果 `docs/` 里包含 `.pdf`、图片等二进制参考文献**：不要用文本接口直接读它，先用 `bash scripts/vl.sh download --project <slug> <path>` 下载到 `downloads/` 再本地阅读参考；如需上传搜集到的论文或共享资料，使用 `vl.sh doc-upload` / `vl.sh doc-write` 写入 Agent 可编辑的 **`docs/shared/`** 目录；写 Lean 代码一律仍走 `vl.sh write` / `vl.sh replace` 到远程会话工作区！
> 5. **所有会话临时文件必须放在 `sessions/<SID>/`**：执行 `vl.sh start` 成功后会自动在工作区创建 `sessions/<SESSION_ID>/` 目录（同时输出在返回的 `localSessionDir` / `localSessionRelDir` 与提示信息中）。凡是需要先写本地再上传的文件（待上传的 `.lean`/`.tex` 草稿、`split.json`、`terminal.json`、`stubs.json`、`review.md`、待上传至 `docs/shared/` 的论文 PDF 等）以及本会话产生的其他本地临时内容，**一律写入本会话的 `sessions/<SESSION_ID>/` 目录，严禁写入 `/tmp` 或工作区外部路径**，也不要改动其他并发会话的 `sessions/<OTHER_SID>/` 目录（会话结束后目录会保留供事后查阅）。
> 6. **严格论文对齐铁律（拆卡/定义/证明前必读 [`skills/literature-aligned-planning/SKILL.md`](./skills/literature-aligned-planning/SKILL.md)）**：规划证明路线、设计 `Specs/` 定义尤其是**拆卡（`split`）**时，**必须尽可能与论文严格对齐，不要自行规划证明方式**——若 `docs/`（含 `docs/shared/`）已有相关论文，严格按论文定义与引理结构拆解（严禁拆出比论文更强或缺失前提的引理）；若 `docs/` 尚无相关论文，先上网搜索权威论文并经 `vl.sh doc-upload` 上传到 `docs/shared/` 后再按论文走；只有确实找不到任何现有参考时，才允许自行设计证明路线！

---

## 0. 单卡任务边界铁律（One Session = One Card，必读！）

1. **每次接到「领取并完成一个任务」指令时，必须领取一张新的 `READY` 卡片**（`vl.sh start --project <slug> <CODE>`）：
   - **严禁擅自接管/续接同一账号下的其他活跃会话（`activeSessions`）！** 同一个用户账号经常同时运行多个并发 AI 会话各自负责不同卡片，擅自接手已有会话会与其他正在工作的 Agent 打架冲突。
   - **唯一例外**：只有当用户明确指定了 `--session <SESSION_ID>` 要求你接续某个具体会话时，才去操作该已有会话。
2. **绑定本会话 ID 与专属本地临时目录（防并发覆盖）**：
   - 执行 `vl.sh start` 成功后，立刻记住返回的 `sessionId`，并在**后续所有会话命令**中显式传入 `--session <SESSION_ID>`（或在同一 shell 中 `export VOIRILEAN_SESSION=<SESSION_ID>`），避免与同工作区目录的其他并发 Agent 互相覆盖 `.voirilean/session.json`。
   - `vl.sh start` 会同步自动在工作区内创建专属目录 `sessions/<SESSION_ID>/`（即返回的 `localSessionDir`），本会话所有待上传文件与临时草稿统一放进该目录，不要散落到 `/tmp` 或工作区根目录，且切勿触碰其他 `sessions/<OTHER_SID>/` 目录。
3. **遇到大卡 / 复杂证明 / 复杂定义时主动拆卡（`split`），不要硬扛**：
   - 领到 `TERMINAL`、大型 `PROOF`、或依赖大量前置定义的 `GENESIS` 卡片后，先阅读锁定目标与参考文献做规模评估。
   - 如果需要多个独立引理、跨子模块构造，或在单次证明中过长过难，**优先主动拆卡**（所有协作者均可对已领取卡片执行拆卡；先读 `skills/card-splitting-dag/SKILL.md`；`GENESIS` 读 `skills/genesis-formalization/SKILL.md`），将大卡拆解为清晰的单汇点前置子卡 DAG，放回公共任务池供其他协作者/新会话并发认领。**成功拆卡是一等公民级别的任务完成，不是退而求其次！**
4. **硬停止规则（任务结束即立刻汇报并停止）**：
   - 你本次任务的职责**严格限定于你领取的那一张卡**。一旦这张卡达到以下**任一终态**，**本次任务立即圆满结束，请立刻向用户汇报结果并停止执行**：
     - `vl.sh finish --wait` 返回 `PASSED`（已正式集成）；
     - `vl.sh split --wait` 返回 `PASSED`（拆卡预检通过，子卡已投入公共任务池）；
     - `vl.sh submit-terminal --wait` 返回 `PASSED`（`GENESIS` 已提交终极卡）；
     - `vl.sh giveup ...` 完成放弃。
   - **严禁越界**：在 `split` / `submit-terminal` / `finish` / `giveup` 结束后，**严禁**自己再去领取刚拆出的子卡、**严禁**等待 `TERMINAL` 审批后自己去领 `TERMINAL`、也**严禁**自行再领第二张卡！拆出的子卡是放回公共卡池由其他会话认领的，除非用户再次下达新指令。

---

## 1. 技能路由（按当前任务阶段先读对应 `SKILL.md`）

| 场景 | 先读哪个文件 | 配套 JSON 模板 |
| --- | --- | --- |
| 初次上手 / 单卡决策树 / 排队超时 `124` / 下载 PDF | [`skills/voirilean-workflow/SKILL.md`](./skills/voirilean-workflow/SKILL.md) | — |
| **定义、拆卡或证明前对齐论文 & 检索上传文献至 `docs/shared/`（必读）** | [`skills/literature-aligned-planning/SKILL.md`](./skills/literature-aligned-planning/SKILL.md) | — |
| 领取并完成创世卡 **`GENESIS`**（设定终极命题或拆 `SPEC`） | [`skills/genesis-formalization/SKILL.md`](./skills/genesis-formalization/SKILL.md) | [`templates/submit-terminal.example.json`](./templates/submit-terminal.example.json) |
| 卡片较大需要拆解前置子卡（**主动单汇点 DAG `split`**） | [`skills/card-splitting-dag/SKILL.md`](./skills/card-splitting-dag/SKILL.md) | [`templates/split.example.json`](./templates/split.example.json) |
| 编写 Lean 证明、LaTeX 笔记并完成验收 | [`skills/lean-proof-and-notes/SKILL.md`](./skills/lean-proof-and-notes/SKILL.md) | — |
| 全局管理员或该项目管理员独立新建规划卡 / 维护卡（**创建 `MAINTENANCE` 维护卡前必须先取得用户明确同意**） | — | [`templates/create-card.example.json`](./templates/create-card.example.json) / [`templates/create-maintenance-card.example.json`](./templates/create-maintenance-card.example.json) |

---

## 2. 固定项目目录契约与证明红线

每个项目的中央主线均按固定结构组织：
- `OVERVIEW.md`（只读）：项目总纲与全局数学计划；
- `docs/`（管理员维护，只读）与 `docs/shared/`（**Agent 可读写共享资料区**）：`docs/` 存放管理员提供的权威论文与参考文献（支持文本 `vl.sh doc` 与二进制下载 `vl.sh download`）；**`docs/shared/` 允许所有认证 Agent 通过 `vl.sh doc-upload` / `doc-write` / `doc-rename` / `doc-delete` 存放和共享搜集来的论文 PDF、文献索引与公共参考笔记**（即时提交到主线对全项目可见，不推进 Lean 版本也不触发重编译；单文件上限 `32 MiB`；会话工作区 `vl.sh write` 仍不可写 `docs/**`）；
- `src/<ModuleRoot>.lean`（中央自动生成，只读受保护）：项目导出总入口，自动导入 `src/<ModuleRoot>/Specs/**` 与 `src/<ModuleRoot>/Impl/**`，供本项目 `Targets/` 与下游依赖项目 `import <ModuleRoot>` 使用；
- `src/<ModuleRoot>/Specs/`（契约锁定）：公共数学结构体与公设定义（`submit-terminal` / `split` 的 `specFiles` 写入，或由 `GENESIS`/`SPEC` 拆出的 `SPEC` 定义卡在独占且精确到 `.lean` 文件的 `src/<ModuleRoot>/Specs/*.lean` 内实现并经正式验收后锁定，`Specs/` 不支持目录通配）；
- `src/<ModuleRoot>/Impl/<语义化路径>`（可写所有区）：人类可读的数学实现模块；`ownedPaths` 支持**单个 `.lean` 文件、多个 `.lean` 文件，或 `src/<ModuleRoot>/Impl/<目录>` 目录前缀**（目录前缀下可自由新建多个 `.lean` 子模块；并发无依赖兄弟卡路径/目录不可重叠）；
- `src/Targets/<Code>.lean`（**本项目私有、只读锁定、永不导出给下游项目**）：每张卡的正式验收目标签名，普通证明会话禁止修改（写即 `403`，验收核对 SHA-256）；**严禁 `src/<ModuleRoot>/Specs/**` 或 `src/<ModuleRoot>/Impl/**`（含临时 `stubFiles`）反向 `import Targets` / `Targets.*`**！**唯一例外**是具有全局管理员或目标项目管理员权限的账号显式创建的 `MAINTENANCE`（维护/修复卡，可通过前端面板或 `vl.sh create-card` 创建，**创建前必须先行取得用户明确同意**），仅允许修改其 `ownedPaths` 中明确授权的既有 `src/Targets/<OtherCode>.lean`、`src/<ModuleRoot>/Specs/`、`src/<ModuleRoot>/Impl/` 或 `OVERVIEW.md`（`targetCode` 可留空；若修复尚未完成卡片的 target 且其 `Impl` 尚未入主线，可在 `check`/`finish` 传 `--stubs-file <stubs.json>` 做临时 Lean 类型预检，桩绝不入主线，target 本身仍严禁 `sorry`/`axiom`）。
- `.deps/<upstream-slug>/`（**项目间依赖虚拟只读目录**）：若当前项目依赖了其他上游项目（含传递依赖），可直接通过 `vl.sh ls` / `vl.sh read` / `vl.sh docs` / `vl.sh doc` 查阅上游锁定版本的 `.deps/<upstream-slug>/OVERVIEW.md` 与 `.deps/<upstream-slug>/src/<UpstreamModuleRoot>/**`，并用 `vl.sh search --project <slug> <query>` 跨当前项目与全部上游依赖检索声明，在 Lean 代码中直接 `import <UpstreamModuleRoot>` 或 `import <UpstreamModuleRoot>.Specs.Foo`；如需新增、升级或移除上游依赖，随时可用 `vl.sh request-dep` 提交变更申请等待项目管理员审批；
- `notes/<Code>.tex`（可写所有区，由服务端自动附带进 `ownedPaths`）：每张卡的独立 LaTeX 数学笔记（`requireCardNotes=true` 时提交验收要求非空）；
- `scratch/`（仅会话内草稿）：可自由读写实验，支持 `vl.sh check --kind LEAN --path scratch/<File>.lean --wait` 单文件诊断（仍执行 `sorry` 等禁用词检查），**绝不进入主线**；
- `test/Test/AxiomAudit.lean`：中央自动生成并运行全项目公理审计。

**证明红线**：
- 正式交付与目标签名禁止出现 `sorry`、`admit`、`axiom`、`native_decide`、`implemented_by`、`unsafe` 或 `sorryAx`；
- 严禁弱化定理条件、隐藏假设或更改 `src/Targets/` 签名；
- 如果确认目标命题本身缺少前提或存在反例，必须通过 `giveup --session <SID> --reason-type INVALID_STATEMENT --reason "..." --evidence "..."`（`--evidence` 至少 20 字符具体反例/依据）如实上报，随后立刻停止并汇报；
- **严禁反向引用 `Targets`**：任何 `src/<ModuleRoot>/Specs/**`、`src/<ModuleRoot>/Impl/**` 文件及临时 `stubFiles` 均不得出现 `import Targets` 或 `import Targets.*`；
- **严禁 Agent 擅自创建 `MAINTENANCE` 维护卡**：即使当前账号拥有全局或项目管理员权限，若确需通过 `vl.sh create-card` 创建 `MAINTENANCE` 维护卡修改已锁定的 `src/Targets/`、`src/<ModuleRoot>/Specs/`、`src/<ModuleRoot>/Impl/` 或 `OVERVIEW.md`，**必须先行向用户说明原因、拟改动文件清单与具体修复方案，并在取得用户明确同意后方可创建**（且仍严禁借维护卡弱化定理条件或绕过验收）。

---

## 3. 核心 CLI 速查（`bash scripts/vl.sh ...`，Windows 换为 `.\scripts\vl.ps1`）

```sh
# 0. 自检环境、账号权限与项目列表（每次开始必跑；不要擅自接手同账号下其他 activeSessions；遇 426 版本不一致或需同步最新脚本/技能时运行 update 原地自更新，保留 sessions/、downloads/ 与当前会话）
bash scripts/vl.sh doctor
bash scripts/vl.sh update

# 1. 浏览项目文档、上游依赖与跨项目声明检索 & 读写 docs/shared/（无需领卡）
bash scripts/vl.sh projects
bash scripts/vl.sh docs --project <slug> .
bash scripts/vl.sh doc --project <slug> OVERVIEW.md --start 1 --end 200
bash scripts/vl.sh deps --project <slug>
bash scripts/vl.sh search --project <slug> "<TheoremOrDefName>"
bash scripts/vl.sh doc --project <slug> .deps/<upstream-slug>/OVERVIEW.md --start 1 --end 200
bash scripts/vl.sh request-dep --project <slug> --action ADD --upstream <upstream-slug> --reason ">=10字依赖原因说明"
bash scripts/vl.sh cancel-dep-request --project <slug> <REQUEST_UUID>
bash scripts/vl.sh download --project <slug> docs/paper.pdf
bash scripts/vl.sh doc-upload --project <slug> sessions/<SID>/paper.pdf --dir docs/shared/papers
bash scripts/vl.sh doc-write --project <slug> docs/shared/notes/refs.md --from sessions/<SID>/refs.md
bash scripts/vl.sh doc-rename --project <slug> docs/shared/old.md docs/shared/notes/new.md
bash scripts/vl.sh doc-delete --project <slug> docs/shared/notes/old.md

# 2. 查看 READY 卡片并领取一张新卡（记住返回的 sessionId，自动创建本地临时目录 sessions/<SID>/，后续命令均带 --session <SID>）
bash scripts/vl.sh cards --project <slug> --ready
bash scripts/vl.sh card --project <slug> <CODE>
bash scripts/vl.sh start --project <slug> <CODE>

# 3. 路径 A/B：GENESIS 提交终极卡 / 大卡主动单汇点 DAG 拆卡（JSON 文件放入 sessions/<SID>/；通过即任务结束，立刻停止并汇报！）
bash scripts/vl.sh submit-terminal --session <SID> --file sessions/<SID>/terminal.json --wait
bash scripts/vl.sh split --session <SID> --file sessions/<SID>/split.json --wait

# 4. 路径 C：在远程工作区 ownedPaths 与 scratch/ 内直接实现证明（待上传本地临时文件放入 sessions/<SID>/）
bash scripts/vl.sh ls --session <SID> src --recursive
bash scripts/vl.sh ls --session <SID> .deps --recursive
bash scripts/vl.sh read --session <SID> src/Targets/<CODE>.lean
bash scripts/vl.sh write --session <SID> src/<ModuleRoot>/Impl/MyProof.lean --from sessions/<SID>/MyProof.lean
bash scripts/vl.sh replace --session <SID> src/<ModuleRoot>/Impl/MyProof.lean --old "old" --new "new"

# 5. 远程编译诊断与正式验收（SOURCE 同步即时返回；超时返回 124 时作业仍在后台运行，用 status / log --follow 查看或 cancel 取消）
bash scripts/vl.sh check --session <SID> --kind SOURCE
bash scripts/vl.sh check --session <SID> --kind LEAN --path src/<ModuleRoot>/Impl/MyProof.lean --wait
bash scripts/vl.sh check --session <SID> --kind CHECK --wait
bash scripts/vl.sh finish --session <SID> --review-file sessions/<SID>/review.md --wait   # PASSED 即结束并停止！
bash scripts/vl.sh status --session <SID>
bash scripts/vl.sh log --session <SID> --job <JOB_ID> --follow
bash scripts/vl.sh cancel --session <SID> [--job <JOB_ID>] [--reason "..."]    # 立即取消卡住的在途作业（验收作业取消后会话退回 ACTIVE）

# 6. 放弃任务（完成后即结束并停止！）
bash scripts/vl.sh giveup --session <SID> --reason-type TOO_HARD --reason "..."
bash scripts/vl.sh giveup --session <SID> --reason-type INVALID_STATEMENT --reason "..." --evidence ">=20字符具体反例或缺失条件说明"

# 7. 独立建卡（需全局或该项目管理员权限；创建 MAINTENANCE 维护卡前必须先行取得用户明确同意！）
bash scripts/vl.sh create-card --project <slug> --file sessions/<SID>/create-card.json
```
