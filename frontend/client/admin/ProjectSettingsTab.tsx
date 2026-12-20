import { useEffect, useState, type FormEvent } from "react";
import { Lock } from "lucide-react";
import { apiFetch } from "../api";
import { VlSelect } from "../FormControls";
import type { ProjectSummary } from "../schema";
import { ProjectPolicyFields, type EditableProjectPolicy } from "./ProjectPolicyFields";

function policyFromProject(project: ProjectSummary): EditableProjectPolicy {
  return {
    maxChildrenPerSplit: project.config.maxChildrenPerSplit,
    maxSplitDepth: project.config.maxSplitDepth,
    invalidStatementThreshold: project.config.invalidStatementThreshold,
    deduplicateInvalidBySameUser: project.config.deduplicateInvalidBySameUser,
    requireTerminalApproval: project.config.requireTerminalApproval,
    autoRollbackGenesis: project.config.autoRollbackGenesis,
    requireCardNotes: project.config.requireCardNotes,
  };
}

export function ProjectSettingsTab({
  project,
  readOnly = false,
  onSaved,
  onError,
}: {
  project: ProjectSummary;
  readOnly?: boolean;
  onSaved: (message: string) => void;
  onError: (error: string) => void;
}) {
  const [title, setTitle] = useState(project.title);
  const [goal, setGoal] = useState(project.goal);
  const [status, setStatus] = useState<ProjectSummary["status"]>(project.status);
  const [toolchain, setToolchain] = useState(project.leanToolchain);
  const [policy, setPolicy] = useState<EditableProjectPolicy>(() => policyFromProject(project));
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    setTitle(project.title);
    setGoal(project.goal);
    setStatus(project.status);
    setToolchain(project.leanToolchain);
    setPolicy(policyFromProject(project));
  }, [
    project.id,
    project.title,
    project.goal,
    project.status,
    project.leanToolchain,
    project.config.maxChildrenPerSplit,
    project.config.maxSplitDepth,
    project.config.invalidStatementThreshold,
    project.config.deduplicateInvalidBySameUser,
    project.config.requireTerminalApproval,
    project.config.autoRollbackGenesis,
    project.config.requireCardNotes,
  ]);

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (readOnly) return;
    setSaving(true);
    onError("");
    try {
      await apiFetch(`/api/admin/projects/${encodeURIComponent(project.id)}/config`, {
        method: "PATCH",
        body: JSON.stringify({
          title: title.trim(),
          goal: goal.trim(),
          status,
          leanToolchain: toolchain.trim(),
          ...policy,
        }),
      });
      onSaved(`已保存项目 ${project.slug} 的配置与自治策略`);
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setSaving(false);
    }
  };

  return (
    <div className="vl-card-box">
      <form className="vl-form" onSubmit={handleSubmit}>
        <h3>项目配置与自治策略 ({project.slug})</h3>
        <div className="vl-stat-row">
          <label><span>项目标题</span><input required disabled={readOnly} value={title} onChange={e => setTitle(e.target.value)} /></label>
          <label>
            <span>项目状态</span>
            <VlSelect
              ariaLabel="项目状态"
              value={status}
              disabled={readOnly}
              options={["ACTIVE", "COMPLETED", "ARCHIVED"].map(v => ({ value: v, label: v }))}
              onChange={v => setStatus(v as ProjectSummary["status"])}
            />
          </label>
          <label><span>Lean 工具链</span><input required disabled={readOnly} value={toolchain} onChange={e => setToolchain(e.target.value)} /></label>
        </div>
        <label><span>总目标描述 (Goal)</span><textarea required rows={3} disabled={readOnly} value={goal} onChange={e => setGoal(e.target.value)} /></label>
        <ProjectPolicyFields policy={policy} disabled={readOnly} onChange={patch => setPolicy(p => ({ ...p, ...patch }))} />
        <div className="vl-form-actions">
          {readOnly ? (
            <span className="vl-readonly-badge">
              <Lock size={12} /> 只读模式（仅全局管理员或本项目管理员可修改配置）
            </span>
          ) : (
            <button type="submit" className="vl-btn primary" disabled={saving}>{saving ? "保存中…" : "保存配置"}</button>
          )}
        </div>
      </form>
    </div>
  );
}
