import { lazy, Suspense, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { ArrowUpRight, Download, LogIn, LogOut, Network, RefreshCw, ShieldCheck, User as UserIcon } from "lucide-react";
import { apiFetch, getToken, setToken } from "./api";
import { AuthModal } from "./AuthModal";
import { formatTime } from "./format";
import { InspectorPanel, ViewBoundary, type DocumentTarget } from "./InspectorPanel";
import { currentPage, pages, pageURL, parseInitialLocation, replaceQueryParams, type Page } from "./navigation";
import type { GraphMode } from "./ProjectPage";
import type { ProjectListResponse, ProjectSummary, UserProfile } from "./schema";
import { useModuleDetails, useSnapshot } from "./useSnapshot";
import { WorkspaceModal } from "./WorkspaceModal";
import "./dashboard-pages.css";

const ProjectPage = lazy(() => import("./ProjectPage").then(m => ({ default: m.ProjectPage })));
const OperationsPanel = lazy(() => import("./OperationsPanel").then(m => ({ default: m.OperationsPanel })));
const Leaderboard = lazy(() => import("./Leaderboard").then(m => ({ default: m.Leaderboard })));
const ServerMonitor = lazy(() => import("./DashboardPages").then(m => ({ default: m.ServerMonitor })));
const QueueMetrics = lazy(() => import("./QueueMetrics").then(m => ({ default: m.QueueMetrics })));
const WorkerManager = lazy(() => import("./WorkerManager").then(m => ({ default: m.WorkerManager })));
const AdminPanel = lazy(() => import("./AdminPanel").then(m => ({ default: m.AdminPanel })));

export default function App() {
  const [page, setPage] = useState<Page>(currentPage);
  const [user, setUser] = useState<UserProfile | null>(null);
  const [authVersion, setAuthVersion] = useState(0);
  const [authOpen, setAuthOpen] = useState(false);
  const [workspaceOpen, setWorkspaceOpen] = useState(false);

  const initialLoc = useMemo(() => parseInitialLocation(), []);
  const [projects, setProjects] = useState<ProjectSummary[]>([]);
  const [projectsLoaded, setProjectsLoaded] = useState(false);
  const [selectedProjectId, setSelectedProjectId] = useState<string>(initialLoc.projectId);

  const loadProjects = useCallback(async () => {
    try {
      const res = await apiFetch<ProjectListResponse>("/api/projects");
      const list = res.projects || [];
      setProjects(list);
      if (list.length) {
        setSelectedProjectId(prev => (prev && list.some(p => p.id === prev) ? prev : list[0].id));
      }
    } catch {
      // ignore if central is unreachable or private
    } finally {
      setProjectsLoaded(true);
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

  const mainRef = useRef<HTMLElement>(null);
  const [mode, setMode] = useState<GraphMode>("tasks");
  const [query, setQuery] = useState("");
  const [statusFilter, setStatusFilter] = useState("all");
  const [group, setGroup] = useState("all");
  const [selection, setSelection] = useState<string | undefined>(initialLoc.task);
  const [document, setDocument] = useState<DocumentTarget>();
  const [expanded, setExpanded] = useState(false);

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
    const onAuthExpired = () => {
      setUser(null);
      setAuthVersion(v => v + 1);
      setPage(prev => {
        if (prev === "admin" || prev === "workers") {
          history.replaceState(null, "", pageURL("project"));
          return "project";
        }
        return prev;
      });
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

  // Wait for projectsLoaded on cold start when no ?projectId= is in URL to avoid double snapshot fetch.
  const needsProject = page === "project" && (projectsLoaded || Boolean(selectedProjectId));
  const { snapshot, connection, error, refresh } = useSnapshot(needsProject, selectedProjectId || undefined, authVersion);
  const [leaderboardRefresh, setLeaderboardRefresh] = useState(0);

  const refreshPage = useCallback(() => {
    if (page === "people") setLeaderboardRefresh(n => n + 1);
    if (page === "project") void refresh(true);
    void loadProjects();
    void loadUser();
  }, [page, refresh, loadProjects, loadUser]);

  const visiblePages = useMemo(() => pages.filter(item => {
    if (item.id === "workers") return !!user;
    if (item.id === "admin") return user?.permission === "ADMIN";
    return true;
  }), [user]);

  const declarationLinks = useMemo(() => {
    if (!document || !snapshot) return [];
    return snapshot.modules.flatMap(module =>
      (module.declarationIndex || module.declarations).map(d => ({ name: d.name, path: module.path, line: d.line }))
    );
  }, [document, snapshot]);

  const node = snapshot?.nodes.find(item => item.id === selection);
  const module = snapshot?.modules.find(item => item.id === selection);
  const details = useModuleDetails(snapshot, node || module);

  // Sync URL query params on the project view when selectedProjectId or selection changes.
  useEffect(() => {
    if (page !== "project") return;
    replaceQueryParams({
      view: null,
      projectId: selectedProjectId || null,
      task: selection || null,
    });
  }, [page, selectedProjectId, selection]);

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
      history.pushState(null, "", pageURL("project", { projectId: nextProjectId || undefined, task: id }));
      resetPage("project");
    }
    setMode("tasks");
    setGroup("all");
    setStatusFilter("all");
    setQuery("");
    setSelection(id);
    setDocument(undefined);
  }, [page, resetPage, selectedProjectId]);

  const changeMode = (next: GraphMode) => {
    setMode(next);
    setSelection(undefined);
    setDocument(undefined);
    setGroup("all");
    setStatusFilter("all");
  };

  const handleLogout = () => {
    setToken(null);
    setUser(null);
    setAuthVersion(v => v + 1);
    if (page === "admin" || page === "workers") {
      navigate("project");
    }
  };

  const handleAuthSuccess = () => {
    setAuthVersion(v => v + 1);
    void loadUser();
    void loadProjects();
  };

  const pageFallback = <div className="loading-state" role="status">正在载入页面…</div>;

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
                <button type="button" className="icon-button" title="退出登录" aria-label="退出登录" onClick={handleLogout}><LogOut size={15} /></button>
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
                <button type="button" className="project-document" onClick={() => setDocument({ path: "OVERVIEW.md" })}>全项目计划 <ArrowUpRight size={13} /></button>
              )}
              <a href="https://github.com/CyanTachyon/Voirilean" target="_blank" rel="noreferrer">项目说明<ArrowUpRight size={13} /></a>
              <span className="toolchain">{snapshot?.project.leanToolchain || "自动管理 Lean 工具链"}</span>
            </div>
          </aside>
          <main className="main-panel" ref={mainRef} data-page={page}>
            <ViewBoundary label="页面视图" resetKey={page}>
              <Suspense fallback={pageFallback}>
                {page === "workers" ? (
                  <WorkerManager user={user} projects={projects} authVersion={authVersion} />
                ) : page === "admin" ? (
                  <AdminPanel user={user} projects={projects} onRefreshSnapshot={refreshPage} />
                ) : page === "servers" ? (
                  <ServerMonitor authVersion={authVersion} onSelect={selectNode} onNavigate={navigate} />
                ) : page === "performance" ? (
                  <QueueMetrics authVersion={authVersion} onSelect={selectNode} onNavigate={navigate} />
                ) : page === "operations" ? (
                  <OperationsPanel
                    projects={projects}
                    user={user}
                    authVersion={authVersion}
                    onSelect={(cardCode, projId) => selectNode(cardCode, projId)}
                    onNavigate={navigate}
                  />
                ) : page === "people" ? (
                  <Leaderboard
                    projects={projects}
                    refreshKey={leaderboardRefresh}
                    authVersion={authVersion}
                    onSelect={(cardCode, projId) => selectNode(cardCode, projId)}
                  />
                ) : (
                  <ProjectPage
                    projects={projects}
                    selectedProjectId={selectedProjectId}
                    snapshot={snapshot}
                    error={error}
                    selection={selection}
                    mode={mode}
                    group={group}
                    statusFilter={statusFilter}
                    query={query}
                    expanded={expanded}
                    onSelectProject={nextId => {
                      setSelectedProjectId(nextId);
                      setSelection(undefined);
                      setDocument(undefined);
                      setGroup("all");
                      setStatusFilter("all");
                      setQuery("");
                    }}
                    onChangeMode={changeMode}
                    onChangeGroup={setGroup}
                    onChangeStatusFilter={setStatusFilter}
                    onChangeQuery={setQuery}
                    onToggleExpanded={() => setExpanded(v => !v)}
                    onSelectNode={id => { setSelection(id); setDocument(undefined); }}
                    onOpenDoc={setDocument}
                    onRetry={() => void refresh(true)}
                  />
                )}
              </Suspense>
            </ViewBoundary>
          </main>
          <InspectorPanel
            projectId={snapshot?.project.id || selectedProjectId || undefined}
            node={node}
            module={module}
            document={document}
            details={details}
            sessions={snapshot?.sessions || []}
            user={user}
            declarationLinks={declarationLinks}
            onOpenDoc={setDocument}
            onCloseDoc={() => setDocument(undefined)}
            onCloseAll={() => { setDocument(undefined); setSelection(undefined); }}
            onSelectNode={id => selectNode(id)}
            onApproved={() => void refresh(true)}
          />
        </div>
      </div>
      <AuthModal open={authOpen} user={user} onClose={() => setAuthOpen(false)} onSuccess={handleAuthSuccess} />
      <WorkspaceModal open={workspaceOpen} user={user} onClose={() => setWorkspaceOpen(false)} onUserUpdated={() => void loadUser()} />
    </>
  );
}
