import { Component, lazy, Suspense, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import {
  AlertTriangle,
  ArrowLeft,
  ArrowUpRight,
  Ban,
  BookOpen,
  CheckCircle2,
  ChevronRight,
  Clock,
  Code2,
  FileText,
  FolderTree,
  GitBranch,
  History,
  Maximize2,
  Minimize2,
  RotateCcw,
  ShieldAlert,
  ShieldCheck,
  User,
  X,
  XCircle,
} from "lucide-react";
import {
  adminCardRollbackAction,
  apiFetch,
  approveTerminalCard,
  fetchPanelCardDetail,
  markAdminCardStatus,
} from "./api";
import { acquireBodyScrollLock } from "./browser";
import {
  ACTIVE_SESSION_STATES,
  CARD_KIND_LABELS,
  CARD_STATUS_META,
  CARD_STATUS_NAMES,
  FEEDBACK_KIND_LABELS,
  GIVE_UP_REASON_LABELS,
  isProjectAdmin,
  JOB_STATE_LABELS,
  SESSION_STATE_LABELS,
} from "./domain";
import { durationMs, formatDateTime, formatTime, shortPath } from "./format";
import type { DeclarationLink } from "./math";
import type {
  CardApprovalContext,
  CardFeedbackView,
  LeanDeclaration,
  LeanModule,
  NodeStatus,
  PanelCardDetailResponse,
  PanelCardRef,
  PanelCardSessionItem,
  ProgressNode,
  SessionSummary,
  UserProfile,
} from "./schema";

const DocumentViewer = lazy(() => import("./DocumentViewer").then(m => ({ default: m.DocumentViewer })));

export type DocumentTarget = { path: string; line?: number };

export class ViewBoundary extends Component<
  { label: string; resetKey?: string; children: ReactNode },
  { failed: boolean; prevResetKey?: string }
> {
  override state = { failed: false, prevResetKey: this.props.resetKey };

  static getDerivedStateFromError() {
    return { failed: true };
  }

  static getDerivedStateFromProps(
    props: { resetKey?: string },
    state: { failed: boolean; prevResetKey?: string },
  ) {
    if (props.resetKey !== state.prevResetKey) {
      return { failed: false, prevResetKey: props.resetKey };
    }
    return null;
  }

  override render() {
    if (this.state.failed) {
      return (
        <div className="notice view-load-error" role="alert">
          <p>{this.props.label}暂时无法载入。其他看板内容仍可使用。</p>
          <button type="button" onClick={() => this.setState({ failed: false })}>重试</button>
          <button type="button" onClick={() => window.location.reload()}>重新加载整个看板</button>
        </div>
      );
    }
    return this.props.children;
  }
}

function StatusPill({ value }: { value: string }) {
  return (
    <span className={`status-pill status-${value}`}>
      <i />
      {CARD_STATUS_NAMES[value] || value}
    </span>
  );
}

function FileLink({ path, label, onOpen, line }: { path: string; label?: string; onOpen: (doc: DocumentTarget) => void; line?: number }) {
  return (
    <button type="button" className="inspector-file-link" onClick={() => onOpen({ path, line })}>
      <FileText size={14} />
      <span>{label || shortPath(path)}</span>
      <ArrowUpRight size={13} />
    </button>
  );
}

function CardRefChips({
  refs,
  onSelect,
}: {
  refs: PanelCardRef[];
  onSelect: (code: string) => void;
}) {
  return (
    <div className="inspector-dep-chips">
      {refs.map(ref => {
        const meta = CARD_STATUS_META[ref.status as NodeStatus];
        return (
          <button
            type="button"
            key={ref.code}
            className={`inspector-dep-chip status-${ref.status}`}
            title={`${ref.code} · ${ref.title} (${meta?.label || ref.status})`}
            onClick={() => onSelect(ref.code)}
          >
            <i style={{ background: meta?.color || "#728395" }} />
            <span>{ref.code}</span>
            <ChevronRight size={12} />
          </button>
        );
      })}
    </div>
  );
}

function DeclarationList({
  items,
  showPath,
  onOpen,
}: {
  items: (LeanDeclaration & { path: string })[];
  showPath: boolean;
  onOpen: (doc: DocumentTarget) => void;
}) {
  return (
    <div className="inspector-decl-list">
      {items.map((declaration, index) => (
        <button
          type="button"
          key={`${declaration.path}:${declaration.line}:${index}`}
          className="inspector-decl-card"
          onClick={() => onOpen({ path: declaration.path, line: declaration.line })}
        >
          <div className="inspector-decl-head">
            <span className={`decl-kind decl-${declaration.kind}`}>{declaration.kind}</span>
            <span className="inspector-decl-loc">
              {showPath ? `${shortPath(declaration.path)}:${declaration.line}` : `第 ${declaration.line} 行`}
              <ArrowUpRight size={12} />
            </span>
          </div>
          <strong title={declaration.name}>{declaration.shortName}</strong>
          <code>
            {declaration.context?.length ? declaration.context.join("\n") + "\n" : ""}
            {declaration.signature}
          </code>
        </button>
      ))}
    </div>
  );
}

function GiveUpBreakdownBar({ detail }: { detail: PanelCardDetailResponse }) {
  const s = detail.giveUpStats;
  const invalidExtra = s.invalidStatementTotal > s.invalidStatementUnresolved
    ? (s.invalidStatementUnresolved > 0
        ? `当前 ${s.invalidStatementUnresolved}/${s.invalidStatementThreshold}`
        : "已清零")
    : undefined;
  const items = [
    { key: "invalid", label: "命题错误", count: s.invalidStatementTotal, extra: invalidExtra, tone: s.invalidStatementUnresolved > 0 ? "danger" : "neutral" },
    { key: "too_hard", label: "难度过高", count: s.tooHardCount, tone: s.tooHardCount > 0 ? "warn" : "neutral" },
    { key: "other", label: "其他放弃", count: s.otherGiveUpCount, tone: "neutral" },
    { key: "timeout", label: "超时", count: s.timedOutSessions, tone: s.timedOutSessions > 0 ? "warn" : "neutral" },
    { key: "rolled_back", label: "已回滚", count: s.rolledBackSessions, tone: s.rolledBackSessions > 0 ? "warn" : "neutral" },
    { key: "completed", label: "完成会话", count: s.completedSessions, tone: s.completedSessions > 0 ? "ok" : "neutral" },
  ];
  const visible = items.filter(it => it.count > 0);
  if (visible.length === 0) return null;
  return (
    <div className="inspector-breakdown" aria-label="放弃与会话原因统计">
      {visible.map(it => (
        <span key={it.key} className={`inspector-breakdown-pill tone-${it.tone}`}>
          <span>{it.label}</span>
          <strong>{it.count}</strong>
          {it.extra && <small>({it.extra})</small>}
        </span>
      ))}
    </div>
  );
}

function SessionCardRow({ session }: { session: PanelCardSessionItem }) {
  const stateKey = session.state.toLowerCase();
  const isActive = ACTIVE_SESSION_STATES.has(stateKey);
  const holder = session.displayName?.trim() || session.username?.trim() || "协作者";
  const lastJobLabel = session.lastJobKind
    ? `${session.lastJobKind} · ${JOB_STATE_LABELS[(session.lastJobState || "").toLowerCase()] || session.lastJobState || ""}`
    : null;

  return (
    <div className={`inspector-session-card${isActive ? " is-active" : ""}`}>
      <div className="inspector-session-head">
        <div className="inspector-session-user">
          <User size={13} />
          <strong>{holder}</strong>
          {session.username && <span className="inspector-session-handle">@{session.username}</span>}
        </div>
        <span className={`inspector-session-state state-${stateKey}`}>
          {SESSION_STATE_LABELS[stateKey] || session.state}
        </span>
      </div>
      {session.email && <div className="inspector-session-email">{session.email}</div>}
      <div className="inspector-session-meta">
        <code title={session.id}>会话 {session.id.slice(0, 12)}</code>
        <span><Clock size={11} /> 创建 {formatDateTime(session.createdAt)}</span>
        {isActive && <span>到期 {formatDateTime(session.expiresAt)}</span>}
      </div>
      <div className="inspector-session-meta">
        <span>作业数：{session.jobCount}</span>
        {lastJobLabel && <span className="inspector-session-job">最近：{lastJobLabel}</span>}
      </div>
      {session.failureReason && (
        <div className="inspector-session-reason">{session.failureReason}</div>
      )}
    </div>
  );
}

function FeedbackRow({ fb }: { fb: CardFeedbackView }) {
  const kindLabel = FEEDBACK_KIND_LABELS[fb.kind] || fb.kind;
  const reasonLabel = fb.reason ? (GIVE_UP_REASON_LABELS[fb.reason] || fb.reason) : null;
  const tone =
    fb.kind === "INVALID_STATEMENT" ? "danger"
      : fb.kind === "ROLLBACK_NOTICE" ? "warn"
        : fb.kind === "HUMAN_NOTE" ? "ok"
          : "neutral";

  return (
    <div className={`inspector-feedback-card tone-${tone}`}>
      <div className="inspector-feedback-head">
        <span className={`inspector-fb-badge tone-${tone}`}>
          {kindLabel}{reasonLabel && reasonLabel !== kindLabel ? ` · ${reasonLabel}` : ""}
        </span>
        <span className="inspector-feedback-author">
          {fb.byUsername || "system"}
          {fb.resolvedByRollback ? " · 已清零" : ""}
        </span>
        <span className="inspector-feedback-time">{formatDateTime(fb.createdAt)}</span>
      </div>
      <div className="inspector-feedback-body">{fb.message}</div>
    </div>
  );
}

type CardTab = "overview" | "activity" | "declarations";
type PendingConfirm = null | "ERROR" | "CANCELED" | "rollback_to_genesis";

function NodeDetails({
  node,
  modules,
  sessions,
  projectId,
  snapshotVersion,
  user,
  loading,
  onOpen,
  onSelect,
  onCloseAll,
  onApproved,
}: {
  node: ProgressNode;
  modules: LeanModule[];
  sessions: SessionSummary[];
  projectId?: string;
  snapshotVersion: number;
  user: UserProfile | null;
  loading?: boolean;
  onOpen: (doc: DocumentTarget) => void;
  onSelect: (id: string) => void;
  onCloseAll: () => void;
  onApproved: () => void;
}) {
  const [tab, setTab] = useState<CardTab>("overview");
  const [detail, setDetail] = useState<PanelCardDetailResponse | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [detailError, setDetailError] = useState("");
  const [detailRefreshKey, setDetailRefreshKey] = useState(0);

  const [approving, setApproving] = useState(false);
  const [approveReason, setApproveReason] = useState("");
  const [approveMsg, setApproveMsg] = useState("");
  const [approveIsError, setApproveIsError] = useState(false);
  const [approvalCtx, setApprovalCtx] = useState<CardApprovalContext | null>(null);

  const [adminReason, setAdminReason] = useState("");
  const [pendingConfirm, setPendingConfirm] = useState<PendingConfirm>(null);
  const [adminBusy, setAdminBusy] = useState(false);
  const [adminMsg, setAdminMsg] = useState("");
  const [adminIsError, setAdminIsError] = useState(false);

  const canManageProject = isProjectAdmin(user, projectId);
  const canApprove = node.status === "pending_approval" && !!projectId && canManageProject;
  const isUncompletedMutable = !["completed", "error", "canceled"].includes(node.status);
  const canAdminMarkStatus = canManageProject && !!projectId && isUncompletedMutable && node.cardKind !== "GENESIS" && node.cardKind !== "TERMINAL";
  const canAdminTerminalAction = canManageProject && !!projectId && isUncompletedMutable && node.cardKind === "TERMINAL" && node.status !== "pending_approval";

  useEffect(() => {
    setTab("overview");
    setDetail(null);
    setDetailError("");
    setApproving(false);
    setApproveReason("");
    setApproveMsg("");
    setApproveIsError(false);
    setApprovalCtx(null);
    setAdminReason("");
    setPendingConfirm(null);
    setAdminBusy(false);
    setAdminMsg("");
    setAdminIsError(false);
  }, [projectId, node.id]);

  useEffect(() => {
    if (!projectId) return;
    const controller = new AbortController();
    setDetailLoading(true);
    setDetailError("");
    void fetchPanelCardDetail(projectId, node.id, controller.signal)
      .then(res => {
        if (!controller.signal.aborted) setDetail(res);
      })
      .catch(err => {
        if (!controller.signal.aborted && !(err instanceof DOMException && err.name === "AbortError")) {
          setDetailError(err instanceof Error ? err.message : String(err));
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setDetailLoading(false);
      });
    return () => controller.abort();
  }, [projectId, node.id, snapshotVersion, detailRefreshKey]);

  useEffect(() => {
    if (!canApprove || !projectId) return;
    const controller = new AbortController();
    void apiFetch<CardApprovalContext>(
      `/api/cards/${encodeURIComponent(node.id)}/approval-context?projectId=${encodeURIComponent(projectId)}`,
      { signal: controller.signal },
    )
      .then(ctx => { if (!controller.signal.aborted) setApprovalCtx(ctx); })
      .catch(() => { /* ignore preview load error; approve action still works */ });
    return () => controller.abort();
  }, [projectId, node.id, canApprove]);

  const submitApproval = async (approved: boolean) => {
    if (!projectId) return;
    setApproving(true);
    setApproveMsg("");
    setApproveIsError(false);
    try {
      await approveTerminalCard(projectId, node.id, approved, approveReason);
      setApproveReason("");
      setApproveMsg(approved ? "已批准锁定 TERMINAL 卡片。" : "已驳回并退回 GENESIS。");
      setDetailRefreshKey(k => k + 1);
      onApproved();
    } catch (err) {
      setApproveIsError(true);
      setApproveMsg(err instanceof Error ? err.message : String(err));
    } finally {
      setApproving(false);
    }
  };

  const executeAdminMark = async (targetStatus: "ERROR" | "CANCELED") => {
    if (!projectId || adminBusy) return;
    setAdminBusy(true);
    setAdminMsg("");
    setAdminIsError(false);
    try {
      const res = await markAdminCardStatus(projectId, node.id, targetStatus, adminReason);
      setAdminReason("");
      setPendingConfirm(null);
      const others = res.affectedCardCodes.filter(c => c !== res.code);
      setAdminMsg(
        targetStatus === "ERROR"
          ? others.length > 0
            ? `已将 ${res.code} 标记为 ERROR，并联动处理相关未完成卡片：${others.join("、")}。`
            : `已将 ${res.code} 标记为 ERROR。`
          : others.length > 0
            ? `已将 ${res.code} 标记为 CANCELED，出边全部作废的未完成上游卡已自动标记为 CANCELED：${others.join("、")}。`
            : `已仅将 ${res.code} 标记为 CANCELED（未影响其他卡片）。`
      );
      setDetailRefreshKey(k => k + 1);
      onApproved();
    } catch (err) {
      setAdminIsError(true);
      setAdminMsg(err instanceof Error ? err.message : String(err));
    } finally {
      setAdminBusy(false);
    }
  };

  const executeAdminRollback = async (action: "reopen" | "rollback_to_genesis") => {
    if (!projectId || adminBusy) return;
    setAdminBusy(true);
    setAdminMsg("");
    setAdminIsError(false);
    try {
      await adminCardRollbackAction(projectId, node.id, action, adminReason);
      setAdminReason("");
      setPendingConfirm(null);
      setAdminMsg(action === "reopen" ? `已清零 ${node.id} 计数并重新开放。` : `已将 ${node.id} 退回至 GENESIS。`);
      setDetailRefreshKey(k => k + 1);
      onApproved();
    } catch (err) {
      setAdminIsError(true);
      setAdminMsg(err instanceof Error ? err.message : String(err));
    } finally {
      setAdminBusy(false);
    }
  };

  const nodeModules = useMemo(
    () => modules.filter(module => node.modules.includes(module.id) || module.taskIds.includes(node.id)),
    [modules, node.modules, node.id],
  );
  const declarations = useMemo(
    () => nodeModules.flatMap(module => module.declarations.map(declaration => ({ ...declaration, path: module.path }))),
    [nodeModules],
  );

  const fallbackActiveSessions: PanelCardSessionItem[] = useMemo(
    () => sessions
      .filter(s => s.task === node.id)
      .map(s => ({
        id: s.id,
        state: s.state,
        username: s.username,
        displayName: s.displayName,
        email: s.email,
        jobCount: 0,
        createdAt: "",
        expiresAt: s.expiresAt || "",
      })),
    [sessions, node.id],
  );

  const allSessions = detail ? detail.sessions : fallbackActiveSessions;
  const allFeedbacks = detail ? detail.feedbacks : node.feedbacks;
  const activeCount = detail ? detail.giveUpStats.activeSessions : fallbackActiveSessions.length;
  const totalSessCount = detail ? detail.giveUpStats.totalSessions : fallbackActiveSessions.length;
  const totalGiveUps = detail ? detail.giveUpStats.givenUpSessions : allFeedbacks.filter(f => f.kind === "GIVE_UP" || f.kind === "INVALID_STATEMENT").length;
  const invalidUnresolved = detail ? detail.giveUpStats.invalidStatementUnresolved : node.invalidStatementStreak;
  const invalidThreshold = detail ? detail.giveUpStats.invalidStatementThreshold : 3;

  const activeSiblings = useMemo(
    () => (detail?.siblings || []).filter(s => !["completed", "error", "canceled"].includes(s.status)),
    [detail?.siblings],
  );

  const depRefs: PanelCardRef[] = detail
    ? detail.dependsOn
    : node.dependsOn.map(code => ({ code, title: code, kind: "PROOF", status: "blocked" }));

  const ownedPaths = detail?.ownedPaths || [];

  return (
    <>
      <div className="inspector-header inspector-header-card">
        <div className="inspector-head-top">
          <div className="inspector-head-badges">
            <code className="inspector-code-badge">{node.id}</code>
            <span className="inspector-kind-badge">{CARD_KIND_LABELS[node.cardKind] || node.cardKind}</span>
            <StatusPill value={node.status} />
          </div>
          <button type="button" className="icon-button" onClick={onCloseAll} aria-label="关闭详情" title="关闭 (Esc)">
            <X size={17} />
          </button>
        </div>
        <h2 className="inspector-title">{node.title}</h2>
        <div className="inspector-submeta">
          <span>优先级 P{node.priority}</span>
          <span>深度 D{node.splitDepth}</span>
          {detail?.parentCard && (
            <button type="button" className="inspector-inline-link" onClick={() => onSelect(detail.parentCard!.code)}>
              <GitBranch size={11} /> 拆自 {detail.parentCard.code}
            </button>
          )}
          {detail?.updatedAt && <span>更新 {formatTime(detail.updatedAt)}</span>}
        </div>
        <div className="inspector-tabs" role="tablist" aria-label="卡片详情页签">
          <button type="button" role="tab" aria-selected={tab === "overview"} className={tab === "overview" ? "active" : ""} onClick={() => setTab("overview")}>
            概览
          </button>
          <button type="button" role="tab" aria-selected={tab === "activity"} className={tab === "activity" ? "active" : ""} onClick={() => setTab("activity")}>
            会话与记录
            <span className="inspector-tab-count">{allSessions.length + allFeedbacks.length}</span>
          </button>
          <button type="button" role="tab" aria-selected={tab === "declarations"} className={tab === "declarations" ? "active" : ""} onClick={() => setTab("declarations")}>
            Lean 声明
            <span className="inspector-tab-count">{loading && declarations.length === 0 ? "…" : declarations.length}</span>
          </button>
        </div>
      </div>

      <div className="inspector-body">
        {detailError && <p className="vl-error" role="alert">加载卡片扩展信息失败：{detailError}</p>}

        {tab === "overview" && (
          <>
            <div className="inspector-kpi-grid">
              <div className={`inspector-kpi${activeCount > 0 ? " tone-gold" : ""}`}>
                <span>会话 (活跃/总)</span>
                <strong>{activeCount} / {detailLoading && !detail ? "…" : totalSessCount}</strong>
              </div>
              <div className={`inspector-kpi${totalGiveUps > 0 ? " tone-warn" : ""}`}>
                <span>累计放弃</span>
                <strong>{detailLoading && !detail ? "…" : totalGiveUps}</strong>
              </div>
              <div className={`inspector-kpi${invalidUnresolved > 0 ? " tone-danger" : ""}`}>
                <span>命题错误</span>
                <strong>{invalidUnresolved} / {invalidThreshold}</strong>
              </div>
              <div className="inspector-kpi">
                <span>Lean 声明</span>
                <strong>{loading && declarations.length === 0 ? "…" : declarations.length}</strong>
              </div>
            </div>

            {detail && <GiveUpBreakdownBar detail={detail} />}

            {canApprove && (
              <section className="inspector-approval-card">
                <div className="inspector-section-head">
                  <h3><ShieldCheck size={14} /> TERMINAL 人工审批</h3>
                </div>
                {approvalCtx?.genesisReview && <p className="inspector-muted-text">GENESIS 摘要：{approvalCtx.genesisReview}</p>}
                {approvalCtx && (approvalCtx.targetFile || approvalCtx.specFiles.length > 0) && (
                  <div className="inspector-file-stack">
                    {approvalCtx.targetFile && (
                      <FileLink path={approvalCtx.targetFile.path} label={`${shortPath(approvalCtx.targetFile.path)} · 审阅锁定目标`} onOpen={onOpen} />
                    )}
                    {approvalCtx.specFiles.map(sf => (
                      <FileLink key={sf.path} path={sf.path} label={`${shortPath(sf.path)} · 审阅 TCB Specs`} onOpen={onOpen} />
                    ))}
                  </div>
                )}
                <input
                  type="text"
                  className="inspector-input"
                  value={approveReason}
                  onChange={e => setApproveReason(e.target.value)}
                  placeholder="审批意见或退回原因（可选）"
                />
                <div className="inspector-action-row">
                  <button type="button" className="vl-btn primary" disabled={approving} onClick={() => void submitApproval(true)}>批准并锁定目标</button>
                  <button type="button" className="vl-btn danger" disabled={approving} onClick={() => void submitApproval(false)}>驳回并退回 GENESIS</button>
                </div>
                {approveMsg && (
                  <p className={approveIsError ? "vl-error" : "vl-success"} role={approveIsError ? "alert" : "status"}>
                    {approveMsg}
                  </p>
                )}
              </section>
            )}

            {(canAdminMarkStatus || canAdminTerminalAction) && (
              <section className="inspector-admin-card">
                <div className="inspector-section-head">
                  <h3><ShieldAlert size={14} /> 管理员状态操作</h3>
                </div>
                <input
                  type="text"
                  className="inspector-input"
                  value={adminReason}
                  onChange={e => setAdminReason(e.target.value)}
                  placeholder="填写标记原因或操作备注（可选）"
                  disabled={adminBusy}
                />
                <div className="inspector-action-row">
                  {canAdminMarkStatus && (
                    <>
                      <button
                        type="button"
                        className="vl-btn danger"
                        disabled={adminBusy}
                        onClick={() => { setAdminMsg(""); setPendingConfirm(prev => prev === "ERROR" ? null : "ERROR"); }}
                      >
                        <XCircle size={13} /> 标记为 ERROR
                      </button>
                      <button
                        type="button"
                        className="vl-btn"
                        disabled={adminBusy}
                        onClick={() => { setAdminMsg(""); setPendingConfirm(prev => prev === "CANCELED" ? null : "CANCELED"); }}
                      >
                        <Ban size={13} /> 仅标记为 CANCELED
                      </button>
                    </>
                  )}
                  {canAdminTerminalAction && (
                    <button
                      type="button"
                      className="vl-btn danger"
                      disabled={adminBusy}
                      onClick={() => { setAdminMsg(""); setPendingConfirm(prev => prev === "rollback_to_genesis" ? null : "rollback_to_genesis"); }}
                    >
                      <RotateCcw size={13} /> 退回 GENESIS
                    </button>
                  )}
                  {node.status === "needs_human_review" && (
                    <button
                      type="button"
                      className="vl-btn primary"
                      disabled={adminBusy}
                      onClick={() => void executeAdminRollback("reopen")}
                    >
                      <RotateCcw size={13} /> 清零计数并重新开放
                    </button>
                  )}
                </div>

                {pendingConfirm === "ERROR" && (
                  <div className="inspector-confirm-bar tone-danger">
                    <p>
                      {activeSiblings.length > 0
                        ? `将执行正常 ERROR 流程：${node.id} 标记为 ERROR，同次拆卡未完成子卡（${activeSiblings.map(s => s.code).join("、")}）同步变为 CANCELED，已完成兄弟卡保留，父卡自动恢复可领取。`
                        : detail?.parentCard
                          ? `将执行正常 ERROR 流程：${node.id} 标记为 ERROR（同次拆卡无其他未完成兄弟卡），父卡 ${detail.parentCard.code} 自动恢复可领取。`
                          : `将 ${node.id} 标记为 ERROR（若有活跃会话将自动关闭），下游依赖视作结清。`}
                    </p>
                    <div className="inspector-action-row">
                      <button type="button" className="vl-btn danger" disabled={adminBusy} onClick={() => void executeAdminMark("ERROR")}>
                        {adminBusy ? "处理中…" : "确认标记 ERROR"}
                      </button>
                      <button type="button" className="vl-btn" disabled={adminBusy} onClick={() => setPendingConfirm(null)}>取消</button>
                    </div>
                  </div>
                )}

                {pendingConfirm === "CANCELED" && (
                  <div className="inspector-confirm-bar tone-warn">
                    <p>
                      仅将当前卡片 <strong>{node.id}</strong> 标记为 CANCELED（若存在活跃会话将自动关闭），不影响同次拆卡的其他兄弟卡；若某未完成前置卡的全部下游出边均已处于 ERROR/CANCELED，该前置卡会自动级联标记为 CANCELED。
                    </p>
                    <div className="inspector-action-row">
                      <button type="button" className="vl-btn primary" disabled={adminBusy} onClick={() => void executeAdminMark("CANCELED")}>
                        {adminBusy ? "处理中…" : "确认仅标记 CANCELED"}
                      </button>
                      <button type="button" className="vl-btn" disabled={adminBusy} onClick={() => setPendingConfirm(null)}>取消</button>
                    </div>
                  </div>
                )}

                {pendingConfirm === "rollback_to_genesis" && (
                  <div className="inspector-confirm-bar tone-danger">
                    <p>
                      将终极卡 <strong>{node.id}</strong> 标记为 CANCELED，取消其未完成子拆卡，并重新开放 GENESIS。
                    </p>
                    <div className="inspector-action-row">
                      <button type="button" className="vl-btn danger" disabled={adminBusy} onClick={() => void executeAdminRollback("rollback_to_genesis")}>
                        {adminBusy ? "处理中…" : "确认退回 GENESIS"}
                      </button>
                      <button type="button" className="vl-btn" disabled={adminBusy} onClick={() => setPendingConfirm(null)}>取消</button>
                    </div>
                  </div>
                )}

                {adminMsg && (
                  <p className={adminIsError ? "vl-error" : "vl-success"} role={adminIsError ? "alert" : "status"}>
                    {adminMsg}
                  </p>
                )}
              </section>
            )}

            <section className="inspector-section">
              <div className="inspector-section-head">
                <h3><ShieldCheck size={14} /> 目标与范围</h3>
              </div>
              <div className="inspector-scope-box">
                <p>{node.description ? node.description.slice(0, 420) + (node.description.length > 420 ? "…" : "") : "具体数学目标与假设以锁定 Targets 与 Lean 声明为准。"}</p>
                {node.description.length > 420 && (
                  <details>
                    <summary>展开完整描述</summary>
                    <p>{node.description}</p>
                  </details>
                )}
              </div>
            </section>

            {allSessions.some(s => ACTIVE_SESSION_STATES.has(s.state.toLowerCase())) && (
              <section className="inspector-section">
                <div className="inspector-section-head">
                  <h3><History size={14} /> 当前活跃会话</h3>
                  <button type="button" className="inspector-inline-link" onClick={() => setTab("activity")}>
                    查看全部 {allSessions.length} 条 <ChevronRight size={12} />
                  </button>
                </div>
                {allSessions
                  .filter(s => ACTIVE_SESSION_STATES.has(s.state.toLowerCase()))
                  .map(s => <SessionCardRow key={s.id} session={s} />)}
              </section>
            )}

            {(depRefs.length > 0 || (detail?.dependents.length ?? 0) > 0 || (detail?.siblings.length ?? 0) > 0) && (
              <section className="inspector-section">
                {depRefs.length > 0 && (
                  <div className="inspector-rel-group">
                    <div className="inspector-section-head">
                      <h3>前置依赖</h3>
                      <span className="inspector-count-pill">{depRefs.length}</span>
                    </div>
                    <CardRefChips refs={depRefs} onSelect={onSelect} />
                  </div>
                )}
                {detail && detail.dependents.length > 0 && (
                  <div className="inspector-rel-group">
                    <div className="inspector-section-head">
                      <h3>下游依赖卡片</h3>
                      <span className="inspector-count-pill">{detail.dependents.length}</span>
                    </div>
                    <CardRefChips refs={detail.dependents} onSelect={onSelect} />
                  </div>
                )}
                {detail && detail.siblings.length > 0 && (
                  <div className="inspector-rel-group">
                    <div className="inspector-section-head">
                      <h3>同次拆卡兄弟卡</h3>
                      <span className="inspector-count-pill">{detail.siblings.length}</span>
                    </div>
                    <CardRefChips refs={detail.siblings} onSelect={onSelect} />
                  </div>
                )}
              </section>
            )}

            <section className="inspector-section">
              <div className="inspector-section-head">
                <h3><BookOpen size={14} /> 目标契约与文件</h3>
              </div>
              <div className="inspector-file-stack">
                {node.targetPath && <FileLink path={node.targetPath} label={`${shortPath(node.targetPath)} · 锁定目标契约`} onOpen={onOpen} />}
                {node.notes.map(path => <FileLink key={path} path={path} label={`${shortPath(path)} · LaTeX 笔记`} onOpen={onOpen} />)}
                {!node.targetPath && node.notes.length === 0 && <p className="inspector-empty">当前卡片无额外关联文档。</p>}
              </div>
              {ownedPaths.length > 0 && (
                <div className="inspector-owned-box">
                  <span className="inspector-owned-label"><FolderTree size={12} /> 拥有路径</span>
                  <div className="inspector-owned-tags">
                    {ownedPaths.map(p => <code key={p}>{p}</code>)}
                  </div>
                </div>
              )}
            </section>

            {(detail?.completedAt || detail?.reviewSummary || node.review) && (
              <section className="inspector-section">
                <div className="inspector-section-head">
                  <h3><CheckCircle2 size={14} /> 集成验收与审查</h3>
                </div>
                <div className="inspector-evidence-box">
                  {(detail?.completedByDisplayName || detail?.completedByUsername) && (
                    <div className="inspector-kv-row">
                      <span>完成协作者</span>
                      <strong>
                        {detail.completedByDisplayName || detail.completedByUsername}
                        {detail.completedByUsername ? ` (@${detail.completedByUsername})` : ""}
                      </strong>
                    </div>
                  )}
                  {detail?.completionDurationMs != null && (
                    <div className="inspector-kv-row">
                      <span>完成耗时</span>
                      <strong>{durationMs(detail.completionDurationMs)}</strong>
                    </div>
                  )}
                  {detail?.completedAt && (
                    <div className="inspector-kv-row">
                      <span>集成时间</span>
                      <span>{formatDateTime(detail.completedAt)}</span>
                    </div>
                  )}
                  {(detail?.reviewSummary || node.review) && (
                    <div className="inspector-review-box">
                      <span className="inspector-owned-label">范围审查摘要</span>
                      <p>{detail?.reviewSummary || node.review}</p>
                    </div>
                  )}
                </div>
              </section>
            )}
          </>
        )}

        {tab === "activity" && (
          <>
            {detail && (
              <section className="inspector-section">
                <div className="inspector-section-head">
                  <h3><AlertTriangle size={14} /> 放弃与会话统计</h3>
                  <span className="inspector-count-pill">共 {detail.giveUpStats.totalSessions} 次会话</span>
                </div>
                <div className="inspector-stats-matrix">
                  <div className={detail.giveUpStats.invalidStatementUnresolved > 0 ? "tone-danger" : ""}>
                    <span>命题错误 (INVALID_STATEMENT)</span>
                    <strong>
                      {detail.giveUpStats.invalidStatementTotal} 次
                      <small>
                        {detail.giveUpStats.invalidStatementTotal > 0 && detail.giveUpStats.invalidStatementUnresolved === 0
                          ? `已清零 0/${detail.giveUpStats.invalidStatementThreshold}`
                          : `当前计数 ${detail.giveUpStats.invalidStatementUnresolved}/${detail.giveUpStats.invalidStatementThreshold}`}
                      </small>
                    </strong>
                  </div>
                  <div className={detail.giveUpStats.tooHardCount > 0 ? "tone-warn" : ""}>
                    <span>难度过高 (TOO_HARD)</span>
                    <strong>{detail.giveUpStats.tooHardCount} 次</strong>
                  </div>
                  <div>
                    <span>其他原因放弃 (OTHER)</span>
                    <strong>{detail.giveUpStats.otherGiveUpCount} 次</strong>
                  </div>
                  <div className={detail.giveUpStats.timedOutSessions > 0 ? "tone-warn" : ""}>
                    <span>不活动超时 (TIMED_OUT)</span>
                    <strong>{detail.giveUpStats.timedOutSessions} 次</strong>
                  </div>
                  <div>
                    <span>拆卡/会话已回滚 (ROLLED_BACK)</span>
                    <strong>{detail.giveUpStats.rolledBackSessions} 次</strong>
                  </div>
                  <div className={detail.giveUpStats.completedSessions > 0 ? "tone-ok" : ""}>
                    <span>完成会话 (COMPLETED)</span>
                    <strong>{detail.giveUpStats.completedSessions} 次</strong>
                  </div>
                </div>
              </section>
            )}

            <section className="inspector-section">
              <div className="inspector-section-head">
                <h3><History size={14} /> 关联会话记录</h3>
                <span className="inspector-count-pill">{detailLoading && !detail ? "…" : allSessions.length}</span>
              </div>
              {detailLoading && !detail ? (
                <p className="inspector-empty">正在读取会话历史…</p>
              ) : allSessions.length === 0 ? (
                <p className="inspector-empty">该卡片尚无历史领取会话。</p>
              ) : (
                <div className="inspector-stack">
                  {allSessions.map(s => <SessionCardRow key={s.id} session={s} />)}
                </div>
              )}
            </section>

            <section className="inspector-section">
              <div className="inspector-section-head">
                <h3><AlertTriangle size={14} /> 反馈与状态变更日志</h3>
                <span className="inspector-count-pill">{allFeedbacks.length}</span>
              </div>
              {allFeedbacks.length === 0 ? (
                <p className="inspector-empty">暂无放弃原因、命题错误或人工备注记录。</p>
              ) : (
                <div className="inspector-stack">
                  {allFeedbacks.map(fb => <FeedbackRow key={fb.id} fb={fb} />)}
                </div>
              )}
            </section>
          </>
        )}

        {tab === "declarations" && (
          <section className="inspector-section">
            <div className="inspector-section-head">
              <h3><Code2 size={14} /> 已集成 Lean 声明</h3>
              <span className="inspector-count-pill">{loading && declarations.length === 0 ? "…" : declarations.length}</span>
            </div>
            {loading && declarations.length === 0 ? (
              <p className="inspector-empty">正在读取完整 Lean 声明索引…</p>
            ) : declarations.length === 0 ? (
              <p className="inspector-empty">当前没有已集成的 Lean 声明索引。规划或未完成内容不会计作已证声明。</p>
            ) : (
              <DeclarationList items={declarations} showPath onOpen={onOpen} />
            )}
          </section>
        )}
      </div>
    </>
  );
}

function ModuleDetails({
  module,
  loading,
  onOpen,
  onSelect,
  onCloseAll,
}: {
  module: LeanModule;
  loading?: boolean;
  onOpen: (doc: DocumentTarget) => void;
  onSelect: (id: string) => void;
  onCloseAll: () => void;
}) {
  const declCount = module.declarationCount;
  return (
    <>
      <div className="inspector-header inspector-header-card">
        <div className="inspector-head-top">
          <div className="inspector-head-badges">
            <span className="inspector-kind-badge">LEAN 模块</span>
            <span className="inspector-count-pill">{declCount} 声明</span>
          </div>
          <button type="button" className="icon-button" onClick={onCloseAll} aria-label="关闭详情" title="关闭 (Esc)">
            <X size={17} />
          </button>
        </div>
        <h2 className="inspector-title inspector-module-title">{module.id}</h2>
      </div>
      <div className="inspector-body">
        <FileLink path={module.path} label={`打开完整源码 · ${module.path}`} onOpen={onOpen} />
        {module.taskIds.length > 0 && (
          <section className="inspector-section">
            <div className="inspector-section-head">
              <h3>归属任务卡</h3>
              <span className="inspector-count-pill">{module.taskIds.length}</span>
            </div>
            <div className="inspector-dep-chips">
              {module.taskIds.map(id => (
                <button type="button" key={id} className="inspector-dep-chip" onClick={() => onSelect(id)}>
                  <span>{id}</span>
                  <ChevronRight size={12} />
                </button>
              ))}
            </div>
          </section>
        )}
        <section className="inspector-section">
          <div className="inspector-section-head">
            <h3><Code2 size={14} /> 声明列表</h3>
            <span className="inspector-count-pill">{declCount}</span>
          </div>
          {loading && module.declarations.length === 0 ? (
            <p className="inspector-empty">正在读取完整 Lean 声明索引…</p>
          ) : (
            <DeclarationList
              items={module.declarations.map(d => ({ ...d, path: module.path }))}
              showPath={false}
              onOpen={onOpen}
            />
          )}
        </section>
      </div>
    </>
  );
}

export function InspectorPanel({
  projectId,
  snapshotVersion = 0,
  node,
  module,
  document,
  details,
  sessions,
  user,
  declarationLinks,
  onOpenDoc,
  onCloseDoc,
  onCloseAll,
  onSelectNode,
  onApproved,
}: {
  projectId?: string;
  snapshotVersion?: number;
  node?: ProgressNode;
  module?: LeanModule;
  document?: DocumentTarget;
  details: { modules: LeanModule[]; error: string; loading: boolean };
  sessions: SessionSummary[];
  user: UserProfile | null;
  declarationLinks: DeclarationLink[];
  onOpenDoc: (doc: DocumentTarget) => void;
  onCloseDoc: () => void;
  onCloseAll: () => void;
  onSelectNode: (id: string) => void;
  onApproved: () => void;
}) {
  const drawerRef = useRef<HTMLElement>(null);
  const [wideDoc, setWideDoc] = useState(false);
  const isOpen = Boolean(node || module || document);

  useEffect(() => {
    if (!document) setWideDoc(false);
  }, [document]);

  useEffect(() => {
    if (!isOpen) return;
    const mq = window.matchMedia("(max-width: 768px)");
    let release: (() => void) | null = null;
    const syncLock = () => {
      if (mq.matches) {
        if (!release) release = acquireBodyScrollLock();
      } else if (release) {
        release();
        release = null;
      }
    };
    syncLock();
    mq.addEventListener("change", syncLock);
    return () => {
      mq.removeEventListener("change", syncLock);
      release?.();
    };
  }, [isOpen]);

  // Close drawer on outside mousedown (excluding React Flow canvas, modal dialogs, mobile sheet, and explicit open triggers)
  // and on Escape key (backing out of document preview first when attached to a node/module).
  useEffect(() => {
    if (!isOpen) return;
    const onMouseDown = (event: MouseEvent) => {
      const target = event.target;
      if (!(target instanceof Element)) return;
      if (drawerRef.current?.contains(target)) return;
      if (target.closest(".vl-modal-backdrop")) return;
      if (target.closest(".vl-select-portal")) return;
      if (target.closest(".mobile-sheet-backdrop")) return;
      if (target.closest("[data-inspector-trigger]")) return;
      if (target.closest(".react-flow")) return;
      onCloseAll();
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== "Escape") return;
      if (globalThis.document.querySelector(".vl-modal-backdrop")) return;
      if (document && (node || module)) {
        onCloseDoc();
      } else {
        onCloseAll();
      }
    };
    window.addEventListener("mousedown", onMouseDown);
    window.addEventListener("keydown", onKeyDown);
    return () => {
      window.removeEventListener("mousedown", onMouseDown);
      window.removeEventListener("keydown", onKeyDown);
    };
  }, [isOpen, document, node, module, onCloseDoc, onCloseAll]);

  if (!isOpen) return null;

  const backLabel = node ? `返回 ${node.id}` : module ? "返回模块" : null;

  return (
    <aside
      ref={drawerRef}
      className={`inspector${document ? " reading" : ""}${document && wideDoc ? " wide" : ""}`}
      aria-label={document ? "文档阅读抽屉" : node ? `任务卡 ${node.id} 详情` : "模块详情"}
    >
      {document ? (
        <>
          <div className="inspector-header inspector-header-doc">
            {backLabel ? (
              <button type="button" className="inspector-back-btn" onClick={onCloseDoc}>
                <ArrowLeft size={14} /> {backLabel}
              </button>
            ) : (
              <span className="inspector-kind-badge">项目文档</span>
            )}
            <div className="inspector-doc-heading" title={document.path}>
              <strong>{shortPath(document.path)}</strong>
              <span>{document.path}{document.line ? `:${document.line}` : ""}</span>
            </div>
            <div className="inspector-doc-controls">
              <button
                type="button"
                className="icon-button inspector-wide-btn"
                onClick={() => setWideDoc(v => !v)}
                aria-label={wideDoc ? "恢复标准宽度" : "宽屏阅读"}
                title={wideDoc ? "恢复标准宽度" : "宽屏阅读"}
              >
                {wideDoc ? <Minimize2 size={15} /> : <Maximize2 size={15} />}
              </button>
              <button type="button" className="icon-button" onClick={onCloseAll} aria-label="关闭抽屉" title="关闭 (Esc)">
                <X size={17} />
              </button>
            </div>
          </div>
          <ViewBoundary label="阅读器" resetKey={`${projectId || ""}:${document.path}`}>
            <Suspense fallback={<div className="doc-message" role="status">正在载入阅读器…</div>}>
              <DocumentViewer
                key={`${projectId || ""}:${document.path}`}
                projectId={projectId}
                path={document.path}
                line={document.line}
                embedded
                declarationLinks={declarationLinks}
                onClose={onCloseDoc}
                onNavigate={(path, line) => onOpenDoc({ path, line })}
              />
            </Suspense>
          </ViewBoundary>
        </>
      ) : node ? (
        <>
          {details.error && <p className="vl-error inspector-top-alert" role="alert">{details.error}</p>}
          <NodeDetails
            node={node}
            modules={details.modules}
            sessions={sessions}
            projectId={projectId}
            snapshotVersion={snapshotVersion}
            user={user}
            loading={details.loading}
            onOpen={onOpenDoc}
            onSelect={onSelectNode}
            onCloseAll={onCloseAll}
            onApproved={onApproved}
          />
        </>
      ) : module ? (
        <ModuleDetails
          module={details.modules.find(item => item.id === module.id) || module}
          loading={details.loading}
          onOpen={onOpenDoc}
          onSelect={onSelectNode}
          onCloseAll={onCloseAll}
        />
      ) : null}
    </aside>
  );
}
