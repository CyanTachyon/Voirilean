import { useEffect, useState } from "react";
import { Lock, Save } from "lucide-react";
import { ApiError, apiFetch, fetchDocument, isAbortError } from "./api";
import { CodeViewer, CopyButton, FileImportButton } from "./CodeViewer";
import { isProjectAdmin } from "./domain";
import { formatBytes } from "./format";
import { SlidingTabs } from "./FormControls";
import { useDeclarationLinks } from "./hooks";
import { RenderedMathView, useRenderedMath } from "./RenderedMathView";
import type { ProjectSummary, Snapshot, UserProfile } from "./schema";

type OverviewMode = "preview" | "source" | "edit";

export function ProjectOverviewEditor({
  variant,
  project,
  snapshot = null,
  user = null,
  readOnly: readOnlyProp,
  refreshKey = 0,
  onOpenLeanPath,
  onSaved,
  onError,
}: {
  variant: "page" | "tab";
  project: ProjectSummary | null;
  snapshot?: Snapshot | null;
  user?: UserProfile | null;
  readOnly?: boolean;
  refreshKey?: number;
  onOpenLeanPath?: (path: string) => void;
  onSaved?: (message: string) => void;
  onError?: (error: string) => void;
}) {
  const projectId = project?.id || snapshot?.project.id || "";
  const projectSlug = project?.slug || snapshot?.project.slug || "";
  const readOnly = readOnlyProp ?? !isProjectAdmin(user, projectId);
  const defaultMode: OverviewMode = variant === "tab" && !readOnly ? "edit" : "preview";

  const [content, setContent] = useState("");
  const [saved, setSaved] = useState("");
  const [mode, setMode] = useState<OverviewMode>(defaultMode);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  useEffect(() => {
    setMode(variant === "tab" && !readOnly ? "edit" : "preview");
  }, [variant, readOnly, projectId]);

  useEffect(() => {
    if (!projectId) return;
    const ac = new AbortController();
    setLoading(true);
    setError("");
    setNotice("");
    void fetchDocument(projectId, "OVERVIEW.md", ac.signal)
      .then(doc => {
        if (ac.signal.aborted) return;
        const text = doc.content || "";
        setContent(text);
        setSaved(text);
      })
      .catch(err => {
        if (isAbortError(err, ac.signal)) return;
        if (err instanceof ApiError && err.status === 404) {
          setContent("");
          setSaved("");
        } else {
          const msg = err instanceof Error ? err.message : String(err);
          setError(msg);
          onError?.(msg);
        }
      })
      .finally(() => {
        if (!ac.signal.aborted) setLoading(false);
      });
    return () => ac.abort();
  }, [projectId, refreshKey]);

  const effectiveMode: OverviewMode = mode === "edit" && readOnly ? "preview" : mode;
  const declarationLinks = useDeclarationLinks(snapshot?.modules);
  const rendered = useRenderedMath(
    effectiveMode === "preview" ? content : null,
    "markdown",
    declarationLinks,
  );
  const stats = snapshot?.codeStats || project?.codeStats;
  const isDirty = content !== saved;

  const handleSave = async () => {
    if (readOnly || !projectId) return;
    setSaving(true);
    setError("");
    setNotice("");
    onError?.("");
    try {
      await apiFetch(`/api/admin/projects/${encodeURIComponent(projectId)}/overview`, {
        method: "PUT",
        body: JSON.stringify({ content }),
      });
      setSaved(content);
      const msg =
        variant === "page"
          ? "已保存 OVERVIEW.md（纯文档更新不触发 Lean 重验）。"
          : `已更新项目 ${projectSlug} 的 OVERVIEW.md`;
      if (variant === "page") setNotice(msg);
      onSaved?.(msg);
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      setError(msg);
      onError?.(msg);
    } finally {
      setSaving(false);
    }
  };

  const actionsBar = (
    <div className="vl-drive-actions">
      <SlidingTabs<OverviewMode>
        variant="sm"
        ariaLabel="总纲查看模式"
        value={effectiveMode}
        onChange={setMode}
        items={[
          { value: "preview", label: "阅读预览" },
          { value: "source", label: "源码" },
          ...(!readOnly ? [{ value: "edit" as const, label: "编辑" }] : []),
        ]}
      />
      <CopyButton text={content} onError={msg => { setError(msg); onError?.(msg); }} />
      {readOnly ? (
        variant === "tab" ? <span className="vl-readonly-badge"><Lock size={12} /> 只读</span> : null
      ) : (
        <>
          <FileImportButton accept=".md,.markdown,.txt" label="导入本地 .md" onText={text => { setContent(text); setMode("edit"); }} />
          <button
            type="button"
            className="vl-btn primary"
            disabled={saving || !isDirty}
            onClick={() => void handleSave()}
          >
            <Save size={14} /> {saving ? "保存中…" : "保存总纲"}
          </button>
        </>
      )}
    </div>
  );

  const body = loading ? (
    <div className="vl-loading">正在加载 OVERVIEW.md…</div>
  ) : effectiveMode === "edit" && !readOnly ? (
    <textarea
      className={variant === "page" ? "vl-drive-editor vl-code-textarea" : "vl-drive-editor"}
      rows={variant === "page" ? 24 : undefined}
      style={variant === "tab" ? { minHeight: 380 } : undefined}
      value={content}
      onChange={e => setContent(e.target.value)}
      spellCheck={false}
    />
  ) : effectiveMode === "preview" ? (
    content.trim() && rendered ? (
      <RenderedMathView
        rendered={rendered}
        renderKind="markdown"
        currentPath="OVERVIEW.md"
        className={variant === "tab" ? "vl-drive-rendered" : ""}
        showTexNote={false}
        onNavigate={onOpenLeanPath}
      />
    ) : (
      <p className="muted" style={{ margin: 0 }}>项目尚未编写 OVERVIEW.md 总纲。</p>
    )
  ) : (
    <CodeViewer content={content} path="OVERVIEW.md" ariaLabel={`项目总纲 ${projectSlug} OVERVIEW.md`} />
  );

  if (variant === "tab") {
    return (
      <div className="vl-card-box">
        <div className="vl-drive-toolbar">
          <div>
            <h3>项目总纲 (OVERVIEW.md)</h3>
            <small className="muted">
              Agent 通过 <code>vl.sh doc --project {projectSlug} OVERVIEW.md</code> 与看板「全项目计划」直接阅读此文档。
            </small>
          </div>
          {actionsBar}
        </div>
        {body}
      </div>
    );
  }

  return (
    <section className="vl-main-workspace has-project-dock" aria-label="项目总纲">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">PROJECT OVERVIEW · {projectSlug}</div>
          <h1>{project?.title || snapshot?.project.title || "项目总纲"}</h1>
        </div>
        {actionsBar}
      </div>

      {stats && (
        <div className="dossier-kpis" style={{ marginBottom: 18 }}>
          <div className="dossier-kpi">
            <span>净 Lean 代码行</span>
            <strong className="mono">{stats.leanCodeLines.toLocaleString()}</strong>
          </div>
          <div className="dossier-kpi">
            <span>定理 / 定义</span>
            <strong className="mono">{stats.theorems} / {stats.definitions}</strong>
          </div>
          <div className="dossier-kpi">
            <span>数学笔记</span>
            <strong className="mono">{stats.noteFiles} 篇 · {stats.noteLines.toLocaleString()} 行</strong>
          </div>
          <div className="dossier-kpi">
            <span>文献资料</span>
            <strong className="mono">{stats.docFiles} 份 · {formatBytes(stats.docBytes, true)}</strong>
          </div>
        </div>
      )}

      {error && <p className="vl-error" style={{ marginBottom: 14 }}>{error}</p>}
      {notice && <p className="vl-success" style={{ marginBottom: 14 }}>{notice}</p>}

      <div className="vl-card overview-doc-card">{body}</div>
    </section>
  );
}
