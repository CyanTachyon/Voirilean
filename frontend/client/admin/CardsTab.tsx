import { useEffect, useMemo, useState } from "react";
import { RotateCcw, Wrench } from "lucide-react";
import { CARD_KIND_LABELS, CARD_STATUS_NAMES } from "../domain";
import { matchesQuery, middleTruncate, middleTruncatePath } from "../format";
import { PaginationBar, SearchInput, VlSelect } from "../FormControls";
import { promptCardRollback } from "../hooks";
import { renderBreakableIdent } from "../lean/LeanShared";
import type { ProjectCardItem } from "../schema";
import { ApprovalReviewPanel } from "./ApprovalReviewPanel";

const CARDS_PAGE_SIZE = 60;

export function CardsTab({
  projectId,
  cards,
  readOnly = false,
  onOpenRepairCard,
  onOpenProjectFile,
  onActionDone,
  onError,
}: {
  projectId: string;
  cards: ProjectCardItem[] | null;
  readOnly?: boolean;
  onOpenRepairCard: (card: ProjectCardItem) => void;
  onOpenProjectFile: (path: string) => void;
  onActionDone: (message: string) => Promise<void>;
  onError: (error: string) => void;
}) {
  const [busyRollbackCode, setBusyRollbackCode] = useState<string | null>(null);
  const [query, setQuery] = useState("");
  const [statusFilter, setStatusFilter] = useState<string>("all");
  const [page, setPage] = useState(1);

  useEffect(() => { setPage(1); }, [projectId, query, statusFilter]);

  const isLoading = cards === null;
  const reviewTargets = (cards || []).filter(
    n => n.status === "pending_approval" || n.status === "needs_human_review",
  );
  const filteredCards = useMemo(() => {
    const q = query.trim().toLowerCase();
    return (cards || []).filter(n =>
      (statusFilter === "all" || n.status === statusFilter) &&
      matchesQuery(q, n.code, n.title, n.status, n.targetPath),
    );
  }, [cards, query, statusFilter]);
  const totalPages = Math.max(1, Math.ceil(filteredCards.length / CARDS_PAGE_SIZE));
  const safePage = Math.min(page, totalPages);
  const pagedCards = filteredCards.slice((safePage - 1) * CARDS_PAGE_SIZE, safePage * CARDS_PAGE_SIZE);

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
      {!isLoading && (reviewTargets.length > 0 ? (
        <ApprovalReviewPanel
          projectId={projectId}
          targets={reviewTargets}
          readOnly={readOnly}
          onOpenProjectFile={onOpenProjectFile}
          onActionDone={onActionDone}
          onError={onError}
        />
      ) : (
        <div className="vl-card" style={{ padding: "10px 14px", marginBottom: 12, display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8, fontSize: 12.5 }}>
          <span style={{ display: "inline-flex", flexWrap: "wrap", alignItems: "center", gap: 7, color: "var(--text-2)" }}>
            <span className="vl-dot dot-completed" />
            <strong style={{ whiteSpace: "nowrap" }}>待人工审批 / 复核</strong>
            <span className="muted">当前无待人工复核的 TERMINAL / GENESIS 卡片</span>
          </span>
          <span className="vl-badge tone-muted mono" style={{ flexShrink: 0 }}>0 待审</span>
        </div>
      ))}

      <div className="vl-drive-toolbar" style={{ flexWrap: "wrap", gap: 10 }}>
        <h3>{isLoading ? "项目任务卡" : `项目任务卡 (${(cards?.length ?? 0).toLocaleString()})`}</h3>
        <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
          <VlSelect
            size="sm"
            ariaLabel="按状态筛选项目任务卡"
            value={statusFilter}
            options={[
              { value: "all", label: "全部状态" },
              { value: "completed", label: "已完成" },
              { value: "active", label: "进行中" },
              { value: "ready", label: "就绪" },
              { value: "blocked", label: "待依赖" },
              { value: "pending_approval", label: "待审批" },
              { value: "needs_human_review", label: "需复核" },
              { value: "error", label: "错误" },
              { value: "canceled", label: "已取消" },
            ]}
            onChange={setStatusFilter}
          />
          <SearchInput
            value={query}
            onChange={setQuery}
            clearable
            placeholder="搜索卡号或标题…"
            style={{ width: 210, maxWidth: "100%" }}
          />
        </div>
      </div>
      {isLoading ? (
        <div className="vl-loading">正在加载项目任务卡…</div>
      ) : (
      <div className="vl-user-table-wrap vl-resp-table-wrap">
        <table className="vl-user-table vl-cards-admin-table vl-resp-table">
          <thead>
            <tr>
              <th style={{ width: 220 }}>代号</th>
              <th>标题</th>
              <th style={{ width: 68 }}>类型</th>
              <th style={{ width: 96 }}>状态</th>
              <th style={{ width: 96 }}>前置依赖</th>
              <th style={{ width: 244 }}>目标契约</th>
              {!readOnly && <th style={{ width: 152 }}>操作</th>}
            </tr>
          </thead>
          <tbody>
            {pagedCards.map(n => {
              const targetViewPath = n.targetPath || (n.cardKind === "GENESIS" ? null : n.ownedPaths[0] || null);
              const canCreateRepair = !readOnly && !["error", "canceled"].includes(n.status) && Boolean(n.targetPath);
              const canRollbackTerminal =
                !readOnly &&
                n.cardKind === "TERMINAL" &&
                !["error", "canceled", "pending_approval", "needs_human_review"].includes(n.status);
              return (
                <tr key={n.code}>
                  <td className="vl-resp-primary" data-label="代号" title={n.code}>
                    <code style={{ fontSize: 12, overflowWrap: "break-word", wordBreak: "normal" }}>
                      {renderBreakableIdent(n.code)}
                    </code>
                  </td>
                  <td className="vl-resp-stack" data-label="标题" title={n.title}><span className="leaderboard-title-clamp">{n.title}</span></td>
                  <td data-label="类型"><span className="vl-badge">{CARD_KIND_LABELS[n.cardKind] || n.cardKind}</span></td>
                  <td data-label="状态">
                    <span className="vl-status-pill">
                      <span className={`vl-dot dot-${n.status}`} />
                      {CARD_STATUS_NAMES[n.status] || n.status}
                    </span>
                  </td>
                  <td data-label="前置依赖" title={n.dependsOn.length ? n.dependsOn.join(", ") : undefined}>
                    {n.dependsOn.length === 0 ? "—" : n.dependsOn.length === 1 ? (
                      <code style={{ fontSize: 11.5, whiteSpace: "nowrap" }}>{middleTruncate(n.dependsOn[0]!, 12)}</code>
                    ) : (
                      <span className="vl-badge mono">{n.dependsOn.length} 项</span>
                    )}
                  </td>
                  <td data-label="目标契约" title={targetViewPath || undefined}>
                    {targetViewPath ? (
                      <button type="button" className="vl-link-btn" style={{ whiteSpace: "nowrap", display: "inline-block", fontSize: 12 }} onClick={() => onOpenProjectFile(targetViewPath)}>
                        <code>{middleTruncatePath(targetViewPath, 34)}</code>
                      </button>
                    ) : "—"}
                  </td>
                  {!readOnly && (
                    <td className="vl-resp-actions" data-label="">
                      {canCreateRepair || canRollbackTerminal ? (
                        <div style={{ display: "inline-flex", flexWrap: "wrap", gap: 6 }}>
                          {canCreateRepair && (
                            <button type="button" className="vl-btn sm" style={{ whiteSpace: "nowrap" }} onClick={() => onOpenRepairCard(n)} title={`创建维护卡修复 ${n.targetPath}`}>
                              <Wrench size={12} /> 修复 Target
                            </button>
                          )}
                          {canRollbackTerminal && (
                            <button
                              type="button"
                              className="vl-btn sm danger"
                              style={{ whiteSpace: "nowrap" }}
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
            {filteredCards.length === 0 && (
              <tr className="vl-resp-empty-row"><td colSpan={readOnly ? 6 : 7} className="muted">没有匹配当前筛选条件的卡片。</td></tr>
            )}
          </tbody>
        </table>
      </div>
      )}
      {filteredCards.length > CARDS_PAGE_SIZE && (
        <PaginationBar
          page={safePage}
          totalPages={totalPages}
          total={filteredCards.length}
          unit="张卡片"
          onPageChange={setPage}
        />
      )}
    </div>
  );
}
