import { useState } from "react";
import { Plus, RotateCcw, Wrench } from "lucide-react";
import { adminCardRollbackAction } from "../api";
import { promptDialog } from "../DialogHost";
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
  const [busyRollbackCode, setBusyRollbackCode] = useState<string | null>(null);
  const reviewTargets = (cards || []).filter(
    n => n.status === "pending_approval" || n.status === "needs_human_review",
  );

  const handleRollbackToGenesis = async (card: ProjectCardItem) => {
    const reason = await promptDialog({
      title: "回滚 TERMINAL 至 GENESIS",
      message: `确定将终极卡 ${card.code} 撤销并回滚至 GENESIS 吗？\n此操作将回滚其未完成的子拆卡（保留已完成主线子卡）、删除主线中的 TERMINAL 目标文件，并重新开放 GENESIS 供重新建构。\n请输入回滚原因：`,
      defaultValue: "管理员手动回滚 TERMINAL 至 GENESIS",
      confirmLabel: "确认退回 GENESIS",
      danger: true,
    });
    if (reason === null) return;
    setBusyRollbackCode(card.code);
    onError("");
    try {
      await adminCardRollbackAction(projectId, card.code, "rollback_to_genesis", reason);
      await onActionDone(`已将 ${card.code} 撤销并回滚至 GENESIS，GENESIS 已重新开放为可领取。`);
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyRollbackCode(null);
    }
  };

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
              const targetViewPath = n.targetPath || (n.cardKind === "GENESIS" ? null : n.ownedPaths[0] || null);
              const canCreateRepair = !readOnly && !["error", "canceled"].includes(n.status) && Boolean(n.targetPath);
              const canRollbackTerminal =
                !readOnly &&
                n.cardKind === "TERMINAL" &&
                !["error", "canceled", "pending_approval", "needs_human_review"].includes(n.status);
              return (
                <tr key={n.code}>
                  <td><code>{n.code}</code></td>
                  <td>{n.title}</td>
                  <td><span className="vl-badge">{n.cardKind}</span></td>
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
                      {canCreateRepair || canRollbackTerminal ? (
                        <div style={{ display: "inline-flex", flexWrap: "wrap", gap: 6 }}>
                          {canCreateRepair && (
                            <button type="button" className="vl-btn sm" onClick={() => onOpenRepairCard(n)} title={`创建维护卡修复 ${n.targetPath}`}>
                              <Wrench size={12} /> 修复 Target
                            </button>
                          )}
                          {canRollbackTerminal && (
                            <button
                              type="button"
                              className="vl-btn sm danger"
                              disabled={busyRollbackCode === n.code}
                              onClick={() => void handleRollbackToGenesis(n)}
                              title="撤销此 TERMINAL 卡、回滚其未完成子拆卡并重新开放 GENESIS"
                            >
                              <RotateCcw size={12} /> {busyRollbackCode === n.code ? "回滚中…" : "退回 GENESIS"}
                            </button>
                          )}
                        </div>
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
          const targetViewPath = n.targetPath || (n.cardKind === "GENESIS" ? null : n.ownedPaths[0] || null);
          const canCreateRepair = !readOnly && !["error", "canceled"].includes(n.status) && Boolean(n.targetPath);
          const canRollbackTerminal =
            !readOnly &&
            n.cardKind === "TERMINAL" &&
            !["error", "canceled", "pending_approval", "needs_human_review"].includes(n.status);
          return (
            <article key={n.code} className="vl-mobile-item-card">
              <div className="vl-mobile-item-head">
                <div className="vl-mobile-item-badges">
                  <code>{n.code}</code>
                  <span className="vl-badge">{n.cardKind}</span>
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
              {(canCreateRepair || canRollbackTerminal) && (
                <div className="vl-mobile-item-actions">
                  {canCreateRepair && (
                    <button type="button" className="vl-btn" onClick={() => onOpenRepairCard(n)} title={`创建维护卡修复 ${n.targetPath}`}>
                      <Wrench size={13} /> 修复 Target
                    </button>
                  )}
                  {canRollbackTerminal && (
                    <button
                      type="button"
                      className="vl-btn danger"
                      disabled={busyRollbackCode === n.code}
                      onClick={() => void handleRollbackToGenesis(n)}
                      title="撤销此 TERMINAL 卡、回滚其未完成子拆卡并重新开放 GENESIS"
                    >
                      <RotateCcw size={13} /> {busyRollbackCode === n.code ? "回滚中…" : "退回 GENESIS"}
                    </button>
                  )}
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
