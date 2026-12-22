import { useEffect, useMemo, useState, type FormEvent } from "react";
import { apiFetch } from "../api";
import { Modal } from "../Modal";
import type { ProjectGitConfig, ProjectSummary } from "../schema";
import { cleanGitConfig, DEFAULT_GIT_CONFIG, GitConfigFields } from "./ProjectGitTab";
import { ProjectPolicyFields, type EditableProjectPolicy } from "./ProjectPolicyFields";

const DEFAULT_POLICY: EditableProjectPolicy = {
  maxChildrenPerSplit: 32,
  maxSplitDepth: 10,
  invalidStatementThreshold: 3,
  deduplicateInvalidBySameUser: false,
  requireTerminalApproval: true,
  autoRollbackGenesis: false,
  requireCardNotes: true,
};

const RESERVED_MODULE_ROOTS = new Set([
  "Specs", "Impl", "Targets", "Main", "Test", "Lean", "Init", "Std", "Lake",
  "Mathlib", "Batteries", "Aesop", "Qq", "ProofWidgets", "ImportGraph", "Cli",
  "Plausible", "Archive", "Counterexamples",
]);

function deriveModuleRootFromSlug(slug: string): string {
  const parts = slug.trim().split(/[-_]+/).filter(Boolean);
  let out = parts.map(p => p.charAt(0).toUpperCase() + p.slice(1)).join("").replace(/[^A-Za-z0-9_]/g, "");
  if (!out) out = "Project";
  if (!/^[A-Za-z]/.test(out)) out = `P${out}`;
  out = out.charAt(0).toUpperCase() + out.slice(1);
  if (out.length < 2) out += "Lib";
  out = out.slice(0, 48);
  if (RESERVED_MODULE_ROOTS.has(out)) out = `${out}Proj`.slice(0, 48);
  return out;
}

interface ExternalDepRow {
  name: string;
  git: string;
  rev: string;
  subDir: string;
}

const EXTERNAL_DEP_PRESETS: Array<{ label: string; name: string; git: string }> = [
  { label: "+ Mathlib", name: "mathlib", git: "https://github.com/leanprover-community/mathlib4.git" },
  { label: "+ Batteries", name: "batteries", git: "https://github.com/leanprover-community/batteries.git" },
  { label: "+ Aesop", name: "aesop", git: "https://github.com/leanprover-community/aesop.git" },
];

function toolchainTag(toolchain: string): string {
  const raw = toolchain.trim();
  const idx = raw.lastIndexOf(":");
  return (idx >= 0 ? raw.slice(idx + 1).trim() : raw) || "v4.16.0";
}

export function CreateProjectModal({
  open,
  existingProjects = [],
  onClose,
  onCreated,
}: {
  open: boolean;
  existingProjects?: ProjectSummary[];
  onClose: () => void;
  onCreated: (project: ProjectSummary) => void;
}) {
  const [slug, setSlug] = useState("");
  const [moduleRoot, setModuleRoot] = useState("");
  const [moduleRootTouched, setModuleRootTouched] = useState(false);
  const [projTitle, setProjTitle] = useState("");
  const [projGoal, setProjGoal] = useState("");
  const [projToolchain, setProjToolchain] = useState("leanprover/lean4:v4.16.0");
  const [externalDeps, setExternalDeps] = useState<ExternalDepRow[]>([]);
  const [selectedDepIds, setSelectedDepIds] = useState<string[]>([]);
  const [gitConfig, setGitConfig] = useState<ProjectGitConfig>(DEFAULT_GIT_CONFIG);
  const [policy, setPolicy] = useState<EditableProjectPolicy>(DEFAULT_POLICY);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState("");

  useEffect(() => { if (open) setError(""); }, [open]);

  const effectiveModuleRoot = moduleRootTouched
    ? moduleRoot
    : (slug.trim() ? deriveModuleRootFromSlug(slug) : "");

  const nonArchivedProjects = useMemo(
    () => existingProjects.filter(p => p.status !== "ARCHIVED"),
    [existingProjects],
  );

  const primaryDepProject = useMemo(
    () => (selectedDepIds.length > 0 ? nonArchivedProjects.find(p => p.id === selectedDepIds[0]) || null : null),
    [nonArchivedProjects, selectedDepIds],
  );

  const toggleUpstreamDep = (proj: ProjectSummary) => {
    setSelectedDepIds(prev => {
      if (prev.includes(proj.id)) {
        return prev.filter(id => id !== proj.id);
      }
      const next = [...prev, proj.id];
      if (prev.length === 0) {
        setProjToolchain(proj.leanToolchain);
      }
      return next;
    });
  };

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (creating) return;
    setCreating(true);
    setError("");
    try {
      const created = await apiFetch<ProjectSummary>("/api/admin/projects", {
        method: "POST",
        body: JSON.stringify({
          slug: slug.trim(),
          moduleRoot: effectiveModuleRoot.trim() || null,
          title: projTitle.trim(),
          goal: projGoal.trim(),
          leanToolchain: (primaryDepProject ? primaryDepProject.leanToolchain : projToolchain).trim(),
          externalDependencies: externalDeps
            .filter(d => d.name.trim() || d.git.trim() || d.rev.trim())
            .map(d => ({
              name: d.name.trim(),
              git: d.git.trim(),
              rev: d.rev.trim(),
              subDir: d.subDir.trim() || null,
            })),
          dependencies: selectedDepIds.map(id => ({ dependsOnProjectId: id })),
          config: { ...policy },
          gitConfig: gitConfig.enabled ? cleanGitConfig(gitConfig) : null,
        }),
      });
      setSlug(""); setModuleRoot(""); setModuleRootTouched(false);
      setProjTitle(""); setProjGoal(""); setProjToolchain("leanprover/lean4:v4.16.0");
      setExternalDeps([]); setSelectedDepIds([]); setGitConfig(DEFAULT_GIT_CONFIG); setPolicy(DEFAULT_POLICY);
      onCreated(created);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setCreating(false);
    }
  };

  return (
    <Modal open={open} wide title="新建形式化项目（自动初始化模块布局与 GENESIS 卡）" ariaLabel="新建形式化项目" onClose={onClose}>
      <form className="vl-form" onSubmit={handleSubmit}>
        <div className="vl-stat-row">
          <label><span>Slug (项目标识)</span><input required value={slug} onChange={e => setSlug(e.target.value)} placeholder="如 zagier-squares" /></label>
          <label>
            <span>Lean 模块根名 (moduleRoot)</span>
            <input
              required
              value={effectiveModuleRoot}
              onChange={e => { setModuleRootTouched(true); setModuleRoot(e.target.value); }}
              placeholder="如 ZagierSquares（全局唯一，创建后不可改）"
            />
          </label>
          <label><span>项目标题</span><input required value={projTitle} onChange={e => setProjTitle(e.target.value)} placeholder="如 Zagier Two-Squares" /></label>
          <label>
            <span>Lean 工具链</span>
            <input
              required
              disabled={Boolean(primaryDepProject)}
              value={primaryDepProject ? primaryDepProject.leanToolchain : projToolchain}
              onChange={e => setProjToolchain(e.target.value)}
            />
          </label>
        </div>
        <label><span>总目标描述 (Goal)</span><textarea required rows={2} value={projGoal} onChange={e => setProjGoal(e.target.value)} placeholder="简述最终需要形式化的核心数学定理..." /></label>

        {nonArchivedProjects.length > 0 && (
          <div className="vl-dep-box">
            <div className="vl-dep-head">
              <div>
                <strong>上游项目依赖（可选，支持 ACTIVE / COMPLETED 项目）</strong>
                <p className="vl-dep-hint">
                  选择上游项目后将锁定相同的 Lean 工具链并自动合并其外部依赖，同时仍可在下方继续追加其他外部 Lean 依赖。
                </p>
              </div>
              {selectedDepIds.length > 0 && (
                <button type="button" className="vl-btn sm" onClick={() => setSelectedDepIds([])}>
                  清空已选 ({selectedDepIds.length})
                </button>
              )}
            </div>
            <div className="vl-dep-chip-list">
              {nonArchivedProjects.map(p => {
                const selected = selectedDepIds.includes(p.id);
                const toolchainMismatch = Boolean(
                  primaryDepProject &&
                  p.leanToolchain.trim() !== primaryDepProject.leanToolchain.trim(),
                );
                return (
                  <button
                    key={p.id}
                    type="button"
                    disabled={toolchainMismatch && !selected}
                    className={`vl-chip-btn${selected ? " active" : ""}`}
                    onClick={() => toggleUpstreamDep(p)}
                    title={
                      toolchainMismatch
                        ? `Lean 工具链不一致（${p.leanToolchain}），不可与 ${primaryDepProject?.id}（${primaryDepProject?.leanToolchain}）同时依赖`
                        : `${p.title} · moduleRoot=${p.moduleRoot} · ${p.leanToolchain}`
                    }
                  >
                    <code>{p.moduleRoot || p.id}</code>
                    <span>{p.id}</span>
                    <small>{p.status}</small>
                  </button>
                );
              })}
            </div>
            {primaryDepProject && (
              <p className="vl-dep-hint">
                已锁定工具链 <code>{primaryDepProject.leanToolchain}</code>；已选上游项目的外部依赖将自动合并继承，创建后自动在 <code>lakefile.toml</code> 中维护内部依赖段。
              </p>
            )}
          </div>
        )}

        <div className="vl-dep-box">
          <div className="vl-dep-head">
            <div>
              <strong>外部 Lean 依赖（可选）</strong>
              <p className="vl-dep-hint">
                {primaryDepProject
                  ? "已选上游项目已有的外部依赖将在创建时自动合并继承，可在此继续追加其他外部 Lean 依赖（同名包版本须与上游一致）。"
                  : "通过下方预设或输入框添加外部 Git 依赖（仅允许 https://），由平台自动生成规范 lakefile.toml。"}
              </p>
            </div>
            <div className="vl-drive-actions">
              {EXTERNAL_DEP_PRESETS.map(preset => {
                const exists = externalDeps.some(d => d.name.trim().toLowerCase() === preset.name);
                return (
                  <button
                    key={preset.name}
                    type="button"
                    className="vl-btn sm"
                    disabled={exists}
                    onClick={() =>
                      setExternalDeps(prev => [
                        ...prev,
                        { name: preset.name, git: preset.git, rev: toolchainTag(primaryDepProject ? primaryDepProject.leanToolchain : projToolchain), subDir: "" },
                      ])
                    }
                  >
                    {preset.label}
                  </button>
                );
              })}
              <button
                type="button"
                className="vl-btn sm"
                onClick={() =>
                  setExternalDeps(prev => [
                    ...prev,
                    { name: "", git: "", rev: toolchainTag(primaryDepProject ? primaryDepProject.leanToolchain : projToolchain), subDir: "" },
                  ])
                }
              >
                + 自定义依赖
              </button>
            </div>
          </div>

          {externalDeps.length > 0 && (
            <div className="vl-ext-dep-list">
              {externalDeps.map((dep, idx) => (
                <div key={idx} className="vl-ext-dep-row">
                  <label>
                    <span>包名 (name)</span>
                    <input
                      required
                      value={dep.name}
                      onChange={e => setExternalDeps(prev => prev.map((r, i) => (i === idx ? { ...r, name: e.target.value } : r)))}
                      placeholder="如 mathlib"
                    />
                  </label>
                  <label>
                    <span>Git 地址 (https://)</span>
                    <input
                      required
                      value={dep.git}
                      onChange={e => setExternalDeps(prev => prev.map((r, i) => (i === idx ? { ...r, git: e.target.value } : r)))}
                      placeholder="https://github.com/..."
                    />
                  </label>
                  <label>
                    <span>版本 Tag / Commit</span>
                    <input
                      required
                      value={dep.rev}
                      onChange={e => setExternalDeps(prev => prev.map((r, i) => (i === idx ? { ...r, rev: e.target.value } : r)))}
                      placeholder="如 v4.16.0"
                    />
                  </label>
                  <label>
                    <span>子目录 (可选)</span>
                    <input
                      value={dep.subDir}
                      onChange={e => setExternalDeps(prev => prev.map((r, i) => (i === idx ? { ...r, subDir: e.target.value } : r)))}
                      placeholder="可选"
                    />
                  </label>
                  <button
                    type="button"
                    className="vl-btn sm danger"
                    onClick={() => setExternalDeps(prev => prev.filter((_, i) => i !== idx))}
                  >
                    移除
                  </button>
                </div>
              ))}
            </div>
          )}

          {externalDeps.some(d => d.name.trim().toLowerCase() === "mathlib") && (
            <p className="vl-dep-hint">
              算力节点（含中央内置执行器）在拉取工具链与依赖后，会自动执行 <code>lake update --keep-toolchain</code> 与 <code>lake exe cache get</code> 拉取预编译 <code>.olean</code> 缓存，避免从零编译 Mathlib。
            </p>
          )}
        </div>

        <GitConfigFields config={gitConfig} onChange={setGitConfig} />

        <ProjectPolicyFields compact policy={policy} onChange={patch => setPolicy(p => ({ ...p, ...patch }))} />
        {error && <p className="vl-error" role="alert">{error}</p>}
        <div className="vl-form-actions">
          <button type="button" className="vl-btn" onClick={onClose} disabled={creating}>取消</button>
          <button type="submit" className="vl-btn primary" disabled={creating}>{creating ? "创建中…" : "创建项目"}</button>
        </div>
      </form>
    </Modal>
  );
}
