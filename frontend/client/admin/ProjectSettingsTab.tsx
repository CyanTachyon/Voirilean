import { useEffect, useState, type FormEvent } from "react";
import { Lock, RefreshCw, Square, Terminal } from "lucide-react";
import { apiFetch, cancelJob } from "../api";
import { badgeToneClass, buildCacheBadgeMeta, jobStateLabel, PROJECT_STATUS_LABELS } from "../domain";
import { clockTime, durationMs, errorMessage } from "../format";
import { VlSelect } from "../FormControls";
import type { ProjectSummary } from "../schema";
import { ProjectPolicyFields, type EditableProjectPolicy } from "./ProjectPolicyFields";

function policyFromProject(project: ProjectSummary): EditableProjectPolicy {
  return { ...project.config };
}

export function ProjectSettingsTab({
  project,
  readOnly = false,
  rebuilding = false,
  onRebuild,
  onOpenJobLog,
  onSaved,
  onRefreshSnapshot,
  onError,
}: {
  project: ProjectSummary;
  readOnly?: boolean;
  rebuilding?: boolean;
  onRebuild?: (clean: boolean) => Promise<void> | void;
  onOpenJobLog?: (jobId: string) => void;
  onSaved: (message: string) => void;
  onRefreshSnapshot?: () => void;
  onError: (error: string) => void;
}) {
  const [title, setTitle] = useState(project.title);
  const [goal, setGoal] = useState(project.goal);
  const [status, setStatus] = useState<ProjectSummary["status"]>(project.status);
  const [toolchain, setToolchain] = useState(project.leanToolchain);
  const [policy, setPolicy] = useState<EditableProjectPolicy>(() => policyFromProject(project));
  const [saving, setSaving] = useState(false);
  const [cancellingRebuild, setCancellingRebuild] = useState(false);

  const bc = project.buildCache;
  const activeJobId = bc?.activeRebuildJobId || null;
  const inspectedJobId = activeJobId || bc?.lastRebuildJobId || null;
  const headLeanRev = project.headLeanRevisionSeq ?? project.headRevisionSeq;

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
    project.config.experimentalFeatures,
  ]);

  const handleCancelRebuild = async () => {
    if (!activeJobId || readOnly) return;
    setCancellingRebuild(true);
    onError("");
    try {
      await cancelJob(activeJobId, "在项目设置页手动取消重编译预热");
      onSaved(`已取消项目 ${project.id} 的重编译作业 ${activeJobId.slice(0, 8)}`);
      onRefreshSnapshot?.();
    } catch (err) {
      onError(errorMessage(err));
    } finally {
      setCancellingRebuild(false);
    }
  };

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
      onSaved(`已保存项目 ${project.id} 的配置与自治策略`);
    } catch (err) {
      onError(errorMessage(err));
    } finally {
      setSaving(false);
    }
  };

  const cacheMeta = buildCacheBadgeMeta(bc);
  const isDirty =
    title.trim() !== project.title ||
    goal.trim() !== project.goal ||
    status !== project.status ||
    toolchain.trim() !== project.leanToolchain ||
    policy.maxChildrenPerSplit !== project.config.maxChildrenPerSplit ||
    policy.maxSplitDepth !== project.config.maxSplitDepth ||
    policy.invalidStatementThreshold !== project.config.invalidStatementThreshold ||
    policy.deduplicateInvalidBySameUser !== project.config.deduplicateInvalidBySameUser ||
    policy.requireTerminalApproval !== project.config.requireTerminalApproval ||
    policy.autoRollbackGenesis !== project.config.autoRollbackGenesis ||
    policy.requireCardNotes !== project.config.requireCardNotes ||
    policy.experimentalFeatures !== project.config.experimentalFeatures;

  return (
    <div style={{ display: "grid", gap: 16 }}>
      <div className="vl-card-box">
        <div style={{ display: "flex", justifyContent: "space-between", alignItems: "flex-start", gap: 12, flexWrap: "wrap" }}>
          <div style={{ flex: "1 1 320px", minWidth: 0 }}>
            <h3 style={{ margin: "0 0 6px" }}>编译校验与中央缓存预热 ({project.moduleRoot})</h3>
            <p className="muted" style={{ margin: 0, fontSize: 13 }}>
              在不改变项目状态（支持进行中 / 已完成 / 已归档项目）与主线版本号的前提下，派发受信任节点执行全量 <code>lake build {project.moduleRoot}</code>、全部 <code>Targets</code> 编译与显式公理审计，并将便携 <code>.olean</code> 产物写入中央共享缓存（若存在同版本依赖快照则自动回填 pinned 缓存）。
            </p>
          </div>
          <div style={{ display: "flex", gap: 6, alignItems: "center", flexWrap: "wrap" }}>
            <span className={badgeToneClass(cacheMeta.tone)}>{cacheMeta.label}</span>
          </div>
        </div>

        <div className="vl-project-meta" style={{ marginTop: 12 }}>
          <span>主线 Lean 版本: #{headLeanRev}（全仓 Rev #{project.headRevisionSeq}）</span>
          <span>中央缓存版本: {bc?.cachedLeanRevisionSeq != null ? `#${bc.cachedLeanRevisionSeq}` : "无"}</span>
          <span>已缓存 .olean 模块: {(bc?.cachedModules ?? 0).toLocaleString()}</span>
          {bc?.lastRebuildState && (
            <span>
              最近重编译: <strong>{jobStateLabel(bc.lastRebuildState)}</strong>
              {bc.lastRebuildDurationMs != null ? ` (${durationMs(bc.lastRebuildDurationMs)})` : ""}
              {bc.lastRebuildFinishedAt != null ? ` · ${clockTime(bc.lastRebuildFinishedAt)}` : ""}
            </span>
          )}
        </div>

        {bc?.lastRebuildState && bc.lastRebuildState !== "PASSED" && bc.lastRebuildFailureReason && (
          <p className="vl-error" style={{ marginTop: 10, marginBottom: 0 }}>
            {bc.lastRebuildState === "CANCELLED" ? "最近取消原因：" : "最近失败原因："}{bc.lastRebuildFailureReason}
          </p>
        )}

        <div className="vl-form-actions" style={{ marginTop: 14, display: "flex", gap: 8, flexWrap: "wrap", alignItems: "center" }}>
          {!readOnly && onRebuild && (
            <>
              <button
                type="button"
                className="vl-btn primary"
                disabled={rebuilding || Boolean(activeJobId)}
                onClick={() => void onRebuild(false)}
              >
                <RefreshCw size={14} /> {activeJobId ? "重编译进行中…" : rebuilding ? "提交中…" : "一键重编译校验 + 预热缓存"}
              </button>
              <button
                type="button"
                className="vl-btn"
                disabled={rebuilding || Boolean(activeJobId)}
                title="跳过节点本地热种子与中央缓存，从零执行全量编译校验"
                onClick={() => void onRebuild(true)}
              >
                <RefreshCw size={14} /> 强制全量重编（跳过缓存）
              </button>
            </>
          )}
          {!readOnly && activeJobId && (
            <button
              type="button"
              className="vl-btn danger"
              disabled={cancellingRebuild}
              onClick={() => void handleCancelRebuild()}
            >
              <Square size={13} /> {cancellingRebuild ? "取消中…" : "取消重编译"}
            </button>
          )}
          {inspectedJobId && onOpenJobLog && (
            <button
              type="button"
              className="vl-btn"
              onClick={() => onOpenJobLog(inspectedJobId)}
            >
              <Terminal size={13} /> {activeJobId ? "查看实时编译日志 ↗" : "查看最近编译日志 ↗"}
            </button>
          )}
        </div>
      </div>

      <div className="vl-card-box">
        <form className="vl-form" onSubmit={handleSubmit}>
          <h3>项目配置与自治策略 ({project.id})</h3>
          <div className="vl-stat-row">
            <label><span>项目标题</span><input required disabled={readOnly} value={title} onChange={e => setTitle(e.target.value)} /></label>
            <label>
              <span>项目状态</span>
              <VlSelect
                ariaLabel="项目状态"
                value={status}
                disabled={readOnly}
                options={(["ACTIVE", "COMPLETED", "ARCHIVED"] as const).map(v => ({
                  value: v,
                  label: `${PROJECT_STATUS_LABELS[v] || v} (${v})`,
                }))}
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
              <button type="submit" className="vl-btn primary" disabled={saving || !isDirty}>{saving ? "保存中…" : "保存配置"}</button>
            )}
          </div>
        </form>
      </div>
    </div>
  );
}
