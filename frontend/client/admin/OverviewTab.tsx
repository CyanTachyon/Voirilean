import { useEffect, useState } from "react";
import { Lock } from "lucide-react";
import { apiFetch } from "../api";
import { CodeViewer, CopyButton, FileImportButton } from "../CodeViewer";
import { RenderedMathView, useRenderedMath } from "../RenderedMathView";
import type { ProjectSummary } from "../schema";

export function OverviewTab({
  project,
  initialContent,
  readOnly = false,
  onSaved,
  onError,
}: {
  project: ProjectSummary;
  initialContent: string;
  readOnly?: boolean;
  onSaved: (content: string, message: string) => void;
  onError: (error: string) => void;
}) {
  const [content, setContent] = useState(initialContent);
  const [saved, setSaved] = useState(initialContent);
  const [saving, setSaving] = useState(false);
  const [mode, setMode] = useState<"preview" | "source" | "edit">(readOnly ? "preview" : "edit");

  useEffect(() => {
    setContent(initialContent);
    setSaved(initialContent);
  }, [project.id, initialContent]);

  useEffect(() => {
    setMode(readOnly ? "preview" : "edit");
  }, [readOnly, project.id]);

  const effectiveMode: "preview" | "source" | "edit" =
    mode === "edit" && readOnly ? "preview" : mode;
  const rendered = useRenderedMath(effectiveMode === "preview" ? content : null, "markdown");

  const handleSave = async () => {
    if (readOnly) return;
    setSaving(true);
    onError("");
    try {
      await apiFetch(`/api/admin/projects/${encodeURIComponent(project.id)}/overview`, {
        method: "PUT",
        body: JSON.stringify({ content }),
      });
      setSaved(content);
      onSaved(content, `已更新项目 ${project.slug} 的 OVERVIEW.md`);
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setSaving(false);
    }
  };

  return (
    <div className="vl-card-box">
      <div className="vl-drive-toolbar">
        <div>
          <h3>项目总纲 (OVERVIEW.md)</h3>
          <small className="muted">Agent 通过 <code>vl.sh doc --project {project.slug} OVERVIEW.md</code> 与看板「全项目计划」直接阅读此文档。</small>
        </div>
        <div className="vl-drive-actions">
          <div className="vl-preview-tabs" role="tablist" aria-label="总纲查看模式">
            <button
              type="button"
              role="tab"
              aria-selected={effectiveMode === "preview"}
              className={effectiveMode === "preview" ? "active" : ""}
              onClick={() => setMode("preview")}
            >
              阅读预览
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={effectiveMode === "source"}
              className={effectiveMode === "source" ? "active" : ""}
              onClick={() => setMode("source")}
            >
              源码
            </button>
            {!readOnly && (
              <button
                type="button"
                role="tab"
                aria-selected={effectiveMode === "edit"}
                className={effectiveMode === "edit" ? "active" : ""}
                onClick={() => setMode("edit")}
              >
                编辑
              </button>
            )}
          </div>
          <CopyButton text={content} onError={onError} />
          {readOnly ? (
            <span className="vl-readonly-badge"><Lock size={12} /> 只读</span>
          ) : (
            <>
              <FileImportButton accept=".md,.markdown,.txt" label="导入本地 .md" onText={setContent} />
              <button
                type="button"
                className="vl-btn primary"
                disabled={saving || content === saved}
                onClick={() => void handleSave()}
              >
                {saving ? "保存中…" : "保存总纲"}
              </button>
            </>
          )}
        </div>
      </div>
      {effectiveMode === "edit" && !readOnly ? (
        <textarea
          className="vl-drive-editor"
          style={{ minHeight: 380 }}
          value={content}
          onChange={e => setContent(e.target.value)}
          spellCheck={false}
        />
      ) : effectiveMode === "preview" && rendered ? (
        <RenderedMathView
          rendered={rendered}
          renderKind="markdown"
          currentPath="OVERVIEW.md"
          className="vl-drive-rendered"
          showTexNote={false}
        />
      ) : (
        <CodeViewer content={content} path="OVERVIEW.md" ariaLabel={`项目总纲 ${project.slug} OVERVIEW.md`} />
      )}
    </div>
  );
}
