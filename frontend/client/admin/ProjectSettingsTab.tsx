import { useEffect, useState, type FormEvent } from "react";
import { apiFetch } from "../api";
import { VlCheckbox, VlSelect } from "../FormControls";
import type { ProjectSummary } from "../schema";

export function ProjectSettingsTab({
  project,
  onSaved,
  onError,
}: {
  project: ProjectSummary;
  onSaved: (message: string) => void;
  onError: (error: string) => void;
}) {
  const [title, setTitle] = useState(project.title);
  const [goal, setGoal] = useState(project.goal);
  const [status, setStatus] = useState<ProjectSummary["status"]>(project.status);
  const [toolchain, setToolchain] = useState(project.leanToolchain);
  const [maxChildren, setMaxChildren] = useState(project.config.maxChildrenPerSplit);
  const [maxDepth, setMaxDepth] = useState(project.config.maxSplitDepth);
  const [invalidThreshold, setInvalidThreshold] = useState(project.config.invalidStatementThreshold);
  const [dedupInvalid, setDedupInvalid] = useState(project.config.deduplicateInvalidBySameUser);
  const [requireApproval, setRequireApproval] = useState(project.config.requireTerminalApproval);
  const [autoRollbackGenesis, setAutoRollbackGenesis] = useState(project.config.autoRollbackGenesis);
  const [requireNotes, setRequireNotes] = useState(project.config.requireCardNotes);
  const [saving, setSaving] = useState(false);

  // Sync cleanly whenever the selected project or its server-side version changes (e.g. post-create).
  useEffect(() => {
    setTitle(project.title);
    setGoal(project.goal);
    setStatus(project.status);
    setToolchain(project.leanToolchain);
    setMaxChildren(project.config.maxChildrenPerSplit);
    setMaxDepth(project.config.maxSplitDepth);
    setInvalidThreshold(project.config.invalidStatementThreshold);
    setDedupInvalid(project.config.deduplicateInvalidBySameUser);
    setRequireApproval(project.config.requireTerminalApproval);
    setAutoRollbackGenesis(project.config.autoRollbackGenesis);
    setRequireNotes(project.config.requireCardNotes);
  }, [project.id, project.updatedAt]);

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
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
          maxChildrenPerSplit: Number(maxChildren),
          maxSplitDepth: Number(maxDepth),
          invalidStatementThreshold: Number(invalidThreshold),
          deduplicateInvalidBySameUser: dedupInvalid,
          requireTerminalApproval: requireApproval,
          autoRollbackGenesis,
          requireCardNotes: requireNotes,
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
          <label><span>项目标题</span><input required value={title} onChange={e => setTitle(e.target.value)} /></label>
          <label>
            <span>项目状态</span>
            <VlSelect
              ariaLabel="项目状态"
              value={status}
              options={[
                { value: "INITIALIZING", label: "INITIALIZING" },
                { value: "ACTIVE", label: "ACTIVE" },
                { value: "COMPLETED", label: "COMPLETED" },
                { value: "ARCHIVED", label: "ARCHIVED" },
              ]}
              onChange={v => setStatus(v as ProjectSummary["status"])}
            />
          </label>
          <label><span>Lean 工具链</span><input required value={toolchain} onChange={e => setToolchain(e.target.value)} /></label>
        </div>
        <label><span>总目标描述 (Goal)</span><textarea required rows={3} value={goal} onChange={e => setGoal(e.target.value)} /></label>
        <div className="vl-stat-row">
          <label><span>单次 Split 最大子卡数</span><input type="number" min={1} max={100} value={maxChildren} onChange={e => setMaxChildren(Number(e.target.value))} /></label>
          <label><span>最大拆卡深度</span><input type="number" min={1} max={32} value={maxDepth} onChange={e => setMaxDepth(Number(e.target.value))} /></label>
          <label><span>连续命题错误回滚阈值</span><input type="number" min={1} max={20} value={invalidThreshold} onChange={e => setInvalidThreshold(Number(e.target.value))} /></label>
        </div>
        <VlCheckbox checked={requireApproval} onChange={setRequireApproval} label="提交 TERMINAL 后需人工审批 (requireTerminalApproval)" />
        <VlCheckbox checked={dedupInvalid} onChange={setDedupInvalid} label="INVALID_STATEMENT 按同用户去重 (deduplicateInvalidBySameUser)" />
        <VlCheckbox checked={autoRollbackGenesis} onChange={setAutoRollbackGenesis} label="TERMINAL 连续错误自动退回 GENESIS" />
        <VlCheckbox checked={requireNotes} onChange={setRequireNotes} label="验收强制要求非空 notes/<Code>.tex" />
        <div className="vl-form-actions">
          <button type="submit" className="primary" disabled={saving}>{saving ? "保存中…" : "保存配置"}</button>
        </div>
      </form>
    </div>
  );
}
