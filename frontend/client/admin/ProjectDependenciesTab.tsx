import { useCallback, useEffect, useMemo, useState } from "react";
import { ArrowUpCircle, Check, GitBranch, Plus, RefreshCw, Trash2, X } from "lucide-react";
import { ApiError, apiFetch } from "../api";
import { VlSelect } from "../FormControls";
import type {
  ProjectDependenciesResponse,
  ProjectDependencyRequestView,
  ProjectDependencyView,
  ProjectSummary,
} from "../schema";

const ACTION_LABELS: Record<string, string> = {
  ADD: "新增依赖",
  UPGRADE: "升级版本",
  REMOVE: "移除依赖",
};

const REQ_STATUS_LABELS: Record<string, string> = {
  PENDING: "待审批",
  APPROVED: "已批准",
  REJECTED: "已驳回",
  CANCELED: "已取消",
};

export function ProjectDependenciesTab({
  project,
  allProjects,
  readOnly = false,
  onChanged,
  onError,
}: {
  project: ProjectSummary;
  allProjects: ProjectSummary[];
  readOnly?: boolean;
  onChanged: (msg: string) => void;
  onError: (msg: string) => void;
}) {
  const [data, setData] = useState<ProjectDependenciesResponse | null>(null);
  const [loading, setLoading] = useState(false);
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const [selectedUpstreamId, setSelectedUpstreamId] = useState("");
  const [reviewNotes, setReviewNotes] = useState<Record<string, string>>({});
  const [forceRemoveId, setForceRemoveId] = useState<string | null>(null);

  const loadDependencies = useCallback(async (signal?: AbortSignal) => {
    setLoading(true);
    try {
      const res = await apiFetch<ProjectDependenciesResponse>(
        `/api/projects/${encodeURIComponent(project.id)}/dependencies`,
        { signal },
      );
      if (signal?.aborted) return;
      setData(res);
    } catch (err) {
      if (signal?.aborted || (err instanceof DOMException && err.name === "AbortError")) return;
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      if (!signal?.aborted) setLoading(false);
    }
  }, [project.id, onError]);

  useEffect(() => {
    const ac = new AbortController();
    void loadDependencies(ac.signal);
    return () => ac.abort();
  }, [loadDependencies]);

  const directDepIds = useMemo(
    () => new Set((data?.dependencies || []).map(d => d.dependsOnProjectId)),
    [data?.dependencies],
  );

  const addableProjects = useMemo(() => {
    const myEnv = data?.runtimeEnvHash || project.runtimeEnvHash || "";
    return allProjects.filter(p => {
      if (p.id === project.id) return false;
      if (p.status === "ARCHIVED") return false;
      if (directDepIds.has(p.id)) return false;
      if (myEnv && p.runtimeEnvHash && p.runtimeEnvHash !== myEnv) return false;
      return true;
    });
  }, [allProjects, project.id, project.runtimeEnvHash, data?.runtimeEnvHash, directDepIds]);

  const handleAddDep = async () => {
    if (!selectedUpstreamId || busyKey) return;
    setBusyKey("add");
    onError("");
    try {
      const updated = await apiFetch<ProjectDependenciesResponse>(
        `/api/admin/projects/${encodeURIComponent(project.id)}/dependencies`,
        {
          method: "POST",
          body: JSON.stringify({ dependsOnProjectId: selectedUpstreamId }),
        },
      );
      setData(updated);
      setSelectedUpstreamId("");
      onChanged(`已添加上游依赖 ${selectedUpstreamId}`);
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleUpgradeDep = async (dep: ProjectDependencyView) => {
    if (busyKey) return;
    setBusyKey(`upgrade:${dep.dependsOnProjectId}`);
    onError("");
    try {
      const updated = await apiFetch<ProjectDependenciesResponse>(
        `/api/admin/projects/${encodeURIComponent(project.id)}/dependencies`,
        {
          method: "POST",
          body: JSON.stringify({
            dependsOnProjectId: dep.dependsOnProjectId,
            pinnedLeanRevisionSeq: dep.latestLeanRevisionSeq,
          }),
        },
      );
      setData(updated);
      onChanged(`已将上游依赖 ${dep.dependsOnProjectId} 升级至 Rev #${dep.latestLeanRevisionSeq}`);
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleRemoveDep = async (dep: ProjectDependencyView, force = false) => {
    if (busyKey) return;
    setBusyKey(`remove:${dep.dependsOnProjectId}`);
    onError("");
    try {
      const updated = await apiFetch<ProjectDependenciesResponse>(
        `/api/admin/projects/${encodeURIComponent(project.id)}/dependencies/${encodeURIComponent(dep.dependsOnProjectId)}${force ? "?force=true" : ""}`,
        { method: "DELETE" },
      );
      setData(updated);
      setForceRemoveId(null);
      onChanged(`已移除上游依赖 ${dep.dependsOnProjectId}`);
    } catch (err) {
      if (err instanceof ApiError && err.status === 409 && !force) {
        setForceRemoveId(dep.dependsOnProjectId);
      }
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleReviewRequest = async (req: ProjectDependencyRequestView, approved: boolean) => {
    if (busyKey) return;
    setBusyKey(`review:${req.id}`);
    onError("");
    try {
      await apiFetch<ProjectDependencyRequestView>(
        `/api/admin/projects/${encodeURIComponent(project.id)}/dependency-requests/${encodeURIComponent(req.id)}/review`,
        {
          method: "POST",
          body: JSON.stringify({
            approved,
            reviewNote: reviewNotes[req.id]?.trim() || null,
          }),
        },
      );
      await loadDependencies();
      onChanged(
        approved
          ? `已批准并生效依赖申请 (${ACTION_LABELS[req.action] || req.action} ${req.dependsOnProjectId})`
          : `已驳回依赖申请 (${req.dependsOnProjectId})`,
      );
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyKey(null);
    }
  };

  const pendingRequests = (data?.requests || []).filter(r => r.status === "PENDING");
  const historyRequests = (data?.requests || []).filter(r => r.status !== "PENDING");

  return (
    <div className="vl-deps-panel">
      <div className="vl-card-box">
        <div className="vl-deps-section-head">
          <div>
            <h3><GitBranch size={15} /> 直接依赖 ({data?.dependencies.length ?? 0})</h3>
            <p className="muted" style={{ fontSize: 12.5, margin: "4px 0 0" }}>
              本项目模块根 <code>{project.moduleRoot}</code>，可在 Lean 源码中 <code>import &lt;UpstreamModuleRoot&gt;</code> 并通过 <code>.deps/&lt;slug&gt;/</code> 浏览上游导出源码。
            </p>
          </div>
          <button type="button" className="vl-btn sm" disabled={loading} onClick={() => void loadDependencies()}>
            <RefreshCw size={13} /> 刷新
          </button>
        </div>

        {!readOnly && project.status !== "ARCHIVED" && (
          <div className="vl-deps-add-bar">
            <div style={{ flex: 1, minWidth: 220 }}>
              <VlSelect
                ariaLabel="选择待添加的上游项目"
                value={selectedUpstreamId}
                placeholder={addableProjects.length > 0 ? "选择相同 Lean 环境的 ACTIVE / COMPLETED 上游项目…" : "暂无可添加的兼容上游项目"}
                options={addableProjects.map(p => ({
                  value: p.id,
                  label: `${p.title} (${p.slug} · ${p.moduleRoot} · ${p.status})`,
                }))}
                onChange={setSelectedUpstreamId}
              />
            </div>
            <button
              type="button"
              className="vl-btn primary"
              disabled={!selectedUpstreamId || busyKey !== null}
              onClick={handleAddDep}
            >
              <Plus size={14} /> 添加依赖
            </button>
          </div>
        )}

        {loading && !data ? (
          <p className="muted">正在加载项目依赖关系…</p>
        ) : (data?.dependencies.length ?? 0) === 0 ? (
          <p className="muted" style={{ margin: "8px 0 0" }}>当前项目尚未配置直接上游依赖。</p>
        ) : (
          <div className="vl-deps-list">
            {(data?.dependencies || []).map(dep => (
              <div className="vl-deps-row" key={dep.dependsOnProjectId}>
                <div className="vl-deps-row-main">
                  <div className="vl-deps-row-title">
                    <strong>{dep.dependsOnTitle}</strong>
                    <code>{dep.dependsOnProjectId}</code>
                    <span className="vl-badge">{dep.dependsOnModuleRoot}</span>
                    <span className="vl-badge">{dep.dependsOnStatus}</span>
                  </div>
                  <div className="vl-deps-row-meta">
                    <span>锁定版本：<code>Rev #{dep.pinnedLeanRevisionSeq}</code></span>
                    <span>上游最新：<code>Rev #{dep.latestLeanRevisionSeq}</code></span>
                    {dep.updateAvailable && <span className="vl-badge vl-badge-warn">有新版本可升级</span>}
                  </div>
                </div>
                {!readOnly && project.status !== "ARCHIVED" && (
                  <div className="vl-deps-row-actions">
                    {dep.updateAvailable && (
                      <button
                        type="button"
                        className="vl-btn sm primary"
                        disabled={busyKey !== null}
                        onClick={() => void handleUpgradeDep(dep)}
                      >
                        <ArrowUpCircle size={13} /> 升级到 #{dep.latestLeanRevisionSeq}
                      </button>
                    )}
                    {forceRemoveId === dep.dependsOnProjectId ? (
                      <button
                        type="button"
                        className="vl-btn sm danger"
                        disabled={busyKey !== null}
                        onClick={() => void handleRemoveDep(dep, true)}
                      >
                        <Trash2 size={13} /> 强制移除 (force)
                      </button>
                    ) : (
                      <button
                        type="button"
                        className="vl-btn sm"
                        disabled={busyKey !== null}
                        onClick={() => void handleRemoveDep(dep, false)}
                      >
                        <Trash2 size={13} /> 移除
                      </button>
                    )}
                  </div>
                )}
              </div>
            ))}
          </div>
        )}
      </div>

      <div className="vl-deps-two-col">
        <div className="vl-card-box">
          <h4>传递依赖 ({data?.transitiveDependencies.length ?? 0})</h4>
          {(data?.transitiveDependencies.length ?? 0) === 0 ? (
            <p className="muted" style={{ fontSize: 12.5, margin: 0 }}>无额外传递上游依赖。</p>
          ) : (
            <div className="vl-dep-chip-list">
              {(data?.transitiveDependencies || []).map(td => (
                <span className="vl-badge" key={td.dependsOnProjectId}>
                  {td.dependsOnModuleRoot} ({td.dependsOnProjectId} @ #{td.pinnedLeanRevisionSeq})
                  {td.viaProjectIds.length > 0 ? ` ← ${td.viaProjectIds.join(", ")}` : ""}
                </span>
              ))}
            </div>
          )}
        </div>

        <div className="vl-card-box">
          <h4>被以下下游项目依赖 ({data?.dependents.length ?? 0})</h4>
          {(data?.dependents.length ?? 0) === 0 ? (
            <p className="muted" style={{ fontSize: 12.5, margin: 0 }}>暂无下游项目依赖本项目。</p>
          ) : (
            <div className="vl-dep-chip-list">
              {(data?.dependents || []).map(d => (
                <span className="vl-badge" key={d.projectId}>
                  {d.title} ({d.projectId} · {d.moduleRoot} · 锁定 #{d.pinnedLeanRevisionSeq})
                </span>
              ))}
            </div>
          )}
        </div>
      </div>

      <div className="vl-card-box">
        <div className="vl-deps-section-head">
          <h3>
            Agent 依赖变更申请
            {pendingRequests.length > 0 && <span className="vl-pill-alert">{pendingRequests.length}</span>}
          </h3>
        </div>
        {pendingRequests.length === 0 ? (
          <p className="muted" style={{ fontSize: 13, margin: "6px 0 0" }}>暂无待审批的 Agent 依赖变更申请。</p>
        ) : (
          <div className="vl-deps-list">
            {pendingRequests.map(req => (
              <div className="vl-deps-req-card" key={req.id}>
                <div className="vl-deps-row-title">
                  <span className="vl-badge vl-badge-warn">{ACTION_LABELS[req.action] || req.action}</span>
                  <strong>{req.dependsOnTitle}</strong>
                  <code>{req.dependsOnProjectId}</code>
                  <span className="vl-badge">{req.dependsOnModuleRoot}</span>
                  {req.requestedLeanRevisionSeq != null && (
                    <span className="muted" style={{ fontSize: 12 }}>目标 Rev #{req.requestedLeanRevisionSeq}</span>
                  )}
                  {req.cardCode && <span className="vl-badge">卡片 {req.cardCode}</span>}
                </div>
                <p className="vl-deps-req-reason">{req.reason}</p>
                <div className="vl-deps-row-meta">
                  <span>申请人：{req.requestedByDisplayName || req.requestedByUsername || "Agent"}</span>
                  <span>提交时间：{new Date(req.createdAt).toLocaleString()}</span>
                </div>
                {!readOnly && (
                  <div className="vl-deps-review-bar">
                    <input
                      type="text"
                      placeholder="审批备注（可选）"
                      value={reviewNotes[req.id] || ""}
                      onChange={e => setReviewNotes(prev => ({ ...prev, [req.id]: e.target.value }))}
                    />
                    <button
                      type="button"
                      className="vl-btn sm primary"
                      disabled={busyKey !== null}
                      onClick={() => void handleReviewRequest(req, true)}
                    >
                      <Check size={13} /> 批准生效
                    </button>
                    <button
                      type="button"
                      className="vl-btn sm danger"
                      disabled={busyKey !== null}
                      onClick={() => void handleReviewRequest(req, false)}
                    >
                      <X size={13} /> 驳回
                    </button>
                  </div>
                )}
              </div>
            ))}
          </div>
        )}

        {historyRequests.length > 0 && (
          <div className="vl-deps-history">
            <h4>历史申请记录 ({historyRequests.length})</h4>
            <div className="vl-deps-list">
              {historyRequests.slice(0, 15).map(req => (
                <div className="vl-deps-row" key={req.id}>
                  <div className="vl-deps-row-main">
                    <div className="vl-deps-row-title">
                      <span className="vl-badge">{REQ_STATUS_LABELS[req.status] || req.status}</span>
                      <span className="vl-badge">{ACTION_LABELS[req.action] || req.action}</span>
                      <code>{req.dependsOnProjectId}</code>
                      {req.appliedLeanRevisionSeq != null && (
                        <span className="muted" style={{ fontSize: 12 }}>生效 Rev #{req.appliedLeanRevisionSeq}</span>
                      )}
                    </div>
                    <div className="vl-deps-row-meta">
                      <span>{req.reason}</span>
                      {req.reviewNote && <span>· 审批备注：{req.reviewNote}</span>}
                      {req.reviewedByUsername && <span>· 审批人：{req.reviewedByUsername}</span>}
                    </div>
                  </div>
                </div>
              ))}
            </div>
          </div>
        )}
      </div>
    </div>
  );
}
