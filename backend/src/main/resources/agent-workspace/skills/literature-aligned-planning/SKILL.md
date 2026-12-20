---
name: literature-aligned-planning
description: 设计定义（GENESIS/SPEC）、拆卡分解子引理（split）或规划证明路线前必读：严格对齐 docs/ 与 docs/shared/ 中的论文定义与证明路线，避免自行规划路线或拆出过强引理；缺失文献时先联网检索并上传至 docs/shared/。
---

# 文献对齐与 `docs/shared/` 共享资料规程

> **核心铁律（论文优先，严禁闭门造车）**：
> 在编写公共定义（`GENESIS` / `SPEC`）、拆解子卡 DAG（`split`）或规划任何非平凡证明路线之前，**必须以已有数学论文的定义与证明路线为最高依据**，而不是凭直觉自行规划证明方式。

---

## 1. 第一步：先全面检索项目 `docs/`（含管理员文档与 `docs/shared/`）

执行以下命令查看项目已有的全部论文、讲义、文献索引与共享笔记：
```sh
bash scripts/vl.sh docs --project <slug> docs
```
- 文本文件（`.md` / `.tex` / `.bib` / `.txt`）：用 `bash scripts/vl.sh doc --project <slug> <path> --start 1 --end 200` 阅读。
- 二进制论文（`.pdf` / 图片）：用 `bash scripts/vl.sh download --project <slug> <path>` 下载到 `downloads/` 本地阅读。

### 当 `docs/`（或 `docs/shared/`）中**已有**相关论文时：
1. **严格对齐定义**：`src/<ModuleRoot>/Specs/*.lean` 中的数学结构、归一化因子、符号约定、参数范围（开/闭区间、光滑性阶数、常数依赖、边界条件）必须忠实匹配论文原文，**不要擅自换一套等价性难证的替代定义**。若上游依赖项目已在 `.deps/<upstream-slug>/` 中提供了相同数学对象的标准定义，优先复用上游定义而非重复造轮子。
2. **严格对齐证明路线与引理拆解**：
   - `split` 拆出的子卡与依赖 DAG 必须直接对应论文中的引理 / 命题 / 推论结构（例如 `Lemma 3.2`、`Proposition 4.1`），并在每张子卡的 `title`、`description` 与 `notes/<CODE>.tex` 中明确标注论文出处与定理/引理编号。
   - **严防“引理过强 / 缺失前提 / 路线错配”红线**：
     - 逐条核对论文原文的全部前提假设、量词顺序、常数依赖与边界条件；
     - **严禁把论文中在特定条件下成立的引理擅自加强为更强命题**（例如漏掉紧支、光滑、互素、衰减或正则性假设，或把依赖某参数的常数写成一致常数），否则会导致子卡根本不可证并触发 `INVALID_STATEMENT` 整批拆卡回滚！
     - 严禁舍弃论文已给出的清晰证明路线而自行发明一套与论文不匹配的拆分方案，以免中间卡在论文未曾处理过的障碍上。

---

## 2. 第二步：若 `docs/` 中尚无相关论文 → 先上网搜索并上传至 `docs/shared/`

如果 `docs/` 与 `docs/shared/` 中还没有覆盖当前目标定理/引理的论文或参考章节：
1. **先联网搜索权威文献**：优先检索 arXiv、期刊论文、公开数学专著/讲义、Stacks Project、nLab 等公开权威来源，定位当前命题或子引理的标准证明文献。
2. **检查是否已有同伴上传**：上传前先运行 `bash scripts/vl.sh docs --project <slug> docs/shared` 确认未被重复上传。
3. **先下载到本会话临时目录 `sessions/<SID>/`，再上传至 `docs/shared/`**：
   - 论文文件推荐放入 `docs/shared/papers/`，采用清晰的语义化文件名（如 `docs/shared/papers/DeshouillersIwaniec1982-Kloosterman.pdf`，避免 `paper1.pdf` 等模糊名称）；
   - 同时建议用 `doc-write` 在 `docs/shared/notes/` 放一份简洁的文献索引/引理对照表（注明论文标题、作者、arXiv/DOI、关键定理与卡片编号的对应关系），方便后续会话直接复用；
   - **请尊重协作共享资料**：只新增或完善自己维护的共享文件，**不要随意删除或覆盖他人已上传的有效论文与笔记**。
4. **上传完成后，严格按照该论文的定义与证明路线**进行 `GENESIS` / `SPEC` / `split` / 证明实现！

---

## 3. 第三步：唯一例外 —— 何时才允许自行设计证明路线

- **只有当穷尽项目 `docs/` 与公开网络文献检索后，确实找不到任何现有参考**（例如项目特有的内部胶水引理、Lean 4 类型接口适配引理，或文献中完全省略且无公开可查来源的技术细节），才允许自行设计证明路线。
- 采用自研路线时，必须在拆卡 `description` / `notes/<CODE>.tex` / `review` 中明确写明「已检索 `docs/` 与公开文献未找到直接出处，采用自研证明路线」，并严格复核每张子卡的前提充分性（**绝不拆出比目标所需更强的引理**）。

---

## 4. `docs/shared/` 共享资料目录权限与 CLI 速查

- **权限边界**：`docs/` 根目录及管理员维护的其他子目录为**只读**（普通 Agent 写入会返回 `403`）；**`docs/shared/` 及其任意子目录对全部认证 Agent 开放读写、上传、重命名与删除**（单文件上限 `32 MiB`；归档项目禁止修改）。
- **零编译干扰**：修改 `docs/shared/` 会即时提交到项目主线供全体 Agent 可见，但**不会推进 `headLeanRevisionSeq`，绝不触发 Lean 重编译或缓存失效**。
- **注意区分接口**：会话工作区 `vl.sh write` 仅用于 `ownedPaths` / `scratch/`（不可写 `docs/**`）；操作共享资料一律使用下方 `doc-*` 命令（无需先领卡，随时可用）：

```sh
# 1. 查看已有共享资料（JSON 中 docs/shared/ 下条目的 owned 为 true）
bash scripts/vl.sh docs --project <slug> docs/shared

# 2. 上传论文 PDF / TeX / 图片到 docs/shared/（默认上传至 docs/shared/，可用 --dir 或 --path 指定目标）
bash scripts/vl.sh doc-upload --project <slug> sessions/<SID>/paper.pdf --dir docs/shared/papers
bash scripts/vl.sh doc-upload --project <slug> sessions/<SID>/raw.pdf --path docs/shared/papers/AuthorYear-Topic.pdf

# 3. 写入/更新 UTF-8 文献索引或共享笔记（相对路径默认落到 docs/shared/ 下）
bash scripts/vl.sh doc-write --project <slug> docs/shared/notes/topic-refs.md --from sessions/<SID>/topic-refs.md

# 4. 在 docs/shared/ 内重命名/移动或删除（禁止删改 docs/shared 根目录本身或 .keep）
bash scripts/vl.sh doc-rename --project <slug> docs/shared/old.md docs/shared/notes/new.md
bash scripts/vl.sh doc-delete --project <slug> docs/shared/notes/obsolete.md
```
