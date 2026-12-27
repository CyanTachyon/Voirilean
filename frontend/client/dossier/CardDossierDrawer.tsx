import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ArrowLeft,
  ChevronDown,
  ChevronRight,
  Orbit,
  RotateCcw,
  Wrench,
  XCircle,
} from "lucide-react";
import { ApprovalReviewPanel } from "../admin/ApprovalReviewPanel";
import {
  fetchDocument,
  fetchPanelCardDetail,
  fetchPanelSessionDetail,
  markAdminCardStatus,
} from "../api";
import { CodeViewer, CopyButton } from "../CodeViewer";
import { promptDialog } from "../DialogHost";
import { SearchInput, SkeletonLines, SlidingTabs } from "../FormControls";
import {
  badgeToneClass,
  CARD_KIND_LABELS,
  CARD_STATUS_META,
  FEEDBACK_KIND_LABELS,
  feedbackKindTone,
  feedbackReasonTone,
  GIVE_UP_REASON_LABELS,
  isActiveJobState,
  isProjectAdmin,
  jobStateLabel,
  sessionStatusLabel,
  sessionStatusTone,
} from "../domain";
import { durationMs, errorMessage, formatDateTime, middleTruncate } from "../format";
import { promptCardRollback, promptForceCloseSession, useDeclarationLinks } from "../hooks";
import { renderBreakableIdent } from "../lean/LeanShared";
import { detectRenderableDocKind, InlineMathText, RenderedMathView, useRenderedMath } from "../RenderedMathView";
import { SessionJobList } from "../mission/SessionJobsDrawer";
import { SlideOverDrawer } from "../SlideOverDrawer";
import type {
  PanelCardDetailResponse,
  PanelSessionDetailResponse,
  ProjectCardItem,
  ProjectDocument,
  Snapshot,
  UserProfile,
} from "../schema";

interface CardDossierDrawerProps {
  projectId: string;
  cardCode: string | null;
  initialTab?: "overview" | "sessions" | "notes";
  highlightJobId?: string | null;
  highlightSessionId?: string | null;
  initialExpandedSessionIds?: string[];
  initialDetail?: PanelCardDetailResponse | null;
  snapshot: Snapshot | null;
  user: UserProfile | null;
  maximized?: boolean;
  onToggleMaximized?: () => void;
  previousCardCode?: string | null;
  onBackCard?: () => void;
  onClose: () => void;
  onSelectCard: (cardCode: string) => void;
  onLocateIn3D: (cardCode: string) => void;
  onOpenJobDetail: (jobId: string, returnTab?: DossierTab, expandedSessionIds?: string[]) => void;
  onOpenLeanPath: (path: string, line?: number) => void;
  onRequestRepairCard?: (card: ProjectCardItem) => void;
  onLaunchAgent?: (projectId: string, cardCode: string) => void;
  onChanged: () => void;
}

type DossierTab = "overview" | "sessions" | "notes";

function toProjectCardItem(detail: PanelCardDetailResponse): ProjectCardItem {
  return {
    code: detail.code,
    title: detail.title,
    cardKind: detail.kind,
    status: detail.status,
    dependsOn: detail.dependsOn.map(d => d.code),
    ownedPaths: detail.ownedPaths,
    targetPath: detail.targetPath,
    updatedAt: Math.floor(Date.parse(detail.updatedAt) / 1000) || 0,
  };
}

function ExpandableText({
  text,
  className = "",
  expanded: controlledExpanded,
  onToggle,
}: {
  text: string;
  className?: string;
  expanded?: boolean;
  onToggle?: () => void;
}) {
  const [localExpanded, setLocalExpanded] = useState(false);
  const expanded = controlledExpanded ?? localExpanded;
  const toggle = onToggle ?? (() => setLocalExpanded(v => !v));
  const isLong = text.length > 240 || text.split("\n").length > 4;
  return (
    <div className={className}>
      <p
        className={isLong && !expanded ? "vl-text-clamp-4" : undefined}
        style={{ margin: 0, whiteSpace: "pre-wrap", lineHeight: 1.6, overflowWrap: "anywhere" }}
      >
        {text}
      </p>
      {isLong && (
        <button type="button" className="vl-expand-btn" onClick={toggle}>
          {expanded ? "收起内容" : "展开全部"}
        </button>
      )}
    </div>
  );
}

function loadDocInto(
  projectId: string,
  path: string | undefined,
  signal: AbortSignal,
  setter: (doc: ProjectDocument | null) => void,
) {
  if (!path) return;
  void fetchDocument(projectId, path, signal)
    .then(d => { if (!signal.aborted) setter(d); })
    .catch(() => { if (!signal.aborted) setter(null); });
}

const REF_CHIP_CAP = 24;

function CardRefListCard({
  title,
  items,
  emptyText,
  onSelectCard,
}: {
  title: string;
  items: { code: string; status: string }[];
  emptyText?: string;
  onSelectCard: (code: string) => void;
}) {
  const [filter, setFilter] = useState("");
  const [showAll, setShowAll] = useState(false);
  const q = filter.trim().toLowerCase();
  const filtered = q ? items.filter(it => it.code.toLowerCase().includes(q) || it.status.toLowerCase().includes(q)) : items;
  const visible = showAll || q.length > 0 ? filtered : filtered.slice(0, REF_CHIP_CAP);
  const hiddenCount = filtered.length - visible.length;

  return (
    <div className="vl-card" style={{ padding: 14, minWidth: 0 }}>
      <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8, marginBottom: 8 }}>
        <div className="eyebrow">{title} ({items.length})</div>
        {items.length > REF_CHIP_CAP && (
          <div style={{ width: 190, maxWidth: "100%" }}>
            <SearchInput value={filter} onChange={setFilter} clearable iconSize={12} paddingLeft={26} placeholder="筛选卡片代号…" />
          </div>
        )}
      </div>
      <div style={{ display: "flex", flexWrap: "wrap", gap: 6, minWidth: 0 }}>
        {visible.map(item => (
          <button
            key={item.code}
            type="button"
            className="vl-btn sm"
            style={{ maxWidth: "100%", minWidth: 0 }}
            title={item.code}
            onClick={() => onSelectCard(item.code)}
          >
            <span className={`vl-dot dot-${item.status}`} style={{ flexShrink: 0 }} />
            <code style={{ fontSize: 11.5, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap", minWidth: 0 }}>
              {middleTruncate(item.code, 32)}
            </code>
          </button>
        ))}
        {hiddenCount > 0 && (
          <button type="button" className="vl-btn sm" onClick={() => setShowAll(true)}>
            展开其余 {hiddenCount.toLocaleString()} 张
          </button>
        )}
        {items.length === 0 && emptyText && <span className="muted" style={{ fontSize: 12.5 }}>{emptyText}</span>}
        {items.length > 0 && filtered.length === 0 && <span className="muted" style={{ fontSize: 12.5 }}>无匹配卡片</span>}
      </div>
    </div>
  );
}

export function CardDossierDrawer({
  projectId,
  cardCode,
  initialTab,
  highlightJobId,
  highlightSessionId,
  initialExpandedSessionIds,
  initialDetail = null,
  snapshot,
  user,
  maximized,
  onToggleMaximized,
  previousCardCode = null,
  onBackCard,
  onClose,
  onSelectCard,
  onLocateIn3D,
  onOpenJobDetail,
  onOpenLeanPath,
  onRequestRepairCard,
  onLaunchAgent,
  onChanged,
}: CardDossierDrawerProps) {
  const initialDetailRef = useRef<PanelCardDetailResponse | null>(initialDetail);
  initialDetailRef.current = initialDetail;
  const bodyRef = useRef<HTMLDivElement | null>(null);
  const [tab, setTab] = useState<DossierTab>("overview");
  const [descExpanded, setDescExpanded] = useState(false);
  const [detail, setDetail] = useState<PanelCardDetailResponse | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [actionBusy, setActionBusy] = useState(false);

  // Lazy-loaded Session -> Job pipelines (GET /api/sessions/{id})
  const [expandedSessions, setExpandedSessions] = useState<Record<string, boolean>>({});
  const [sessionDetails, setSessionDetails] = useState<Record<string, PanelSessionDetailResponse>>({});
  const [sessionLoading, setSessionLoading] = useState<Record<string, boolean>>({});

  // Target contract and math note files
  const [targetDoc, setTargetDoc] = useState<ProjectDocument | null>(null);
  const [targetWrapLines, setTargetWrapLines] = useState(true);
  const [noteDoc, setNoteDoc] = useState<ProjectDocument | null>(null);

  const canManage = isProjectAdmin(user, projectId);

  const loadDetail = useCallback(
    async (signal?: AbortSignal) => {
      if (!projectId || !cardCode) return;
      setLoading(true);
      setError("");
      try {
        const res = await fetchPanelCardDetail(projectId, cardCode, signal);
        if (!signal?.aborted) setDetail(res);
      } catch (err) {
        if (!signal?.aborted) setError(errorMessage(err));
      } finally {
        if (!signal?.aborted) setLoading(false);
      }
    },
    [projectId, cardCode],
  );

  useEffect(() => {
    if (!cardCode || !projectId) {
      setDetail(null);
      return;
    }
    setTab(initialTab || (highlightJobId ? "sessions" : "overview"));
    setDescExpanded(false);
    setNotice("");
    setExpandedSessions({});
    setSessionDetails({});
    setTargetDoc(null);
    setNoteDoc(null);
    const prefetched = initialDetailRef.current;
    if (prefetched && prefetched.projectId === projectId && prefetched.code === cardCode) {
      setDetail(prefetched);
      setLoading(false);
      setError("");
      return;
    }
    setDetail(null);
    const ac = new AbortController();
    void loadDetail(ac.signal);
    return () => ac.abort();
  }, [cardCode, projectId, initialTab, highlightJobId, loadDetail]);

  useEffect(() => {
    if (bodyRef.current) bodyRef.current.scrollTop = 0;
  }, [tab, cardCode]);

  // Auto-restore previously expanded sessions when returning from JobDetailDrawer
  const restoreSessionsKey = (initialExpandedSessionIds || []).join(",");
  useEffect(() => {
    if (!restoreSessionsKey || !detail) return;
    const ids = restoreSessionsKey.split(",").filter(Boolean);
    const ac = new AbortController();
    setExpandedSessions(prev => {
      const next = { ...prev };
      for (const sid of ids) next[sid] = true;
      return next;
    });
    for (const sid of ids) {
      setSessionLoading(prev => ({ ...prev, [sid]: true }));
      void fetchPanelSessionDetail(sid, ac.signal)
        .then(data => {
          if (!ac.signal.aborted) setSessionDetails(prev => ({ ...prev, [sid]: data }));
        })
        .catch(() => {})
        .finally(() => {
          if (!ac.signal.aborted) setSessionLoading(prev => ({ ...prev, [sid]: false }));
        });
    }
    return () => ac.abort();
  }, [restoreSessionsKey, detail]);

  // Auto-locate & expand the exact session containing highlightJobId when jumped from Diagnostics / JobDetail
  useEffect(() => {
    if (!highlightJobId || !highlightSessionId || !detail) return;
    const ac = new AbortController();
    setSessionLoading(prev => ({ ...prev, [highlightSessionId]: true }));
    void fetchPanelSessionDetail(highlightSessionId, ac.signal)
      .then(data => {
        if (ac.signal.aborted) return;
        setSessionDetails(prev => ({ ...prev, [highlightSessionId]: data }));
        setExpandedSessions(prev => ({ ...prev, [highlightSessionId]: true }));
        window.setTimeout(() => {
          document.getElementById(`dossier-job-${highlightJobId}`)?.scrollIntoView({
            behavior: "smooth",
            block: "center",
          });
        }, 80);
      })
      .catch(() => {
        // ignore if session detail cannot be loaded
      })
      .finally(() => {
        if (!ac.signal.aborted) {
          setSessionLoading(prev => ({ ...prev, [highlightSessionId]: false }));
        }
      });
    return () => ac.abort();
  }, [highlightJobId, highlightSessionId, detail]);

  // Load locked target contract when detail loads
  useEffect(() => {
    if (!detail?.targetPath || !projectId) return;
    const ac = new AbortController();
    loadDocInto(projectId, detail.targetPath, ac.signal, setTargetDoc);
    return () => ac.abort();
  }, [detail?.targetPath, detail?.code, projectId]);

  // Load math note when entering notes tab (skip guaranteed-404 uncommitted paths)
  useEffect(() => {
    if (tab !== "notes" || !detail || !projectId) return;
    const ac = new AbortController();
    const mods = snapshot?.project.id === projectId ? snapshot.modules : null;
    const notePath = detail.notesPaths[0];
    const noteExists = Boolean(notePath && (detail.status === "completed" || !mods || mods.some(m => m.notePaths?.includes(notePath))));
    if (noteExists) loadDocInto(projectId, notePath, ac.signal, setNoteDoc);
    return () => ac.abort();
  }, [tab, detail, projectId, snapshot]);

  const toggleSession = async (sessionId: string) => {
    const nextOpen = !expandedSessions[sessionId];
    setExpandedSessions(prev => ({ ...prev, [sessionId]: nextOpen }));
    if (nextOpen && !sessionDetails[sessionId] && !sessionLoading[sessionId]) {
      setSessionLoading(prev => ({ ...prev, [sessionId]: true }));
      try {
        const res = await fetchPanelSessionDetail(sessionId);
        setSessionDetails(prev => ({ ...prev, [sessionId]: res }));
      } catch (err) {
        setError(errorMessage(err));
      } finally {
        setSessionLoading(prev => ({ ...prev, [sessionId]: false }));
      }
    }
  };

  const runDossierAction = async (work: () => Promise<string | null>) => {
    setActionBusy(true);
    setError("");
    setNotice("");
    try {
      const msg = await work();
      if (!msg) return;
      setNotice(msg);
      onChanged();
      await loadDetail();
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setActionBusy(false);
    }
  };

  const handleMarkStatus = async (status: "ERROR" | "CANCELED") => {
    if (!detail) return;
    const hint =
      status === "ERROR"
        ? "标记 ERROR 将仅取消依赖本卡的下游未完成子卡（独立平铺兄弟卡不受连坐）。"
        : "标记 CANCELED 仅作废本卡（以及出边全作废的上游未完成卡）。";
    const reason = await promptDialog({
      title: `标记卡片为 ${status}`,
      message: `确定将 ${detail.code} 标记为 ${status} 吗？\n${hint}\n请输入操作原因：`,
      defaultValue: `管理员在卡片档案标记为 ${status}`,
      confirmLabel: `确认标记 ${status}`,
      danger: true,
    });
    if (reason === null) return;
    await runDossierAction(async () => {
      const res = await markAdminCardStatus(projectId, detail.code, status, reason);
      return `已将 ${detail.code} 标记为 ${status}（影响卡片：${res.affectedCardCodes.join(", ")}）。`;
    });
  };

  const handleRollback = (action: "reopen" | "rollback_split" | "rollback_to_genesis") => {
    if (!detail) return;
    return runDossierAction(async () => {
      if (!(await promptCardRollback(projectId, detail.code, action))) return null;
      return action === "rollback_to_genesis"
        ? `已将 ${detail.code} 撤销并回滚至 GENESIS，GENESIS 已重新开放为可领取。`
        : `已对 ${detail.code} 执行 ${action}。`;
    });
  };

  const handleForceCloseSession = (sessionId: string) =>
    runDossierAction(async () => {
      const short = sessionId.slice(0, 8);
      if (!(await promptForceCloseSession(sessionId, short, "管理员在卡片档案强制释放"))) return null;
      return `已强制释放会话 ${short}。`;
    });

  const declarationLinks = useDeclarationLinks(snapshot?.modules);
  const noteRenderKind = detectRenderableDocKind(detail?.notesPaths[0], noteDoc?.kind) ?? "tex";
  const renderedNote = useRenderedMath(
    noteDoc?.content || null,
    noteDoc ? noteRenderKind : null,
    declarationLinks,
    projectId,
  );
  const feedbackById = useMemo(
    () => new Map((detail?.feedbacks || []).map(fb => [fb.id, fb])),
    [detail?.feedbacks],
  );

  if (!cardCode) return null;

  const canMarkTerminalState =
    canManage &&
    detail &&
    detail.kind !== "GENESIS" &&
    detail.kind !== "TERMINAL" &&
    !["completed", "error", "canceled"].includes(detail.status);

  const canRollbackToGenesis =
    canManage &&
    detail &&
    detail.kind === "TERMINAL" &&
    !["error", "canceled", "pending_approval", "needs_human_review"].includes(detail.status);

  const canRepair =
    canManage &&
    detail &&
    !["error", "canceled"].includes(detail.status) &&
    Boolean(detail.targetPath);

  const canRollbackSplit = Boolean(canMarkTerminalState && detail?.parentCard);

  const canReopen = Boolean(
    canManage &&
    detail &&
    (detail.status === "error" || detail.status === "canceled" || detail.status === "needs_human_review"),
  );
  const hasAdminActions = Boolean(
    (canRepair && onRequestRepairCard) || canMarkTerminalState || canRollbackSplit || canRollbackToGenesis || canReopen,
  );

  const approvalTarget: ProjectCardItem[] =
    detail && (detail.status === "pending_approval" || detail.status === "needs_human_review")
      ? [toProjectCardItem(detail)]
      : [];

  return (
    <SlideOverDrawer
      open
      ariaLabel={`卡片档案 ${cardCode}`}
      maximized={maximized}
      onToggleMaximized={onToggleMaximized}
      onEscape={previousCardCode && onBackCard ? onBackCard : onClose}
      onClose={onClose}
      headerLeft={(
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, minWidth: 0, maxWidth: "100%" }}>
          {previousCardCode && onBackCard && (
            <button
              type="button"
              className="vl-btn sm"
              style={{ maxWidth: "100%", minWidth: 0 }}
              onClick={onBackCard}
              title={`返回上一张卡片 ${previousCardCode} (Esc)`}
            >
              <ArrowLeft size={12} style={{ flexShrink: 0 }} /> <code style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap", minWidth: 0 }}>{previousCardCode}</code> <kbd className="dossier-back-kbd">Esc</kbd>
            </button>
          )}
          {detail?.parentCard && (
            <button
              type="button"
              className="vl-btn sm"
              style={{ maxWidth: 168, minWidth: 0 }}
              onClick={() => onSelectCard(detail.parentCard!.code)}
              title={`跳转到拆出本卡的父卡档案：${detail.parentCard.code}`}
            >
              <span style={{ flexShrink: 0 }}>拆自</span> <code style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap", minWidth: 0 }}>{detail.parentCard.code}</code>
            </button>
          )}
          <code style={{ fontSize: 14, fontWeight: 700, minWidth: 0, overflowWrap: "break-word", wordBreak: "normal" }}>{renderBreakableIdent(cardCode)}</code>
          {detail && (
            <span style={{ display: "inline-flex", alignItems: "center", gap: 6, flexWrap: "nowrap", flexShrink: 0 }}>
              <span className="vl-badge">{CARD_KIND_LABELS[detail.kind] || detail.kind}</span>
              <span className="vl-status-pill">
                <span className={`vl-dot dot-${detail.status}`} />
                {CARD_STATUS_META[detail.status]?.label || detail.status}
              </span>
              <span
                className="mono"
                style={{ fontSize: 11.5, color: "var(--text-3)", whiteSpace: "nowrap" }}
                title={`调度优先级 P${detail.priority} · 拆卡深度 D${detail.splitDepth}`}
              >
                P{detail.priority} · D{detail.splitDepth}
              </span>
            </span>
          )}
        </div>
      )}
      headerActions={(
        <div style={{ display: "inline-flex", alignItems: "center", gap: 6 }}>
          {user && detail?.status === "ready" && onLaunchAgent && (
            <button
              type="button"
              className="vl-btn sm primary"
              onClick={() => onLaunchAgent(projectId, cardCode)}
              title="派发托管云电脑 Agent 自动攻克此卡"
            >
              派托管 Agent
            </button>
          )}
          <button
            type="button"
            className="vl-btn sm"
            title="定位 3D"
            aria-label="定位 3D"
            onClick={() => {
              onClose();
              onLocateIn3D(cardCode);
            }}
          >
            <Orbit size={13} /> <span className="dossier-locate-label">定位 3D</span>
          </button>
        </div>
      )}
      headerExtra={(
        <>
          <h2 className="dossier-title">
            {detail?.title ? <InlineMathText text={detail.title} /> : "正在加载卡片档案…"}
          </h2>

          {detail && (
            <div className="dossier-head-bar">
              <SlidingTabs<DossierTab>
                variant="seg"
                ariaLabel="卡片档案页签"
                value={tab}
                onChange={setTab}
                items={[
                  { value: "overview", label: "概览与契约" },
                  { value: "sessions", label: `会话与作业 (${detail.sessions.length})` },
                  { value: "notes", label: "数学笔记" },
                ]}
              />
            </div>
          )}
        </>
      )}
    >
      <div ref={bodyRef} className="dossier-body">
          {error && <p className="vl-error" role="alert">{error}</p>}
          {notice && <p className="vl-success" role="status">{notice}</p>}
          {loading && !detail && (
            <div style={{ display: "flex", flexDirection: "column", gap: 14 }} role="status" aria-label="正在读取完整卡片上下文">
              <div className="dossier-kpis">
                {[1, 2, 3, 4].map(i => (
                  <SkeletonLines key={i} className="dossier-kpi" widths={[64, [88, 16]]} gap={6} />
                ))}
              </div>
              <SkeletonLines className="vl-card" style={{ padding: 16 }} gap={10} widths={[110, "92%", "76%"]} />
              <SkeletonLines className="vl-card" style={{ padding: 16 }} gap={10} widths={[130, "64%"]} />
            </div>
          )}

          {detail && approvalTarget.length > 0 && tab !== "overview" && (
            <div className="vl-notice" role="status">
              <span>当前卡片处于待人工审批 / 复核状态，可切回「概览与契约」审阅 TCB 代码并执行操作。</span>
              <button type="button" className="vl-btn sm" onClick={() => setTab("overview")}>
                前往审批
              </button>
            </div>
          )}

          {/* TAB 1: Overview, Dependencies, Locked Target & Feedbacks */}
          {detail && tab === "overview" && (
            <>
              <div className="dossier-kpis">
                <div className="dossier-kpi">
                  <span>完成耗时</span>
                  <strong className="mono">{durationMs(detail.completionDurationMs)}</strong>
                </div>
                <div className="dossier-kpi">
                  <span>会话 (活跃/总计)</span>
                  <strong className="mono">
                    {detail.giveUpStats.activeSessions} / {detail.giveUpStats.totalSessions}
                  </strong>
                </div>
                <div className="dossier-kpi">
                  <span>命题错误（回滚阈值）</span>
                  <strong
                    className="mono"
                    style={{
                      color:
                        detail.giveUpStats.invalidStatementUnresolved > 0
                          ? "var(--danger-text)"
                          : "var(--text-1)",
                    }}
                  >
                    {detail.giveUpStats.invalidStatementUnresolved} / {detail.giveUpStats.invalidStatementThreshold}
                  </strong>
                </div>
                <div className="dossier-kpi">
                  <span>未完成会话</span>
                  <strong className="mono">{detail.giveUpStats.abortedSessions}</strong>
                </div>
              </div>

              {approvalTarget.length > 0 && (
                <ApprovalReviewPanel
                  projectId={projectId}
                  targets={approvalTarget}
                  readOnly={!canManage}
                  hideDescription
                  onSelectCard={onSelectCard}
                  onOpenProjectFile={path => { onClose(); onOpenLeanPath(path); }}
                  onActionDone={async msg => {
                    setNotice(msg);
                    onChanged();
                    await loadDetail();
                  }}
                  onError={setError}
                />
              )}
              <div className="vl-card" style={{ padding: 16 }}>
                <div className="eyebrow" style={{ marginBottom: 8 }}>目标描述与范围</div>
                <ExpandableText
                  text={detail.description || "暂无描述。"}
                  expanded={descExpanded}
                  onToggle={() => setDescExpanded(v => !v)}
                />
                {detail.completedByUsername && (
                  <div style={{ marginTop: 10, fontSize: 12, color: "var(--text-2)" }}>
                    由 <strong>{detail.completedByDisplayName || detail.completedByUsername}</strong> (@{detail.completedByUsername}) 完成于 {formatDateTime(detail.completedAt)}
                  </div>
                )}
              </div>

              <div
                style={{
                  display: "grid",
                  gridTemplateColumns:
                    (detail.dependsOn.length === 0 && detail.dependents.length > 4) ||
                    (detail.dependents.length === 0 && detail.dependsOn.length > 4)
                      ? "1fr"
                      : "repeat(auto-fit, minmax(min(260px, 100%), 1fr))",
                  gap: 12,
                }}
              >
                <CardRefListCard title="前置依赖" items={detail.dependsOn} emptyText="无前置依赖" onSelectCard={onSelectCard} />
                <CardRefListCard title="下游依赖" items={detail.dependents} emptyText="暂无下游依赖" onSelectCard={onSelectCard} />
              </div>

              {detail.siblings.length > 0 && (
                <CardRefListCard title="同次拆卡兄弟卡" items={detail.siblings} onSelectCard={onSelectCard} />
              )}

              {detail.targetPath && approvalTarget.length === 0 && (
                <div className="vl-card" style={{ padding: 14, display: "flex", flexDirection: "column", gap: 10 }}>
                  <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                    <span className="eyebrow">锁定目标契约 · <code>{detail.targetPath}</code></span>
                    {targetDoc && (
                      <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
                        <button
                          type="button"
                          className={`vl-btn sm${targetWrapLines ? " primary" : ""}`}
                          aria-pressed={targetWrapLines}
                          onClick={() => setTargetWrapLines(v => !v)}
                        >
                          自动换行
                        </button>
                        <CopyButton text={targetDoc.content} className="vl-btn sm" />
                      </div>
                    )}
                  </div>
                  {targetDoc ? (
                    <CodeViewer content={targetDoc.content} path={detail.targetPath} language="lean" wrapLines={targetWrapLines} className="vl-dossier-code-viewer" />
                  ) : (
                    <span className="muted" style={{ fontSize: 12.5 }}>正在读取锁定目标代码…</span>
                  )}
                </div>
              )}

              {detail.feedbacks.length > 0 && (
                <div className="vl-card" style={{ padding: 16, display: "flex", flexDirection: "column", gap: 10 }}>
                  <div className="eyebrow">反馈与状态变更日志 ({detail.feedbacks.length})</div>
                  {detail.feedbacks.map(fb => {
                    const kindTone = feedbackKindTone(fb.kind, fb.reason);
                    const reasonTone = fb.reason ? feedbackReasonTone(fb.reason) : "neutral";
                    const entryTone =
                      kindTone === "danger" || kindTone === "warn" || kindTone === "ok" || kindTone === "info"
                        ? ` tone-${kindTone}`
                        : "";
                    return (
                      <div key={fb.id} className={`feedback-entry${entryTone}`}>
                        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                          <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 6 }}>
                            <span className={badgeToneClass(kindTone)}>
                              {FEEDBACK_KIND_LABELS[fb.kind] || fb.kind}
                            </span>
                            {fb.reason && fb.reason !== fb.kind && (
                              <span className={badgeToneClass(reasonTone)}>
                                {GIVE_UP_REASON_LABELS[fb.reason] || fb.reason}
                              </span>
                            )}
                            {fb.resolvedByRollback && (
                              <span className="vl-badge tone-muted">已因回滚消解</span>
                            )}
                            <span className="muted">{fb.byUsername || "system"}</span>
                          </div>
                          <span className="mono" style={{ fontSize: 11, color: "var(--text-3)" }}>
                            {formatDateTime(fb.createdAt)}
                          </span>
                        </div>
                        <ExpandableText text={fb.message} />
                      </div>
                    );
                  })}
                </div>
              )}

              {hasAdminActions && (
                <div className="vl-card dossier-admin-card" role="group" aria-label="管理员状态操作">
                  <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 6 }}>
                    <span className="dossier-admin-label">管理操作</span>
                    {canRepair && onRequestRepairCard && (
                      <button
                        type="button"
                        className="vl-btn sm"
                        disabled={actionBusy}
                        onClick={() => onRequestRepairCard(toProjectCardItem(detail))}
                      >
                        <Wrench size={12} /> 修复 Target
                      </button>
                    )}
                    {canReopen && (
                      <button type="button" className="vl-btn sm" disabled={actionBusy} onClick={() => void handleRollback("reopen")}>
                        <RotateCcw size={12} /> 重开
                      </button>
                    )}
                  </div>
                  {(canMarkTerminalState || canRollbackSplit || canRollbackToGenesis) && (
                    <div className="dossier-admin-danger-group">
                      {canMarkTerminalState && (
                        <>
                          <button type="button" className="vl-btn sm vl-btn-danger-subtle" disabled={actionBusy} onClick={() => void handleMarkStatus("ERROR")}>
                            标 ERROR
                          </button>
                          <button type="button" className="vl-btn sm" disabled={actionBusy} onClick={() => void handleMarkStatus("CANCELED")}>
                            标 CANCELED
                          </button>
                        </>
                      )}
                      {canRollbackSplit && (
                        <button type="button" className="vl-btn sm vl-btn-danger-subtle" disabled={actionBusy} onClick={() => void handleRollback("rollback_split")} title="整批回滚本次拆卡，取消同次拆出的全部未完成兄弟子卡（保留已完成卡）">
                          <RotateCcw size={12} /> 回滚整次拆卡
                        </button>
                      )}
                      {canRollbackToGenesis && (
                        <button
                          type="button"
                          className="vl-btn sm vl-btn-danger-subtle"
                          disabled={actionBusy}
                          onClick={() => void handleRollback("rollback_to_genesis")}
                          title="撤销此 TERMINAL 卡、回滚其未完成子拆卡并重新开放 GENESIS"
                        >
                          <RotateCcw size={12} /> 退回 GENESIS
                        </button>
                      )}
                    </div>
                  )}
                </div>
              )}
            </>
          )}

          {/* TAB 2: Clickable Sessions & 4-Segment Job Pipelines */}
          {detail && tab === "sessions" && (
            <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
              <div style={{ fontSize: 12.5, color: "var(--text-2)" }}>
                点击任意会话行展开其完整作业流水线（含等待 / 准备 / 编译 / 公理审计四段耗时甘特条与作业详细信息入口）。
              </div>
              {detail.sessions.length === 0 && (
                <div className="vl-loading">该卡片尚无历史或活跃会话记录。</div>
              )}
              {detail.sessions.map(s => {
                const sessState = s.state.toLowerCase();
                const lastJobSt = (s.lastJobState || "").toLowerCase();
                const activeJobKind = isActiveJobState(lastJobSt) ? s.lastJobKind : null;
                const activeJobSt = isActiveJobState(lastJobSt) ? lastJobSt : null;
                const sessStatusLabel = sessionStatusLabel(sessState, activeJobKind, activeJobSt);
                const isOpen = Boolean(expandedSessions[s.id]);
                const sessDetail = sessionDetails[s.id];
                const isSessLoading = Boolean(sessionLoading[s.id]);
                const isActive = sessState === "active";
                const matchedFb = s.feedbackId ? feedbackById.get(s.feedbackId) || null : null;
                const fbKind = (s.feedbackKind || matchedFb?.kind || "").toUpperCase();
                const fbReason = (s.feedbackReason || matchedFb?.reason || "").toUpperCase();
                const isInvalidStatement =
                  sessState === "aborted" &&
                  (fbKind === "INVALID_STATEMENT" || fbReason === "INVALID_STATEMENT");
                const isTooHard = sessState === "aborted" && fbReason === "TOO_HARD";
                const isLastJobFailed = lastJobSt === "failed" || lastJobSt === "resource_failed";
                const dotClass = isInvalidStatement
                  ? "dot-error"
                  : isTooHard
                    ? "dot-pending"
                    : `dot-${sessState}`;
                const cardTone =
                  isInvalidStatement || isLastJobFailed
                    ? " tone-danger"
                    : isTooHard
                      ? " tone-warn"
                      : "";
                const reasonTone =
                  isInvalidStatement
                    ? " tone-danger"
                    : isTooHard
                      ? " tone-warn"
                      : "";

                return (
                  <div key={s.id} className={`session-card${cardTone}`}>
                    <div className="session-card-head-row">
                      <button
                        type="button"
                        className="session-card-head"
                        style={{ flex: 1, minWidth: 0 }}
                        onClick={() => void toggleSession(s.id)}
                        aria-expanded={isOpen}
                      >
                        <div style={{ display: "flex", alignItems: "center", gap: 10, minWidth: 0 }}>
                          {isOpen ? <ChevronDown size={15} /> : <ChevronRight size={15} />}
                          <span className={`vl-dot lg ${dotClass}`} />
                          <div style={{ minWidth: 0 }}>
                            <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 6 }}>
                              <strong style={{ fontSize: 13.5 }}>{s.displayName || s.username || "未知用户"}</strong>
                              <code style={{ fontSize: 11.5, color: "var(--text-3)" }}>{s.id.slice(0, 12)}</code>
                              {isInvalidStatement ? (
                                <>
                                  <span className="vl-badge tone-danger">命题错误</span>
                                  <span className="vl-badge tone-muted">已放弃</span>
                                  {matchedFb?.resolvedByRollback && (
                                    <span className="vl-badge tone-muted">已消解</span>
                                  )}
                                </>
                              ) : isTooHard ? (
                                <>
                                  <span className="vl-badge tone-warn">难度过高</span>
                                  <span className="vl-badge tone-muted">已放弃</span>
                                </>
                              ) : (
                                <span className={badgeToneClass(sessionStatusTone(sessState, activeJobKind, activeJobSt))}>
                                  {sessStatusLabel}
                                </span>
                              )}
                              {isLastJobFailed && (
                                <span className="vl-badge tone-danger">
                                  {lastJobSt === "resource_failed" ? "最近作业资源失败" : "最近作业失败"}
                                </span>
                              )}
                            </div>
                            <div className="mono" style={{ fontSize: 11.5, color: "var(--text-3)", marginTop: 3 }}>
                              创建 {formatDateTime(s.createdAt)} · 耗时 {durationMs(s.durationMs)} · 作业 {s.jobCount}
                              {s.lastJobKind ? ` · 最近 ${s.lastJobKind} (${jobStateLabel(lastJobSt, s.lastJobKind)})` : ""}
                            </div>
                          </div>
                        </div>
                      </button>

                      {isActive && canManage && (
                        <button
                          type="button"
                          className="vl-btn sm vl-btn-danger-subtle"
                          disabled={actionBusy}
                          style={{ flexShrink: 0, marginRight: 12 }}
                          onClick={() => void handleForceCloseSession(s.id)}
                        >
                          <XCircle size={12} /> 强制释放
                        </button>
                      )}
                    </div>

                    {s.failureReason && (
                      <div className={`session-reason-box${reasonTone}`}>
                        <ExpandableText text={s.failureReason} />
                      </div>
                    )}

                    {isOpen && (
                      <div className="session-jobs-box">
                        {isSessLoading ? (
                          <div className="muted" style={{ fontSize: 12.5, padding: "8px 0" }}>正在加载会话全部作业流水线…</div>
                        ) : !sessDetail || sessDetail.jobs.length === 0 ? (
                          <div className="muted" style={{ fontSize: 12.5, padding: "4px 0" }}>该会话尚未提交任何编译或验收作业。</div>
                        ) : (
                          <SessionJobList
                            jobs={sessDetail.jobs}
                            highlightJobId={highlightJobId}
                            clickableRow
                            onOpenJobDetail={jobId =>
                              onOpenJobDetail(
                                jobId,
                                tab,
                                Object.keys(expandedSessions).filter(id => expandedSessions[id]),
                              )
                            }
                          />
                        )}
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          )}

          {/* TAB 3: Math Notes (KaTeX) */}
          {detail && tab === "notes" && (
            <div className="vl-card" style={{ padding: 16, display: "flex", flexDirection: "column", gap: 10 }}>
              <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between" }}>
                <span className="eyebrow">数学笔记 · {detail.notesPaths[0] || "无"}</span>
              </div>
              {noteDoc && renderedNote ? (
                <RenderedMathView
                  rendered={renderedNote}
                  renderKind={noteRenderKind}
                  currentPath={detail.notesPaths[0] || ""}
                  rawContent={noteDoc.content}
                  onNavigate={(path, line) => { onClose(); onOpenLeanPath(path, line); }}
                />
              ) : (
                <p className="muted" style={{ margin: 0, fontSize: 13 }}>当前卡片暂无已发布的数学笔记文件。</p>
              )}
            </div>
          )}
      </div>
    </SlideOverDrawer>
  );
}
