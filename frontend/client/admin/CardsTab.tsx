import { Plus, Wrench } from "lucide-react";
import { CARD_STATUS_NAMES } from "../domain";
import type { ProjectCardItem } from "../schema";
import { ApprovalReviewPanel } from "./ApprovalReviewPanel";

export function CardsTab({
  projectId,
  cards,
  readOnly = false,
  onOpenCreateCard,
  onOpenRepairCard,
  onOpenProjectFile,
  onActionDone,
  onError,
}: {
  projectId: string;
  cards: ProjectCardItem[] | null;
  readOnly?: boolean;
  onOpenCreateCard: () => void;
  onOpenRepairCard: (card: ProjectCardItem) => void;
  onOpenProjectFile: (path: string) => void;
  onActionDone: (message: string) => Promise<void>;
  onError: (error: string) => void;
}) {
  const reviewTargets = (cards || []).filter(
    n => n.status === "pending_approval" || n.status === "needs_human_review",
  );

  return (
    <div className="vl-card-box">
      <ApprovalReviewPanel
        projectId={projectId}
        targets={reviewTargets}
        readOnly={readOnly}
        onOpenProjectFile={onOpenProjectFile}
        onActionDone={onActionDone}
        onError={onError}
      />

      <div className="vl-drive-toolbar">
        <h3>项目任务卡 ({cards?.length ?? 0})</h3>
        {!readOnly && (
          <button type="button" className="vl-btn primary" onClick={onOpenCreateCard}>
            <Plus size={14} /> 创建独立卡片
          </button>
        )}
      </div>
      <div className="vl-user-table-wrap">
        <table className="vl-user-table">
          <thead>
            <tr>
              <th>代号</th>
              <th>标题</th>
              <th>类型</th>
              <th>状态</th>
              <th>前置依赖</th>
              <th>目标契约</th>
              {!readOnly && <th>操作</th>}
            </tr>
          </thead>
          <tbody>
            {(cards || []).map(n => {
              const targetViewPath = n.targetPath || (n.cardKind === "GENESIS" ? null : n.ownedPaths?.[0] || null);
              const canCreateRepair = !readOnly && !["error", "canceled"].includes(n.status) && Boolean(n.targetPath);
              return (
                <tr key={n.code}>
                  <td><code>{n.code}</code></td>
                  <td>{n.title}</td>
                  <td><span className="vl-badge">{n.cardKind || "PROOF"}</span></td>
                  <td>{CARD_STATUS_NAMES[n.status] || n.status}</td>
                  <td>{n.dependsOn.length ? n.dependsOn.join(", ") : "—"}</td>
                  <td>
                    {targetViewPath ? (
                      <button type="button" className="vl-link-btn" onClick={() => onOpenProjectFile(targetViewPath)}>
                        <code>{targetViewPath}</code>
                      </button>
                    ) : "—"}
                  </td>
                  {!readOnly && (
                    <td>
                      {canCreateRepair ? (
                        <button type="button" onClick={() => onOpenRepairCard(n)} title={`创建维护卡修复 ${n.targetPath}`}>
                          <Wrench size={12} /> 修复 Target
                        </button>
                      ) : "—"}
                    </td>
                  )}
                </tr>
              );
            })}
            {(!cards || cards.length === 0) && (
              <tr><td colSpan={readOnly ? 6 : 7} className="muted">暂无卡片。</td></tr>
            )}
          </tbody>
        </table>
      </div>
      <div className="vl-mobile-card-list">
        {(cards || []).map(n => {
          const targetViewPath = n.targetPath || (n.cardKind === "GENESIS" ? null : n.ownedPaths?.[0] || null);
          const canCreateRepair = !readOnly && !["error", "canceled"].includes(n.status) && Boolean(n.targetPath);
          return (
            <article key={n.code} className="vl-mobile-item-card">
              <div className="vl-mobile-item-head">
                <div className="vl-mobile-item-badges">
                  <code>{n.code}</code>
                  <span className="vl-badge">{n.cardKind || "PROOF"}</span>
                </div>
                <span className={`status-pill status-${n.status}`}><i />{CARD_STATUS_NAMES[n.status] || n.status}</span>
              </div>
              <strong className="vl-mobile-item-title">{n.title}</strong>
              <div className="vl-mobile-item-meta">
                <span>前置依赖：{n.dependsOn.length ? n.dependsOn.join(", ") : "无"}</span>
                {targetViewPath && (
                  <button type="button" className="vl-link-btn vl-mobile-target-link" onClick={() => onOpenProjectFile(targetViewPath)}>
                    目标：<code>{targetViewPath}</code>
                  </button>
                )}
              </div>
              {canCreateRepair && (
                <div className="vl-mobile-item-actions">
                  <button type="button" className="vl-btn" onClick={() => onOpenRepairCard(n)} title={`创建维护卡修复 ${n.targetPath}`}>
                    <Wrench size={13} /> 修复 Target
                  </button>
                </div>
              )}
            </article>
          );
        })}
        {(!cards || cards.length === 0) && <p className="muted">暂无卡片。</p>}
      </div>
    </div>
  );
}
