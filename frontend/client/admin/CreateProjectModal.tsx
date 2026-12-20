import { useEffect, useMemo, useState, type FormEvent } from "react";
import { apiFetch } from "../api";
import { FileImportButton } from "../CodeViewer";
import { VlCheckbox } from "../FormControls";
import { Modal } from "../Modal";
import type { ProjectSummary } from "../schema";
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

function buildLakefileTemplate(
  slugVal: string,
  moduleRootVal: string,
  toolchainVal: string,
  withMathlib: boolean,
  revOverride: string,
): string {
  const pkgName = (slugVal.trim() || "voirilean_project").replace(/[^a-zA-Z0-9_]/g, "_");
  const modRoot = moduleRootVal.trim() || deriveModuleRootFromSlug(slugVal || "voirilean-project");
  const rawTc = toolchainVal.trim() || "leanprover/lean4:v4.16.0";
  const rev = revOverride.trim() || (rawTc.includes(":") ? rawTc.slice(rawTc.lastIndexOf(":") + 1).trim() : rawTc) || "v4.16.0";
  const mathlibBlock = withMathlib
    ? `\n[leanOptions]\npp.unicode.fun = true\nrelaxedAutoImplicit = false\n\n[[require]]\nname = "mathlib"\ngit = "https://github.com/leanprover-community/mathlib4.git"\nrev = "${rev}"`
    : "";
  const libs = [modRoot, "Targets"].map(n => `[[lean_lib]]\nname = "${n}"\nsrcDir = "src"`).join("\n\n");
  return `name = "${pkgName}"\nversion = "0.1.0"\ndefaultTargets = ["${modRoot}"]${mathlibBlock}\n\n${libs}\n`;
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
  const [projOverview, setProjOverview] = useState("");
  const [useMathlib, setUseMathlib] = useState(false);
  const [mathlibRev, setMathlibRev] = useState("");
  const [selectedDepIds, setSelectedDepIds] = useState<string[]>([]);
  const [showAdvancedDeps, setShowAdvancedDeps] = useState(false);
  const [customLakefile, setCustomLakefile] = useState("");
  const [customManifest, setCustomManifest] = useState("");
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
      const inheritFromId = primaryDepProject ? primaryDepProject.id : null;
      const created = await apiFetch<ProjectSummary>("/api/admin/projects", {
        method: "POST",
        body: JSON.stringify({
          slug: slug.trim(),
          moduleRoot: effectiveModuleRoot.trim() || null,
          title: projTitle.trim(),
          goal: projGoal.trim(),
          leanToolchain: projToolchain.trim(),
          overviewMarkdown: projOverview.trim() || null,
          useMathlib: !inheritFromId && !customLakefile.trim() && useMathlib,
          mathlibRev: mathlibRev.trim() || null,
          lakefileToml: customLakefile.trim() || null,
          lakeManifestJson: customManifest.trim() || null,
          inheritEnvFromProjectId: inheritFromId,
          dependencies: selectedDepIds.map(id => ({ dependsOnProjectId: id })),
          config: { ...policy },
        }),
      });
      setSlug(""); setModuleRoot(""); setModuleRootTouched(false);
      setProjTitle(""); setProjGoal(""); setProjToolchain("leanprover/lean4:v4.16.0"); setProjOverview("");
      setUseMathlib(false); setMathlibRev(""); setSelectedDepIds([]); setShowAdvancedDeps(false);
      setCustomLakefile(""); setCustomManifest(""); setPolicy(DEFAULT_POLICY);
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
        <label><span>OVERVIEW.md 初始总纲（可选，创建后亦可在项目页面编辑）</span><textarea rows={3} value={projOverview} onChange={e => setProjOverview(e.target.value)} /></label>

        {nonArchivedProjects.length > 0 && (
          <div className="vl-dep-box">
            <div className="vl-dep-head">
              <div>
                <strong>上游项目依赖（可选，支持 ACTIVE / COMPLETED 项目）</strong>
                <p className="vl-dep-hint">
                  选择上游项目后将自动继承其 Lean 工具链与外部包环境（<code>runtimeEnvHash</code>），并锁定至上游当前最新 Lean 版本。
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
                const envMismatch = Boolean(
                  primaryDepProject &&
                  primaryDepProject.runtimeEnvHash &&
                  p.runtimeEnvHash &&
                  p.runtimeEnvHash !== primaryDepProject.runtimeEnvHash,
                );
                return (
                  <button
                    key={p.id}
                    type="button"
                    disabled={envMismatch && !selected}
                    className={`vl-chip-btn${selected ? " active" : ""}`}
                    onClick={() => toggleUpstreamDep(p)}
                    title={
                      envMismatch
                        ? `环境哈希不一致（${p.leanToolchain}），不可与 ${primaryDepProject?.slug} 同时依赖`
                        : `${p.title} · moduleRoot=${p.moduleRoot} · ${p.leanToolchain}`
                    }
                  >
                    <code>{p.moduleRoot || p.slug}</code>
                    <span>{p.slug}</span>
                    <small>{p.status}</small>
                  </button>
                );
              })}
            </div>
            {primaryDepProject && (
              <p className="vl-dep-hint">
                已继承 <code>{primaryDepProject.slug}</code> 的工具链（<code>{primaryDepProject.leanToolchain}</code>）与外部包配置；创建后将自动在 <code>lakefile.toml</code> 中维护内部依赖段。
              </p>
            )}
          </div>
        )}

        <div className="vl-dep-box">
          <div className="vl-dep-head">
            <div>
              <strong>外部 Lean 依赖配置</strong>
              <p className="vl-dep-hint">可选自定义 <code>lakefile.toml</code> / <code>lake-manifest.json</code></p>
            </div>
            <button type="button" className="vl-btn sm" onClick={() => setShowAdvancedDeps(v => !v)}>
              {showAdvancedDeps ? "收起高级依赖" : "高级依赖配置"}
            </button>
          </div>
          <VlCheckbox
            disabled={Boolean(primaryDepProject) || !!customLakefile.trim()}
            checked={useMathlib}
            onChange={setUseMathlib}
            label={`启用 Mathlib 依赖${primaryDepProject ? `（已自动继承自 ${primaryDepProject.slug}）` : customLakefile.trim() ? "（当前由下方自定义 lakefile.toml 接管）" : ""}`}
          />
          {useMathlib && !primaryDepProject && !customLakefile.trim() && (
            <div className="vl-dep-sub">
              <label>
                <span>Mathlib 版本 Tag (rev)</span>
                <input
                  value={mathlibRev}
                  onChange={e => setMathlibRev(e.target.value)}
                  placeholder={`留空默认与工具链一致（如 ${projToolchain.includes(":") ? projToolchain.slice(projToolchain.lastIndexOf(":") + 1) : "v4.16.0"}）`}
                />
              </label>
              <p className="vl-dep-hint">
                算力节点（含中央内置执行器）在拉取工具链与依赖后，会自动执行 <code>lake update --keep-toolchain</code> 与 <code>lake exe cache get</code> 拉取预编译 <code>.olean</code> 缓存，避免从零编译 Mathlib。
              </p>
            </div>
          )}

          {showAdvancedDeps && (
            <div className="vl-dep-advanced">
              <div>
                <div className="vl-dep-head">
                  <span>自定义 <code>lakefile.toml</code>（可选；须保留 <code>{effectiveModuleRoot || "<ModuleRoot>"}</code> 与 <code>Targets</code> 两个 <code>[[lean_lib]]</code>）</span>
                  <div className="vl-drive-actions">
                    <button
                      type="button"
                      className="vl-btn"
                      onClick={() => setCustomLakefile(buildLakefileTemplate(slug, effectiveModuleRoot, projToolchain, useMathlib, mathlibRev))}
                    >
                      填入模板
                    </button>
                    <FileImportButton accept=".toml,.txt" onText={setCustomLakefile} />
                  </div>
                </div>
                <textarea className="vl-code-textarea" rows={7} spellCheck={false} value={customLakefile} onChange={e => setCustomLakefile(e.target.value)} placeholder="留空则按上方选项自动生成默认 2 库（<ModuleRoot> + Targets）lakefile.toml；如需引入 batteries / aesop 等外部依赖可在此编辑" />
              </div>
              <div>
                <div className="vl-dep-head">
                  <span>锁定 <code>lake-manifest.json</code>（可选，留空由节点首次供给时自动解析）</span>
                  <FileImportButton accept=".json" onText={setCustomManifest} />
                </div>
                <textarea className="vl-code-textarea" rows={4} spellCheck={false} value={customManifest} onChange={e => setCustomManifest(e.target.value)} placeholder='{"version": "1.1.0", "packagesDir": ".lake/packages", "packages": [...]}' />
              </div>
            </div>
          )}
        </div>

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
