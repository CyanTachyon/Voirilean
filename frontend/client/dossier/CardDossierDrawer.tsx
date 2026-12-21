import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ChevronDown,
  ChevronRight,
  ExternalLink,
  ListChecks,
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
import { SlidingTabs } from "../FormControls";
import {
  ACTIVE_SESSION_STATES,
  badgeToneClass,
  CARD_KIND_LABELS,
  CARD_STATUS_META,
  FEEDBACK_KIND_LABELS,
  feedbackKindTone,
  feedbackReasonTone,
  GIVE_UP_REASON_LABELS,
  isActiveJobState,
  isProjectAdmin,
  JOB_PHASE_LABELS,
  JOB_STATE_LABELS,
  jobStateTone,
  SESSION_STATE_LABELS,
  sessionStateTone,
} from "../domain";
import { durationMs, formatDateTime } from "../format";
import { promptCardRollback, promptForceCloseSession, useDeclarationLinks } from "../hooks";
import { detectRenderableDocKind, RenderedMathView, useRenderedMath } from "../RenderedMathView";
import { SlideOverDrawer } from "../SlideOverDrawer";
import { TimingGanttBar } from "../TimingGanttBar";
import type {
  PanelCardDetailResponse,
  PanelSessionDetailResponse,
  PanelSessionJobItem,
  ProjectCardItem,
  ProjectDocument,
  Snapshot,
  UserProfile,
} from "../schema";

interface CardDossierDrawerProps {
  projectId: string;
  cardCode: string | null;
  initialTab?: "overview" | "sessions" | "code";
  highlightJobId?: string | null;
  highlightSessionId?: string | null;
  initialDetail?: PanelCardDetailResponse | null;
  snapshot: Snapshot | null;
  user: UserProfile | null;
  onClose: () => void;
  onSelectCard: (cardCode: string) => void;
  onLocateIn3D: (cardCode: string) => void;
  onOpenJobDetail: (jobId: string) => void;
  onOpenLeanPath: (path: string) => void;
  onRequestRepairCard?: (card: ProjectCardItem) => void;
  onChanged: () => void;
}

type DossierTab = "overview" | "sessions" | "code";

export function CardDossierDrawer({
  projectId,
  cardCode,
  initialTab,
  highlightJobId,
  highlightSessionId,
  initialDetail = null,
  snapshot,
  user,
  onClose,
  onSelectCard,
  onLocateIn3D,
  onOpenJobDetail,
  onOpenLeanPath,
  onRequestRepairCard,
  onChanged,
}: CardDossierDrawerProps) {
  const initialDetailRef = useRef<PanelCardDetailResponse | null>(initialDetail);
  initialDetailRef.current = initialDetail;
  const [tab, setTab] = useState<DossierTab>("overview");
  const [detail, setDetail] = useState<PanelCardDetailResponse | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [actionBusy, setActionBusy] = useState(false);

  // Lazy-loaded Session -> Job pipelines (GET /api/sessions/{id})
  const [expandedSessions, setExpandedSessions] = useState<Record<string, boolean>>({});
  const [sessionDetails, setSessionDetails] = useState<Record<string, PanelSessionDetailResponse>>({});
  const [sessionLoading, setSessionLoading] = useState<Record<string, boolean>>({});

  // Target contract, note, and impl files
  const [targetDoc, setTargetDoc] = useState<ProjectDocument | null>(null);
  const [noteDoc, setNoteDoc] = useState<ProjectDocument | null>(null);
  const [implDoc, setImplDoc] = useState<ProjectDocument | null>(null);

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
        if (!signal?.aborted) setError(err instanceof Error ? err.message : String(err));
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
    setNotice("");
    setExpandedSessions({});
    setSessionDetails({});
    setTargetDoc(null);
    setNoteDoc(null);
    setImplDoc(null);
    const prefetched = initialDetailRef.current;
    if (prefetched && prefetched.projectId === projectId && prefetched.code === cardCode) {
      setDetail(prefetched);
      setLoading(false);
      setError("");
      return;
    }
    const ac = new AbortController();
    void loadDetail(ac.signal);
    return () => ac.abort();
  }, [cardCode, projectId, initialTab, highlightJobId, loadDetail]);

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
    void fetchDocument(projectId, detail.targetPath, ac.signal)
      .then(d => { if (!ac.signal.aborted) setTargetDoc(d); })
      .catch(() => { if (!ac.signal.aborted) setTargetDoc(null); });
    return () => ac.abort();
  }, [detail?.targetPath, detail?.code, projectId]);

  // Load math note & first owned .lean impl when entering code tab
  useEffect(() => {
    if (tab !== "code" || !detail || !projectId) return;
    const ac = new AbortController();
    const notePath = detail.notesPaths[0];
    if (notePath) {
      void fetchDocument(projectId, notePath, ac.signal)
        .then(d => { if (!ac.signal.aborted) setNoteDoc(d); })
        .catch(() => { if (!ac.signal.aborted) setNoteDoc(null); });
    }
    const firstLean = detail.ownedPaths.find(p => p.endsWith(".lean"));
    if (firstLean) {
      void fetchDocument(projectId, firstLean, ac.signal)
        .then(d => { if (!ac.signal.aborted) setImplDoc(d); })
        .catch(() => { if (!ac.signal.aborted) setImplDoc(null); });
    }
    return () => ac.abort();
  }, [tab, detail, projectId]);

  const toggleSession = async (sessionId: string) => {
    const nextOpen = !expandedSessions[sessionId];
    setExpandedSessions(prev => ({ ...prev, [sessionId]: nextOpen }));
    if (nextOpen && !sessionDetails[sessionId] && !sessionLoading[sessionId]) {
      setSessionLoading(prev => ({ ...prev, [sessionId]: true }));
      try {
        const res = await fetchPanelSessionDetail(sessionId);
        setSessionDetails(prev => ({ ...prev, [sessionId]: res }));
      } catch (err) {
        setError(err instanceof Error ? err.message : String(err));
      } finally {
        setSessionLoading(prev => ({ ...prev, [sessionId]: false }));
      }
    }
  };

  const handleMarkStatus = async (status: "ERROR" | "CANCELED") => {
    if (!detail) return;
    const hint =
      status === "ERROR"
        ? "标记 ERROR 将按正常命题错误流程，自动取消同次拆卡的其余未完成兄弟卡。"
        : "标记 CANCELED 仅作废本卡（以及出边全作废的上游未完成卡）。";
    const reason = await promptDialog({
      title: `标记卡片为 ${status}`,
      message: `确定将 ${detail.code} 标记为 ${status} 吗？\n${hint}\n请输入操作原因：`,
      defaultValue: `管理员在卡片档案标记为 ${status}`,
      confirmLabel: `确认标记 ${status}`,
      danger: true,
    });
    if (reason === null) return;
    setActionBusy(true);
    setError("");
    setNotice("");
    try {
      const res = await markAdminCardStatus(projectId, detail.code, status, reason);
      setNotice(`已将 ${detail.code} 标记为 ${status}（影响卡片：${res.affectedCardCodes.join(", ")}）。`);
      onChanged();
      await loadDetail();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setActionBusy(false);
    }
  };

  const handleRollback = async (action: "reopen" | "rollback_split" | "rollback_to_genesis") => {
    if (!detail) return;
    setActionBusy(true);
    setError("");
    setNotice("");
    try {
      const done = await promptCardRollback(projectId, detail.code, action);
      if (!done) return;
      setNotice(
        action === "rollback_to_genesis"
          ? `已将 ${detail.code} 撤销并回滚至 GENESIS，GENESIS 已重新开放为可领取。`
          : `已对 ${detail.code} 执行 ${action}。`,
      );
      onChanged();
      await loadDetail();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setActionBusy(false);
    }
  };

  const handleForceCloseSession = async (sessionId: string) => {
    setActionBusy(true);
    setError("");
    try {
      const done = await promptForceCloseSession(sessionId, sessionId.slice(0, 8), "管理员在卡片档案强制释放");
      if (!done) return;
      setNotice(`已强制释放会话 ${sessionId.slice(0, 8)}。`);
      onChanged();
      await loadDetail();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setActionBusy(false);
    }
  };

  const declarationLinks = useDeclarationLinks(snapshot?.modules);
  const noteRenderKind = detectRenderableDocKind(detail?.notesPaths[0], noteDoc?.kind) ?? "tex";
  const renderedNote = useRenderedMath(
    noteDoc?.content || null,
    noteDoc ? noteRenderKind : null,
    declarationLinks,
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

  const approvalTarget: ProjectCardItem[] =
    detail && (detail.status === "pending_approval" || detail.status === "needs_human_review")
      ? [{
          code: detail.code,
          title: detail.title,
          cardKind: detail.kind,
          status: detail.status,
          dependsOn: detail.dependsOn.map(d => d.code),
          ownedPaths: detail.ownedPaths,
          targetPath: detail.targetPath,
          updatedAt: Math.floor(Date.parse(detail.updatedAt) / 1000) || 0,
        }]
      : [];

  return (
    <SlideOverDrawer
      open
      ariaLabel={`卡片档案 ${cardCode}`}
      maximizeTitle="全屏展开档案"
      restoreTitle="还原 760px 抽屉"
      closeLabel="关闭档案"
      onClose={onClose}
      headerLeft={(
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8 }}>
          {detail?.parentCard && (
            <button
              type="button"
              className="vl-btn sm"
              onClick={() => onSelectCard(detail.parentCard!.code)}
              title="跳转到拆出本卡的父卡档案"
            >
              拆自 <code>{detail.parentCard.code}</code>
            </button>
          )}
          <code style={{ fontSize: 14, fontWeight: 700 }}>{cardCode}</code>
          {detail && (
            <>
              <span className="vl-badge">{CARD_KIND_LABELS[detail.kind] || detail.kind}</span>
              <span className="vl-status-pill">
                <span className={`vl-dot dot-${detail.status}`} />
                {CARD_STATUS_META[detail.status]?.label || detail.status}
              </span>
              <span className="mono" style={{ fontSize: 11.5, color: "var(--text-3)" }}>
                P{detail.priority} · D{detail.splitDepth}
              </span>
            </>
          )}
        </div>
      )}
      headerActions={(
        <button
          type="button"
          className="vl-btn sm"
          onClick={() => {
            onClose();
            onLocateIn3D(cardCode);
          }}
        >
          <Orbit size={13} /> 定位 3D
        </button>
      )}
      headerExtra={(
        <>
          <h2 style={{ margin: 0, fontSize: 20, fontWeight: 600, letterSpacing: "-0.02em", lineHeight: 1.35 }}>
            {detail?.title || "正在加载卡片档案…"}
          </h2>

          {detail && (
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
                  <span>命题错误</span>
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
                  <span>放弃 / 回滚 / 超时</span>
                  <strong className="mono">
                    {detail.giveUpStats.givenUpSessions} / {detail.giveUpStats.rolledBackSessions} / {detail.giveUpStats.timedOutSessions}
                  </strong>
                </div>
              </div>

              <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                <SlidingTabs<"overview" | "sessions" | "code">
                  variant="seg"
                  ariaLabel="卡片档案页签"
                  value={tab}
                  onChange={setTab}
                  items={[
                    { value: "overview", label: "概览与契约" },
                    { value: "sessions", label: `会话与作业 (${detail.sessions.length})` },
                    { value: "code", label: "笔记与源码" },
                  ]}
                />

                {canManage && (
                  <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
                    {canRepair && onRequestRepairCard && (
                      <button
                        type="button"
                        className="vl-btn sm"
                        disabled={actionBusy}
                        onClick={() =>
                          onRequestRepairCard({
                            code: detail.code,
                            title: detail.title,
                            cardKind: detail.kind,
                            status: detail.status,
                            dependsOn: detail.dependsOn.map(d => d.code),
                            ownedPaths: detail.ownedPaths,
                            targetPath: detail.targetPath,
                            updatedAt: Math.floor(Date.parse(detail.updatedAt) / 1000) || 0,
                          })
                        }
                      >
                        <Wrench size={12} /> 修复 Target
                      </button>
                    )}
                    {canMarkTerminalState && (
                      <>
                        <button type="button" className="vl-btn sm danger" disabled={actionBusy} onClick={() => void handleMarkStatus("ERROR")}>
                          标 ERROR
                        </button>
                        <button type="button" className="vl-btn sm" disabled={actionBusy} onClick={() => void handleMarkStatus("CANCELED")}>
                          标 CANCELED
                        </button>
                      </>
                    )}
                    {canRollbackToGenesis && (
                      <button
                        type="button"
                        className="vl-btn sm danger"
                        disabled={actionBusy}
                        onClick={() => void handleRollback("rollback_to_genesis")}
                        title="撤销此 TERMINAL 卡、回滚其未完成子拆卡并重新开放 GENESIS"
                      >
                        <RotateCcw size={12} /> 退回 GENESIS
                      </button>
                    )}
                    {(detail.status === "error" || detail.status === "canceled" || detail.status === "needs_human_review") && (
                      <button type="button" className="vl-btn sm" disabled={actionBusy} onClick={() => void handleRollback("reopen")}>
                        <RotateCcw size={12} /> 重开
                      </button>
                    )}
                  </div>
                )}
              </div>
            </>
          )}
        </>
      )}
    >
      <div className="dossier-body">
          {error && <p className="vl-error" role="alert">{error}</p>}
          {notice && <p className="vl-success" role="status">{notice}</p>}
          {loading && !detail && <div className="vl-loading">正在读取完整卡片上下文…</div>}

          {detail && approvalTarget.length > 0 && (
            <ApprovalReviewPanel
              projectId={projectId}
              targets={approvalTarget}
              readOnly={!canManage}
              onOpenProjectFile={path => { onClose(); onOpenLeanPath(path); }}
              onActionDone={async msg => {
                setNotice(msg);
                onChanged();
                await loadDetail();
              }}
              onError={setError}
            />
          )}

          {/* TAB 1: Overview, Dependencies, Locked Target & Feedbacks */}
          {detail && tab === "overview" && (
            <>
              <div className="vl-card" style={{ padding: 16 }}>
                <div className="eyebrow" style={{ marginBottom: 8 }}>目标描述与范围</div>
                <p style={{ margin: 0, fontSize: 13.5, lineHeight: 1.7, whiteSpace: "pre-wrap" }}>
                  {detail.description || "暂无描述。"}
                </p>
                {detail.completedByUsername && (
                  <div style={{ marginTop: 10, fontSize: 12, color: "var(--text-2)" }}>
                    由 <strong>{detail.completedByDisplayName || detail.completedByUsername}</strong> (@{detail.completedByUsername}) 完成于 {formatDateTime(detail.completedAt)}
                  </div>
                )}
              </div>

              <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(220px, 1fr))", gap: 12 }}>
                <div className="vl-card" style={{ padding: 14 }}>
                  <div className="eyebrow" style={{ marginBottom: 8 }}>前置依赖 ({detail.dependsOn.length})</div>
                  <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
                    {detail.dependsOn.map(d => (
                      <button key={d.code} type="button" className="vl-btn sm" onClick={() => onSelectCard(d.code)}>
                        <span className={`vl-dot dot-${d.status}`} />
                        <code style={{ fontSize: 11.5 }}>{d.code}</code>
                      </button>
                    ))}
                    {detail.dependsOn.length === 0 && <span className="muted" style={{ fontSize: 12.5 }}>无前置依赖</span>}
                  </div>
                </div>

                <div className="vl-card" style={{ padding: 14 }}>
                  <div className="eyebrow" style={{ marginBottom: 8 }}>下游依赖卡 ({detail.dependents.length})</div>
                  <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
                    {detail.dependents.map(d => (
                      <button key={d.code} type="button" className="vl-btn sm" onClick={() => onSelectCard(d.code)}>
                        <span className={`vl-dot dot-${d.status}`} />
                        <code style={{ fontSize: 11.5 }}>{d.code}</code>
                      </button>
                    ))}
                    {detail.dependents.length === 0 && <span className="muted" style={{ fontSize: 12.5 }}>暂无下游依赖</span>}
                  </div>
                </div>
              </div>

              {detail.siblings.length > 0 && (
                <div className="vl-card" style={{ padding: 14 }}>
                  <div className="eyebrow" style={{ marginBottom: 8 }}>同次拆卡兄弟卡 ({detail.siblings.length})</div>
                  <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
                    {detail.siblings.map(s => (
                      <button key={s.code} type="button" className="vl-btn sm" onClick={() => onSelectCard(s.code)}>
                        <span className={`vl-dot dot-${s.status}`} />
                        <code style={{ fontSize: 11.5 }}>{s.code}</code>
                      </button>
                    ))}
                  </div>
                </div>
              )}

              {detail.targetPath && (
                <div className="vl-card" style={{ padding: 14, display: "flex", flexDirection: "column", gap: 10 }}>
                  <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                    <span className="eyebrow">锁定目标契约 · <code>{detail.targetPath}</code></span>
                    {targetDoc && <CopyButton text={targetDoc.content} className="vl-btn sm" />}
                  </div>
                  {targetDoc ? (
                    <CodeViewer content={targetDoc.content} path={detail.targetPath} language="lean" />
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
                        <p style={{ margin: 0, whiteSpace: "pre-wrap", lineHeight: 1.6 }}>{fb.message}</p>
                      </div>
                    );
                  })}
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
                const lastJobKind = (s.lastJobKind || "").toUpperCase();
                const sessStatusLabel =
                  sessState === "active" && isActiveJobState(lastJobSt)
                    ? lastJobKind === "SPLIT_TYPECHECK"
                      ? "拆卡检查中"
                      : lastJobKind === "TERMINAL_TYPECHECK"
                        ? "终极预检中"
                        : SESSION_STATE_LABELS[sessState] || s.state
                    : SESSION_STATE_LABELS[sessState] || s.state;
                const isOpen = Boolean(expandedSessions[s.id]);
                const sessDetail = sessionDetails[s.id];
                const isSessLoading = Boolean(sessionLoading[s.id]);
                const isActive = ACTIVE_SESSION_STATES.has(sessState);
                const matchedFb = s.feedbackId ? feedbackById.get(s.feedbackId) || null : null;
                const fbKind = (s.feedbackKind || matchedFb?.kind || "").toUpperCase();
                const fbReason = (s.feedbackReason || matchedFb?.reason || "").toUpperCase();
                const isInvalidStatement =
                  sessState === "given_up" &&
                  (fbKind === "INVALID_STATEMENT" || fbReason === "INVALID_STATEMENT");
                const isTooHard = sessState === "given_up" && fbReason === "TOO_HARD";
                const isLastJobFailed = lastJobSt === "failed" || lastJobSt === "resource_failed";
                const dotClass = isInvalidStatement
                  ? "dot-error"
                  : isTooHard
                    ? "dot-pending"
                    : `dot-${sessState}`;
                const cardTone =
                  isInvalidStatement || sessState === "rolled_back" || isLastJobFailed
                    ? " tone-danger"
                    : isTooHard || sessState === "timed_out"
                      ? " tone-warn"
                      : "";
                const reasonTone =
                  isInvalidStatement || sessState === "rolled_back"
                    ? " tone-danger"
                    : isTooHard || sessState === "timed_out"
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
                                <span className={badgeToneClass(sessionStateTone(sessState))}>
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
                              {s.lastJobKind ? ` · 最近 ${s.lastJobKind} (${JOB_STATE_LABELS[lastJobSt] || s.lastJobState})` : ""}
                            </div>
                          </div>
                        </div>
                      </button>

                      {isActive && canManage && (
                        <button
                          type="button"
                          className="vl-btn sm danger"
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
                        {s.failureReason}
                      </div>
                    )}

                    {isOpen && (
                      <div className="session-jobs-box">
                        {isSessLoading ? (
                          <div className="muted" style={{ fontSize: 12.5, padding: "8px 0" }}>正在加载会话全部作业流水线…</div>
                        ) : !sessDetail || sessDetail.jobs.length === 0 ? (
                          <div className="muted" style={{ fontSize: 12.5, padding: "4px 0" }}>该会话尚未提交任何编译或验收作业。</div>
                        ) : (
                          [...sessDetail.jobs]
                            .sort((a, b) => Date.parse(b.createdAt) - Date.parse(a.createdAt) || b.id.localeCompare(a.id))
                            .map((j: PanelSessionJobItem) => {
                            const jState = j.state.toLowerCase();
                            const jPhase = (j.phase || "").toLowerCase();
                            const isHighlighted = Boolean(highlightJobId && j.id === highlightJobId);
                            return (
                            <div
                              key={j.id}
                              id={`dossier-job-${j.id}`}
                              className={`session-job-row ${isHighlighted ? "highlighted" : ""}`}
                            >
                              <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                                <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 7 }}>
                                  <span className={`vl-dot dot-${jState}`} />
                                  <strong className="mono" style={{ fontSize: 12.5 }}>{j.kind}</strong>
                                  <span className={badgeToneClass(jobStateTone(jState))}>
                                    {jState === "running"
                                      ? JOB_PHASE_LABELS[jPhase] || j.phase
                                      : JOB_STATE_LABELS[jState] || j.state}
                                  </span>
                                  {isHighlighted && <span className="vl-badge tone-warn">当前定位作业</span>}
                                  {j.workerNodeName && (
                                    <span className="mono" style={{ fontSize: 11.5, color: "var(--text-3)" }}>
                                      {j.workerNodeName}{j.slotIndex != null ? ` · slot #${j.slotIndex + 1}` : ""}
                                    </span>
                                  )}
                                  {j.buildSeedUsed && <span className="vl-badge tone-info">暖种子</span>}
                                  {j.publishedRevisionSeq != null && <span className="vl-badge tone-ok">Rev #{j.publishedRevisionSeq}</span>}
                                  {j.exitCode != null && (
                                    <span
                                      className="mono"
                                      style={{ fontSize: 11, color: j.exitCode !== 0 ? "var(--danger-text)" : "var(--text-3)" }}
                                    >
                                      exit {j.exitCode}
                                    </span>
                                  )}
                                </div>

                                <button
                                  type="button"
                                  className="vl-btn sm"
                                  onClick={() => {
                                    onOpenJobDetail(j.id);
                                  }}
                                >
                                  <ListChecks size={12} /> 详细信息
                                </button>
                              </div>

                              <TimingGanttBar
                                waitMs={j.waitMs}
                                prepareMs={j.prepareMs}
                                buildMs={j.buildMs}
                                auditMs={j.auditMs}
                                totalMs={j.totalMs}
                              />

                              {j.failureReason && (
                                <div className="vl-error" style={{ padding: "8px 10px", fontSize: 12 }}>
                                  {j.failureReason}
                                </div>
                              )}
                            </div>
                          );})
                        )}
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          )}

          {/* TAB 3: Math Notes (KaTeX) & Owned Lean Source */}
          {detail && tab === "code" && (
            <div style={{ display: "flex", flexDirection: "column", gap: 16 }}>
              <div className="vl-card" style={{ padding: 16, display: "flex", flexDirection: "column", gap: 10 }}>
                <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between" }}>
                  <span className="eyebrow">数学笔记 · {detail.notesPaths[0] || "无"}</span>
                </div>
                {noteDoc && renderedNote ? (
                  <RenderedMathView
                    rendered={renderedNote}
                    renderKind={noteRenderKind}
                    currentPath={detail.notesPaths[0] || ""}
                    onNavigate={path => { onClose(); onOpenLeanPath(path); }}
                  />
                ) : (
                  <p className="muted" style={{ margin: 0, fontSize: 13 }}>当前卡片暂无已发布的数学笔记文件。</p>
                )}
              </div>

              <div className="vl-card" style={{ padding: 16, display: "flex", flexDirection: "column", gap: 10 }}>
                <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                  <span className="eyebrow">
                    实现模块 ({detail.ownedPaths.filter(p => p.endsWith(".lean")).length})
                  </span>
                  {implDoc && (
                    <div style={{ display: "flex", gap: 6 }}>
                      <button
                        type="button"
                        className="vl-btn sm"
                        onClick={() => {
                          onClose();
                          onOpenLeanPath(implDoc.path);
                        }}
                      >
                        <ExternalLink size={12} /> 在双栏阅读器打开
                      </button>
                      <CopyButton text={implDoc.content} className="vl-btn sm" />
                    </div>
                  )}
                </div>
                {implDoc ? (
                  <CodeViewer content={implDoc.content} path={implDoc.path} language="lean" />
                ) : (
                  <p className="muted" style={{ margin: 0, fontSize: 13 }}>
                    尚未集成主线 <code>Impl/</code> 或 <code>Specs/</code> 模块。所有权路径：{detail.ownedPaths.join(", ") || "无"}
                  </p>
                )}
              </div>
            </div>
          )}
      </div>
    </SlideOverDrawer>
  );
}
