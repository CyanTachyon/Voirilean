import { useEffect, useState, type FormEvent } from "react";
import { X } from "lucide-react";
import { apiFetch } from "../api";
import { VlCheckbox } from "../FormControls";
import type { ProjectSummary } from "../schema";

function buildLakefileTemplate(
  slugVal: string,
  toolchainVal: string,
  withMathlib: boolean,
  revOverride: string
): string {
  const pkgName = (slugVal.trim() || "voirilean_project").replace(/[^a-zA-Z0-9_]/g, "_");
  const rawTc = toolchainVal.trim() || "leanprover/lean4:v4.16.0";
  const inferredRev = rawTc.includes(":") ? rawTc.slice(rawTc.lastIndexOf(":") + 1).trim() : rawTc;
  const rev = revOverride.trim() || inferredRev || "v4.16.0";
  const mathlibBlock = withMathlib
    ? `\n[leanOptions]\npp.unicode.fun = true\nrelaxedAutoImplicit = false\n\n[[require]]\nname = "mathlib"\ngit = "https://github.com/leanprover-community/mathlib4.git"\nrev = "${rev}"`
    : "";
  return [
    `name = "${pkgName}"`,
    `version = "0.1.0"`,
    `defaultTargets = ["Main"]${mathlibBlock}`,
    "",
    `[[lean_lib]]`,
    `name = "Specs"`,
    `srcDir = "src"`,
    "",
    `[[lean_lib]]`,
    `name = "Targets"`,
    `srcDir = "src"`,
    "",
    `[[lean_lib]]`,
    `name = "Impl"`,
    `srcDir = "src"`,
    "",
    `[[lean_lib]]`,
    `name = "Main"`,
    `srcDir = "src"`,
    "",
    `[[lean_lib]]`,
    `name = "Test"`,
    `srcDir = "test"`,
    "",
  ].join("\n");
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
  const [maxChildren, setMaxChildren] = useState(32);
  const [maxDepth, setMaxDepth] = useState(10);
  const [invalidThreshold, setInvalidThreshold] = useState(3);
  const [dedupInvalid, setDedupInvalid] = useState(false);
  const [requireApproval, setRequireApproval] = useState(true);
  const [autoRollbackGenesis, setAutoRollbackGenesis] = useState(false);
  const [requireNotes, setRequireNotes] = useState(true);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState("");

  useEffect(() => {
    if (!open) return;
    setError("");
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open, onClose]);

  if (!open) return null;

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
          config: {
            maxChildrenPerSplit: Number(maxChildren),
            maxSplitDepth: Number(maxDepth),
            invalidStatementThreshold: Number(invalidThreshold),
            deduplicateInvalidBySameUser: dedupInvalid,
            requireTerminalApproval: requireApproval,
            autoRollbackGenesis,
            requireCardNotes: requireNotes,
            allowSorryPaths: [],
          },
        }),
      });
      setSlug("");
      setProjTitle("");
      setProjGoal("");
      setProjOverview("");
      setUseMathlib(false);
      setMathlibRev("");
      setShowAdvancedDeps(false);
      setCustomLakefile("");
      setCustomManifest("");
      onCreated(created);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setCreating(false);
    }
  };

  return (
    <div className="vl-modal-backdrop" onClick={onClose}>
      <div className="vl-modal vl-modal-wide" role="dialog" aria-modal="true" aria-label="新建形式化项目" onClick={e => e.stopPropagation()}>
        <div className="vl-modal-head">
          <h3>新建形式化项目（自动初始化固定目录与 GENESIS 卡）</h3>
          <button type="button" className="icon-button" onClick={onClose} aria-label="关闭"><X size={16} /></button>
        </div>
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
              <strong>Lean 依赖配置</strong>
              <button
                type="button"
                className="vl-btn"
                onClick={() => setShowAdvancedDeps(v => !v)}
              >{showAdvancedDeps ? "收起高级依赖配置" : "高级依赖配置（自定义 lakefile.toml / lake-manifest.json）"}</button>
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
                    <span>自定义 <code>lakefile.toml</code>（可选；须保留 Specs/Targets/Impl/Main/Test 五个 <code>[[lean_lib]]</code>）</span>
                    <div className="vl-drive-actions">
                      <button
                        type="button"
                        className="vl-btn"
                        onClick={() => setCustomLakefile(buildLakefileTemplate(slug, projToolchain, useMathlib, mathlibRev))}
                      >填入模板</button>
                      <label className="vl-btn" style={{ cursor: "pointer" }}>
                        导入文件
                        <input
                          type="file"
                          accept=".toml,.txt"
                          style={{ display: "none" }}
                          onChange={async e => {
                            const f = e.target.files?.[0];
                            if (f) {
                              setCustomLakefile(await f.text());
                              e.target.value = "";
                            }
                          }}
                        />
                      </label>
                    </div>
                  </div>
                  <textarea
                    className="vl-code-textarea"
                    rows={7}
                    spellCheck={false}
                    value={customLakefile}
                    onChange={e => setCustomLakefile(e.target.value)}
                    placeholder="留空则按上方选项自动生成默认 5 库 lakefile.toml；如需引入 batteries / aesop 等任意依赖可在此编辑"
                  />
                </div>

                <div>
                  <div className="vl-dep-head">
                    <span>锁定 <code>lake-manifest.json</code>（可选，留空由节点首次供给时自动解析）</span>
                    <label className="vl-btn" style={{ cursor: "pointer" }}>
                      导入文件
                      <input
                        type="file"
                        accept=".json"
                        style={{ display: "none" }}
                        onChange={async e => {
                          const f = e.target.files?.[0];
                          if (f) {
                            setCustomManifest(await f.text());
                            e.target.value = "";
                          }
                        }}
                      />
                    </label>
                  </div>
                  <textarea
                    className="vl-code-textarea"
                    rows={4}
                    spellCheck={false}
                    value={customManifest}
                    onChange={e => setCustomManifest(e.target.value)}
                    placeholder='{"version": "1.1.0", "packagesDir": ".lake/packages", "packages": [...]}'
                  />
                </div>
              </div>
            )}
          </div>

          <div className="vl-stat-row">
            <label><span>单次 Split 最大子卡</span><input type="number" min={1} max={100} value={maxChildren} onChange={e => setMaxChildren(Number(e.target.value))} /></label>
            <label><span>最大拆卡深度</span><input type="number" min={1} max={32} value={maxDepth} onChange={e => setMaxDepth(Number(e.target.value))} /></label>
            <label><span>报错回退阈值</span><input type="number" min={1} max={20} value={invalidThreshold} onChange={e => setInvalidThreshold(Number(e.target.value))} /></label>
          </div>
          <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fit,minmax(240px,1fr))", gap: 8 }}>
            <VlCheckbox checked={requireApproval} onChange={setRequireApproval} label="TERMINAL 需人工审批" />
            <VlCheckbox checked={dedupInvalid} onChange={setDedupInvalid} label="INVALID_STATEMENT 同用户去重" />
            <VlCheckbox checked={autoRollbackGenesis} onChange={setAutoRollbackGenesis} label="TERMINAL 错误自动退回 GENESIS" />
            <VlCheckbox checked={requireNotes} onChange={setRequireNotes} label="强制填写 notes/<Code>.tex" />
          </div>
          {error && <p className="vl-error" role="alert">{error}</p>}
          <div className="vl-form-actions">
            <button type="button" onClick={onClose} disabled={creating}>取消</button>
            <button type="submit" className="primary" disabled={creating}>{creating ? "创建中…" : "创建项目"}</button>
          </div>
        </form>
      </div>
    </div>
  );
}
