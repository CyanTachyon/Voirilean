import { useEffect, useMemo, useState } from "react";
import { Edit3, Save, X } from "lucide-react";
import { ApiError, apiFetch } from "../api";
import { isProjectAdmin } from "../domain";
import { formatBytes } from "../format";
import { RenderedMathView, useRenderedMath } from "../RenderedMathView";
import type { ProjectDocument, ProjectSummary, Snapshot, UserProfile } from "../schema";

interface OverviewViewProps {
  project: ProjectSummary | null;
  snapshot: Snapshot | null;
  user: UserProfile | null;
  onOpenLeanPath: (path: string) => void;
  onSaved: () => void;
}

export function OverviewView({
  project,
  snapshot,
  user,
  onOpenLeanPath,
  onSaved,
}: OverviewViewProps) {
  const projectId = project?.id || snapshot?.project.id || "";
  const canEdit = isProjectAdmin(user, projectId);
  const [content, setContent] = useState("");
  const [draft, setDraft] = useState("");
  const [editing, setEditing] = useState(false);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  useEffect(() => {
    if (!projectId) return;
    const ac = new AbortController();
    setLoading(true);
    setError("");
    setEditing(false);
    void apiFetch<ProjectDocument>(
      `/api/document?projectId=${encodeURIComponent(projectId)}&path=OVERVIEW.md`,
      { signal: ac.signal },
    )
      .then(doc => {
        if (!ac.signal.aborted) {
          setContent(doc.content || "");
          setDraft(doc.content || "");
        }
      })
      .catch(err => {
        if (ac.signal.aborted) return;
        if (err instanceof ApiError && err.status === 404) {
          setContent("");
          setDraft("");
        } else {
          setError(err instanceof Error ? err.message : String(err));
        }
      })
      .finally(() => {
        if (!ac.signal.aborted) setLoading(false);
      });
    return () => ac.abort();
  }, [projectId]);

  const declarationLinks = useMemo(
    () =>
      (snapshot?.modules || []).flatMap(m =>
        m.declarationIndex.map(d => ({ name: d.name, path: m.path, line: d.line })),
      ),
    [snapshot?.modules],
  );
  const rendered = useRenderedMath(content, "markdown", declarationLinks);
  const stats = snapshot?.codeStats || project?.codeStats;

  const saveOverview = async () => {
    if (!projectId) return;
    setSaving(true);
    setError("");
    setNotice("");
    try {
      await apiFetch(`/api/admin/projects/${encodeURIComponent(projectId)}/overview`, {
        method: "PUT",
        body: JSON.stringify({ content: draft }),
      });
      setContent(draft);
      setEditing(false);
      setNotice("已保存 OVERVIEW.md（纯文档更新不触发 Lean 重验）。");
      onSaved();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setSaving(false);
    }
  };

  return (
    <section className="vl-main-workspace has-project-dock" aria-label="项目总纲">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">PROJECT OVERVIEW · {project?.slug || snapshot?.project.slug}</div>
          <h1>{project?.title || snapshot?.project.title || "项目总纲"}</h1>
        </div>
        {canEdit && (
          <div style={{ display: "flex", gap: 8 }}>
            {editing ? (
              <>
                <button type="button" className="vl-btn" onClick={() => { setEditing(false); setDraft(content); }} disabled={saving}>
                  <X size={14} /> 取消
                </button>
                <button type="button" className="vl-btn primary" onClick={() => void saveOverview()} disabled={saving}>
                  <Save size={14} /> {saving ? "保存中…" : "保存总纲"}
                </button>
              </>
            ) : (
              <button type="button" className="vl-btn" onClick={() => setEditing(true)}>
                <Edit3 size={14} /> 编辑 OVERVIEW.md
              </button>
            )}
          </div>
        )}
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

      <div className="vl-card" style={{ padding: "26px 32px" }}>
        {loading ? (
          <div className="vl-loading">正在加载 OVERVIEW.md…</div>
        ) : editing ? (
          <textarea
            className="vl-code-textarea"
            rows={24}
            style={{ width: "100%", padding: 14, borderRadius: 14, border: "1px solid var(--border-strong)", background: "var(--surface-2)" }}
            value={draft}
            onChange={e => setDraft(e.target.value)}
          />
        ) : content.trim() && rendered ? (
          <RenderedMathView rendered={rendered} renderKind="markdown" currentPath="OVERVIEW.md" onNavigate={onOpenLeanPath} />
        ) : (
          <p className="muted" style={{ margin: 0 }}>项目尚未编写 OVERVIEW.md 总纲。</p>
        )}
      </div>
    </section>
  );
}
