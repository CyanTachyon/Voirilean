import { lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ArrowUpRight, BookOpen, Check, Download, LogIn, LogOut, MoreHorizontal, Network, RefreshCw, ShieldCheck, User as UserIcon, X } from "lucide-react";
import { ApiError, apiFetch, getToken, setToken } from "./api";
import { AuthModal } from "./AuthModal";
import { acquireBodyScrollLock } from "./browser";
import { hasAnyAdminAccess, isProjectAdmin } from "./domain";
import { formatTime } from "./format";
import { InspectorPanel, ViewBoundary, type DocumentTarget } from "./InspectorPanel";
import { currentPage, MOBILE_PRIMARY_PAGE_IDS, pages, pageURL, parseInitialLocation, replaceQueryParams, type Page } from "./navigation";
import type { ProjectListResponse, ProjectSummary, UserProfile } from "./schema";
import { useModuleDetails, useSnapshot } from "./useSnapshot";
import { WorkspaceModal, type CollaborateTab } from "./WorkspaceModal";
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
  const [workspaceTab, setWorkspaceTab] = useState<CollaborateTab>("workspace");
  const [moreOpen, setMoreOpen] = useState(false);

  const initialLoc = useMemo(() => parseInitialLocation(), []);
  const [projects, setProjects] = useState<ProjectSummary[]>([]);
  const [projectsLoaded, setProjectsLoaded] = useState(false);
  const [selectedProjectId, setSelectedProjectId] = useState<string>(initialLoc.projectId);
  const [adminTargetProjectId, setAdminTargetProjectId] = useState<string | null>(null);

  const loadProjects = useCallback(async () => {
    try {
      const res = await apiFetch<ProjectListResponse>("/api/projects");
      const list = res.projects || [];
      setProjects(list);
      if (list.length) {
        setSelectedProjectId(prev => (prev && list.some(p => p.id === prev) ? prev : list[0].id));
      } else {
        setSelectedProjectId("");
        setSelection(undefined);
      }
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        setProjects([]);
        setSelectedProjectId("");
        setSelection(undefined);
        setDocument(undefined);
      }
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
  const [filterResetKey, setFilterResetKey] = useState(0);
  const [selection, setSelection] = useState<string | undefined>(initialLoc.task);
  const [document, setDocument] = useState<DocumentTarget>();
  const [expanded, setExpanded] = useState(false);

  const resetPage = useCallback((next: Page) => {
    setPage(next);
    setSelection(undefined);
    setDocument(undefined);
    setExpanded(false);
    setMoreOpen(false);
    mainRef.current?.scrollTo?.(0, 0);
    window.scrollTo?.(0, 0);
  }, []);

  useEffect(() => {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") return;
    const mq = window.matchMedia("(min-width: 769px)");
    const syncDesktopScroll = () => {
      if (mq.matches && (window.scrollY !== 0 || window.scrollX !== 0)) {
        window.scrollTo(0, 0);
      }
    };
    syncDesktopScroll();
    mq.addEventListener("change", syncDesktopScroll);
    return () => mq.removeEventListener("change", syncDesktopScroll);
  }, []);

  useEffect(() => {
    if (!moreOpen) return;
    const releaseScroll = acquireBodyScrollLock();
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") setMoreOpen(false);
    };
    window.addEventListener("keydown", onKeyDown);
    return () => {
      releaseScroll();
      window.removeEventListener("keydown", onKeyDown);
    };
  }, [moreOpen]);

  const navigate = useCallback((next: Page, params?: Record<string, string>) => {
    history.pushState(null, "", pageURL(next, params));
    resetPage(next);
  }, [resetPage]);

  const handleAuthCleared = useCallback((usePush: boolean) => {
    setUser(null);
    setDocument(undefined);
    setAuthVersion(v => v + 1);
    void loadProjects();
    setPage(prev => {
      if (prev === "admin" || prev === "workers") {
        const targetUrl = pageURL("project");
        if (usePush) history.pushState(null, "", targetUrl);
        else history.replaceState(null, "", targetUrl);
        return "project";
      }
      return prev;
    });
  }, [loadProjects]);

  useEffect(() => {
    const onAuthExpired = () => handleAuthCleared(false);
    window.addEventListener("voirilean:auth-expired", onAuthExpired);
    return () => window.removeEventListener("voirilean:auth-expired", onAuthExpired);
  }, [handleAuthCleared]);

  // Wait for projectsLoaded on cold start when no ?projectId= is in URL to avoid double snapshot fetch.
  const needsProject = page === "project" && (projectsLoaded || Boolean(selectedProjectId));
  const { snapshot, connection, error, refresh } = useSnapshot(needsProject, selectedProjectId || undefined, authVersion);
  const [leaderboardRefresh, setLeaderboardRefresh] = useState(0);

  const refreshPage = useCallback(() => {
    if (page === "people") setLeaderboardRefresh(n => n + 1);
    if (page === "project") void refresh(true);
    void loadProjects();
    if (page !== "admin") void loadUser();
  }, [page, refresh, loadProjects, loadUser]);

  const visiblePages = useMemo(() => pages.filter(item => {
    if (item.id === "workers") return !!user;
    if (item.id === "admin") return hasAnyAdminAccess(user);
    return true;
  }), [user]);

  useEffect(() => {
    if (page === "admin" && user && !hasAnyAdminAccess(user)) {
      history.replaceState(null, "", pageURL("project"));
      setPage("project");
    }
  }, [page, user]);

  const activePageMeta = useMemo(() => pages.find(item => item.id === page) || pages[0], [page]);
  const mobilePrimaryPages = useMemo(
    () => visiblePages.filter(item => MOBILE_PRIMARY_PAGE_IDS.includes(item.id)),
    [visiblePages],
  );
  const mobileSecondaryPages = useMemo(
    () => visiblePages.filter(item => !MOBILE_PRIMARY_PAGE_IDS.includes(item.id)),
    [visiblePages],
  );
  const isSecondaryPage = mobileSecondaryPages.some(item => item.id === page);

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
    setFilterResetKey(k => k + 1);
    setSelection(id);
    setDocument(undefined);
  }, [page, resetPage, selectedProjectId]);

  const handleLogout = () => {
    setMoreOpen(false);
    setToken(null);
    handleAuthCleared(true);
  };

  const handleProjectCreated = useCallback((created: ProjectSummary) => {
    setProjects(prev => (prev.some(p => p.id === created.id) ? prev.map(p => (p.id === created.id ? created : p)) : [created, ...prev]));
    setSelectedProjectId(prev => prev || created.id);
  }, []);

  const handleAuthSuccess = () => {
    setAuthVersion(v => v + 1);
    void loadUser();
    void loadProjects();
  };

  const pageFallback = <div className="loading-state" role="status">正在载入页面…</div>;

  const connectionLabel = connection === "live" ? "实时连接" : connection === "offline" ? "重新连接中" : "正在连接";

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
            <span className="brand-mark"><Network size={22} strokeWidth={1.4} /></span>
            <div className="brand-text">
              <span className="eyebrow">FORMALIZATION COLLABORATION PLATFORM</span>
              <strong>Voirilean<span className="brand-project"> / {snapshot?.project.title || "协作观测台"}</span></strong>
              <span className="brand-mobile-page">{activePageMeta.title}</span>
            </div>
          </a>
          <div className="topbar-right">
            {page === "project" && (
              <>
                <span className={`live-indicator ${connection}`} title={connectionLabel} aria-label={connectionLabel}>
                  <i />
                  <span className="live-label">{connectionLabel}</span>
                </span>
                <span className="update-time">{formatTime(snapshot?.generatedAt)}</span>
                <button type="button" className="icon-button" onClick={refreshPage} title="立即刷新" aria-label="立即刷新"><RefreshCw size={16} /></button>
              </>
            )}
            {page === "people" && (
              <button type="button" className="icon-button" onClick={refreshPage} title="立即刷新榜单" aria-label="立即刷新榜单"><RefreshCw size={16} /></button>
            )}
            {user ? (
              <>
                <button
                  type="button"
                  className="topbar-btn topbar-collab-btn"
                  aria-label="参与协作"
                  title="参与协作"
                  onClick={() => { setWorkspaceTab("workspace"); setWorkspaceOpen(true); }}
                >
                  <Download size={14} /><span className="topbar-btn-label">参与协作</span>
                </button>
                <button
                  type="button"
                  className="topbar-btn topbar-user-btn"
                  title={`${user.username} (${user.permission})`}
                  onClick={() => setAuthOpen(true)}
                >
                  <UserIcon size={14} />
                  <span className="topbar-user-name">{user.username}</span>
                  <span className="topbar-user-role"> ({user.permission})</span>
                </button>
                <button type="button" className="icon-button topbar-logout-btn" title="退出登录" aria-label="退出登录" onClick={handleLogout}><LogOut size={15} /></button>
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
                <button type="button" className="project-document" data-inspector-trigger="true" onClick={() => setDocument({ path: "OVERVIEW.md" })}>全项目计划 <ArrowUpRight size={13} /></button>
              )}
              <a href="https://github.com/CyanTachyon/Voirilean" target="_blank" rel="noreferrer">项目说明<ArrowUpRight size={13} /></a>
              <span className="toolchain">{snapshot?.project.leanToolchain || "自动管理 Lean 工具链"}</span>
            </div>
          </aside>
          <main className="main-panel" ref={mainRef} data-page={page}>
            <ViewBoundary label="页面视图" resetKey={page}>
              <Suspense fallback={pageFallback}>
                {page === "workers" ? (
                  <WorkerManager
                    user={user}
                    projects={projects}
                    authVersion={authVersion}
                    onOpenWorkerBundle={() => { setWorkspaceTab("worker"); setWorkspaceOpen(true); }}
                  />
                ) : page === "admin" ? (
                  <AdminPanel
                    user={user}
                    projects={projects}
                    initialProjectId={adminTargetProjectId}
                    onConsumeInitialProject={() => setAdminTargetProjectId(null)}
                    onProjectCreated={handleProjectCreated}
                    onRefreshSnapshot={refreshPage}
                    onRefreshUser={() => void loadUser()}
                  />
                ) : page === "servers" ? (
                  <ServerMonitor user={user} authVersion={authVersion} onSelect={selectNode} onNavigate={navigate} />
                ) : page === "performance" ? (
                  <QueueMetrics authVersion={authVersion} onSelect={selectNode} onNavigate={navigate} />
                ) : page === "operations" ? (
                  <OperationsPanel
                    projects={projects}
                    user={user}
                    authVersion={authVersion}
                    onSelect={selectNode}
                    onNavigate={navigate}
                  />
                ) : page === "people" ? (
                  <Leaderboard
                    projects={projects}
                    refreshKey={leaderboardRefresh}
                    authVersion={authVersion}
                    onSelect={selectNode}
                  />
                ) : (
                  <ProjectPage
                    projects={projects}
                    selectedProjectId={selectedProjectId}
                    snapshot={snapshot}
                    error={error}
                    selection={selection}
                    filterResetKey={filterResetKey}
                    expanded={expanded}
                    canManageProject={isProjectAdmin(user, snapshot?.project.id || selectedProjectId)}
                    onManageProject={pid => {
                      setAdminTargetProjectId(pid);
                      navigate("admin");
                    }}
                    onSelectProject={nextId => {
                      setSelectedProjectId(nextId);
                      setSelection(undefined);
                      setDocument(undefined);
                    }}
                    onClearSelection={() => { setSelection(undefined); setDocument(undefined); }}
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
            snapshotVersion={snapshot?.stateVersion ?? 0}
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
            onSelectNode={selectNode}
            onApproved={() => void refresh(true)}
          />
        </div>
        <nav className="mobile-bottom-nav" aria-label="移动端主导航">
          {mobilePrimaryPages.map(item => (
            <a
              key={item.id}
              href={pageURL(item.id)}
              aria-label={item.title}
              aria-current={page === item.id ? "page" : undefined}
              className={"mobile-nav-item " + (page === item.id && !moreOpen ? "selected" : "")}
              onClick={e => {
                if (!e.metaKey && !e.ctrlKey && !e.altKey && !e.shiftKey && e.button === 0) {
                  e.preventDefault();
                  navigate(item.id);
                }
              }}
            >
              <item.icon size={19} />
              <span>{item.shortTitle}</span>
            </a>
          ))}
          <button
            type="button"
            className={"mobile-nav-item " + (moreOpen || isSecondaryPage ? "selected" : "")}
            aria-label="更多页面与功能"
            aria-expanded={moreOpen}
            onClick={() => setMoreOpen(v => !v)}
          >
            <span className="mobile-nav-icon-wrap">
              <MoreHorizontal size={19} />
              {isSecondaryPage && !moreOpen && <i className="mobile-nav-dot" aria-hidden="true" />}
            </span>
            <span>更多</span>
          </button>
        </nav>
      </div>
      {moreOpen && (
        <div
          className="mobile-sheet-backdrop"
          role="dialog"
          aria-modal="true"
          aria-label="更多页面与快捷操作"
          onClick={e => { if (e.target === e.currentTarget) setMoreOpen(false); }}
        >
          <div className="mobile-sheet">
            <div className="mobile-sheet-handle" aria-hidden="true" />
            <div className="mobile-sheet-head">
              <h3>更多页面与快捷操作</h3>
              <button type="button" className="icon-button" aria-label="关闭菜单" onClick={() => setMoreOpen(false)}>
                <X size={18} />
              </button>
            </div>
            <div className="mobile-sheet-section">
              <div className="mobile-sheet-label">更多视图</div>
              <div className="mobile-sheet-list">
                {mobileSecondaryPages.map(item => (
                  <a
                    key={item.id}
                    href={pageURL(item.id)}
                    aria-current={page === item.id ? "page" : undefined}
                    className={"mobile-sheet-item " + (page === item.id ? "selected" : "")}
                    onClick={e => {
                      if (!e.metaKey && !e.ctrlKey && !e.altKey && !e.shiftKey && e.button === 0) {
                        e.preventDefault();
                        navigate(item.id);
                      }
                    }}
                  >
                    <item.icon size={18} />
                    <span>{item.title}</span>
                    {page === item.id && <Check size={16} className="mobile-sheet-check" />}
                  </a>
                ))}
              </div>
            </div>
            <div className="mobile-sheet-section">
              <div className="mobile-sheet-label">快捷操作</div>
              <div className="mobile-sheet-list">
                {snapshot?.project.id && (
                  <button
                    type="button"
                    className="mobile-sheet-item"
                    data-inspector-trigger="true"
                    onClick={() => {
                      setMoreOpen(false);
                      setDocument({ path: "OVERVIEW.md" });
                    }}
                  >
                    <BookOpen size={18} />
                    <span>全项目计划 (OVERVIEW.md)</span>
                    <ArrowUpRight size={15} className="mobile-sheet-trail" />
                  </button>
                )}
                {user ? (
                  <>
                    <button
                      type="button"
                      className="mobile-sheet-item"
                      onClick={() => {
                        setMoreOpen(false);
                        setWorkspaceTab("workspace");
                        setWorkspaceOpen(true);
                      }}
                    >
                      <Download size={18} />
                      <span>参与协作（工作区 / 算力节点 ZIP）</span>
                      <ArrowUpRight size={15} className="mobile-sheet-trail" />
                    </button>
                    <button
                      type="button"
                      className="mobile-sheet-item"
                      onClick={() => {
                        setMoreOpen(false);
                        setAuthOpen(true);
                      }}
                    >
                      <UserIcon size={18} />
                      <span>账号设置（{user.username} · {user.permission}）</span>
                    </button>
                    <button type="button" className="mobile-sheet-item danger" onClick={handleLogout}>
                      <LogOut size={18} />
                      <span>退出登录</span>
                    </button>
                  </>
                ) : (
                  <button
                    type="button"
                    className="mobile-sheet-item primary"
                    onClick={() => {
                      setMoreOpen(false);
                      setAuthOpen(true);
                    }}
                  >
                    <LogIn size={18} />
                    <span>登录 / 注册</span>
                  </button>
                )}
                <a
                  className="mobile-sheet-item"
                  href="https://github.com/CyanTachyon/Voirilean"
                  target="_blank"
                  rel="noreferrer"
                  onClick={() => setMoreOpen(false)}
                >
                  <Network size={18} />
                  <span>GitHub 项目说明</span>
                  <ArrowUpRight size={15} className="mobile-sheet-trail" />
                </a>
              </div>
            </div>
            <div className="mobile-sheet-foot">
              <div className="proof-boundary"><ShieldCheck size={15} /><span>每一步，都有证明边界</span></div>
              <span className="toolchain">{snapshot?.project.leanToolchain || "自动管理 Lean 工具链"}</span>
            </div>
          </div>
        </div>
      )}
      <AuthModal open={authOpen} user={user} onClose={() => setAuthOpen(false)} onSuccess={handleAuthSuccess} />
      <WorkspaceModal
        open={workspaceOpen}
        user={user}
        initialTab={workspaceTab}
        onClose={() => setWorkspaceOpen(false)}
        onUserUpdated={() => void loadUser()}
      />
    </>
  );
}
