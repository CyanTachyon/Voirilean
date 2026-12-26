import { useEffect, useMemo, useState } from "react";
import { FolderOpen, Lock, Pencil, Save, X } from "lucide-react";
import { ApiError, apiFetch, fetchDocument } from "./api";
import { CodeViewer, CopyButton, FileImportButton } from "./CodeViewer";
import { isProjectAdmin } from "./domain";
import { errorMessage, formatBytes } from "./format";
import { SkeletonLines, SlidingTabs } from "./FormControls";
import { useDeclarationLinks } from "./hooks";
import { replaceQueryParams } from "./navigation";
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
  onOpenDocs,
  onSaved,
  onError,
}: {
  variant: "page" | "tab";
  project: ProjectSummary | null;
  snapshot?: Snapshot | null;
  user?: UserProfile | null;
  readOnly?: boolean;
  refreshKey?: number;
  onOpenLeanPath?: (path: string, line?: number) => void;
  onOpenDocs?: () => void;
  onSaved?: (message: string) => void;
  onError?: (error: string) => void;
}) {
  const projectId = project?.id || snapshot?.project.id || "";
  const readOnly = readOnlyProp ?? !isProjectAdmin(user, projectId);
  const defaultMode: OverviewMode = (() => {
    if (variant === "page") {
      const qm = new URLSearchParams(location.search).get("omode");
      if (qm === "source" || (qm === "edit" && !readOnly)) return qm;
      return "preview";
    }
    return "preview";
  })();

  const [content, setContent] = useState("");
  const [saved, setSaved] = useState("");
  const [mode, setMode] = useState<OverviewMode>(defaultMode);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  const reportError = (msg: string) => {
    setError(msg);
    onError?.(msg);
  };

  useEffect(() => {
    if (variant === "tab") setMode("preview");
  }, [variant, projectId]);

  useEffect(() => {
    if (variant !== "page") return;
    replaceQueryParams({ omode: mode === "preview" ? null : mode });
  }, [variant, mode]);

  useEffect(() => {
    if (!projectId) return;
    let active = true;
    setLoading(true);
    setError("");
    setNotice("");
    void fetchDocument(projectId, "OVERVIEW.md")
      .then(doc => {
        if (!active) return;
        const text = doc.content || "";
        setContent(text);
        setSaved(text);
      })
      .catch(err => {
        if (!active) return;
        if (err instanceof ApiError && err.status === 404) {
          setContent("");
          setSaved("");
        } else {
          reportError(errorMessage(err));
        }
      })
      .finally(() => {
        if (active) setLoading(false);
      });
    return () => { active = false; };
  }, [projectId, refreshKey]);

  const effectiveMode: OverviewMode = mode === "edit" && readOnly ? "preview" : mode;
  const declarationLinks = useDeclarationLinks(snapshot?.modules);
  const rendered = useRenderedMath(
    effectiveMode === "preview" ? content : null,
    "markdown",
    declarationLinks,
    projectId,
  );
  const renderedDoc = useMemo(
    () =>
      rendered && variant === "page"
        ? { ...rendered, html: rendered.html.replace(/<h1(\b[^>]*)>/gi, "<h2$1>").replace(/<\/h1>/gi, "</h2>") }
        : rendered,
    [rendered, variant],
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
      await apiFetch(`/api/admin/projects/${encodeURIComponent(projectId)}/docs`, {
        method: "POST",
        body: JSON.stringify({ path: "OVERVIEW.md", content }),
      });
      setSaved(content);
      const msg =
        variant === "page"
          ? "已保存 OVERVIEW.md（纯文档更新不触发 Lean 重验）。"
          : `已更新项目 ${projectId} 的 OVERVIEW.md`;
      if (variant === "page") setNotice(msg);
      onSaved?.(msg);
    } catch (err) {
      reportError(errorMessage(err));
    } finally {
      setSaving(false);
    }
  };

  const actionsBar = (
    <div className="vl-drive-actions">
      {effectiveMode !== "edit" && (
        <SlidingTabs<"preview" | "source">
          variant="sm"
          ariaLabel="总纲查看模式"
          value={effectiveMode}
          onChange={setMode}
          items={[
            { value: "preview", label: "阅读预览" },
            { value: "source", label: "源码" },
          ]}
        />
      )}
      <CopyButton text={content} onError={reportError} />
      {readOnly ? (
        variant === "tab" ? <span className="vl-readonly-badge"><Lock size={12} /> 只读</span> : null
      ) : effectiveMode === "edit" ? (
        <>
          <FileImportButton accept=".md,.markdown,.txt" label="导入本地 .md" onText={text => { setContent(text); setMode("edit"); }} />
          <button
            type="button"
            className="vl-btn sm"
            disabled={saving}
            onClick={() => {
              if (isDirty) setContent(saved);
              setMode("preview");
            }}
          >
            <X size={13} /> 退出编辑
          </button>
          <button
            type="button"
            className="vl-btn primary"
            disabled={saving || !isDirty}
            onClick={() => void handleSave()}
          >
            <Save size={14} /> {saving ? "保存中…" : "保存总纲"}
          </button>
        </>
      ) : (
        <button
          type="button"
          className="vl-btn sm"
          onClick={() => setMode("edit")}
        >
          <Pencil size={13} /> 编辑总纲
        </button>
      )}
    </div>
  );

  const body = loading ? (
    <SkeletonLines widths={[["38%", 18], "94%", "86%", "72%"]} gap={12} style={{ padding: "8px 0" }} ariaLabel="正在加载 OVERVIEW.md" />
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
    content.trim() && renderedDoc ? (
      <RenderedMathView
        rendered={renderedDoc}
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
    <CodeViewer content={content} path="OVERVIEW.md" ariaLabel={`项目总纲 ${projectId} OVERVIEW.md`} />
  );

  if (variant === "tab") {
    return (
      <div className="vl-card-box">
        <div className="vl-drive-toolbar">
          <div>
            <h3>项目总纲配置 (OVERVIEW.md)</h3>
            <small className="muted">
              Agent 通过 <code>vl.sh doc --project {projectId} OVERVIEW.md</code> 与项目「总纲」视图直接阅读此文档。
            </small>
          </div>
          {actionsBar}
        </div>
        {body}
      </div>
    );
  }

  return (
    <section className="vl-main-workspace" aria-label="项目总纲">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">
            {project?.title || snapshot?.project.title || "项目"} · {projectId}
          </div>
          <h1>项目总纲</h1>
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
            <strong className="mono">{stats.theorems.toLocaleString()} / {stats.definitions.toLocaleString()}</strong>
          </div>
          <div className="dossier-kpi">
            <span>数学笔记</span>
            <strong className="mono">{stats.noteFiles.toLocaleString()} 篇 · {stats.noteLines.toLocaleString()} 行</strong>
          </div>
          {onOpenDocs ? (
            <button
              type="button"
              className="dossier-kpi dossier-kpi-link"
              onClick={onOpenDocs}
              title="打开项目文件浏览全部源码、参考论文与共享资料"
            >
              <span className="dossier-kpi-link-head">
                <span style={{ display: "inline-flex", alignItems: "center", gap: 4 }}>
                  <FolderOpen size={12} /> 文献资料
                </span>
                <span className="dossier-kpi-action-tag">浏览项目文件 ↗</span>
              </span>
              <strong className="mono">{stats.docFiles.toLocaleString()} 份 · {formatBytes(stats.docBytes, true)}</strong>
            </button>
          ) : (
            <div className="dossier-kpi">
              <span>文献资料</span>
              <strong className="mono">{stats.docFiles.toLocaleString()} 份 · {formatBytes(stats.docBytes, true)}</strong>
            </div>
          )}
        </div>
      )}

      {error && <p className="vl-error" style={{ marginBottom: 14 }}>{error}</p>}
      {notice && <p className="vl-success" style={{ marginBottom: 14 }}>{notice}</p>}

      <div className="vl-card overview-doc-card">{body}</div>
    </section>
  );
}
