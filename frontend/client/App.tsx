import { Component, type ReactNode, lazy, Suspense, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { Activity, AlertTriangle, ArrowLeft, ArrowUpRight, BookOpen, Check, ChevronRight, Code2, Download, FileText, GitBranch, LogIn, LogOut, Maximize2, Network, RefreshCw, Search, ShieldCheck, User as UserIcon, X } from "lucide-react";
import type { Snapshot, ProgressNode, LeanModule, SessionSummary } from "./schema";
import type { GraphItem, GraphLink } from "./GraphView";
const GraphView = lazy(() => import("./GraphView").then(module => ({ default: module.GraphView })));
const DocumentViewer = lazy(() => import("./DocumentViewer").then(module => ({ default: module.DocumentViewer })));
import { projectScope } from "./scope";
import { apiFetch, apiFetchWithHeaders, getToken, setToken, sseEventsUrl, type ProjectListResponse, type ProjectSummary, type UserProfile } from "./api";

import { HolderNames, TaskHolders } from "./TaskHolders";
import { Leaderboard } from "./Leaderboard";
import { OperationsPanel } from "./OperationsPanel";
import { pages, currentPage, pageURL, ServerMonitor, type Page } from "./DashboardPages";
import { QueueMetrics } from "./QueueMetrics";
import { AuthModal } from "./AuthModal";
import { WorkspaceModal } from "./WorkspaceModal";
import { WorkerManager } from "./WorkerManager";
import { AdminPanel } from "./AdminPanel";
import { VlSelect } from "./FormControls";
import "./dashboard-pages.css";

class ViewBoundary extends Component<{ label: string; children: ReactNode }, { failed: boolean }> {
  override state = { failed: false };
  static getDerivedStateFromError() { return { failed: true }; }
  override render() {
    if (this.state.failed) return (
      <div className="notice view-load-error" role="alert">
        <p>{this.props.label}暂时无法载入。其他看板内容仍可使用。</p>
        <button type="button" onClick={() => window.location.reload()}>重新加载整个看板</button>
      </div>
    );
    return this.props.children;
  }
}

type Mode = "tasks" | "modules";
type DocumentTarget = { path: string; line?: number };
const statusNames: Record<string, string> = {
  completed: "已集成",
  active: "已领取",
  ready: "依赖就绪",
  blocked: "等待依赖",
  planned: "规划中",
  design: "设计完成",
  error: "需处理",
  pending_approval: "待审批",
  needs_human_review: "需人工复核",
  rolled_back: "已回退",
  archived: "已归档",
};
const groupNames: Record<string, string> = {
  ROOT: "元卡片",
  S: "公共规格",
  G: "通用证明",
  T: "终极目标",
};
function parseInitialLocation(): { projectId: string; task?: string } {
  const qs = new URLSearchParams(location.search);
  const rawProject = qs.get("projectId")?.trim() || "";
  const rawTask = qs.get("task")?.trim() || "";
  if (!rawTask) return { projectId: rawProject };
  const colon = rawTask.indexOf(":");
  if (colon > 0) {
    return { projectId: rawProject || rawTask.slice(0, colon), task: rawTask.slice(colon + 1) };
  }
  return { projectId: rawProject, task: rawTask };
}
const shortPath = (path: string) => path.split("/").at(-1) || path;
function formatTime(value?: string) { return value ? new Date(value).toLocaleTimeString("zh-CN", { hour12: false }) : "—"; }

export function useSnapshot(enabled = true, projectId?: string, authVersion = 0) {
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [connection, setConnection] = useState<"connecting" | "live" | "offline">("connecting");
  const [error, setError] = useState("");
  const etag = useRef<string | undefined>(undefined);
  const lastSseRev = useRef<string | undefined>(undefined);
  const activeAbort = useRef<AbortController | null>(null);
  const reqSeq = useRef(0);
  const connected = useRef(false);
  const retry = useRef(true);
  const again = useRef(false);
  const pending = useRef(false);

  const refresh = useCallback(async (force = false): Promise<void> => {
    if (pending.current && !force) { again.current = true; return; }
    if (force) activeAbort.current?.abort();
    const controller = new AbortController();
    activeAbort.current = controller;
    const seq = ++reqSeq.current;
    pending.current = true;
    try {
      const qs = new URLSearchParams({ view: "overview" });
      if (projectId) qs.set("projectId", projectId);
      const res = await apiFetchWithHeaders<Snapshot>(`/api/snapshot?${qs}`, {
        cache: "no-store",
        signal: AbortSignal.any([controller.signal, AbortSignal.timeout(60000)]),
        headers: etag.current ? { "If-None-Match": etag.current } : {},
      });
      if (controller.signal.aborted || seq !== reqSeq.current) return;
      if (res.status === 304) { retry.current = false; setError(""); return; }
      const data = res.data!;
      etag.current = res.headers.get("ETag") || `"v${data.stateVersion}"`;
      retry.current = false;
      setSnapshot(data);
      setError("");
    } catch (cause) {
      if (controller.signal.aborted || seq !== reqSeq.current) return;
      retry.current = true;
      setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      if (seq === reqSeq.current) {
        pending.current = false;
        if (again.current) {
          again.current = false;
          void refresh();
        }
      }
    }
  }, [projectId]);

  useEffect(() => {
    etag.current = undefined;
    lastSseRev.current = undefined;
    activeAbort.current?.abort();
    pending.current = false;
    again.current = false;
  }, [projectId, authVersion]);

  useEffect(() => {
    if (!enabled) return;
    void refresh(true);
    const ssePath = projectId ? `/api/events?projectId=${encodeURIComponent(projectId)}` : "/api/events";
    const source = new EventSource(sseEventsUrl(ssePath));
    source.onopen = () => { connected.current = true; setConnection("live"); };
    const handleEvent = (event: Event) => {
      try {
        const value = JSON.parse((event as MessageEvent).data);
        const rev = String(value.revision || "");
        if (!rev || lastSseRev.current === rev) return;
        lastSseRev.current = rev;
        void refresh();
      } catch {
        void refresh();
      }
    };
    source.addEventListener("connected", (event) => {
      try {
        const value = JSON.parse((event as MessageEvent).data);
        if (value.revision) lastSseRev.current = String(value.revision);
      } catch {
        // ignore
      }
    });
    source.addEventListener("project_changed", handleEvent);
    source.addEventListener("workers_changed", handleEvent);
    source.onerror = () => { connected.current = false; setConnection("offline"); };
    const timer = setInterval(() => {
      if (!document.hidden && (!connected.current || retry.current)) void refresh();
    }, 15000);
    return () => {
      clearInterval(timer);
      source.close();
      connected.current = false;
      activeAbort.current?.abort();
    };
  }, [refresh, enabled, projectId, authVersion]);

  return { snapshot, connection, error, refresh };
}

function useModuleDetails(snapshot: Snapshot | null, selected?: ProgressNode | LeanModule) {
  const cache = useRef(new Map<string, LeanModule>());
  const [loaded, setLoaded] = useState<LeanModule[]>([]);
  const [error, setError] = useState("");
  const projectId = snapshot?.project.id || "";
  const ids = selected ? ("declarations" in selected ? [selected.id] : selected.modules) : [];
  const targets = (snapshot?.modules || []).filter(module => ids.includes(module.id));
  const key = [
    projectId,
    snapshot?.stateVersion ?? 0,
    ...targets.map(module => `${module.id}:${module.blobHash || snapshot?.stateVersion}`),
  ].join("|");

  useEffect(() => {
    if (targets.length === 0) {
      setLoaded([]);
      setError("");
      return;
    }
    const controller = new AbortController();
    setError("");
    const load = async () => {
      try {
        const modules = await Promise.all(targets.map(async module => {
          const cacheKey = `${projectId}:${module.id}:${module.blobHash || snapshot?.stateVersion}`;
          const cached = cache.current.get(cacheKey);
          if (cached) return cached;
          if (!module.declarationIndex) return module;
          const qs = new URLSearchParams({ id: module.id });
          if (projectId) qs.set("projectId", projectId);
          const value = await apiFetch<LeanModule>(`/api/module?${qs}`, { signal: controller.signal });
          if (value.id !== module.id || !Array.isArray(value.declarations)) throw new Error("声明接口返回无效数据");
          if (module.blobHash && value.blobHash !== module.blobHash) throw new Error("源码正在更新，稍后重新选择节点");
          if (cache.current.size >= 32) cache.current.delete(cache.current.keys().next().value!);
          cache.current.set(cacheKey, value);
          return value;
        }));
        if (!controller.signal.aborted) setLoaded(modules);
      } catch (cause) {
        if (!controller.signal.aborted) setError(String(cause));
      }
    };
    void load();
    return () => controller.abort();
  }, [key]);

  const modules = (snapshot?.modules || []).map(module => {
    const cached = loaded.find(value => value.id === module.id && (!module.blobHash || value.blobHash === module.blobHash));
    return cached ? { ...module, declarations: cached.declarations } : module;
  });
  return {
    modules,
    error,
    loading: !error && targets.some(module => module.declarationIndex && !modules.find(value => value.id === module.id)?.declarations.length && (module.declarationCount || 0) > 0),
  };
}

function Status({ value }: { value: string }) { return <span className={`status-pill status-${value}`}><i />{statusNames[value] || value}</span>; }
function FileLink({ path, label, onOpen, line }: { path: string; label?: string; onOpen: (doc: DocumentTarget) => void; line?: number }) {
  return <button className="file-link" onClick={() => onOpen({ path, line })}><FileText size={15} /><span>{label || shortPath(path)}</span><ArrowUpRight size={14} /></button>;
}

function NodeDetails({
  node,
  modules,
  sessions,
  projectId,
  user,
  onOpen,
  onSelect,
  onApproved,
}: {
  node: ProgressNode;
  modules: LeanModule[];
  sessions: SessionSummary[];
  projectId?: string;
  user: UserProfile | null;
  onOpen: (doc: DocumentTarget) => void;
  onSelect: (id: string) => void;
  onApproved?: () => void;
}) {
  const [approving, setApproving] = useState(false);
  const [approveReason, setApproveReason] = useState("");
  const [approveMsg, setApproveMsg] = useState("");
  const canApprove = node.status === "pending_approval" && !!projectId && (user?.permission === "ADMIN" || user?.canApproveTerminal);

  const submitApproval = async (approved: boolean) => {
    if (!projectId) return;
    setApproving(true);
    setApproveMsg("");
    try {
      await apiFetch(`/api/cards/${encodeURIComponent(node.id)}/approve?projectId=${encodeURIComponent(projectId)}`, {
        method: "POST",
        body: JSON.stringify({ approved, reason: approveReason.trim() || undefined }),
      });
      setApproveReason("");
      setApproveMsg(approved ? "已批准锁定 TERMINAL 卡片。" : "已驳回并退回 GENESIS。");
      onApproved?.();
    } catch (err) {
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
        {node.cardKind === "GENESIS" ? "GENESIS 初始元卡片" : node.cardKind === "TERMINAL" ? "TERMINAL 终极目标卡片" : "形式化任务"}
        {" "}<span>{node.id}</span>
      </div>
      <h2>{node.title}</h2>
      <div className="detail-status">
        <Status value={node.status} />
        <span className="campaign-tag">{node.cardKind} · depth {node.splitDepth}</span>
        {node.invalidStatementStreak > 0 && <span className="campaign-tag">INVALID 计数 {node.invalidStatementStreak}</span>}
      </div>
      {canApprove && (
        <section className="vl-card-box" style={{ margin: "8px 0", padding: "10px 12px" }}>
          <h3 style={{ marginTop: 0 }}>TERMINAL 人工审批</h3>
          <input
            type="text"
            value={approveReason}
            onChange={e => setApproveReason(e.target.value)}
            placeholder="审批意见或退回原因（可选）"
            style={{ width: "100%", marginBottom: 8 }}
          />
          <div style={{ display: "flex", gap: 8 }}>
            <button type="button" className="vl-btn primary" disabled={approving} onClick={() => void submitApproval(true)}>批准并锁定目标</button>
            <button type="button" className="vl-btn danger" disabled={approving} onClick={() => void submitApproval(false)}>驳回并退回 GENESIS</button>
          </div>
          {approveMsg && <p className="muted small" style={{ marginTop: 6 }}>{approveMsg}</p>}
        </section>
      )}
      <div className="detail-scope">
        <ShieldCheck size={17} />
        <div className="detail-scope-content">
          <p>{node.scope ? node.scope.slice(0, 420) + (node.scope.length > 420 ? "…" : "") : "具体数学目标与假设以锁定 Targets 与 Lean 声明为准。"}</p>
          {node.scope.length > 420 && <details><summary>展开完整目标与假设</summary><p>{node.scope}</p></details>}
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
                <span className="decl-kind">{fb.kind}</span>
                <strong>{fb.byUsername || "system"} {fb.resolvedByRollback ? "(已回退处理)" : ""}</strong>
                <code>{fb.message}</code>
                <span className="decl-location">{formatTime(fb.createdAt)}</span>
              </div>
            ))}
          </div>
        </section>
      )}
      <section>
        <h3><Code2 size={15} /> Lean 声明 <span>{declarations.length}</span></h3>
        {declarations.length === 0 ? (
          <p className="muted small">当前没有已集成的声明索引。规划或设计内容不会计作证明。</p>
        ) : (
          <div className="declarations">
            {declarations.map((declaration, index) => (
              <button key={`${declaration.path}:${declaration.line}:${index}`} className="declaration" onClick={() => onOpen({ path: declaration.path, line: declaration.line })}>
                <span className={`decl-kind decl-${declaration.kind}`}>{declaration.kind}</span>
                <strong title={declaration.name}>{declaration.shortName}</strong>
                <code>{declaration.context?.length ? declaration.context.join("\n") + "\n" : ""}{declaration.signature}</code>
                <span className="decl-location">{shortPath(declaration.path)}:{declaration.line}<ArrowUpRight size={12} /></span>
              </button>
            ))}
          </div>
        )}
      </section>
      {node.validation && (
        <section className="evidence-section">
          <h3><ShieldCheck size={15} /> 集成验收</h3>
          <div className="evidence-row">
            <span>全项目验收</span>
            <strong>{node.validation.exitCode === 0 ? "通过" : node.validation.exitCode === null ? "未记录" : "未通过"}</strong>
          </div>
          <div className="evidence-row">
            <span>记录时间</span>
            <span>{node.validation.checkedAt ? new Date(node.validation.checkedAt).toLocaleString("zh-CN", { hour12: false }) : "详见结果记录"}</span>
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

function ModuleDetails({ module, onOpen, onSelect }: { module: LeanModule; onOpen: (doc: DocumentTarget) => void; onSelect: (id: string) => void }) {
  return (
    <div className="detail-body">
      <div className="detail-kicker">LEAN 模块 <span>{module.declarations.length} 声明</span></div>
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
        <div className="declarations">
          {module.declarations.map((declaration, index) => (
            <button key={`${declaration.line}:${index}`} className="declaration" onClick={() => onOpen({ path: module.path, line: declaration.line })}>
              <span className="decl-kind">{declaration.kind}</span>
              <strong>{declaration.shortName}</strong>
              <code>{declaration.context?.length ? declaration.context.join("\n") + "\n" : ""}{declaration.signature}</code>
              <span className="decl-location">第 {declaration.line} 行<ArrowUpRight size={12} /></span>
            </button>
          ))}
        </div>
      </section>
    </div>
  );
}

export default function App() {
  const [page, setPage] = useState<Page>(currentPage);
  const [user, setUser] = useState<UserProfile | null>(null);
  const [authVersion, setAuthVersion] = useState(0);
  const [authOpen, setAuthOpen] = useState(false);
  const [workspaceOpen, setWorkspaceOpen] = useState(false);

  const initialLoc = useMemo(() => parseInitialLocation(), []);
  const [projects, setProjects] = useState<ProjectSummary[]>([]);
  const [selectedProjectId, setSelectedProjectId] = useState<string>(initialLoc.projectId);

  const loadProjects = useCallback(async () => {
    try {
      const res = await apiFetch<ProjectListResponse>("/api/projects");
      setProjects(res.projects || []);
      if (res.projects?.length) {
        setSelectedProjectId(prev => (prev && res.projects.some(p => p.id === prev) ? prev : res.projects[0].id));
      }
    } catch {
      // ignore if central is unreachable
    }
  }, []);

  const loadUser = useCallback(async () => {
    if (!getToken()) { setUser(null); return; }
    try {
      const me = await apiFetch<UserProfile>("/api/user/me");
      setUser(me);
    } catch {
      setUser(null);
    }
  }, []);

  useEffect(() => {
    void loadUser();
    void loadProjects();
  }, [loadUser, loadProjects]);

  useEffect(() => {
    const onAuthExpired = () => {
      setUser(null);
      setAuthVersion(v => v + 1);
    };
    window.addEventListener("voirilean:auth-expired", onAuthExpired);
    return () => window.removeEventListener("voirilean:auth-expired", onAuthExpired);
  }, []);

  useLayoutEffect(() => {
    if (page !== "operations") return;
    const root = window.document.documentElement;
    root.classList.add("operations-viewport");
    return () => { root.classList.remove("operations-viewport"); };
  }, [page]);

  const needsProject = page === "project";
  const { snapshot, connection, error, refresh } = useSnapshot(needsProject, selectedProjectId || undefined, authVersion);
  const [leaderboardRefresh, setLeaderboardRefresh] = useState(0);
  const refreshPage = () => {
    if (page === "people") setLeaderboardRefresh(n => n + 1);
    if (page === "project") void refresh();
    void loadProjects();
    void loadUser();
  };

  const visiblePages = useMemo(() => pages.filter(item => {
    if (item.id === "workers") return !!user;
    if (item.id === "admin") return user?.permission === "ADMIN";
    return true;
  }), [user]);

  const [mode, setMode] = useState<Mode>("tasks");
  const [query, setQuery] = useState("");
  const [statusFilter, setStatusFilter] = useState("all");
  const [group, setGroup] = useState("all");
  const [selection, setSelection] = useState<string | undefined>(initialLoc.task);
  const [document, setDocument] = useState<DocumentTarget>();
  const [expanded, setExpanded] = useState(false);

  const scope = useMemo(() => projectScope(snapshot), [snapshot]);
  // Lazily build declaration link table ONLY when DocumentViewer is actually open
  const declarationLinks = useMemo(() => {
    if (!document || !snapshot) return [];
    return snapshot.modules.flatMap(module =>
      (module.declarationIndex || module.declarations).map(d => ({ name: d.name, path: module.path, line: d.line }))
    );
  }, [document, snapshot]);

  const node = snapshot?.nodes.find(item => item.id === selection);
  const module = snapshot?.modules.find(item => item.id === selection);
  const details = useModuleDetails(snapshot, node || module);
  const [moduleMatches, setModuleMatches] = useState<string[]>([]);

  useEffect(() => {
    setModuleMatches([]);
    if (!query.trim() || !snapshot?.modules.some(m => m.declarationIndex)) return;
    const controller = new AbortController();
    const timer = setTimeout(async () => {
      try {
        const qs = new URLSearchParams({ q: query.trim().slice(0, 200) });
        if (snapshot.project.id) qs.set("projectId", snapshot.project.id);
        const value = await apiFetch<{ revision: string; ids: string[] }>(`/api/module-search?${qs}`, { signal: controller.signal });
        if (!controller.signal.aborted && Array.isArray(value.ids)) setModuleMatches(value.ids);
      } catch {
        // ignore search abort
      }
    }, 180);
    return () => { clearTimeout(timer); controller.abort(); };
  }, [mode, query, snapshot?.stateVersion, snapshot?.project.id]);

  const tasks = scope.tasks;
  const active = scope.held;
  const families = Array.from(new Set(tasks.map(item => item.group || "G"))).sort();

  const graph = useMemo(() => {
    if (!snapshot || page !== "project") return { nodes: [] as GraphItem[], edges: [] as GraphLink[] };
    const byTask = new Map(snapshot.nodes.map(item => [item.id, item]));
    if (mode === "modules") {
      const nodes = scope.modules.map(item => {
        const owners = item.taskIds.map(id => byTask.get(id)).filter((owner): owner is ProgressNode => !!owner);
        const status = owners.some(owner => owner.status === "completed")
          ? "completed"
          : owners.find(owner => ["error", "active", "design", "ready"].includes(owner.status))?.status || "planned";
        const leanName = item.id.replace(/^(?:src|test)\./, "");
        return {
          id: item.id,
          title: leanName,
          status: status as GraphItem["status"],
          searchText: (item.declarationIndex || item.declarations).map(d => d.name + ("signature" in d ? " " + d.signature : "")).join(" ") + (moduleMatches.includes(item.id) ? " " + query : ""),
          kind: "module",
          group: leanName.split(".")[0],
          subtitle: `${item.declarationCount ?? item.declarations.length} 个声明`,
        };
      });
      const byImportName = new Map<string, string>();
      for (const n of nodes) {
        byImportName.set(n.id, n.id);
        byImportName.set(n.id.replace(/^(?:src|test)\./, ""), n.id);
      }
      const edges = scope.modules.flatMap(item =>
        item.imports
          .map(dep => byImportName.get(dep))
          .filter((srcId): srcId is string => !!srcId && srcId !== item.id)
          .map(srcId => ({ source: srcId, target: item.id, kind: "dependency" }))
      );
      return { nodes, edges };
    }
    const items = tasks.filter(item => group === "all" || (item.group || "G") === group);
    const ids = new Set(items.map(item => item.id));
    return {
      nodes: items.map(item => ({
        id: item.id,
        title: item.title,
        searchText: item.modules.flatMap(id => {
          const m = snapshot.modules.find(mod => mod.id === id);
          return (m?.declarationIndex || m?.declarations || []).map(d => d.name + ("signature" in d ? " " + d.signature : ""));
        }).join(" ") + (item.modules.some(id => moduleMatches.includes(id)) ? " " + query : ""),
        status: item.status as GraphItem["status"],
        kind: item.cardKind,
        group: item.group,
        subtitle: item.targetPath ? shortPath(item.targetPath) : (item.modules.length ? `${item.modules.length} 个模块` : item.cardKind),
      })),
      edges: snapshot.edges.filter(edge => edge.kind === "dependency" && ids.has(edge.source) && ids.has(edge.target)),
    };
  }, [page, snapshot, mode, group, scope, tasks, moduleMatches, query]);

  const mainRef = useRef<HTMLElement>(null);
  const resetPage = useCallback((next: Page) => {
    setPage(next);
    setSelection(undefined);
    setDocument(undefined);
    setExpanded(false);
    mainRef.current?.scrollTo?.(0, 0);
  }, []);
  const navigate = useCallback((next: Page, params?: Record<string, string>) => {
    history.pushState(null, "", pageURL(next, params));
    resetPage(next);
  }, [resetPage]);

  useEffect(() => {
    const back = () => {
      const nextPage = currentPage();
      resetPage(nextPage);
      if (nextPage === "project") {
        const parsed = parseInitialLocation();
        if (parsed.projectId) setSelectedProjectId(parsed.projectId);
        if (parsed.task) setSelection(parsed.task);
      }
    };
    window.addEventListener("popstate", back);
    return () => window.removeEventListener("popstate", back);
  }, [resetPage]);

  const selectNode = useCallback((id: string, targetProjectId?: string) => {
    const nextProjectId = targetProjectId || selectedProjectId;
    if (targetProjectId && targetProjectId !== selectedProjectId) setSelectedProjectId(targetProjectId);
    if (page !== "project") {
      const qs = new URLSearchParams();
      if (nextProjectId) qs.set("projectId", nextProjectId);
      qs.set("task", id);
      history.pushState(null, "", `/?${qs.toString()}`);
      resetPage("project");
    }
    setMode("tasks");
    setGroup("all");
    setStatusFilter("all");
    setQuery("");
    setSelection(id);
    setDocument(undefined);
  }, [page, resetPage, selectedProjectId]);

  const changeMode = (next: Mode) => {
    setMode(next);
    setSelection(undefined);
    setDocument(undefined);
    setGroup("all");
    setStatusFilter("all");
  };
  const openDoc = (target: DocumentTarget) => setDocument(target);

  return (
    <>
      <div className={`app ${expanded ? "graph-expanded" : ""}`}>
        <header className="topbar">
          <a
            className="brand"
            href="/"
            aria-label="Voirilean 形式化协作观测台"
            onClick={e => {
              if (!e.metaKey && !e.ctrlKey && !e.altKey && !e.shiftKey && e.button === 0) {
                e.preventDefault();
                navigate("project");
              }
            }}
          >
            <span className="brand-mark"><Network size={25} strokeWidth={1.3} /></span>
            <div>
              <span className="eyebrow">FORMALIZATION COLLABORATION PLATFORM</span>
              <strong>Voirilean<span> / {snapshot?.project.title || "协作观测台"}</span></strong>
            </div>
          </a>
          <div className="topbar-right">
            {page === "project" && (
              <>
                <span className={`live-indicator ${connection}`}><i />{connection === "live" ? "实时连接" : connection === "offline" ? "重新连接中" : "正在连接"}</span>
                <span className="update-time">{formatTime(snapshot?.generatedAt)}</span>
                <button className="icon-button" onClick={refreshPage} title="立即刷新" aria-label="立即刷新"><RefreshCw size={16} /></button>
              </>
            )}
            {page === "people" && (
              <button className="icon-button" onClick={refreshPage} title="立即刷新榜单" aria-label="立即刷新榜单"><RefreshCw size={16} /></button>
            )}
            {user ? (
              <>
                <button type="button" className="topbar-btn" onClick={() => setWorkspaceOpen(true)}><Download size={14} /><span>工作区</span></button>
                <button type="button" className="topbar-btn" onClick={() => setAuthOpen(true)}><UserIcon size={14} /><span>{user.username} ({user.permission})</span></button>
                <button type="button" className="icon-button" title="退出登录" aria-label="退出登录" onClick={() => { setToken(null); setUser(null); setAuthVersion(v => v + 1); }}><LogOut size={15} /></button>
              </>
            ) : (
              <button type="button" className="topbar-btn primary" onClick={() => setAuthOpen(true)}><LogIn size={14} /><span>登录 / 注册</span></button>
            )}
          </div>
        </header>
        <div className="workspace">
          <aside className="sidebar">
            <nav aria-label="主导航">
              {visiblePages.map(item => (
                <a
                  key={item.id}
                  href={pageURL(item.id)}
                  aria-label={item.title}
                  title={item.title}
                  aria-current={page === item.id ? "page" : undefined}
                  className={"nav-item " + (page === item.id ? "selected" : "")}
                  onClick={e => {
                    if (!e.metaKey && !e.ctrlKey && !e.altKey && !e.shiftKey && e.button === 0) {
                      e.preventDefault();
                      navigate(item.id);
                    }
                  }}
                >
                  <item.icon size={18} /><span>{item.title}</span>
                </a>
              ))}
            </nav>
            <div className="sidebar-bottom">
              <div className="proof-boundary"><ShieldCheck size={17} /><span>每一步，都有证明边界</span></div>
              {snapshot?.project.id && (
                <button type="button" className="campaign-document" onClick={() => openDoc({ path: "OVERVIEW.md" })}>全项目计划 <ArrowUpRight size={13} /></button>
              )}
              <a href="https://github.com/CyanTachyon/Voirilean" target="_blank" rel="noreferrer">项目说明<ArrowUpRight size={13} /></a>
              <span className="toolchain">{snapshot?.project.leanToolchain || "自动管理 Lean 工具链"}</span>
            </div>
          </aside>
          <main className="main-panel" ref={mainRef} data-page={page}>
            {page === "workers" ? <WorkerManager user={user} projects={projects} /> :
             page === "admin" ? <AdminPanel user={user} projects={projects} onRefreshSnapshot={refreshPage} /> :
             page === "servers" ? <ServerMonitor onSelect={selectNode} onNavigate={navigate} /> :
             page === "performance" ? <QueueMetrics onSelect={selectNode} onNavigate={navigate} /> :
             page === "operations" ? (
               <OperationsPanel
                 projects={projects}
                 user={user}
                 onSelect={(cardCode, projId) => selectNode(cardCode, projId)}
                 onNavigate={navigate}
               />
             ) :
             page === "people" ? (
               <Leaderboard
                 projects={projects}
                 refreshKey={leaderboardRefresh}
                 onSelect={(cardCode, projId) => selectNode(cardCode, projId)}
               />
             ) : (
               <>
                 <div className="project-heading">
                   <div className="project-heading-main">
                     <h1>{snapshot?.project.title || "项目情况"}</h1>
                     {snapshot?.project.id && (
                       <span className="campaign-tag">
                         状态: {snapshot.project.status} · Rev #{snapshot.project.headRevisionSeq}
                       </span>
                     )}
                   </div>
                   {projects.length > 0 && (
                     <div className="project-switcher">
                       <span className="project-switcher-label">当前项目</span>
                       <VlSelect
                         ariaLabel="切换项目"
                         value={selectedProjectId}
                         options={projects.map(p => ({ value: p.id, label: `${p.slug} · ${p.title} (${p.status})` }))}
                         onChange={nextId => {
                           setSelectedProjectId(nextId);
                           setSelection(undefined);
                           setDocument(undefined);
                           setGroup("all");
                           setStatusFilter("all");
                           setQuery("");
                         }}
                       />
                     </div>
                   )}
                 </div>
                 {snapshot?.warnings?.length ? (
                   <div className="claim-notice" role="status">
                     <AlertTriangle size={16} />
                     <div><strong>提示</strong><span>{snapshot.warnings.join("；")}</span></div>
                   </div>
                 ) : null}
                 <section className="campaign-panel project-panel" aria-label="项目目标与任务状态">
                   <div className="campaign-heading">
                     <div>
                       <span className="campaign-eyebrow">当前项目 · {snapshot?.project.slug || "未选择"}</span>
                       <h2>{snapshot?.project.goal || "请在管理控制台创建一个形式化项目"}</h2>
                     </div>
                     {snapshot?.project.id && <button className="campaign-document" onClick={() => openDoc({ path: "OVERVIEW.md" })}>全项目计划<ArrowUpRight size={14} /></button>}
                   </div>
                   <div className="campaign-summary">
                     <span><strong>{scope.pending.length}</strong> 未完成卡片</span>
                     <span><strong>{scope.ready.length}</strong> 可领取</span>
                     <span><strong>{scope.held.length}</strong> 进行中</span>
                     <span><strong>{scope.blocked.length}</strong> 待依赖</span>
                     <span><strong>{scope.integrated.length}</strong> 已集成</span>
                     {scope.attention.length > 0 && <span><strong>{scope.attention.length}</strong> 需人工/审批</span>}
                   </div>
                   <div className="campaign-ready">
                     <div className="campaign-row-label">可领取卡片</div>
                     <div>
                       {scope.ready.length ? scope.ready.slice(0, 8).map(item => (
                         <button key={item.id} onClick={() => selectNode(item.id)}>
                           <code>{item.id}</code><span>{item.title}</span><ArrowUpRight size={12} />
                         </button>
                       )) : <span className="campaign-empty">当前没有可直接领取的卡片。</span>}
                     </div>
                   </div>
                 </section>
                 <div className="metric-strip" aria-label="项目统计">
                   <div><span className="metric-icon complete"><Check size={17} /></span><strong>{snapshot ? scope.integrated.length : "—"}</strong><span>已集成卡片</span></div>
                   <div><span className="metric-icon active"><Activity size={17} /></span><strong>{snapshot ? scope.held.length : "—"}</strong><span>进行中</span></div>
                   <div><span className="metric-icon declarations"><Code2 size={17} /></span><strong>{snapshot ? scope.declarations : "—"}</strong><span>源码声明</span></div>
                   <div><span className="metric-icon modules"><GitBranch size={17} /></span><strong>{snapshot ? scope.modules.length : "—"}</strong><span>Lean 模块</span></div>
                 </div>
                 {error && <div className="notice error-notice">{error} <button type="button" onClick={() => void refresh(true)}>重试</button></div>}
                 <section className="graph-section">
                   <div className="graph-controls">
                     <div className="graph-control-field">
                       <span>视图</span>
                       <VlSelect
                         size="sm"
                         ariaLabel="图表类型"
                         value={mode}
                         options={[
                           { value: "tasks", label: "任务依赖 DAG" },
                           { value: "modules", label: "Lean 模块" },
                         ]}
                         onChange={v => changeMode(v as Mode)}
                       />
                     </div>
                     {mode === "tasks" && (
                       <div className="graph-control-field">
                         <span>分组</span>
                         <VlSelect
                           size="sm"
                           ariaLabel="分组筛选"
                           value={group}
                           options={[
                             { value: "all", label: "全部卡片" },
                             ...families.map(letter => ({ value: letter, label: groupNames[letter] || `分组 ${letter}` })),
                           ]}
                           onChange={setGroup}
                         />
                       </div>
                     )}
                   </div>
                   <div className="graph-toolbar">
                     <div className="graph-title"><Network size={17} /><strong>{mode === "tasks" ? "任务依赖 DAG" : "模块依赖图"}</strong><span>{graph.nodes.length} 节点</span></div>
                     <div className="graph-actions">
                       <label className="search">
                         <Search size={15} />
                         <input aria-label="搜索节点或命题" maxLength={200} placeholder="搜索节点、声明…" value={query} onChange={e => setQuery(e.target.value)} />
                         {query && <button onClick={() => setQuery("")} aria-label="清除搜索"><X size={12} /></button>}
                       </label>
                       <VlSelect
                         size="sm"
                         ariaLabel="筛选节点状态"
                         value={statusFilter}
                         options={[
                           { value: "all", label: "全部状态" },
                           ...Object.entries(statusNames).map(([value, label]) => ({ value, label })),
                         ]}
                         onChange={setStatusFilter}
                       />
                       <button className="icon-button" onClick={() => setExpanded(!expanded)} aria-label={expanded ? "退出专注模式" : "专注模式"} title="专注模式"><Maximize2 size={16} /></button>
                     </div>
                   </div>
                   <div className="graph-canvas">
                     <ViewBoundary label="依赖图">
                       <Suspense fallback={<div className="loading-state" role="status">正在载入依赖图…</div>}>
                         <GraphView
                           loading={!snapshot}
                           graphKey={`${selectedProjectId}:${mode}:${group}`}
                           nodes={graph.nodes}
                           edges={graph.edges}
                           selectedId={selection}
                           onSelect={id => { setSelection(id); setDocument(undefined); }}
                           query={query}
                           statusFilter={statusFilter}
                         />
                       </Suspense>
                     </ViewBoundary>
                   </div>
                   <div className="graph-footer">
                     <div className="legend">
                       {["completed", "active", "ready", "pending_approval", "needs_human_review", "rolled_back"].map(status => (
                         <span key={status}><i className={`legend-${status}`} />{statusNames[status]}</span>
                       ))}
                     </div>
                     <span>拖动平移 · 滚轮缩放 · 点击查看 Targets / Notes / Feedback</span>
                   </div>
                 </section>
                 <section className="activity-strip">
                   <div className="activity-heading"><span className="pulse-dot" /><strong>正在推进</strong><span>{active.length} 个活跃任务</span></div>
                   <div className="active-tasks">
                     {active.length ? active.map(item => (
                       <button key={item.id} onClick={() => selectNode(item.id)}>
                         <span>{item.id}</span>{item.title}<HolderNames task={item.id} sessions={snapshot?.sessions || []} /><ArrowUpRight size={13} />
                       </button>
                     )) : <span className="muted">当前没有活跃会话。</span>}
                   </div>
                 </section>
                 <footer className="page-footer"><span>固定项目结构：Specs / Targets / Impl / notes · 每张卡锁定目标与公理边界。</span></footer>
               </>
             )}
          </main>
          {(node || module || document) && (
            <aside className={`inspector ${document ? "reading" : ""}`}>
              <div className="inspector-header">
                <button className="inspector-back" onClick={() => document ? setDocument(undefined) : setSelection(undefined)}>
                  <ArrowLeft size={15} />{document ? "返回节点" : "收起详情"}
                </button>
                <button className="icon-button" onClick={() => { setDocument(undefined); setSelection(undefined); }} aria-label="关闭详情"><X size={17} /></button>
              </div>
              {details.error && !document && <p className="notice" role="alert">{details.error}</p>}
              {details.loading && !document && <p className="notice" role="status">正在读取完整 Lean 声明…</p>}
              {document ? (
                <ViewBoundary label="阅读器">
                  <Suspense fallback={<div className="doc-message" role="status">正在载入阅读器…</div>}>
                    <DocumentViewer
                      key={`${selectedProjectId}:${document.path}:${document.line || 0}`}
                      projectId={snapshot?.project.id || selectedProjectId || undefined}
                      path={document.path}
                      line={document.line}
                      declarationLinks={declarationLinks}
                      onClose={() => setDocument(undefined)}
                      onNavigate={(path, line) => openDoc({ path, line })}
                    />
                  </Suspense>
                </ViewBoundary>
              ) : node ? (
                <NodeDetails
                  node={node}
                  modules={details.modules}
                  sessions={snapshot?.sessions || []}
                  projectId={snapshot?.project.id || selectedProjectId || undefined}
                  user={user}
                  onOpen={openDoc}
                  onSelect={selectNode}
                  onApproved={() => void refresh(true)}
                />
              ) : module ? (
                <ModuleDetails
                  module={details.modules.find(item => item.id === module.id) || module}
                  onOpen={openDoc}
                  onSelect={selectNode}
                />
              ) : null}
            </aside>
          )}
        </div>
      </div>
      <AuthModal open={authOpen} user={user} onClose={() => setAuthOpen(false)} onSuccess={() => { setAuthVersion(v => v + 1); void loadUser(); void refresh(true); }} />
      <WorkspaceModal open={workspaceOpen} user={user} onClose={() => setWorkspaceOpen(false)} onUserUpdated={() => void loadUser()} />
    </>
  );
}
