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
import { toast } from "../ToastHost";
import { ExpandableText, isLongExpandableText, SearchInput, SkeletonLines } from "../FormControls";
import {
  badgeToneClass,
  canRepairCardTarget,
  canRollbackTerminalToGenesis,
  CARD_KIND_LABELS,
  CARD_STATUS_META,
  FEEDBACK_KIND_LABELS,
  feedbackKindTone,
  feedbackReasonTone,
  GIVE_UP_REASON_LABELS,
  isActiveJobState,
  isCardPendingReview,
  isProjectAdmin,
  isVoidedCard,
  jobStateLabel,
  sessionStatusLabel,
  sessionStatusTone,
} from "../domain";
import { durationMs, errorMessage, formatDateTime, middleTruncate } from "../format";
import { promptCardRollback, promptForceCloseSession, useDeclarationLinks, useKeyedAction } from "../hooks";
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
import "./cardDossier.css";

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

function InlineBacktickText({
  text,
  expanded,
  onToggle,
}: {
  text: string;
  expanded: boolean;
  onToggle: () => void;
}) {
  const isLong = isLongExpandableText(text);
  const segments = useMemo(() => {
    const out: Array<{ code: boolean; val: string }> = [];
    const re = /`([^`\n]+)`/g;
    let last = 0;
    for (const m of text.matchAll(re)) {
      const idx = m.index ?? 0;
      if (idx > last) out.push({ code: false, val: text.slice(last, idx) });
      out.push({ code: true, val: m[1]! });
      last = idx + m[0].length;
    }
    if (last < text.length) out.push({ code: false, val: text.slice(last) });
    return out;
  }, [text]);

  return (
    <div>
      <p className={`cd-prose${isLong && !expanded ? " vl-text-clamp-4" : ""}`}>
        {segments.map((seg, i) =>
          seg.code
            ? <code key={i} className="cd-inline-code mono">{seg.val}</code>
            : seg.val,
        )}
      </p>
      {isLong && (
        <button type="button" className="cd-expand-btn" onClick={onToggle}>
          {expanded ? "收起内容" : "展开全部"}
        </button>
      )}
    </div>
  );
}

const REF_CHIP_CAP = 24;

function CardLineageRow({
  label,
  items,
  emptyText,
  onSelectCard,
}: {
  label: string;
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
    <div className="cd-lineage-row">
      <div className="cd-lineage-key">
        <span>{label}</span>
        <span className="vlm-num cd-lineage-count mono">{items.length}</span>
      </div>
      <div className="vlm-stack">
        {items.length > REF_CHIP_CAP && (
          <div className="cd-lineage-filter">
            <SearchInput value={filter} onChange={setFilter} clearable iconSize={12} paddingLeft={26} placeholder="筛选卡片代号…" />
          </div>
        )}
        <div className="vlm-row-wrap vlm-gap-sm">
          {visible.map(item => (
            <button
              key={item.code}
              type="button"
              className="vlm-btn vlm-btn-sm cd-ref-chip"
              title={item.code}
              onClick={() => onSelectCard(item.code)}
            >
              <span className={`vl-dot dot-${item.status}`} />
              <code className="vlm-trunc mono">{middleTruncate(item.code, 34)}</code>
            </button>
          ))}
          {hiddenCount > 0 && (
            <button type="button" className="vlm-btn vlm-btn-sm cd-ref-more" onClick={() => setShowAll(true)}>
              展开其余 {hiddenCount.toLocaleString()} 张
            </button>
          )}
          {items.length === 0 && emptyText && <span className="cd-lineage-empty">{emptyText}</span>}
          {items.length > 0 && filtered.length === 0 && <span className="cd-lineage-empty">无匹配卡片</span>}
        </div>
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
  const { busyKey: dossierBusyKey, run: runKeyedDossier } = useKeyedAction();
  const actionBusy = dossierBusyKey !== null;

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

  const { notePath, noteExists } = useMemo(() => {
    const path = detail?.notesPaths[0] || "";
    if (!detail || !path) return { notePath: path, noteExists: false };
    const mods = snapshot?.project.id === projectId ? snapshot.modules : null;
    const exists = detail.status === "completed" || !mods || mods.some(m => m.notePaths?.includes(path));
    return { notePath: path, noteExists: Boolean(exists) };
  }, [detail, projectId, snapshot]);

  // Load math note when entering notes tab (skip guaranteed-404 uncommitted paths)
  useEffect(() => {
    if (tab !== "notes" || !detail || !projectId || !noteExists) return;
    const ac = new AbortController();
    loadDocInto(projectId, notePath, ac.signal, setNoteDoc);
    return () => ac.abort();
  }, [tab, detail, projectId, notePath, noteExists]);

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

  const runDossierAction = (work: () => Promise<string | null>) =>
    runKeyedDossier("dossier", async () => {
      const msg = await work();
      if (!msg) return;
      toast.ok(msg);
      onChanged();
      await loadDetail();
    });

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
  const noteRenderKind = detectRenderableDocKind(notePath || undefined, noteDoc?.kind) ?? "tex";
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
    detail.status !== "completed" && !isVoidedCard(detail.status);

  const canRollbackToGenesis = Boolean(canManage && detail && canRollbackTerminalToGenesis(detail));
  const canRepair = Boolean(canManage && detail && canRepairCardTarget(detail));
  const canRollbackSplit = Boolean(canMarkTerminalState && detail?.parentCard);
  const canReopen = Boolean(
    canManage && detail && (isVoidedCard(detail.status) || detail.status === "needs_human_review"),
  );
  const hasAdminActions = Boolean(
    (canRepair && onRequestRepairCard) || canMarkTerminalState || canRollbackSplit || canRollbackToGenesis || canReopen,
  );

  const approvalTarget: ProjectCardItem[] =
    detail && isCardPendingReview(detail.status) ? [toProjectCardItem(detail)] : [];

  const statusLabel = detail ? CARD_STATUS_META[detail.status]?.label || detail.status : "";
  const invalidCount = detail?.giveUpStats.invalidStatementUnresolved ?? 0;
  const activityCount = detail ? detail.sessions.length : 0;

  const statusTone =
    detail?.status === "completed" ? "vlm-tone-jade"
      : detail?.status === "active" ? "vlm-tone-celadon"
      : detail?.status === "pending_approval" || detail?.status === "needs_human_review" ? "vlm-tone-ochre"
      : detail?.status === "error" ? "vlm-tone-cinnabar"
      : "";

  return (
    <SlideOverDrawer
      open
      ariaLabel={`卡片档案 ${cardCode}`}
      panelClassName={`cd-drawer${!detail ? " cd-head-no-tabs" : ""}`}
      maximized={maximized}
      onToggleMaximized={onToggleMaximized}
      onEscape={previousCardCode && onBackCard ? onBackCard : onClose}
      onClose={onClose}
      headerLeft={(
        <div className="vlm-row-wrap vlm-gap-sm cd-crumbs">
          {previousCardCode && onBackCard && (
            <button
              type="button"
              className="vlm-btn vlm-btn-ghost cd-crumb-btn"
              onClick={onBackCard}
              title={`返回上一张卡片 ${previousCardCode} (Esc)`}
            >
              <ArrowLeft size={13} className="vlm-shrink-0" />
              <code className="vlm-trunc mono">{previousCardCode}</code>
              <kbd className="dossier-back-kbd">Esc</kbd>
            </button>
          )}
          {previousCardCode && onBackCard && detail?.parentCard && (
            <span className="cd-sep" aria-hidden="true">/</span>
          )}
          {detail?.parentCard ? (
            <button
              type="button"
              className="vlm-btn vlm-btn-ghost cd-crumb-btn"
              onClick={() => onSelectCard(detail.parentCard!.code)}
              title={`跳转到拆出本卡的父卡档案：${detail.parentCard.code}`}
            >
              <span className="vlm-shrink-0">拆自</span>
              <code className="vlm-trunc mono">{detail.parentCard.code}</code>
            </button>
          ) : !previousCardCode ? (
            <span className="vlm-eyebrow">卡片档案</span>
          ) : null}
        </div>
      )}
      headerActions={(
        <div className="vlm-drawer-actions">
          {user && detail?.status === "ready" && onLaunchAgent && (
            <button
              type="button"
              className="vlm-btn vlm-btn-cta"
              onClick={() => onLaunchAgent(projectId, cardCode)}
              title="派发托管云电脑 Agent 自动攻克此卡"
            >
              派托管 Agent
            </button>
          )}
          <button
            type="button"
            className="vlm-btn vlm-btn-ghost"
            title="定位 3D"
            aria-label="定位 3D"
            onClick={() => {
              onClose();
              onLocateIn3D(cardCode);
            }}
          >
            <Orbit size={13} />
            <span className="dossier-locate-label">定位 3D</span>
          </button>
        </div>
      )}
      headerExtra={(
        <>
          <h2 className="dossier-title cd-title">
            {detail?.title ? <InlineMathText text={detail.title} /> : "正在加载卡片档案…"}
          </h2>

          <div className="vlm-row-wrap vlm-row-between cd-meta-bar">
            <div className="vlm-row-wrap cd-meta-identity">
              {detail && (
                <>
                  <span className={`vlm-row vlm-gap-xs vlm-shrink-0 cd-meta-state${statusTone ? ` ${statusTone}` : ""}`}>
                    <span className={`vl-dot dot-${detail.status}`} />
                    {statusLabel}
                  </span>
                  <span className="cd-sep" aria-hidden="true">·</span>
                </>
              )}
              <code className="cd-meta-id mono">{renderBreakableIdent(cardCode)}</code>
              {detail && (
                <>
                  <span className="cd-sep" aria-hidden="true">·</span>
                  <span>{CARD_KIND_LABELS[detail.kind] || detail.kind}</span>
                  <span className="cd-sep" aria-hidden="true">·</span>
                  <span
                    className="vlm-num vlm-shrink-0 cd-meta-pd mono"
                    title={`调度优先级 P${detail.priority} · 拆卡深度 D${detail.splitDepth}`}
                  >
                    P{detail.priority} · D{detail.splitDepth}
                  </span>
                </>
              )}
            </div>

            {detail && (
              <button
                type="button"
                className="vlm-btn vlm-btn-ghost vlm-num cd-meta-tele-btn mono"
                onClick={() => setTab("sessions")}
                title="点击查看全部会话、作业与反馈动态"
              >
                <span>耗时 <strong>{durationMs(detail.completionDurationMs)}</strong></span>
                <span>会话 <strong>{detail.giveUpStats.activeSessions}/{detail.giveUpStats.totalSessions}</strong></span>
                <span>错误 <strong className={invalidCount > 0 ? "vlm-tone-cinnabar" : ""}>{invalidCount}/{detail.giveUpStats.invalidStatementThreshold}</strong></span>
              </button>
            )}
          </div>

          {detail && (
            <nav className="vlm-drawer-tabs cd-tabs" role="tablist" aria-label="卡片档案页签">
              <button
                type="button"
                role="tab"
                aria-selected={tab === "overview"}
                className={`vlm-drawer-tab${tab === "overview" ? " is-active" : ""}`}
                onClick={() => setTab("overview")}
              >
                档案与契约
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={tab === "sessions"}
                className={`vlm-drawer-tab${tab === "sessions" ? " is-active" : ""}`}
                onClick={() => setTab("sessions")}
              >
                会话与动态
                <span className="vlm-drawer-tab-count mono">{activityCount}</span>
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={tab === "notes"}
                className={`vlm-drawer-tab${tab === "notes" ? " is-active" : ""}`}
                onClick={() => setTab("notes")}
              >
                数学笔记
              </button>
            </nav>
          )}
        </>
      )}
    >
      <div ref={bodyRef} className="dossier-body cd-body">
        {error && <p className="vl-error" role="alert">{error}</p>}

        {loading && !detail && (
          <div style={{ display: "flex", flexDirection: "column", gap: 20 }} role="status" aria-label="正在读取完整卡片上下文">
            <SkeletonLines gap={10} widths={[110, "92%", "76%"]} />
            <SkeletonLines gap={10} widths={[90, "68%"]} />
            <SkeletonLines gap={10} widths={[140, "100%", "84%"]} />
          </div>
        )}

        {detail && approvalTarget.length > 0 && tab !== "overview" && (
          <div className="vl-notice" role="status" style={{ marginBottom: 14 }}>
            <span>当前卡片处于待人工审批 / 复核状态，可切回「档案与契约」审阅 TCB 代码并执行操作。</span>
            <button type="button" className="vlm-btn" onClick={() => setTab("overview")}>
              前往审批
            </button>
          </div>
        )}

        {/* TAB 1: Definition, Lineage & Locked Contract */}
        {detail && tab === "overview" && (
          <>
            {approvalTarget.length > 0 && (
              <div className="cd-approval-wrap">
                <ApprovalReviewPanel
                  projectId={projectId}
                  targets={approvalTarget}
                  readOnly={!canManage}
                  hideDescription
                  onSelectCard={onSelectCard}
                  onOpenProjectFile={path => { onClose(); onOpenLeanPath(path); }}
                  onActionDone={async msg => {
                    toast.ok(msg);
                    onChanged();
                    await loadDetail();
                  }}
                  onError={toast.error}
                />
              </div>
            )}

            <section className="vlm-stack vlm-gap-md cd-section">
              <div className="vlm-eyebrow">目标描述与范围</div>
              <InlineBacktickText
                text={detail.description || "暂无描述。"}
                expanded={descExpanded}
                onToggle={() => setDescExpanded(v => !v)}
              />
              {detail.completedByUsername && (
                <div className="cd-completion-note">
                  由 <strong>{detail.completedByDisplayName || detail.completedByUsername}</strong> (@{detail.completedByUsername}) 完成于 {formatDateTime(detail.completedAt)}
                </div>
              )}
            </section>

            <section className="vlm-stack vlm-gap-md cd-section">
              <div className="vlm-eyebrow">谱系与依赖</div>
              <div className="vlm-stack vlm-gap-md">
                <CardLineageRow label="前置依赖" items={detail.dependsOn} emptyText="无前置依赖" onSelectCard={onSelectCard} />
                <CardLineageRow label="下游依赖" items={detail.dependents} emptyText="暂无下游依赖" onSelectCard={onSelectCard} />
                {detail.siblings.length > 0 && (
                  <CardLineageRow label="同次兄弟" items={detail.siblings} onSelectCard={onSelectCard} />
                )}
              </div>
            </section>

            {detail.targetPath && approvalTarget.length === 0 && (
              <section className="vlm-stack vlm-gap-md cd-section">
                <div className="vlm-eyebrow">锁定目标契约</div>
                <div className="vlm-card cd-code-frame">
                  <div className="vlm-row-wrap vlm-row-between cd-code-bar">
                    <code className="vlm-trunc cd-code-path mono" title={detail.targetPath}>{detail.targetPath}</code>
                    {targetDoc && (
                      <div className="vlm-drawer-actions">
                        <button
                          type="button"
                          className={`vlm-drawer-tool-btn${targetWrapLines ? " is-active" : ""}`}
                          aria-pressed={targetWrapLines}
                          onClick={() => setTargetWrapLines(v => !v)}
                        >
                          自动换行
                        </button>
                        <CopyButton text={targetDoc.content} className="vlm-drawer-tool-btn" iconSize={12} />
                      </div>
                    )}
                  </div>
                  {targetDoc ? (
                    <CodeViewer
                      content={targetDoc.content}
                      path={detail.targetPath}
                      language="lean"
                      wrapLines={targetWrapLines}
                      className="cd-code-viewer"
                    />
                  ) : (
                    <span className="cd-code-loading">正在读取锁定目标代码…</span>
                  )}
                </div>
              </section>
            )}

            {hasAdminActions && (
              <div className="vlm-row-wrap vlm-row-between cd-admin-strip" role="group" aria-label="管理员状态操作">
                <div className="vlm-row-wrap vlm-gap-sm">
                  <span className="vlm-eyebrow cd-admin-label">管理操作</span>
                  {canRepair && onRequestRepairCard && (
                    <button
                      type="button"
                      className="vlm-btn vlm-btn-sm"
                      disabled={actionBusy}
                      onClick={() => onRequestRepairCard(toProjectCardItem(detail))}
                    >
                      <Wrench size={12} /> 修复 Target
                    </button>
                  )}
                  {canReopen && (
                    <button type="button" className="vlm-btn vlm-btn-sm" disabled={actionBusy} onClick={() => void handleRollback("reopen")}>
                      <RotateCcw size={12} /> 重开
                    </button>
                  )}
                </div>
                {(canMarkTerminalState || canRollbackSplit || canRollbackToGenesis) && (
                  <div className="vlm-row-wrap vlm-gap-sm cd-admin-danger">
                    {canMarkTerminalState && (
                      <>
                        <button type="button" className="vlm-btn is-danger vlm-btn-sm" disabled={actionBusy} onClick={() => void handleMarkStatus("ERROR")}>
                          标 ERROR
                        </button>
                        <button type="button" className="vlm-btn vlm-btn-sm" disabled={actionBusy} onClick={() => void handleMarkStatus("CANCELED")}>
                          标 CANCELED
                        </button>
                      </>
                    )}
                    {canRollbackSplit && (
                      <button
                        type="button"
                        className="vlm-btn is-danger vlm-btn-sm"
                        disabled={actionBusy}
                        onClick={() => void handleRollback("rollback_split")}
                        title="整批回滚本次拆卡，取消同次拆出的全部未完成兄弟子卡（保留已完成卡）"
                      >
                        <RotateCcw size={12} /> 回滚整次拆卡
                      </button>
                    )}
                    {canRollbackToGenesis && (
                      <button
                        type="button"
                        className="vlm-btn is-danger vlm-btn-sm"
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

        {/* TAB 2: Unified Runtime Telemetry, Sessions/Jobs & Feedback Timeline */}
        {detail && tab === "sessions" && (
          <>
            <div className="vlm-kpi-strip cd-ledger">
              <div className="vlm-kpi-cell cd-ledger-item">
                <span className="vlm-kpi-label vlm-trunc">完成耗时</span>
                <strong className="vlm-kpi-val cd-ledger-val mono">{durationMs(detail.completionDurationMs)}</strong>
              </div>
              <div className="vlm-kpi-cell cd-ledger-item">
                <span className="vlm-kpi-label vlm-trunc">会话 (活跃 / 总计)</span>
                <strong className="vlm-kpi-val cd-ledger-val mono">
                  {detail.giveUpStats.activeSessions} / {detail.giveUpStats.totalSessions}
                </strong>
              </div>
              <div className="vlm-kpi-cell cd-ledger-item">
                <span className="vlm-kpi-label vlm-trunc">命题错误（回滚阈值）</span>
                <strong className={`vlm-kpi-val cd-ledger-val mono${invalidCount > 0 ? " vlm-tone-cinnabar" : ""}`}>
                  {invalidCount} / {detail.giveUpStats.invalidStatementThreshold}
                </strong>
              </div>
              <div className="vlm-kpi-cell cd-ledger-item">
                <span className="vlm-kpi-label vlm-trunc">未完成会话</span>
                <strong className="vlm-kpi-val cd-ledger-val mono">{detail.giveUpStats.abortedSessions}</strong>
              </div>
            </div>

            <section className="vlm-stack vlm-gap-md cd-section">
              <div className="vlm-row-wrap vlm-row-between">
                <span className="vlm-eyebrow">会话与作业流水线 ({detail.sessions.length})</span>
              </div>

              {detail.sessions.length === 0 ? (
                <p className="cd-empty-note">该卡片尚无历史或活跃会话记录。</p>
              ) : (
                <div className="vlm-stack cd-flat-list">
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
                    const reasonTone = isInvalidStatement
                      ? " tone-danger"
                      : isTooHard
                        ? " tone-warn"
                        : "";

                    return (
                      <div key={s.id} className="cd-session-item">
                        <div className="vlm-row">
                          <button
                            type="button"
                            className="vlm-flex-1 cd-session-toggle"
                            onClick={() => void toggleSession(s.id)}
                            aria-expanded={isOpen}
                          >
                            <span className="vlm-shrink-0 cd-session-chevron">
                              {isOpen ? <ChevronDown size={15} /> : <ChevronRight size={15} />}
                            </span>
                            <span className={`vl-dot lg vlm-shrink-0 cd-session-dot ${dotClass}`} />
                            <span className="vlm-stack vlm-flex-1 cd-session-content">
                              <span className="vlm-row-wrap vlm-gap-sm">
                                <span className="cd-session-user">{s.displayName || s.username || "未知用户"}</span>
                                <code className="cd-muted-xs mono">{s.id.slice(0, 12)}</code>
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
                              </span>
                              <span className="vlm-num cd-muted-xs mono">
                                创建 {formatDateTime(s.createdAt)} · 耗时 {durationMs(s.durationMs)} · 作业 {s.jobCount}
                                {s.lastJobKind ? ` · 最近 ${s.lastJobKind} (${jobStateLabel(lastJobSt, s.lastJobKind)})` : ""}
                              </span>
                            </span>
                          </button>

                          {isActive && canManage && (
                            <button
                              type="button"
                              className="vlm-btn is-danger vlm-btn-sm vlm-shrink-0"
                              disabled={actionBusy}
                              onClick={() => void handleForceCloseSession(s.id)}
                            >
                              <XCircle size={12} /> 强制释放
                            </button>
                          )}
                        </div>

                        {s.failureReason && (
                          <div className={`vlm-card cd-session-reason${reasonTone}`}>
                            <ExpandableText text={s.failureReason} />
                          </div>
                        )}

                        {isOpen && (
                          <div className="vlm-stack cd-session-jobs">
                            {isSessLoading ? (
                              <div className="muted" style={{ fontSize: 12.5, padding: "6px 0" }}>正在加载会话全部作业流水线…</div>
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
            </section>

            {detail.feedbacks.length > 0 && (
              <section className="vlm-stack vlm-gap-md cd-section">
                <div className="vlm-eyebrow">反馈与状态变更日志 ({detail.feedbacks.length})</div>
                <div className="vlm-stack cd-flat-list">
                  {detail.feedbacks.map(fb => {
                    const kindTone = feedbackKindTone(fb.kind, fb.reason);
                    const reasonTone = fb.reason ? feedbackReasonTone(fb.reason) : "neutral";
                    return (
                      <div key={fb.id} className="vlm-stack vlm-gap-xs cd-feedback-item">
                        <div className="vlm-row-wrap vlm-row-between">
                          <div className="vlm-row-wrap vlm-gap-sm">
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
                          <span className="vlm-num cd-muted-xs mono">
                            {formatDateTime(fb.createdAt)}
                          </span>
                        </div>
                        <ExpandableText text={fb.message} />
                      </div>
                    );
                  })}
                </div>
              </section>
            )}
          </>
        )}

        {/* TAB 3: Math Notes (KaTeX) */}
        {detail && tab === "notes" && (
          <div className="vlm-stack vlm-gap-md">
            <div className="cd-notes-path mono">数学笔记 · {notePath || "无"}</div>
            {noteDoc && renderedNote ? (
              <RenderedMathView
                rendered={renderedNote}
                renderKind={noteRenderKind}
                currentPath={notePath}
                rawContent={noteDoc.content}
                onNavigate={(path, line) => { onClose(); onOpenLeanPath(path, line); }}
              />
            ) : (
              <p className="cd-empty-note">当前卡片暂无已发布的数学笔记文件。</p>
            )}
          </div>
        )}
      </div>
    </SlideOverDrawer>
  );
}
