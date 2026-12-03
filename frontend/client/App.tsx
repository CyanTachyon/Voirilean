import { Component, type ReactNode, lazy, Suspense, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { Activity, ArrowLeft, ArrowUpRight, BookOpen, Check, ChevronRight, Code2, Download, FileText, GitBranch, LogIn, LogOut, Maximize2, Network, RefreshCw, Search, ShieldCheck, User as UserIcon, X } from "lucide-react";
import type { Snapshot, ProgressNode, LeanModule, SessionSummary } from "./schema";
import type { GraphItem, GraphLink } from "./GraphView";
const GraphView = lazy(() => import("./GraphView").then(module => ({ default: module.GraphView })));
const DocumentViewer = lazy(() => import("./DocumentViewer").then(module => ({ default: module.DocumentViewer })));
import { projectScope, type ViewScope } from "./scope";
import { apiFetch, apiFetchWithHeaders, getToken, setToken, sseEventsUrl, type UserProfile } from "./api";

import { HolderNames, TaskHolders } from "./TaskHolders";
import { Leaderboard } from "./Leaderboard";
import { OperationsPanel, claimedTasks } from "./OperationsPanel";
import { pages, currentPage, pageURL, ServerMonitor, type Page } from "./DashboardPages";
import { QueueMetrics } from "./QueueMetrics";
import { AuthModal } from "./AuthModal";
import { WorkspaceModal } from "./WorkspaceModal";
import { WorkerManager } from "./WorkerManager";
import { AdminPanel } from "./AdminPanel";
import "./dashboard-pages.css";

class ViewBoundary extends Component<{ label: string; children: ReactNode }, { failed: boolean }> {
  override state = { failed: false };
  static getDerivedStateFromError() { return { failed: true }; }
  override render() {
    if (this.state.failed) return <div className="notice view-load-error" role="alert">
      <p>{this.props.label}暂时无法载入。其他看板内容仍可使用。</p>
      <button type="button" onClick={() => window.location.reload()}>重新加载整个看板</button>
    </div>;
    return this.props.children;
  }
}

type Mode = "roadmap" | "tasks" | "modules";
type DocumentTarget = { path: string; line?: number };
const statusNames: Record<string, string> = { completed: "已集成", active: "已领取", ready: "依赖就绪", blocked: "等待依赖", planned: "规划中", partial: "部分完成", design: "设计完成", error: "需处理" };
const groupNames: Record<string, string> = { P: "多项式模型", F: "形式乘积", G: "图与算子", M: "Moyal 示例", A: "分次代数", H: "Hochschild", K: "HKR", L: "L∞ 理论", W: "图权重", Q: "局部量子化", C: "配置空间", X: "整体化", E: "规范等价", O: "扩展专题" };
const displayId = (id: string) => id.replace(/^phase:/, "");
const shortPath = (path: string) => path.split("/").at(-1) || path;
function formatTime(value?: string) { return value ? new Date(value).toLocaleTimeString("zh-CN", { hour12: false }) : "—"; }

export function useSnapshot(enabled = true) {
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [connection, setConnection] = useState<"connecting" | "live" | "offline">("connecting");
  const [error, setError] = useState("");
  const etag = useRef<string | undefined>(undefined);
  const currentRevision = useRef<string | undefined>(undefined);
  const desiredRevision = useRef<string | undefined>(undefined);
  const pending = useRef(false);
  const connected = useRef(false);
  const retry = useRef(true);
  const again = useRef(false);
  const refresh = useCallback(async (): Promise<void> => {
    if (pending.current) { again.current = true; return; }
    pending.current = true;
    const desiredAtStart = desiredRevision.current;
    try {
      const res = await apiFetchWithHeaders<Snapshot>("/api/snapshot?view=overview", {
        cache: "no-store",
        signal: AbortSignal.timeout(60000),
        headers: etag.current ? { "If-None-Match": etag.current } : {},
      });
      if (res.status === 304) { retry.current = false; setError(""); return; }
      const data = res.data!;
      etag.current = res.headers.get("ETag") || '"' + data.fingerprint + '"';
      currentRevision.current = data.fingerprint;
      retry.current = false; setSnapshot(data); setError("");
    } catch (cause) { retry.current = true; setError(cause instanceof Error ? cause.message : String(cause)); }
    finally {
      pending.current = false;
      if (again.current || (!retry.current && desiredRevision.current && desiredRevision.current !== currentRevision.current && desiredRevision.current !== desiredAtStart)) {
        again.current = false; void refresh();
      }
    }
  }, []);
  useEffect(() => {
    if (!enabled) return;
    if (!pending.current) void refresh();
    const source = new EventSource(sseEventsUrl("/api/events?updates=revision"));
    source.onopen = () => { connected.current = true; setConnection("live"); };
    source.addEventListener("revision", (event) => {
      try {
        const value = JSON.parse((event as MessageEvent).data);
        desiredRevision.current = value.revision;
        if (currentRevision.current !== value.revision && !pending.current) void refresh();
      } catch { refresh(); }
    });
    source.addEventListener("snapshot", (event) => { try { setSnapshot(JSON.parse((event as MessageEvent).data)); setError(""); setConnection("live"); } catch {} });
    source.onerror = () => { connected.current = false; setConnection("offline"); };
    const timer = setInterval(() => { if (!connected.current || retry.current) refresh(); }, 15000);
    return () => { clearInterval(timer); source.close(); };
  }, [refresh, enabled]);
  return { snapshot, connection, error, refresh };
}

function useDetails(snapshot: Snapshot | null, selected?: ProgressNode | LeanModule) {
  const cache = useRef(new Map<string, LeanModule>());
  const [loaded, setLoaded] = useState<LeanModule[]>([]);
  const [fullNode, setFullNode] = useState<{ revision: string; node: ProgressNode }>();
  const [error, setError] = useState("");
  const task = selected && !("declarations" in selected) ? selected : undefined;
  const ids = selected ? "declarations" in selected ? [selected.id] : selected.modules : [];
  const targets = (snapshot?.modules || []).filter(module => ids.includes(module.id));
  const key = [task?.id, task ? snapshot?.fingerprint : "", ...targets.map(module => module.id + ":" + (module.sourceFingerprint || snapshot?.fingerprint))].join("|");
  useEffect(() => {
    const controller = new AbortController();
    setError("");
    const load = async () => {
      try {
        const requestNode = async () => {
          if (!task || !snapshot || !task.review || task.review.length < 360) return;
          const value = await apiFetch<{ revision: string; node: ProgressNode }>("/api/task?id=" + encodeURIComponent(task.id), { signal: controller.signal });
          if (value.revision !== snapshot.fingerprint || value.node?.id !== task.id) throw new Error("项目正在更新，稍后重新选择节点");
          if (!controller.signal.aborted) setFullNode(value);
        };
        const modules = await Promise.all(targets.map(async module => {
          const cacheKey = module.id + ":" + (module.sourceFingerprint || snapshot?.fingerprint);
          const cached = cache.current.get(cacheKey);
          if (cached) return cached;
          if (!module.declarationIndex) return module;
          const value = await apiFetch<LeanModule>("/api/module?id=" + encodeURIComponent(module.id), { signal: controller.signal });
          if (value.id !== module.id || !Array.isArray(value.declarations)) throw new Error("声明接口返回无效数据");
          if (module.sourceFingerprint && value.sourceFingerprint !== module.sourceFingerprint) throw new Error("源码正在更新，稍后重新选择节点");
          if (cache.current.size >= 32) cache.current.delete(cache.current.keys().next().value!);
          cache.current.set(cacheKey, value);
          return value;
        }));
        if (!controller.signal.aborted) setLoaded(modules);
        await requestNode();
      } catch (cause) { if (!controller.signal.aborted) setError(String(cause)); }
    };
    void load();
    return () => controller.abort();
  }, [key]);
  const modules = (snapshot?.modules || []).map(module => {
    const cached = loaded.find(value => value.id === module.id && (!module.sourceFingerprint || value.sourceFingerprint === module.sourceFingerprint));
    // Only declarations are cached by source content. Registry ownership and
    // all other metadata always come from the current consistent snapshot.
    return cached ? { ...module, declarations: cached.declarations } : module;
  });
  return { modules, node: fullNode && fullNode.revision === snapshot?.fingerprint && fullNode?.node.id === task?.id ? fullNode.node : task, error,
    loading: !error && targets.some(module => module.declarationIndex && !modules.find(value => value.id === module.id)?.declarations.length && (module.declarationCount || 0) > 0) };
}

function Status({ value }: { value: string }) { return <span className={`status-pill status-${value}`}><i />{statusNames[value] || value}</span>; }
function FileLink({ path, label, onOpen, line }: { path: string; label?: string; onOpen: (doc: DocumentTarget) => void; line?: number }) {
  return <button className="file-link" onClick={() => onOpen({ path, line })}><FileText size={15} /><span>{label || shortPath(path)}</span><ArrowUpRight size={14} /></button>;
}

function NodeDetails({ node, modules, sessions, onOpen, onSelect }: { node: ProgressNode; modules: LeanModule[]; sessions: SessionSummary[]; onOpen: (doc: DocumentTarget) => void; onSelect: (id: string) => void }) {
  const nodeModules = modules.filter(module => node.modules.includes(module.id) || module.taskIds.includes(node.id));
  const declarations = nodeModules.flatMap(module => module.declarations.map(declaration => ({ ...declaration, path: module.path })));
  return <div className="detail-body">
    <div className="detail-kicker">{node.kind === "milestone" ? "路线里程碑" : node.evidence.includes("deferred_horizon") ? "未登记远期合同" : "形式化任务"} <span>{displayId(node.id)}</span></div>
    <h2>{node.title}</h2><div className="detail-status"><Status value={node.status} />{node.campaign && <span className="campaign-tag">{node.campaign} 攻坚{node.priority !== undefined ? ` · 优先级 ${node.priority}` : ""}</span>}</div>
    <div className="detail-scope"><ShieldCheck size={17} /><div className="detail-scope-content"><p>{node.scope ? node.scope.slice(0, 420) + (node.scope.length > 420 ? "…" : "") : "具体数学目标与假设以任务卡和 Lean 声明为准。"}</p>{node.scope.length > 420 && <details><summary>展开完整目标与假设</summary><p>{node.scope}</p></details>}</div></div>
    {node.kind === "task" && !node.evidence.includes("deferred_horizon") && <TaskHolders task={node.id} sessions={sessions} />}
    {node.dependsOn.length > 0 && <section><h3>前置依赖 <span>{node.dependsOn.length}</span></h3><div className="dependency-chips">{node.dependsOn.map(id => <button key={id} onClick={() => onSelect(id)}>{displayId(id)}<ChevronRight size={12} /></button>)}</div></section>}
    {node.children.length > 0 && <section><h3>已拆分任务 <span>{node.children.length}</span></h3><div className="dependency-chips">{node.children.map(id => <button key={id} onClick={() => onSelect(id)}>{displayId(id)}<ChevronRight size={12} /></button>)}</div><p className="muted small">子任务点亮不代表整个里程碑已完成。</p></section>}
    <section><h3><BookOpen size={15} /> 数学内容</h3>
      {node.card && <FileLink path={node.card} label={node.evidence.includes("deferred_horizon") ? "远期计划 · 冻结门与必要验收" : "任务卡 · 目标与证明范围"} onOpen={onOpen} />}
      {node.notes.map(path => <FileLink key={path} path={path} label={`${shortPath(path)} · LaTeX 笔记`} onOpen={onOpen} />)}
      {!node.card && node.notes.length === 0 && <FileLink path="docs/ROADMAP.md" label="形式化路线与验收目标" onOpen={onOpen} />}
    </section>
    <section><h3><Code2 size={15} /> Lean 声明 <span>{declarations.length}</span></h3>
      {declarations.length === 0 ? <p className="muted small">当前没有已集成的声明索引。规划或设计内容不会计作证明。</p> : <div className="declarations">{declarations.map((declaration, index) => <button key={`${declaration.path}:${declaration.line}:${index}`} className="declaration" onClick={() => onOpen({ path: declaration.path, line: declaration.line })}><span className={`decl-kind decl-${declaration.kind}`}>{declaration.kind}</span><strong title={declaration.name}>{declaration.shortName}</strong><code>{declaration.context?.length ? declaration.context.join("\n") + "\n" : ""}{declaration.signature}</code><span className="decl-location">{shortPath(declaration.path)}:{declaration.line}<ArrowUpRight size={12} /></span></button>)}</div>}
    </section>
    {node.validation && <section className="evidence-section"><h3><ShieldCheck size={15} /> 集成验收</h3><div className="evidence-row"><span>全项目验收</span><strong>{node.validation.exitCode === 0 ? "通过" : node.validation.exitCode === null ? "未记录" : "未通过"}</strong></div><div className="evidence-row"><span>记录时间</span><span>{node.validation.checkedAt ? new Date(node.validation.checkedAt).toLocaleString("zh-CN", { hour12: false }) : "详见结果记录"}</span></div>{node.resultPath && <FileLink path={node.resultPath} label="验收记录与数学签名 review" onOpen={onOpen} />}</section>}
    {node.review && <section><h3>范围审查</h3><p className="review-excerpt">{node.review.slice(0, 360)}{node.review.length > 360 ? "…" : ""}</p>{node.review.length > 360 && <details><summary>完整范围审查</summary><p className="review-excerpt">{node.review}</p></details>}</section>}
  </div>;
}

function ModuleDetails({ module, onOpen, onSelect }: { module: LeanModule; onOpen: (doc: DocumentTarget) => void; onSelect: (id: string) => void }) {
  return <div className="detail-body"><div className="detail-kicker">LEAN 模块 <span>{module.declarations.length} 声明</span></div><h2 className="module-heading">{module.id.replace("DeformationQuantization.", "")}</h2><FileLink path={module.path} label="打开完整 Lean 源码" onOpen={onOpen} />
    <section><h3>归属任务</h3><div className="dependency-chips">{module.taskIds.map(id => <button key={id} onClick={() => onSelect(id)}>{displayId(id)}<ChevronRight size={12} /></button>)}</div></section>
    <section><h3>声明</h3><div className="declarations">{module.declarations.map((declaration, index) => <button key={`${declaration.line}:${index}`} className="declaration" onClick={() => onOpen({ path: module.path, line: declaration.line })}><span className="decl-kind">{declaration.kind}</span><strong>{declaration.shortName}</strong><code>{declaration.context?.length ? declaration.context.join("\n") + "\n" : ""}{declaration.signature}</code><span className="decl-location">第 {declaration.line} 行<ArrowUpRight size={12} /></span></button>)}</div></section></div>;
}


export default function App() {
  const [page,setPage]=useState<Page>(currentPage);
  const [user, setUser] = useState<UserProfile | null>(null);
  const [authOpen, setAuthOpen] = useState(false);
  const [workspaceOpen, setWorkspaceOpen] = useState(false);

  const loadUser = useCallback(async () => {
    if (!getToken()) {
      setUser(null);
      return;
    }
    try {
      const me = await apiFetch<UserProfile>("/api/user/me");
      setUser(me);
    } catch {
      setUser(null);
    }
  }, []);

  useEffect(() => {
    void loadUser();
  }, [loadUser]);

  useLayoutEffect(() => {
    if (page !== "operations") return;
    const root = window.document.documentElement;
    root.classList.add("operations-viewport");
    return () => { root.classList.remove("operations-viewport"); };
  }, [page]);
  const needsProject=page==="project" || page==="people" || page==="operations";
  const { snapshot, connection, error, refresh } = useSnapshot(needsProject);
  const [leaderboardRefresh, setLeaderboardRefresh] = useState(0);
  const refreshPage = () => {
    if (page === "people") setLeaderboardRefresh(n => n + 1);
    void refresh();
    void loadUser();
  };
  const visiblePages = useMemo(() => pages.filter(item => {
    if (item.id === "workers") return !!user;
    if (item.id === "admin") return user?.permission === "ADMIN";
    return true;
  }), [user]);
  const [mode, setMode] = useState<Mode>("roadmap");

  const [viewScope, setViewScope] = useState<ViewScope>("all");
  const [query, setQuery] = useState(""); const [statusFilter, setStatusFilter] = useState("all");
  const [group, setGroup] = useState("all"); const [selection, setSelection] = useState<string>();
  const [document, setDocument] = useState<DocumentTarget>(); const [expanded, setExpanded] = useState(false);
  const campaign = snapshot?.campaign;
  useEffect(() => {
    if (!campaign && viewScope === "campaign") setViewScope("all");
  }, [campaign, viewScope]);
  const scope = useMemo(() => projectScope(snapshot, viewScope), [snapshot, viewScope]);
  const focusedView = scope.focused;
  const { campaignTaskIds, campaignPhaseIds } = scope;
  const declarationLinks = useMemo(() => snapshot?.modules.flatMap(module => (module.declarationIndex || module.declarations).map(declaration => ({ name: declaration.name, path: module.path, line: declaration.line }))) || [], [snapshot?.modules]);
  const node = snapshot?.nodes.find(item => item.id === selection);
  const module = snapshot?.modules.find(item => item.id === selection);
  const details = useDetails(snapshot, node || module);
  const [moduleMatches, setModuleMatches] = useState<string[]>([]);
  useEffect(() => {
    setModuleMatches([]);
    if (!query.trim() || !snapshot?.modules.some(module => module.declarationIndex)) return;
    const controller = new AbortController();
    const timer = setTimeout(async () => {
      try {
        const value = await apiFetch<{ revision: string; ids: string[] }>("/api/module-search?q=" + encodeURIComponent(query.trim().slice(0, 200)), { signal: controller.signal });
        if (!controller.signal.aborted && value.revision === snapshot.fingerprint && Array.isArray(value.ids)) setModuleMatches(value.ids);
      } catch { /* Local declaration names remain searchable while reconnecting. */ }
    }, 180);
    return () => { clearTimeout(timer); controller.abort(); };
  }, [mode, query, snapshot?.fingerprint]);
  const tasks = scope.tasks;
  const milestones = scope.milestones;
  const graph = useMemo(() => {
    if (!snapshot || page !== "project") return { nodes: [] as GraphItem[], edges: [] as GraphLink[] };
    const byTask = new Map(snapshot.nodes.map(item => [item.id, item]));
    if (mode === "modules") {
      const nodes = scope.modules.filter(item=>group==="all" || item.taskIds.some(id=>id.startsWith(group)) || scope.tasks.some(task=>task.id.startsWith(group)&&task.modules.includes(item.id))).map(item => {
        const owners = item.taskIds.map(id => byTask.get(id)).filter((owner): owner is ProgressNode => !!owner);
        // Existing source remains integrated when another card plans future work.
        // A real outstanding contract on its owning card must stay visible.
        const status = owners.some(owner => owner.status === "partial") ? "partial" : owners.some(owner => owner.status === "completed") ? "completed" : owners.find(owner => ["error", "active", "design", "ready"].includes(owner.status))?.status || "planned";
        return { id: item.id, title: item.id.replace("DeformationQuantization.", ""), status: status as GraphItem["status"], searchText: (item.declarationIndex || item.declarations).map(d => d.name + ("signature" in d ? " " + d.signature : "")).join(" ") + (moduleMatches.includes(item.id) ? " " + query : ""), kind: "module", group: item.id.split(".")[1], subtitle: `${item.declarationCount ?? item.declarations.length} 个声明`, campaign: item.taskIds.some(id => campaignTaskIds.has(id)) || scope.tasks.some(task => campaignTaskIds.has(task.id) && task.modules.includes(item.id)), campaignLabel: campaign?.id };
      });
      const ids = new Set(nodes.map(item => item.id));
      const edges = snapshot.modules.flatMap(item => item.imports.map(dep => ({ source: dep, target: item.id, kind: "dependency" }))).filter(edge => ids.has(edge.source) && ids.has(edge.target));
      return { nodes, edges };
    }
    const items = (mode === "roadmap" ? scope.milestones : scope.tasks).filter(item => group === "all" || displayId(item.id).startsWith(group));
    const ids = new Set(items.map(item => item.id));
    return { nodes: items.map(item => {
      const children = item.children.filter(id => !focusedView || campaignTaskIds.has(id));
      return { id: item.id, title: item.title, searchText: item.modules.flatMap(id => { const module = snapshot.modules.find(m => m.id === id); return (module?.declarationIndex || module?.declarations || []).map(d => d.name + ("signature" in d ? " " + d.signature : "")); }).join(" ") + (item.modules.some(id => moduleMatches.includes(id)) ? " " + query : ""), status: item.status as GraphItem["status"], kind: item.kind, group: item.group, campaign: item.kind === "milestone" ? campaignPhaseIds.has(item.id) : campaignTaskIds.has(item.id), campaignLabel: campaign?.id, subtitle: item.kind === "milestone" && children.length ? `${children.filter(id => ["completed", "design"].includes(byTask.get(id)?.status || "")).length} / ${children.length} 已集成子任务` : (item.modules.length ? `${item.modules.length} 个 Lean 模块` : undefined) };
    }), edges: snapshot.edges.filter(edge => edge.kind === "dependency" && ids.has(edge.source) && ids.has(edge.target)) };
  }, [page, snapshot, mode, group, scope, focusedView, campaign, campaignTaskIds, campaignPhaseIds, moduleMatches, query]);
  const active = scope.held;
  const outsideClaims = claimedTasks(snapshot).filter(item => focusedView && !campaignTaskIds.has(item.id));
  const families = Array.from(new Set((mode === "roadmap" ? milestones : tasks).filter(item => !focusedView || (mode === "roadmap" ? campaignPhaseIds : campaignTaskIds).has(item.id)).map(item => displayId(item.id)[0]))).sort();
  const mainRef=useRef<HTMLElement>(null);
  const resetPage=useCallback((next:Page)=>{
    setPage(next);setSelection(undefined);setDocument(undefined);setExpanded(false);
    mainRef.current?.scrollTo?.(0,0);
  },[]);
  const navigate=useCallback((next:Page)=>{
    history.pushState(null,"",pageURL(next));resetPage(next);
  },[resetPage]);
  useEffect(()=>{
    const back=()=>resetPage(currentPage());
    window.addEventListener("popstate",back);return ()=>window.removeEventListener("popstate",back);
  },[resetPage]);
  const selectNode = useCallback((id: string) => {
    if (page !== "project") {
      history.pushState(null,"","/?task="+encodeURIComponent(id));resetPage("project");
    }
    const selected = snapshot?.nodes.find(n => n.id === id);
    if (selected?.kind === "task") setMode("tasks");
    if (selected?.kind === "milestone") setMode("roadmap");
    if (focusedView && selected && !(selected.kind === "milestone" ? campaignPhaseIds : campaignTaskIds).has(id)) setViewScope("all");
    setGroup("all"); setStatusFilter("all"); setQuery(""); setSelection(id); setDocument(undefined);
  }, [page, resetPage, snapshot, focusedView, campaignTaskIds, campaignPhaseIds]);
  useEffect(() => {
    const requested = new URLSearchParams(location.search).get("task");
    if (page==="project" && requested && snapshot?.nodes.some(item => item.id === requested)) selectNode(requested);
  }, [snapshot?.project.head, page]);
  const changeMode = (next: Mode) => { setMode(next); setSelection(undefined); setDocument(undefined); setGroup("all"); setStatusFilter("all"); };
  const changeScope = (next: ViewScope) => { setViewScope(next); setGroup("all"); setStatusFilter("all"); setQuery(""); setSelection(undefined); setDocument(undefined); };
  const openDoc = (target: DocumentTarget) => setDocument(target);

  return <><div className={`app ${expanded ? "graph-expanded" : ""}`}>
    <header className="topbar"><a className="brand" href="/" aria-label="Voirilean 形式化协作观测台"><span className="brand-mark"><Network size={25} strokeWidth={1.3} /></span><div><span className="eyebrow">FORMALIZATION COLLABORATION PLATFORM</span><strong>Voirilean<span> / {snapshot?.project.name || "协作观测台"}</span></strong></div></a><div className="topbar-right">{(page==="project"||page==="people")&&<><span className={`live-indicator ${connection}`}><i />{connection === "live" ? "实时连接" : connection === "offline" ? "重新连接中" : "正在连接"}</span><span className="update-time">{formatTime(snapshot?.generatedAt)}</span><button className="icon-button" onClick={refreshPage} title="立即刷新" aria-label="立即刷新"><RefreshCw size={16} /></button></>}{user ? (<><button type="button" className="topbar-btn" onClick={() => setWorkspaceOpen(true)}><Download size={14} /><span>工作区</span></button><button type="button" className="topbar-btn" onClick={() => setAuthOpen(true)}><UserIcon size={14} /><span>{user.username} ({user.permission})</span></button><button type="button" className="icon-button" title="退出登录" aria-label="退出登录" onClick={() => { setToken(null); setUser(null); }}><LogOut size={15} /></button></>) : (<button type="button" className="topbar-btn primary" onClick={() => setAuthOpen(true)}><LogIn size={14} /><span>登录 / 注册</span></button>)}</div></header>
    <div className="workspace">
      <aside className="sidebar"><nav aria-label="主导航">{visiblePages.map(item=><a key={item.id} href={pageURL(item.id)} aria-label={item.title} title={item.title} aria-current={page===item.id?"page":undefined} className={"nav-item "+(page===item.id?"selected":"")} onClick={e=>{if(!e.metaKey&&!e.ctrlKey&&!e.altKey&&!e.shiftKey&&e.button===0){e.preventDefault();navigate(item.id);}}}><item.icon size={18}/><span>{item.title}</span></a>)}</nav>
        <div className="sidebar-bottom"><div className="proof-boundary"><ShieldCheck size={17} /><span>每一步，都有证明边界</span></div><button onClick={() => openDoc({ path: campaign?.document || "docs/README.md" })}>项目说明<ArrowUpRight size={13} /></button><span className="toolchain">{snapshot?.project.leanToolchain || "固定 Lean 工具链"}</span></div>
      </aside>
      <main className="main-panel" ref={mainRef} data-page={page}>
        {page==="workers" ? <WorkerManager user={user} /> : page==="admin" ? <AdminPanel user={user} onRefreshSnapshot={refreshPage} /> : page==="servers" ? <ServerMonitor/> : page==="performance" ? <QueueMetrics/> : page==="operations" ? <OperationsPanel snapshot={snapshot} onSelect={selectNode}/> : page==="people" ? <Leaderboard head={snapshot?.project.head} refreshKey={leaderboardRefresh} onSelect={selectNode} /> : <>
        <div className="project-heading"><h1>项目情况</h1>{campaign && <div className="segment" role="group" aria-label="项目范围"><button aria-pressed={viewScope==="all"} onClick={()=>changeScope("all")}>全部项目</button><button aria-pressed={viewScope==="campaign"} onClick={()=>changeScope("campaign")}>{campaign.id} 攻坚</button></div>}</div>
        <section className={`campaign-panel ${focusedView ? "" : "project-panel"}`} aria-label={`${scope.label}计划与任务池`}>
          <div className="campaign-heading"><div><span className="campaign-eyebrow">{focusedView ? `当前主目标 · ${campaign?.id}` : "整个项目 · 长期任务池"}</span><h2>{focusedView ? campaign?.title : "从代数骨架，到真实权重与整体量子化"}</h2></div><button className="campaign-document" onClick={() => openDoc({ path: focusedView ? campaign!.document : "docs/PROJECT_PLAN.md" })}>{focusedView ? "攻坚计划" : "全项目计划"}<ArrowUpRight size={14} /></button></div>
          <p className="campaign-goal">{focusedView ? campaign?.goal : "按实际依赖推进代数、MC 与规范等价、图算子、配置空间、积分及整体化；任务合同和文献核对决定可实施边界。"}</p>
          <div className="campaign-summary"><span><strong>{scope.pending.length}</strong> 已登记待办</span><span><strong>{scope.dependencyReady.length}</strong> 依赖齐（含已领）</span><span><strong>{scope.ready.length}</strong> 未领候选</span><span><strong>{scope.held.length}</strong> 已领取</span><span><strong>{scope.blocked.length}</strong> 等待依赖</span>{scope.attention.length > 0 && <span><strong>{scope.attention.length}</strong> 需处理</span>}</div>
          <p className="pool-breakdown">未领候选：数学 {scope.readyByKind.mathematics.length} · 设计 {scope.readyByKind.design.length} · 维护 {scope.readyByKind.maintenance.length}{scope.readyByKind.unclassified.length > 0 ? ` · 待分类 ${scope.readyByKind.unclassified.length}` : ""}。依赖就绪仍须通过中央领取的作者、路径与存储准入。</p>
          <div className="campaign-ready"><div className="campaign-row-label">优先未领候选</div><div>{scope.ready.length ? scope.ready.slice(0, 6).map(item => <button key={item.id} onClick={() => selectNode(item.id)}><code>{item.id}</code><span>{item.title}</span><ArrowUpRight size={12} /></button>) : <span className="campaign-empty">当前范围没有未领候选；查看已领取任务和实际依赖。</span>}{scope.ready.length > 6 && <button className="campaign-ready-more" onClick={() => { setMode("tasks"); setGroup("all"); setStatusFilter("ready"); setQuery(""); setSelection(undefined); setDocument(undefined); }}>查看全部 {scope.ready.length} 张<ChevronRight size={12} /></button>}</div></div>
          {focusedView && campaign && campaign.gates.length > 0 && <details className="campaign-gates"><summary>决策门 <span>{campaign.gates.filter(gate => gate.status === "design-complete").length} / {campaign.gates.length} 已有设计</span></summary><div>{campaign.gates.map(gate => <article key={gate.id}><div><strong>{gate.title}</strong><span className={`gate-status ${gate.status}`}>{gate.status === "design-complete" ? "设计完成" : "待决策"}</span></div><p>{gate.description}</p><div className="gate-tasks">{gate.task_ids.map(id => <button key={id} onClick={() => selectNode(id)}>{id}<ChevronRight size={11} /></button>)}</div></article>)}</div></details>}
          <p className="campaign-boundary campaign-goal">{scope.label}：历史集成 {scope.integrated.length} 张，其中设计 {scope.integratedDesigns.length}、维护 {scope.integratedMaintenance.length}；尚缺原合同 {scope.partial.length} 张，未登记远期合同 {scope.horizon.length} 项，其他索引规划 {scope.plannedOther.length} 项。设计与卡数不代表母目标完成。</p>
          {!focusedView && <button className="pool-document" onClick={() => openDoc({ path: "docs/TASK_POOL.md" })}>阅读任务池、分支与依赖边界<ArrowUpRight size={13} /></button>}
        </section>
        {outsideClaims.length > 0 && <div className="claim-notice" role="status"><Activity size={16} /><div><strong>全项目还有 {outsideClaims.length} 张领取中的任务</strong><span>当前仅展示 {scope.label}；点击任务即可查看。</span></div><div className="claim-notice-links">{outsideClaims.map(item => <button key={item.id} onClick={() => selectNode(item.id)}>{item.id}<ArrowUpRight size={12} /></button>)}</div></div>}
        <div className="metric-strip" aria-label={`${scope.label}统计`}><div><span className="metric-icon complete"><Check size={17} /></span><strong>{snapshot ? scope.integratedMathematics.length : "—"}</strong><span>数学卡已集成</span></div><div><span className="metric-icon active"><Activity size={17} /></span><strong>{snapshot ? scope.held.length : "—"}</strong><span>已领取</span></div><div><span className="metric-icon declarations"><Code2 size={17} /></span><strong>{snapshot ? scope.declarations : "—"}</strong><span>源码声明</span></div><div><span className="metric-icon modules"><GitBranch size={17} /></span><strong>{snapshot ? scope.modules.length : "—"}</strong><span>Lean 模块</span></div></div>
        {error && <div className="notice error-notice">{error} <button onClick={refresh}>重试</button></div>}
        {snapshot?.consistency.state !== "stable" && snapshot && <div className="notice"><RefreshCw size={14} />{snapshot.consistency.message || "正在发布新结果，暂时展示上一份完整快照。"}</div>}
        <section className="graph-section"><div className="graph-controls"><label>图表<select aria-label="图表类型" value={mode} onChange={e=>changeMode(e.target.value as Mode)}><option value="roadmap">全局路线</option><option value="tasks">任务依赖</option><option value="modules">Lean 模块</option></select></label><label>数学方向<select aria-label="数学方向" value={group} onChange={e=>setGroup(e.target.value)}><option value="all">全部方向</option>{families.map(letter=><option key={letter} value={letter}>{groupNames[letter]||letter}</option>)}</select></label></div><div className="graph-toolbar"><div className="graph-title"><Network size={17} /><strong>{mode === "roadmap" ? "形式化蓝图" : mode === "tasks" ? "任务依赖图" : "模块依赖图"}</strong><span>{graph.nodes.length} 节点</span></div><span className="graph-scope">{scope.label}</span><div className="graph-actions"><label className="search"><Search size={15} /><input aria-label="搜索节点或命题" maxLength={200} placeholder="搜索节点、命题…" value={query} onChange={e => setQuery(e.target.value)} />{query && <button onClick={() => setQuery("")} aria-label="清除搜索"><X size={12} /></button>}</label><select aria-label="筛选节点状态" value={statusFilter} onChange={e => setStatusFilter(e.target.value)}><option value="all">全部状态</option>{Object.entries(statusNames).map(([value, label]) => <option key={value} value={value}>{label}</option>)}</select><button className="icon-button" onClick={() => setExpanded(!expanded)} aria-label={expanded ? "退出专注模式" : "专注模式"} title="专注模式"><Maximize2 size={16} /></button></div></div>
          <div className="graph-canvas"><ViewBoundary label="依赖图"><Suspense fallback={<div className="loading-state" role="status">正在载入依赖图…</div>}><GraphView loading={!snapshot} graphKey={`${mode}:${group}:${focusedView ? campaign?.id : "all"}`} nodes={graph.nodes} edges={graph.edges} selectedId={selection} onSelect={id => { setSelection(id); setDocument(undefined); }} query={query} statusFilter={statusFilter} /></Suspense></ViewBoundary></div>
          <div className="graph-footer"><div className="legend">{["completed", "active", "partial", "design", "planned"].map(status => <span key={status}><i className={`legend-${status}`} />{statusNames[status]}</span>)}{campaign && <span><i className="legend-campaign" />{campaign.id} 攻坚</span>}</div><span>拖动平移 · 滚轮缩放 · 点击阅读</span></div>
        </section>
        <section className="activity-strip"><div className="activity-heading"><span className="pulse-dot" /><strong>{`${scope.label}正在推进`}</strong><span>{active.length} 个独立任务</span></div><div className="active-tasks">{active.length ? active.map(item => <button key={item.id} onClick={() => selectNode(item.id)}><span>{item.id}</span>{item.title}<HolderNames task={item.id} sessions={snapshot?.sessions || []} /><ArrowUpRight size={13} /></button>) : <span className="muted">当前没有领取中的{focusedView ? "攻坚" : ""}任务。新会话出现后会自动更新。</span>}</div></section>
        <footer className="page-footer"><span>点亮依据：正式集成记录；设计与条件结果单独标明。</span><button onClick={() => openDoc({ path: "docs/STATUS.md" })}>查看项目状态<ArrowUpRight size={12} /></button></footer>
        </>}
      </main>
      {(node || module || document) && <aside className={`inspector ${document ? "reading" : ""}`}><div className="inspector-header"><button className="inspector-back" onClick={() => document ? setDocument(undefined) : setSelection(undefined)}><ArrowLeft size={15} />{document ? "返回节点" : "收起详情"}</button><button className="icon-button" onClick={() => { setDocument(undefined); setSelection(undefined); }} aria-label="关闭详情"><X size={17} /></button></div>{details.error && !document && <p className="notice" role="alert">{details.error}</p>}{details.loading && !document && <p className="notice" role="status">正在读取完整 Lean 声明…</p>}{document ? <ViewBoundary label="阅读器"><Suspense fallback={<div className="doc-message" role="status">正在载入阅读器…</div>}><DocumentViewer key={`${document.path}:${document.line || 0}`} path={document.path} line={document.line} declarationLinks={declarationLinks} onClose={() => setDocument(undefined)} onNavigate={(path, line) => openDoc({ path, line })} /></Suspense></ViewBoundary> : node ? <NodeDetails node={details.node || node} modules={details.modules} sessions={snapshot?.sessions || []} onOpen={openDoc} onSelect={selectNode} /> : module ? <ModuleDetails module={details.modules.find(item => item.id === module.id) || module} onOpen={openDoc} onSelect={selectNode} /> : null}</aside>}
    </div>
    </div>
    <AuthModal open={authOpen} user={user} onClose={() => setAuthOpen(false)} onSuccess={() => { void loadUser(); void refresh(); }} />
    <WorkspaceModal open={workspaceOpen} user={user} onClose={() => setWorkspaceOpen(false)} onUserUpdated={() => void loadUser()} />
  </>;
}
