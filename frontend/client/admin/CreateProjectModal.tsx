import { useEffect, useState, type FormEvent } from "react";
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

function buildLakefileTemplate(slugVal: string, toolchainVal: string, withMathlib: boolean, revOverride: string): string {
  const pkgName = (slugVal.trim() || "voirilean_project").replace(/[^a-zA-Z0-9_]/g, "_");
  const rawTc = toolchainVal.trim() || "leanprover/lean4:v4.16.0";
  const rev = revOverride.trim() || (rawTc.includes(":") ? rawTc.slice(rawTc.lastIndexOf(":") + 1).trim() : rawTc) || "v4.16.0";
  const mathlibBlock = withMathlib
    ? `\n[leanOptions]\npp.unicode.fun = true\nrelaxedAutoImplicit = false\n\n[[require]]\nname = "mathlib"\ngit = "https://github.com/leanprover-community/mathlib4.git"\nrev = "${rev}"`
    : "";
  const libs = ["Specs", "Targets", "Impl", "Main"].map(n => `[[lean_lib]]\nname = "${n}"\nsrcDir = "src"`).join("\n\n");
  return `name = "${pkgName}"\nversion = "0.1.0"\ndefaultTargets = ["Main"]${mathlibBlock}\n\n${libs}\n`;
}

export function CreateProjectModal({
  open,
  onClose,
  onCreated,
}: {
  open: boolean;
  onClose: () => void;
  onCreated: (project: ProjectSummary) => void;
}) {
  const [slug, setSlug] = useState("");
  const [projTitle, setProjTitle] = useState("");
  const [projGoal, setProjGoal] = useState("");
  const [projToolchain, setProjToolchain] = useState("leanprover/lean4:v4.16.0");
  const [projOverview, setProjOverview] = useState("");
  const [useMathlib, setUseMathlib] = useState(false);
  const [mathlibRev, setMathlibRev] = useState("");
  const [showAdvancedDeps, setShowAdvancedDeps] = useState(false);
  const [customLakefile, setCustomLakefile] = useState("");
  const [customManifest, setCustomManifest] = useState("");
  const [policy, setPolicy] = useState<EditableProjectPolicy>(DEFAULT_POLICY);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState("");

  useEffect(() => { if (open) setError(""); }, [open]);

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
          title: projTitle.trim(),
          goal: projGoal.trim(),
          leanToolchain: projToolchain.trim(),
          overviewMarkdown: projOverview.trim() || null,
          useMathlib: !customLakefile.trim() && useMathlib,
          mathlibRev: mathlibRev.trim() || null,
          lakefileToml: customLakefile.trim() || null,
          lakeManifestJson: customManifest.trim() || null,
          config: { ...policy },
        }),
      });
      setSlug(""); setProjTitle(""); setProjGoal(""); setProjToolchain("leanprover/lean4:v4.16.0"); setProjOverview("");
      setUseMathlib(false); setMathlibRev(""); setShowAdvancedDeps(false);
      setCustomLakefile(""); setCustomManifest(""); setPolicy(DEFAULT_POLICY);
      onCreated(created);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setCreating(false);
    }
  };

  return (
    <Modal open={open} wide title="新建形式化项目（自动初始化固定目录与 GENESIS 卡）" ariaLabel="新建形式化项目" onClose={onClose}>
      <form className="vl-form" onSubmit={handleSubmit}>
        <div className="vl-stat-row">
          <label><span>Slug (项目标识)</span><input required value={slug} onChange={e => setSlug(e.target.value)} placeholder="如 zagier-squares" /></label>
          <label><span>项目标题</span><input required value={projTitle} onChange={e => setProjTitle(e.target.value)} placeholder="如 Zagier Two-Squares" /></label>
          <label><span>Lean 工具链</span><input required value={projToolchain} onChange={e => setProjToolchain(e.target.value)} /></label>
        </div>
        <label><span>总目标描述 (Goal)</span><textarea required rows={2} value={projGoal} onChange={e => setProjGoal(e.target.value)} placeholder="简述最终需要形式化的核心数学定理..." /></label>
        <label><span>OVERVIEW.md 初始总纲（可选，创建后亦可在项目页面编辑）</span><textarea rows={3} value={projOverview} onChange={e => setProjOverview(e.target.value)} /></label>

        <div className="vl-dep-box">
          <div className="vl-dep-head">
            <div>
              <strong>Lean 依赖配置</strong>
              <p className="vl-dep-hint">可选自定义 <code>lakefile.toml</code> / <code>lake-manifest.json</code></p>
            </div>
            <button type="button" className="vl-btn sm" onClick={() => setShowAdvancedDeps(v => !v)}>
              {showAdvancedDeps ? "收起高级依赖" : "高级依赖配置"}
            </button>
          </div>
          <VlCheckbox
            disabled={!!customLakefile.trim()}
            checked={useMathlib}
            onChange={setUseMathlib}
            label={`启用 Mathlib 依赖${customLakefile.trim() ? "（当前由下方自定义 lakefile.toml 接管）" : ""}`}
          />
          {useMathlib && !customLakefile.trim() && (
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
                  <span>自定义 <code>lakefile.toml</code>（可选；须保留 Specs/Targets/Impl/Main 四个 <code>[[lean_lib]]</code>）</span>
                  <div className="vl-drive-actions">
                    <button type="button" className="vl-btn" onClick={() => setCustomLakefile(buildLakefileTemplate(slug, projToolchain, useMathlib, mathlibRev))}>填入模板</button>
                    <FileImportButton accept=".toml,.txt" onText={setCustomLakefile} />
                  </div>
                </div>
                <textarea className="vl-code-textarea" rows={7} spellCheck={false} value={customLakefile} onChange={e => setCustomLakefile(e.target.value)} placeholder="留空则按上方选项自动生成默认 4 库 lakefile.toml；如需引入 batteries / aesop 等任意依赖可在此编辑" />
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
