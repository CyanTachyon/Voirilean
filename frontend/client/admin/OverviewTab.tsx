import { useEffect, useState } from "react";
import { apiFetch } from "../api";
import { FileImportButton } from "../CodeViewer";
import type { ProjectSummary } from "../schema";

export function OverviewTab({
  project,
  initialContent,
  onSaved,
  onError,
}: {
  project: ProjectSummary;
  initialContent: string;
  onSaved: (content: string, message: string) => void;
  onError: (error: string) => void;
}) {
  const [content, setContent] = useState(initialContent);
  const [saved, setSaved] = useState(initialContent);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    setContent(initialContent);
    setSaved(initialContent);
  }, [project.id, initialContent]);

  const handleSave = async () => {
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
          <FileImportButton accept=".md,.markdown,.txt" label="导入本地 .md" onText={setContent} />
          <button
            type="button"
            className="vl-btn primary"
            disabled={saving || content === saved}
            onClick={() => void handleSave()}
          >
            {saving ? "保存中…" : "保存总纲"}
          </button>
        </div>
      </div>
      <textarea
        className="vl-drive-editor"
        style={{ minHeight: 380 }}
        value={content}
        onChange={e => setContent(e.target.value)}
        spellCheck={false}
      />
    </div>
  );
}
