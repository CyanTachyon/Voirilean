import { useState } from "react";
import { Eye, Plus, RefreshCw, Settings } from "lucide-react";
import { badgeToneClass, buildCacheBadgeMeta, isProjectAdmin, PROJECT_STATUS_LABELS, projectStatusTone } from "../domain";
import { SlidingTabs } from "../FormControls";
import type { ProjectSummary, UserProfile } from "../schema";

type ProjectStatusFilter = "all" | "ACTIVE" | "COMPLETED" | "ARCHIVED";

export function ProjectListView({
  projects,
  user = null,
  canCreateProject = false,
  rebuildingProjectId = null,
  pendingApprovalProjectIds = [],
  onCreateProject,
  onOpenProject,
  onRebuildProject,
}: {
  projects: ProjectSummary[];
  user?: UserProfile | null;
  canCreateProject?: boolean;
  rebuildingProjectId?: string | null;
  pendingApprovalProjectIds?: readonly string[];
  onCreateProject?: () => void;
  onOpenProject: (project: ProjectSummary) => void;
  onRebuildProject?: (project: ProjectSummary) => void;
}) {
  const [statusFilter, setStatusFilter] = useState<ProjectStatusFilter>("all");
  const statusCounts = projects.reduce(
    (acc, p) => {
      if (p.status === "ACTIVE") acc.ACTIVE += 1;
      else if (p.status === "COMPLETED") acc.COMPLETED += 1;
      else if (p.status === "ARCHIVED") acc.ARCHIVED += 1;
      return acc;
    },
    { ACTIVE: 0, COMPLETED: 0, ARCHIVED: 0 },
  );
  const visibleProjects = statusFilter === "all" ? projects : projects.filter(p => p.status === statusFilter);
  const statusItems = [
    { value: "all" as const, label: `全部 (${projects.length})` },
    ...(statusCounts.ACTIVE > 0 ? [{ value: "ACTIVE" as const, label: `进行中 (${statusCounts.ACTIVE})` }] : []),
    ...(statusCounts.COMPLETED > 0 ? [{ value: "COMPLETED" as const, label: `已完成 (${statusCounts.COMPLETED})` }] : []),
    ...(statusCounts.ARCHIVED > 0 ? [{ value: "ARCHIVED" as const, label: `已归档 (${statusCounts.ARCHIVED})` }] : []),
  ];
  const cardPct = (p: ProjectSummary) =>
    p.totalCards > 0
      ? (p.completedCards < p.totalCards ? Math.min(99, Math.round((p.completedCards / p.totalCards) * 100)) : 100)
      : 0;

  return (
    <>
      {(projects.length > 1 || (canCreateProject && onCreateProject)) && (
        <div className="vl-drive-toolbar">
          {projects.length > 1 && statusItems.length > 2 ? (
            <SlidingTabs<ProjectStatusFilter>
              variant="sm"
              ariaLabel="按项目状态筛选"
              value={statusFilter}
              onChange={setStatusFilter}
              items={statusItems}
            />
          ) : (
            <span className="muted" style={{ fontSize: 13 }}>项目列表 ({projects.length})</span>
          )}
          {canCreateProject && onCreateProject && (
            <button type="button" className="vl-btn primary" onClick={onCreateProject}>
              <Plus size={15} /> 新建项目
            </button>
          )}
        </div>
      )}
      {visibleProjects.length === 0 ? (
        <div className="vl-card-box">
          <p className="muted">
            {projects.length > 0
              ? "当前状态筛选下暂无项目。"
              : canCreateProject
                ? "暂无形式化项目，请点击上方「新建项目」创建一个项目。"
                : "暂无形式化项目。"}
          </p>
        </div>
      ) : (
        <div className="vl-user-table-wrap vl-resp-table-wrap">
          <table className="vl-user-table vl-resp-table">
            <thead>
              <tr>
                <th>项目</th>
                <th>状态</th>
                <th style={{ width: 170 }}>有效进度</th>
                <th>编译缓存与工具链</th>
                <th>运行与依赖</th>
                <th style={{ textAlign: "left" }}>操作</th>
              </tr>
            </thead>
            <tbody>
              {visibleProjects.map(p => {
                const pct = cardPct(p);
                const canManage = isProjectAdmin(user, p.id);
                const cacheMeta = p.buildCache ? buildCacheBadgeMeta(p.buildCache) : null;
                return (
                  <tr key={p.id}>
                    <td className="vl-resp-primary" data-label="项目">
                      <div style={{ display: "flex", flexDirection: "column", gap: 2, minWidth: 0 }}>
                        <button
                          type="button"
                          className="vl-card-title-btn"
                          style={{ fontSize: 14, fontWeight: 600 }}
                          onClick={() => onOpenProject(p)}
                        >
                          {p.title}
                        </button>
                        <div className="mono" style={{ fontSize: 11.5, color: "var(--text-3)", display: "flex", flexWrap: "wrap", gap: "2px 8px" }}>
                          <span>{p.id}</span>
                          {p.moduleRoot && <span>· {p.moduleRoot}</span>}
                        </div>
                      </div>
                    </td>
                    <td data-label="状态">
                      <div style={{ display: "flex", flexWrap: "wrap", gap: 5 }}>
                        <span className={badgeToneClass(projectStatusTone(p.status))}>{PROJECT_STATUS_LABELS[p.status] || p.status}</span>
                        {pendingApprovalProjectIds.includes(p.id) && <span className="vl-badge tone-warn">待审批</span>}
                        {(p.pendingDependencyRequests ?? 0) > 0 && <span className="vl-badge tone-warn">待审依赖 {p.pendingDependencyRequests}</span>}
                        {!canManage ? (
                          <span className="vl-badge">只读</span>
                        ) : user?.permission !== "ADMIN" ? (
                          <span className="vl-badge tone-info">项目管理员</span>
                        ) : null}
                      </div>
                    </td>
                    <td data-label="有效进度">
                      <div style={{ display: "flex", flexDirection: "column", gap: 5, minWidth: 132 }}>
                        <span className="mono" style={{ fontSize: 12 }}>
                          {p.completedCards.toLocaleString()}/{p.totalCards.toLocaleString()} ({pct}%)
                        </span>
                        <div className="vl-progress-track" aria-hidden="true">
                          <div className={`vl-progress-fill is-${projectStatusTone(p.status)}`} style={{ width: `${pct}%` }} />
                        </div>
                      </div>
                    </td>
                    <td data-label="编译缓存与工具链">
                      <div style={{ display: "flex", flexDirection: "column", alignItems: "flex-start", gap: 4 }}>
                        {cacheMeta && (
                          <span
                            className={badgeToneClass(cacheMeta.tone)}
                            title={
                              p.buildCache?.upToDate
                                ? `中央共享 .olean 编译产物缓存已就绪：#${p.buildCache.cachedLeanRevisionSeq}（覆盖 ${p.buildCache.cachedModules.toLocaleString()} 个已编译模块）`
                                : p.buildCache?.cached
                                  ? `中央缓存版本 #${p.buildCache.cachedLeanRevisionSeq} 落后于主线 Lean 版本 #${p.headLeanRevisionSeq ?? p.headRevisionSeq}`
                                  : "中央共享 .olean 编译产物缓存状态"
                            }
                          >
                            {cacheMeta.label}
                          </span>
                        )}
                        <span className="mono" style={{ fontSize: 11.5, color: "var(--text-3)" }}>
                          Lean {p.leanToolchain.replace(/^leanprover\/lean4:/, "")} · Rev #{p.headRevisionSeq}
                        </span>
                      </div>
                    </td>
                    <td data-label="运行与依赖" className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
                      <div>会话 {p.activeSessions} · 节点 {p.readyWorkers}</div>
                      {(p.dependencyCount ?? 0) > 0 && <div style={{ fontSize: 11.5, color: "var(--text-3)" }}>上游依赖 {p.dependencyCount}</div>}
                    </td>
                    <td className="vl-resp-actions" data-label="">
                      <div style={{ display: "inline-flex", alignItems: "center", justifyContent: "flex-start", gap: 6, flexWrap: "wrap" }}>
                        <button type="button" className="vl-btn sm" onClick={() => onOpenProject(p)}>
                          {canManage ? <Settings size={12} /> : <Eye size={12} />} {canManage ? "管理配置" : "只读查看"}
                        </button>
                        {canManage && onRebuildProject && (
                          <button
                            type="button"
                            className="vl-btn sm ghost"
                            disabled={rebuildingProjectId === p.id || Boolean(p.buildCache?.activeRebuildJobId)}
                            title="在不修改项目状态与主线的前提下，触发可信节点全量 Lean 编译校验、显式公理审计并预热中央 .olean 缓存"
                            onClick={() => onRebuildProject(p)}
                          >
                            <RefreshCw size={12} /> {p.buildCache?.activeRebuildJobId ? "重编译中…" : rebuildingProjectId === p.id ? "提交中…" : "重编译预热"}
                          </button>
                        )}
                      </div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </>
  );
}
