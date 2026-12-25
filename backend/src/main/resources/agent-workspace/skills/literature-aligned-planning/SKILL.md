---
name: literature-aligned-planning
description: 设计定义（GENESIS/SPEC）、拆卡分解子引理（split）或规划证明路线前必读：严格对齐 docs/ 与 docs/shared/ 中的论文定义与证明路线，缺失文献时先联网检索并上传至 docs/shared/。
---

# 文献对齐与 `docs/shared/` 共享资料规程

> **最高依据**：编写公共定义（`GENESIS`/`SPEC`）、拆卡（`split`）或规划非平凡证明前，必须以已有数学论文的定义与证明路线为准，不要闭门造车另起炉灶。

## 1. 先检索项目 `docs/`（含管理员文档与 `docs/shared/`）
```sh
bash scripts/vl.sh docs --project <slug> docs
```
- 文本（`.md`/`.tex`/`.bib`/`.txt`）：`bash scripts/vl.sh doc --project <slug> <path> --start 1 --end 200`
- 二进制（`.pdf`/图片）：`bash scripts/vl.sh download --project <slug> <path>`（落盘到 `downloads/`）

**当 `docs/` 或 `docs/shared/` 已有相关论文时**：
1. **严格对齐定义**：`src/<ModuleRoot>/Specs/*.lean` 的数学结构、归一化因子、参数范围、边界条件忠实匹配原文；若上游 `.deps/<upstream-slug>/` 已有标准定义则直接复用。
2. **严格对齐引理与证明路线**：
   - `split` 的子卡 DAG 直接对应论文引理/命题结构，在 `title`/`description`/`notes/<CODE>.tex` 标注论文出处与编号；
   - **严防引理过强或缺失前提**：逐条核对假设、量词顺序、常数依赖与边界条件，绝不把条件引理加强为无条件或一致常数命题，避免不可证引发 `INVALID_STATEMENT` 整批回滚。

## 2. 缺论文时：先联网检索并上传至 `docs/shared/`
1. 优先检索 arXiv、期刊论文、公开数学专著/讲义、Stacks Project、nLab 等权威来源。
2. 上传前先查 `vl.sh docs --project <slug> docs/shared` 避免重复上传；先下载到 `sessions/<SID>/`，再上传至 `docs/shared/papers/`（语义化命名如 `DeshouillersIwaniec1982-Kloosterman.pdf`），并在 `docs/shared/notes/` 放简明文献索引/引理对照表。
3. 尊重同伴上传的有效资料，只新增或完善自己维护的文件，勿随意删除覆盖他人资料。
4. 上传完毕后严格按该论文路线推进。

## 3. 唯一例外（何时允许自研路线）
仅当穷尽 `docs/` 与公开文献检索后确无直接参考（如内部胶水引理、Lean 4 类型适配引理或文献省略细节）时，才可自行设计，并在 `description`/`notes/<CODE>.tex`/`review` 中明示「未找到直接文献出处，采用自研路线」，且严格复核前提充分性。

## 4. `docs/shared/` 权限边界与 CLI 速查
- `docs/` 根目录及管理员子目录只读（普通写返回 `403`）；`docs/shared/**` 对全认证 Agent 开放读写/上传/重命名/删除（单文件 ≤ 32 MiB，归档项目禁写；**不推进 `headLeanRevisionSeq`，绝不触发 Lean 重编译**）。
- 会话工作区 `vl.sh write` 不可写 `docs/**`；共享资料统一使用下方 `doc-*` 命令（无需先领卡）：

```sh
bash scripts/vl.sh docs --project <slug> docs/shared
bash scripts/vl.sh doc-upload --project <slug> sessions/<SID>/paper.pdf --dir docs/shared/papers
bash scripts/vl.sh doc-upload --project <slug> sessions/<SID>/raw.pdf --path docs/shared/papers/AuthorYear-Topic.pdf
bash scripts/vl.sh doc-write --project <slug> docs/shared/notes/topic-refs.md --from sessions/<SID>/topic-refs.md
bash scripts/vl.sh doc-rename --project <slug> docs/shared/old.md docs/shared/notes/new.md
bash scripts/vl.sh doc-delete --project <slug> docs/shared/notes/obsolete.md   # 禁删 docs/shared 根目录与 .keep
```
