import { useState } from "react";
import { Plus, RotateCcw, Wrench } from "lucide-react";
import { CARD_KIND_LABELS, CARD_STATUS_NAMES } from "../domain";
import { promptCardRollback } from "../hooks";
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
    setBusyRollbackCode(card.code);
    onError("");
    try {
      const done = await promptCardRollback(projectId, card.code, "rollback_to_genesis");
      if (!done) return;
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
      <div className="vl-user-table-wrap vl-resp-table-wrap">
        <table className="vl-user-table vl-resp-table">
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
                  <td className="vl-resp-primary" data-label="代号">
                    <code>{n.code}</code>
                  </td>
                  <td data-label="标题">{n.title}</td>
                  <td data-label="类型"><span className="vl-badge">{CARD_KIND_LABELS[n.cardKind] || n.cardKind}</span></td>
                  <td data-label="状态">
                    <span className="vl-status-pill">
                      <span className={`vl-dot dot-${n.status}`} />
                      {CARD_STATUS_NAMES[n.status] || n.status}
                    </span>
                  </td>
                  <td data-label="前置依赖">{n.dependsOn.length ? n.dependsOn.join(", ") : "—"}</td>
                  <td data-label="目标契约">
                    {targetViewPath ? (
                      <button type="button" className="vl-link-btn" onClick={() => onOpenProjectFile(targetViewPath)}>
                        <code>{targetViewPath}</code>
                      </button>
                    ) : "—"}
                  </td>
                  {!readOnly && (
                    <td className="vl-resp-actions" data-label="">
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
              <tr className="vl-resp-empty-row"><td colSpan={readOnly ? 6 : 7} className="muted">暂无卡片。</td></tr>
            )}
          </tbody>
        </table>
      </div>
    </div>
  );
}
