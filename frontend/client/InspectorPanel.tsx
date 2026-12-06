import { Component, lazy, Suspense, useEffect, useState, type ReactNode } from "react";
import { AlertTriangle, ArrowLeft, ArrowUpRight, BookOpen, ChevronRight, Code2, FileText, ShieldCheck, X } from "lucide-react";
import { apiFetch, approveTerminalCard } from "./api";
import { CARD_STATUS_NAMES } from "./domain";
import { formatDateTime, formatTime, shortPath } from "./format";
import type { DeclarationLink } from "./math";
import type { CardApprovalContext, LeanDeclaration, LeanModule, ProgressNode, SessionSummary, UserProfile } from "./schema";
import { TaskHolders } from "./TaskHolders";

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

function Status({ value }: { value: string }) {
  return <span className={`status-pill status-${value}`}><i />{CARD_STATUS_NAMES[value] || value}</span>;
}

function FileLink({ path, label, onOpen, line }: { path: string; label?: string; onOpen: (doc: DocumentTarget) => void; line?: number }) {
  return (
    <button className="file-link" onClick={() => onOpen({ path, line })}>
      <FileText size={15} />
      <span>{label || shortPath(path)}</span>
      <ArrowUpRight size={14} />
    </button>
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
    <div className="declarations">
      {items.map((declaration, index) => (
        <button
          key={`${declaration.path}:${declaration.line}:${index}`}
          className="declaration"
          onClick={() => onOpen({ path: declaration.path, line: declaration.line })}
        >
          <span className={`decl-kind decl-${declaration.kind}`}>{declaration.kind}</span>
          <strong title={declaration.name}>{declaration.shortName}</strong>
          <code>{declaration.context?.length ? declaration.context.join("\n") + "\n" : ""}{declaration.signature}</code>
          <span className="decl-location">
            {showPath ? `${shortPath(declaration.path)}:${declaration.line}` : `第 ${declaration.line} 行`}
            <ArrowUpRight size={12} />
          </span>
        </button>
      ))}
    </div>
  );
}

function NodeDetails({
  node,
  modules,
  sessions,
  projectId,
  user,
  loading,
  onOpen,
  onSelect,
  onApproved,
}: {
  node: ProgressNode;
  modules: LeanModule[];
  sessions: SessionSummary[];
  projectId?: string;
  user: UserProfile | null;
  loading?: boolean;
  onOpen: (doc: DocumentTarget) => void;
  onSelect: (id: string) => void;
  onApproved?: () => void;
}) {
  const [approving, setApproving] = useState(false);
  const [approveReason, setApproveReason] = useState("");
  const [approveMsg, setApproveMsg] = useState("");
  const [approveIsError, setApproveIsError] = useState(false);
  const [approvalCtx, setApprovalCtx] = useState<CardApprovalContext | null>(null);
  const canApprove = node.status === "pending_approval" && !!projectId && (user?.permission === "ADMIN" || user?.canApproveTerminal);

  useEffect(() => {
    setApproving(false);
    setApproveReason("");
    setApproveMsg("");
    setApproveIsError(false);
    setApprovalCtx(null);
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
      onApproved?.();
    } catch (err) {
      setApproveIsError(true);
      setApproveMsg(err instanceof Error ? err.message : String(err));
    } finally {
      setApproving(false);
    }
  };

  const nodeModules = modules.filter(module => node.modules.includes(module.id) || module.taskIds.includes(node.id));
  const declarations = nodeModules.flatMap(module => module.declarations.map(declaration => ({ ...declaration, path: module.path })));

  return (
    <div className="detail-body">
      <div className="detail-kicker">
        {node.cardKind === "GENESIS"
          ? "GENESIS 初始元卡片"
          : node.cardKind === "TERMINAL"
            ? "TERMINAL 终极目标卡片"
            : node.cardKind === "MAINTENANCE"
              ? "MAINTENANCE 维护/修复卡"
              : "形式化任务"}
        {" "}<span>{node.id}</span>
      </div>
      <h2>{node.title}</h2>
      <div className="detail-status">
        <Status value={node.status} />
        <span className="project-tag">{node.cardKind} · depth {node.splitDepth}</span>
        {node.invalidStatementStreak > 0 && <span className="project-tag">INVALID 计数 {node.invalidStatementStreak}</span>}
      </div>
      {canApprove && (
        <section className="inspector-approval-card">
          <h3>TERMINAL 人工审批</h3>
          {approvalCtx?.genesisReview && <p>GENESIS 摘要：{approvalCtx.genesisReview}</p>}
          {approvalCtx && (approvalCtx.targetFile || approvalCtx.specFiles.length > 0) && (
            <div>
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
            value={approveReason}
            onChange={e => setApproveReason(e.target.value)}
            placeholder="审批意见或退回原因（可选）"
          />
          <div className="inspector-approval-actions">
            <button type="button" className="vl-btn primary" disabled={approving} onClick={() => void submitApproval(true)}>批准并锁定目标</button>
            <button type="button" className="vl-btn danger" disabled={approving} onClick={() => void submitApproval(false)}>驳回并退回 GENESIS</button>
          </div>
          {approveMsg && (
            <p className={approveIsError ? "vl-error" : "vl-success"} role={approveIsError ? "alert" : "status"} style={{ marginTop: 6 }}>
              {approveMsg}
            </p>
          )}
        </section>
      )}
      <div className="detail-scope">
        <ShieldCheck size={17} />
        <div className="detail-scope-content">
          <p>{node.description ? node.description.slice(0, 420) + (node.description.length > 420 ? "…" : "") : "具体数学目标与假设以锁定 Targets 与 Lean 声明为准。"}</p>
          {node.description.length > 420 && <details><summary>展开完整目标与假设</summary><p>{node.description}</p></details>}
        </div>
      </div>
      <TaskHolders task={node.id} sessions={sessions} />
      {node.dependsOn.length > 0 && (
        <section>
          <h3>前置依赖 <span>{node.dependsOn.length}</span></h3>
          <div className="dependency-chips">
            {node.dependsOn.map(id => <button key={id} onClick={() => onSelect(id)}>{id}<ChevronRight size={12} /></button>)}
          </div>
        </section>
      )}
      <section>
        <h3><BookOpen size={15} /> 目标锁定与笔记</h3>
        {node.targetPath && <FileLink path={node.targetPath} label={`${shortPath(node.targetPath)} · 锁定目标契约`} onOpen={onOpen} />}
        {node.notes.map(path => <FileLink key={path} path={path} label={`${shortPath(path)} · LaTeX 笔记`} onOpen={onOpen} />)}
        {!node.targetPath && node.notes.length === 0 && <p className="muted small">当前卡片无额外关联文档。</p>}
      </section>
      {node.feedbacks.length > 0 && (
        <section>
          <h3><AlertTriangle size={15} /> 反馈与回退记录 <span>{node.feedbacks.length}</span></h3>
          <div className="declarations">
            {node.feedbacks.map(fb => (
              <div className="declaration" key={fb.id}>
                <span className="decl-kind">{fb.kind}{fb.reason ? ` · ${fb.reason}` : ""}</span>
                <strong>{fb.byUsername || "system"} {fb.resolvedByRollback ? "(已回退处理)" : ""}</strong>
                <code>{fb.message}</code>
                <span className="decl-location">{formatTime(fb.createdAt)}</span>
              </div>
            ))}
          </div>
        </section>
      )}
      <section>
        <h3><Code2 size={15} /> Lean 声明 <span>{loading && declarations.length === 0 ? "…" : declarations.length}</span></h3>
        {loading && declarations.length === 0 ? (
          <p className="muted small">正在读取完整 Lean 声明索引…</p>
        ) : declarations.length === 0 ? (
          <p className="muted small">当前没有已集成的声明索引。规划或设计内容不会计作证明。</p>
        ) : (
          <DeclarationList items={declarations} showPath onOpen={onOpen} />
        )}
      </section>
      {node.validation && (
        <section className="evidence-section">
          <h3><ShieldCheck size={15} /> 集成验收</h3>
          <div className="evidence-row">
            <span>全项目验收</span>
            <strong>通过</strong>
          </div>
          <div className="evidence-row">
            <span>记录时间</span>
            <span>{node.validation.checkedAt ? formatDateTime(node.validation.checkedAt) : "详见结果记录"}</span>
          </div>
        </section>
      )}
      {node.review && (
        <section>
          <h3>范围审查</h3>
          <p className="review-excerpt">{node.review.slice(0, 360)}{node.review.length > 360 ? "…" : ""}</p>
          {node.review.length > 360 && <details><summary>完整范围审查</summary><p className="review-excerpt">{node.review}</p></details>}
        </section>
      )}
    </div>
  );
}

function ModuleDetails({ module, loading, onOpen, onSelect }: { module: LeanModule; loading?: boolean; onOpen: (doc: DocumentTarget) => void; onSelect: (id: string) => void }) {
  const declCount = module.declarationCount ?? module.declarations.length;
  return (
    <div className="detail-body">
      <div className="detail-kicker">LEAN 模块 <span>{declCount} 声明</span></div>
      <h2 className="module-heading">{module.id}</h2>
      <FileLink path={module.path} label="打开完整 Lean 源码" onOpen={onOpen} />
      <section>
        <h3>归属任务</h3>
        <div className="dependency-chips">
          {module.taskIds.map(id => <button key={id} onClick={() => onSelect(id)}>{id}<ChevronRight size={12} /></button>)}
        </div>
      </section>
      <section>
        <h3>声明</h3>
        {loading && module.declarations.length === 0 ? (
          <p className="muted small">正在读取完整 Lean 声明索引…</p>
        ) : (
          <DeclarationList
            items={module.declarations.map(d => ({ ...d, path: module.path }))}
            showPath={false}
            onOpen={onOpen}
          />
        )}
      </section>
    </div>
  );
}

export function InspectorPanel({
  projectId,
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
  if (!node && !module && !document) return null;

  return (
    <aside className={`inspector ${document ? "reading" : ""}`}>
      <div className="inspector-header">
        <button className="inspector-back" onClick={() => document ? onCloseDoc() : onCloseAll()}>
          <ArrowLeft size={15} />{document ? "返回节点" : "收起详情"}
        </button>
        <button className="icon-button" onClick={onCloseAll} aria-label="关闭详情"><X size={17} /></button>
      </div>
      {details.error && !document && <p className="notice" role="alert">{details.error}</p>}
      {details.loading && !document && <p className="notice" role="status">正在读取完整 Lean 声明…</p>}
      {document ? (
        <ViewBoundary label="阅读器" resetKey={`${projectId || ""}:${document.path}`}>
          <Suspense fallback={<div className="doc-message" role="status">正在载入阅读器…</div>}>
            <DocumentViewer
              key={`${projectId || ""}:${document.path}`}
              projectId={projectId}
              path={document.path}
              line={document.line}
              declarationLinks={declarationLinks}
              onClose={onCloseDoc}
              onNavigate={(path, line) => onOpenDoc({ path, line })}
            />
          </Suspense>
        </ViewBoundary>
      ) : node ? (
        <NodeDetails
          node={node}
          modules={details.modules}
          sessions={sessions}
          projectId={projectId}
          user={user}
          loading={details.loading}
          onOpen={onOpenDoc}
          onSelect={onSelectNode}
          onApproved={onApproved}
        />
      ) : module ? (
        <ModuleDetails
          module={details.modules.find(item => item.id === module.id) || module}
          loading={details.loading}
          onOpen={onOpenDoc}
          onSelect={onSelectNode}
        />
      ) : null}
    </aside>
  );
}
