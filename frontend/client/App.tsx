import { lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ArrowLeft,
  BookOpen,
  Code2,
  Grid2x2,
  Layers,
  LogIn,
  LogOut,
  Moon,
  Network,
  Orbit,
  Search,
  Sparkles,
  Sun,
  Table2,
  User as UserIcon,
} from "lucide-react";
import { CreateCardModal } from "./admin/CreateCardModal";
import { ApiError, apiFetch, getToken, readStorage, setToken, writeStorage } from "./api";
import { AuthModal } from "./AuthModal";
import { CommandPalette } from "./CommandPalette";
import { DialogHost } from "./DialogHost";
import type { CosmosCameraCommand } from "./cosmos/CosmosCanvas";
import { SYNTHETIC_TERMINAL_ID } from "./cosmos/cosmosLayout";
import { CardDossierDrawer } from "./dossier/CardDossierDrawer";
import { compareProjects } from "./domain";
import { SlidingTabs } from "./FormControls";
import { AgentRunDrawer, StartAgentModal, type ResumeAgentTarget } from "./mission/AgentRunDrawer";
import { JobDetailDrawer, type JobDrawerView } from "./mission/JobDetailDrawer";
import { SessionJobsDrawer } from "./mission/SessionJobsDrawer";
import {
  currentView,
  domains,
  parseInitialLocation,
  replaceQueryParams,
  viewURL,
  type AccountTab,
  type CardViewMode,
  type DomainId,
  type LeanViewMode,
  type ProjectSubview,
  type ViewId,
} from "./navigation";
import type {
  ActiveClaimRow,
  OpsJobRow,
  PanelCardDetailResponse,
  ProjectCardItem,
  ProjectListResponse,
  ProjectSummary,
  UserProfile,
} from "./schema";
import { useSnapshot, useUniverseCardGraphs } from "./useSnapshot";

const AccountView = lazy(() => import("./AccountView").then(m => ({ default: m.AccountView })));

const CosmosCanvas = lazy(() => import("./cosmos/CosmosCanvas").then(m => ({ default: m.CosmosCanvas })));
const CardPracticalViews = lazy(() => import("./cosmos/CardPracticalViews").then(m => ({ default: m.CardPracticalViews })));
const ProjectOverviewEditor = lazy(() => import("./ProjectOverviewEditor").then(m => ({ default: m.ProjectOverviewEditor })));
const LeanAtlasView = lazy(() => import("./lean/LeanAtlasView").then(m => ({ default: m.LeanAtlasView })));
const MissionControlView = lazy(() => import("./mission/MissionControlView").then(m => ({ default: m.MissionControlView })));
const ComputeGridView = lazy(() => import("./grid/ComputeGridView").then(m => ({ default: m.ComputeGridView })));
const Leaderboard = lazy(() => import("./Leaderboard").then(m => ({ default: m.Leaderboard })));
const AdminPanel = lazy(() => import("./AdminPanel").then(m => ({ default: m.AdminPanel })));

const THEME_KEY = "voirilean_theme";
const CARD_MODE_CRUMB: Partial<Record<CardViewMode, string>> = { dag: "2D 拓扑", table: "卡片清单" };
const LEAN_MODE_CRUMB: Record<LeanViewMode, string> = {
  constellation: "Lean 3D 星群",
  spectral: "2D 模块图",
  treemap: "热力图",
  reader: "源码阅读",
};

function readInitialTheme(): "dark" | "light" {
  const v = readStorage(THEME_KEY);
  return v === "light" || v === "dark" ? v : "dark";
}

interface DossierTarget {
  projectId: string;
  cardCode: string;
  initialTab?: "overview" | "sessions" | "code";
  highlightJobId?: string | null;
  highlightSessionId?: string | null;
  initialDetail?: PanelCardDetailResponse | null;
}

export default function App() {
  const initial = useMemo(() => parseInitialLocation(), []);
  const initialInGalaxy = Boolean(
    initial.projectId ||
      initial.card ||
      initial.doc ||
      initial.sub !== "cards" ||
      initial.cardMode !== "cosmos",
  );

  const [theme, setTheme] = useState<"dark" | "light">(readInitialTheme);
  const [domain, setDomain] = useState<ViewId>(initial.view);
  const [accountTab, setAccountTab] = useState<AccountTab>(initial.accountTab);
  const [subview, setSubview] = useState<ProjectSubview>(initial.sub);
  const [cardMode, setCardMode] = useState<CardViewMode>(initial.cardMode);
  const [leanMode, setLeanMode] = useState<LeanViewMode>(initial.leanMode);

  // Cosmos camera state shared cleanly between Topbar, CosmosCanvas, and unified ProjectDock
  const [cosmosScope, setCosmosScope] = useState<"universe" | "galaxy">(
    initialInGalaxy ? "galaxy" : "universe",
  );
  const [cosmosFocusedBodyId, setCosmosFocusedBodyId] = useState<string | null>(null);
  const cmdSeqRef = useRef(0);
  const [cameraCmd, setCameraCmd] = useState<CosmosCameraCommand | null>(null);

  const dispatchCamera = useCallback(
    (kind: CosmosCameraCommand["kind"], cardCode?: string) => {
      cmdSeqRef.current += 1;
      setCameraCmd({ seq: cmdSeqRef.current, kind, cardCode });
    },
    [],
  );

  const [projects, setProjects] = useState<ProjectSummary[]>([]);
  const [projectsLoaded, setProjectsLoaded] = useState(false);
  const [selectedProjectId, setSelectedProjectId] = useState<string>(initial.projectId);

  const [user, setUser] = useState<UserProfile | null>(null);
  const [authVersion, setAuthVersion] = useState(0);
  const [authOpen, setAuthOpen] = useState(false);
  const [cmdkOpen, setCmdkOpen] = useState(false);

  // Cross-view deep links
  const [dossierCard, setDossierCard] = useState<DossierTarget | null>(
    initial.card && initial.projectId ? { projectId: initial.projectId, cardCode: initial.card } : null,
  );
  const [sessionDrawer, setSessionDrawer] = useState<{
    sessionId: string;
    fallbackClaim?: ActiveClaimRow | null;
  } | null>(null);
  const [jobDrawer, setJobDrawer] = useState<{
    jobId: string;
    view: JobDrawerView;
    fallbackJob?: OpsJobRow | null;
    returnToSession?: { sessionId: string; fallbackClaim?: ActiveClaimRow | null } | null;
  } | null>(initial.job ? { jobId: initial.job, view: "overview" } : null);
  const [leanDocTarget, setLeanDocTarget] = useState<{ path: string; line?: number } | null>(
    initial.doc ? { path: initial.doc, line: initial.line } : null,
  );
  const [repairModalCard, setRepairModalCard] = useState<ProjectCardItem | null>(null);
  const [agentRunId, setAgentRunId] = useState<string | null>(null);
  const [startAgentModal, setStartAgentModal] = useState<{ projectId: string; cardCode?: string | null; resumeTarget?: ResumeAgentTarget | null } | null>(null);
  const [leaderboardRefresh, setLeaderboardRefresh] = useState(0);

  // Apply theme attribute to document root
  useEffect(() => {
    document.documentElement.setAttribute("data-theme", theme);
    writeStorage(THEME_KEY, theme);
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute("content", theme === "dark" ? "#09090B" : "#FAFAFA");
  }, [theme]);

  // Global ⌘K / Ctrl+K shortcut
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        setCmdkOpen(v => !v);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, []);

  const loadProjects = useCallback(async () => {
    try {
      const res = await apiFetch<ProjectListResponse>("/api/projects");
      const list = [...(res.projects || [])].sort(compareProjects);
      setProjects(list);
      if (list.length) {
        setSelectedProjectId(prev => (prev && list.some(p => p.id === prev) ? prev : list[0].id));
      } else {
        setSelectedProjectId("");
      }
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        setProjects([]);
        setSelectedProjectId("");
      }
    } finally {
      setProjectsLoaded(true);
    }
  }, []);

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
    void loadProjects();
  }, [loadUser, loadProjects]);

  useEffect(() => {
    const onAuthExpired = () => {
      setUser(null);
      setAuthVersion(v => v + 1);
      void loadProjects();
    };
    window.addEventListener("voirilean:auth-expired", onAuthExpired);
    return () => window.removeEventListener("voirilean:auth-expired", onAuthExpired);
  }, [loadProjects]);

  const inProjectView =
    domain === "cosmos" &&
    (cosmosScope === "galaxy" || subview !== "cards" || cardMode !== "cosmos");

  const needsSnapshot =
    (inProjectView || cmdkOpen || Boolean(dossierCard)) &&
    (projectsLoaded || Boolean(selectedProjectId));
  const { snapshot, loading: snapshotLoading, connection, refresh: refreshSnapshot } = useSnapshot(
    needsSnapshot,
    selectedProjectId || undefined,
    authVersion,
    subview !== "lean",
  );
  const universeGraphs = useUniverseCardGraphs(
    domain === "cosmos" && projectsLoaded,
    projects,
    snapshot,
    authVersion,
    needsSnapshot ? selectedProjectId || undefined : undefined,
  );

  const activeProject = useMemo(
    () => projects.find(p => p.id === selectedProjectId) || null,
    [projects, selectedProjectId],
  );

  // Sync URL query params (keep `/` completely clean while at Universe Galaxy Cluster!)
  useEffect(() => {
    replaceQueryParams({
      view: domain === "cosmos" ? null : domain,
      tab: domain === "account" && accountTab !== "profile" ? accountTab : null,
      projectId: inProjectView ? selectedProjectId || null : null,
      sub: inProjectView && subview !== "cards" ? subview : null,
      cardMode: inProjectView && subview === "cards" && cardMode !== "cosmos" ? cardMode : null,
      leanMode: inProjectView && subview === "lean" && leanMode !== "constellation" ? leanMode : null,
      card: dossierCard?.cardCode || null,
    });
  }, [domain, accountTab, inProjectView, selectedProjectId, subview, cardMode, leanMode, dossierCard?.cardCode]);

  useEffect(() => {
    const onPop = () => {
      const next = parseInitialLocation();
      setDomain(currentView());
      setAccountTab(next.accountTab);
      if (next.projectId) {
        setSelectedProjectId(next.projectId);
        setCosmosScope("galaxy");
      } else if (next.sub === "cards" && next.cardMode === "cosmos") {
        setCosmosScope("universe");
      }
      setSubview(next.sub);
      setCardMode(next.cardMode);
      setLeanMode(next.leanMode);
    };
    window.addEventListener("popstate", onPop);
    return () => window.removeEventListener("popstate", onPop);
  }, []);

  const navigateDomain = useCallback((next: DomainId) => {
    history.pushState(null, "", viewURL(next));
    setDomain(next);
    window.scrollTo?.(0, 0);
  }, []);

  const openAccount = useCallback((tab: AccountTab = "profile") => {
    if (!user) {
      setAuthOpen(true);
      return;
    }
    history.pushState(null, "", viewURL("account", tab === "profile" ? undefined : { tab }));
    setDomain("account");
    setAccountTab(tab);
    window.scrollTo?.(0, 0);
  }, [user]);

  const goToUniverseCluster = useCallback(() => {
    setDomain("cosmos");
    setSubview("cards");
    setCardMode("cosmos");
    setCosmosScope("universe");
    setCosmosFocusedBodyId(null);
    setDossierCard(null);
    dispatchCamera("universe");
  }, [dispatchCamera]);

  const goToGalaxyOverview = useCallback(
    (pid?: string) => {
      const targetId = pid || selectedProjectId || projects[0]?.id || "";
      if (targetId && targetId !== selectedProjectId) setSelectedProjectId(targetId);
      setDomain("cosmos");
      setSubview("cards");
      setCardMode("cosmos");
      setCosmosScope("galaxy");
      setCosmosFocusedBodyId(null);
      dispatchCamera("galaxy");
    },
    [dispatchCamera, projects, selectedProjectId],
  );

  const closeAllDrawers = useCallback(() => {
    setDossierCard(null);
    setSessionDrawer(null);
    setJobDrawer(null);
    setAgentRunId(null);
  }, []);

  const openCardDossier = useCallback(
    (
      cardCode: string,
      projectId?: string,
      opts?: {
        tab?: "overview" | "sessions" | "code";
        highlightJobId?: string;
        highlightSessionId?: string | null;
        initialDetail?: PanelCardDetailResponse | null;
      },
    ) => {
      const pid = projectId || selectedProjectId || projects[0]?.id || "";
      if (!pid) return;
      if (projectId && projectId !== selectedProjectId) setSelectedProjectId(projectId);
      closeAllDrawers();
      setDossierCard({
        projectId: pid,
        cardCode,
        initialTab: opts?.tab,
        highlightJobId: opts?.highlightJobId || null,
        highlightSessionId: opts?.highlightSessionId || null,
        initialDetail: opts?.initialDetail || null,
      });
    },
    [projects, selectedProjectId, closeAllDrawers],
  );

  const locateIn3D = useCallback(
    (cardCode: string, projectId?: string) => {
      if (projectId && projectId !== selectedProjectId) setSelectedProjectId(projectId);
      setDomain("cosmos");
      setSubview("cards");
      setCardMode("cosmos");
      setCosmosScope("galaxy");
      dispatchCamera("card", cardCode);
    },
    [dispatchCamera, selectedProjectId],
  );

  const reopenSessionDrawer = useCallback(
    (target: { sessionId: string; fallbackClaim?: ActiveClaimRow | null }) => {
      closeAllDrawers();
      setSessionDrawer(target);
    },
    [closeAllDrawers],
  );

  const openSessionJobs = useCallback(
    (claim: ActiveClaimRow) => reopenSessionDrawer({ sessionId: claim.sessionId, fallbackClaim: claim }),
    [reopenSessionDrawer],
  );

  const openJobDetail = useCallback(
    (
      jobId: string,
      view: JobDrawerView = "overview",
      fallbackJob: OpsJobRow | null = null,
      returnToSession: { sessionId: string; fallbackClaim?: ActiveClaimRow | null } | null = null,
    ) => {
      closeAllDrawers();
      setJobDrawer({ jobId, view, fallbackJob, returnToSession });
    },
    [closeAllDrawers],
  );

  const openJobLog = useCallback(
    (jobId: string) => {
      openJobDetail(jobId, "log");
    },
    [openJobDetail],
  );

  const openAgentRun = useCallback((runId: string) => {
    closeAllDrawers();
    setAgentRunId(runId);
  }, [closeAllDrawers]);

  const launchAgent = useCallback(
    (projectId: string, cardCode?: string | null) => {
      if (!user) {
        setAuthOpen(true);
        return;
      }
      setStartAgentModal({ projectId: cardCode ? (projectId || selectedProjectId || projects[0]?.id || "") : projectId, cardCode: cardCode ?? null });
    },
    [user, selectedProjectId, projects],
  );

  const openResumeAgent = useCallback((t: ResumeAgentTarget) => {
    setStartAgentModal({ projectId: t.projectId, cardCode: t.cardCode, resumeTarget: t });
  }, []);

  const openLeanPath = useCallback((path: string, line?: number) => {
    setDomain("cosmos");
    setCosmosScope("galaxy");
    setSubview("lean");
    setLeanMode("reader");
    setLeanDocTarget({ path, line });
  }, []);

  const openCodeForCard = useCallback(
    (cardCode: string, leanPath?: string | null) => {
      if (leanPath) {
        openLeanPath(leanPath);
        return;
      }
      const mod = snapshot?.modules.find(m => m.taskIds.includes(cardCode)) || null;
      if (mod) {
        openLeanPath(mod.path);
      } else {
        setDomain("cosmos");
        setCosmosScope("galaxy");
        setSubview("lean");
        setLeanMode("reader");
      }
    },
    [snapshot?.modules, openLeanPath],
  );

  const handleLogout = () => {
    setToken(null);
    setUser(null);
    setAuthVersion(v => v + 1);
    if (domain === "account") {
      history.pushState(null, "", viewURL("cosmos"));
      setDomain("cosmos");
    }
    void loadProjects();
  };

  const handleAuthSuccess = () => {
    setAuthVersion(v => v + 1);
    void loadUser();
    void loadProjects();
  };

  const handleProjectCreated = (created: ProjectSummary) => {
    setProjects(prev =>
      prev.some(p => p.id === created.id)
        ? prev.map(p => (p.id === created.id ? created : p))
        : [created, ...prev],
    );
    setSelectedProjectId(prev => prev || created.id);
    setUser(prev => {
      if (!prev || prev.permission === "ADMIN" || prev.adminProjectIds.includes(created.id)) return prev;
      return { ...prev, adminProjectIds: [...prev.adminProjectIds, created.id] };
    });
  };

  const handleCosmosScopeChange = useCallback(
    (scope: "universe" | "galaxy", focusedId: string | null) => {
      setCosmosScope(scope);
      setCosmosFocusedBodyId(focusedId);
    },
    [],
  );

  const isImmersive3D =
    domain === "cosmos" &&
    ((subview === "cards" && cardMode === "cosmos") ||
      (subview === "lean" && leanMode === "constellation"));

  const isUniverseOverview =
    domain === "cosmos" && subview === "cards" && cardMode === "cosmos" && cosmosScope === "universe";

  const hasPendingGovernance = useMemo(
    () =>
      (snapshot?.nodes || []).some(
        n => n.status === "pending_approval" || n.status === "needs_human_review",
      ) ||
      (snapshot?.project.pendingDependencyRequests ?? 0) > 0 ||
      projects.some(p => (p.pendingDependencyRequests ?? 0) > 0),
    [snapshot?.nodes, snapshot?.project.pendingDependencyRequests, projects],
  );

  const subviewCrumbLabel =
    subview === "cards" ? (CARD_MODE_CRUMB[cardMode] ?? null) : subview === "lean" ? LEAN_MODE_CRUMB[leanMode] : "项目总纲";

  const fallback = <div className="vl-loading" role="status">正在载入视图…</div>;

  return (
    <div className={`vl-shell ${isImmersive3D ? "is-cosmos" : ""}`}>
      {/* Single-Row Floating Capsule Header */}
      <header className={`vl-topbar ${isImmersive3D ? "cosmos-hud-dark" : ""}`}>
        {/* Left Capsule: Brand + Live Breadcrumb (No Project Dropdown!) */}
        <div className="vl-capsule vl-glass vl-topbar-left">
          <button
            type="button"
            className="vl-brand-btn"
            onClick={goToUniverseCluster}
            title="返回 Voirilean 形式化宇宙星系群全景"
            aria-label="Voirilean 返回星系群全景"
          >
            <span className="vl-brand-mark">
              <Orbit size={14} strokeWidth={2.2} />
            </span>
            <span className="vl-brand-text">Voirilean</span>
          </button>

          {domain === "cosmos" ? (
            isUniverseOverview ? (
              <>
                <span className="vl-crumb-sep">/</span>
                <span className="vl-crumb-btn active">星系群全景</span>
              </>
            ) : (
              <>
                <span className="vl-crumb-sep vl-crumb-mid">/</span>
                <button type="button" className="vl-crumb-btn vl-crumb-mid" onClick={goToUniverseCluster}>
                  星系群
                </button>
                {activeProject && (
                  <>
                    <span className="vl-crumb-sep">/</span>
                    <button
                      type="button"
                      className={`vl-crumb-btn vl-crumb-project ${
                        subview === "cards" && cardMode === "cosmos" && !cosmosFocusedBodyId ? "active" : ""
                      }`}
                      onClick={() => goToGalaxyOverview(activeProject.id)}
                      title={activeProject.title}
                    >
                      <ArrowLeft size={12} className="vl-crumb-mobile-arrow" />
                      <span className="vl-crumb-label">{activeProject.id}</span>
                    </button>
                  </>
                )}
                {subview === "cards" &&
                cardMode === "cosmos" &&
                cosmosFocusedBodyId &&
                cosmosFocusedBodyId !== SYNTHETIC_TERMINAL_ID ? (
                  <>
                    <span className="vl-crumb-sep vl-crumb-sub">/</span>
                    <button
                      type="button"
                      className="vl-crumb-btn vl-crumb-sub active mono"
                      onClick={() => openCardDossier(cosmosFocusedBodyId)}
                      title="打开当前聚焦卡片的完整档案"
                    >
                      {cosmosFocusedBodyId}
                    </button>
                  </>
                ) : subviewCrumbLabel ? (
                  <>
                    <span className="vl-crumb-sep vl-crumb-sub">/</span>
                    <span className="vl-crumb-btn vl-crumb-sub active">{subviewCrumbLabel}</span>
                  </>
                ) : null}
                <span
                  className={`vl-dot dot-${connection}`}
                  style={{ marginLeft: 2, marginRight: 6 }}
                  title={connection === "live" ? "SSE 实时连接" : "重连中"}
                />
              </>
            )
          ) : (
            <>
              <span className="vl-crumb-sep">/</span>
              <span className="vl-crumb-btn active">
                {domain === "account" ? "个人中心" : domains.find(d => d.id === domain)?.title}
              </span>
            </>
          )}
        </div>

        {/* Center Capsule: ALL 5 Top-Level Domains Centered via 3-Column Grid */}
        <nav className="vl-capsule vl-glass vl-domain-nav-capsule" aria-label="主领域导航">
          <SlidingTabs
            variant="domain"
            role="navigation"
            ariaLabel="主领域切换"
            value={domain === "account" ? null : domain}
            onChange={navigateDomain}
            items={domains.map(d => ({
              value: d.id,
              label: (
                <>
                  <d.icon size={14} />
                  <span>{d.title}</span>
                  {d.id === "governance" && hasPendingGovernance && (
                    <span className="vl-dot dot-pending" />
                  )}
                </>
              ),
            }))}
          />
        </nav>

        {/* Right Capsule: Global Utilities ONLY (⌘K · Theme · Collaborate CTA · User) */}
        <div className="vl-topbar-right">
          <div className="vl-capsule vl-glass">
            <button
              type="button"
              className="vl-kbd-btn"
              onClick={() => setCmdkOpen(true)}
              title="全局检索 (⌘K)"
              aria-label="全局检索"
            >
              <Search size={14} />
              <span>检索</span>
              <kbd>⌘K</kbd>
            </button>

            <button
              type="button"
              className="icon-button"
              onClick={() => setTheme(t => (t === "dark" ? "light" : "dark"))}
              title={theme === "dark" ? "切换白昼阅读模式" : "切换黑曜石深色模式"}
              aria-label="切换明暗主题"
            >
              {theme === "dark" ? <Sun size={15} /> : <Moon size={15} />}
            </button>

            {user ? (
              <>
                <button
                  type="button"
                  className={`vl-btn ghost sm vl-topbar-user${domain === "account" ? " active" : ""}`}
                  onClick={() => openAccount("profile")}
                  title={`个人中心 · ${user.username} (${user.permission})`}
                >
                  <UserIcon size={13} />
                  <span className="vl-user-name">{user.username}</span>
                </button>
                <button
                  type="button"
                  className="icon-button"
                  onClick={handleLogout}
                  title="退出登录"
                  aria-label="退出登录"
                >
                  <LogOut size={14} />
                </button>
              </>
            ) : (
              <button
                type="button"
                className="vl-btn primary sm vl-topbar-cta vl-login-cta"
                onClick={() => setAuthOpen(true)}
              >
                <LogIn size={13} />
                <span className="vl-login-full">登录 / 注册</span>
                <span className="vl-login-short">登录</span>
              </button>
            )}
          </div>
        </div>
      </header>

      {/* Main Content Area */}
      <main>
        <Suspense fallback={fallback}>
          {domain === "cosmos" && subview === "cards" && cardMode === "cosmos" && (
            <CosmosCanvas
              projects={projects}
              activeProjectId={selectedProjectId}
              snapshot={snapshot}
              universeGraphs={universeGraphs}
              cosmosScope={cosmosScope}
              cameraCmd={cameraCmd}
              onScopeChange={handleCosmosScopeChange}
              onSelectProject={pid => setSelectedProjectId(pid)}
              onOpenDossier={(code, detail) => openCardDossier(code, undefined, { initialDetail: detail })}
              onOpenCodeForCard={openCodeForCard}
              onSwitchTo2D={() => {
                setCosmosScope("galaxy");
                setSubview("cards");
                setCardMode("dag");
              }}
            />
          )}

          {domain === "cosmos" && subview === "cards" && cardMode !== "cosmos" && (
            <CardPracticalViews
              snapshot={snapshot}
              mode={cardMode}
              onOpenDossier={code => openCardDossier(code)}
              onLocateIn3D={code => locateIn3D(code)}
            />
          )}

          {domain === "cosmos" && subview === "lean" && (
            <LeanAtlasView
              snapshot={snapshot}
              loading={snapshotLoading}
              mode={leanMode}
              initialDocPath={leanDocTarget?.path}
              initialLine={leanDocTarget?.line}
              onChangeMode={setLeanMode}
              onOpenCardDossier={code => openCardDossier(code)}
            />
          )}

          {domain === "cosmos" && subview === "overview" && (
            <ProjectOverviewEditor
              variant="page"
              project={activeProject}
              snapshot={snapshot}
              user={user}
              onOpenLeanPath={path => openLeanPath(path)}
              onSaved={() => void refreshSnapshot(true)}
            />
          )}

          {domain === "mission" && (
            <MissionControlView
              projects={projects}
              user={user}
              authVersion={authVersion}
              activeJobId={jobDrawer?.jobId || null}
              activeSessionId={sessionDrawer?.sessionId || null}
              onOpenJobDetail={openJobDetail}
              onOpenSessionJobs={openSessionJobs}
              onOpenCardDossier={(code, pid, opts) => openCardDossier(code, pid, opts)}
              onOpenAgentRun={openAgentRun}
              onLaunchAgent={launchAgent}
              onResumeSession={openResumeAgent}
            />
          )}

          {domain === "grid" && (
            <ComputeGridView
              projects={projects}
              user={user}
              authVersion={authVersion}
              onOpenJobDetail={jobId => openJobDetail(jobId, "overview", null)}
              onOpenWorkerBundle={() => openAccount("worker")}
            />
          )}

          {domain === "people" && (
            <div className="vl-main-workspace">
              <Leaderboard
                projects={projects}
                refreshKey={leaderboardRefresh}
                authVersion={authVersion}
                onSelect={(code, pid) => openCardDossier(code, pid)}
              />
            </div>
          )}

          {domain === "governance" && (
            <div className="vl-main-workspace">
              <AdminPanel
                user={user}
                projects={projects}
                onProjectCreated={handleProjectCreated}
                onRefreshSnapshot={() => {
                  void loadProjects();
                  void refreshSnapshot(true);
                  setLeaderboardRefresh(n => n + 1);
                }}
                onRefreshUser={() => void loadUser()}
                onOpenJobLog={openJobLog}
              />
            </div>
          )}

          {domain === "account" && (
            <AccountView
              user={user}
              authVersion={authVersion}
              tab={accountTab}
              onChangeTab={setAccountTab}
              onUserUpdated={() => void loadUser()}
              onLogout={handleLogout}
              onRequestLogin={() => setAuthOpen(true)}
            />
          )}
        </Suspense>

        {/* Single Unified Bottom-Center ProjectDock (OUTSIDE Suspense so lazy route loads NEVER hide/remount it!) */}
        {domain === "cosmos" && !isUniverseOverview && (
          <div className={`vl-dock-wrap ${isImmersive3D ? "cosmos-hud-dark" : ""}`}>
            {subview === "cards" && (
              <SlidingTabs<CardViewMode>
                key="dock-cards"
                variant="dock"
                className="vl-dock-sub vl-glass"
                ariaLabel="任务卡展示模式"
                value={cardMode}
                onChange={next => {
                  setCardMode(next);
                  if (next === "cosmos") setCosmosScope("galaxy");
                }}
                items={[
                  { value: "cosmos", label: <><Sparkles size={13} /> 3D 星系</> },
                  { value: "dag", label: <><Network size={13} /> 2D 拓扑</> },
                  { value: "table", label: <><Table2 size={13} /> 卡片清单</> },
                ]}
              />
            )}

            {subview === "lean" && (
              <SlidingTabs<LeanViewMode>
                key="dock-lean"
                variant="dock"
                className="vl-dock-sub vl-glass"
                ariaLabel="Lean 代码展示模式"
                value={leanMode}
                onChange={setLeanMode}
                items={[
                  { value: "constellation", label: <><Sparkles size={13} /> 3D 星群</> },
                  { value: "spectral", label: <><Network size={13} /> 2D 模块图</> },
                  { value: "treemap", label: <><Grid2x2 size={13} /> 热力图</> },
                  { value: "reader", label: <><BookOpen size={13} /> 源码阅读</> },
                ]}
              />
            )}

            <div className="vl-dock vl-glass" role="toolbar" aria-label="项目主视角切换">
              <button
                type="button"
                className="vl-dock-btn vl-dock-back-btn"
                onClick={goToUniverseCluster}
                title="退回多项目星系群全景"
                aria-label="退回多项目星系群全景"
              >
                <ArrowLeft size={13} />
                <span className="vl-dock-back-label">星系群</span>
              </button>
              <span className="vl-dock-sep" />
              <SlidingTabs<ProjectSubview>
                variant="dock-inline"
                ariaLabel="项目主视角"
                value={subview}
                onChange={next => {
                  setCosmosScope("galaxy");
                  setSubview(next);
                }}
                items={[
                  { value: "cards", label: <><Layers size={13} /> 任务卡</> },
                  { value: "lean", label: <><Code2 size={13} /> Lean<span className="vl-dock-lean-suffix"> 代码</span></> },
                  { value: "overview", label: <><BookOpen size={13} /> 总纲</> },
                ]}
              />
            </div>
          </div>
        )}
      </main>

      {/* Mobile Bottom 5-Domain Tab Bar */}
      <nav className={`vl-mobile-nav ${isImmersive3D ? "cosmos-hud-dark" : ""}`} aria-label="移动端主导航">
        {domains.map(d => (
          <button
            key={d.id}
            type="button"
            className={domain === d.id ? "active" : ""}
            onClick={() => navigateDomain(d.id)}
          >
            <d.icon size={17} />
            <span>{d.shortTitle}</span>
          </button>
        ))}
      </nav>

      {/* Wide 760px / Fullscreen Card Dossier Drawer */}
      <CardDossierDrawer
        projectId={dossierCard?.projectId || selectedProjectId}
        cardCode={dossierCard?.cardCode || null}
        initialTab={dossierCard?.initialTab}
        highlightJobId={dossierCard?.highlightJobId}
        highlightSessionId={dossierCard?.highlightSessionId}
        initialDetail={dossierCard?.initialDetail || null}
        snapshot={snapshot}
        user={user}
        onClose={() => setDossierCard(null)}
        onSelectCard={code =>
          setDossierCard(prev => ({
            projectId: prev?.projectId || selectedProjectId,
            cardCode: code,
          }))
        }
        onLocateIn3D={code => locateIn3D(code, dossierCard?.projectId || selectedProjectId)}
        onOpenJobDetail={jobId => openJobDetail(jobId, "overview")}
        onOpenLeanPath={path => openLeanPath(path)}
        onRequestRepairCard={card => setRepairModalCard(card)}
        onLaunchAgent={(pid, code) => launchAgent(pid, code)}
        onChanged={() => {
          void loadProjects();
          void refreshSnapshot(true);
        }}
      />

      {/* Global Wide 760px / Fullscreen Session Jobs Drawer */}
      <SessionJobsDrawer
        sessionId={sessionDrawer?.sessionId || null}
        fallbackClaim={sessionDrawer?.fallbackClaim || null}
        authVersion={authVersion}
        onClose={() => setSessionDrawer(null)}
        onOpenJobDetail={jobId => openJobDetail(jobId, "overview", null, sessionDrawer)}
        onOpenCardDossier={(code, pid, opts) => openCardDossier(code, pid, opts)}
      />

      {/* Global Wide 760px / Fullscreen Job Detail & Streaming Log Drawer */}
      <JobDetailDrawer
        jobId={jobDrawer?.jobId || null}
        initialView={jobDrawer?.view || "overview"}
        fallbackJob={jobDrawer?.fallbackJob || null}
        user={user}
        authVersion={authVersion}
        onClose={() => setJobDrawer(null)}
        onBackToSession={
          jobDrawer?.returnToSession
            ? () => reopenSessionDrawer(jobDrawer.returnToSession!)
            : undefined
        }
        onOpenCardDossier={(code, pid, opts) => openCardDossier(code, pid, opts)}
        onJobMutated={() => {
          void loadProjects();
          void refreshSnapshot(true);
        }}
      />

      {/* Global Wide 760px / Fullscreen Built-in Agent Run Drawer */}
      <AgentRunDrawer
        runId={agentRunId}
        authVersion={authVersion}
        currentUserId={user?.id ?? null}
        onClose={() => setAgentRunId(null)}
        onOpenCardDossier={(code, pid) => openCardDossier(code, pid)}
        onRequestResume={openResumeAgent}
      />

      {/* Start Built-in Agent Modal */}
      <StartAgentModal
        open={Boolean(startAgentModal)}
        projects={projects}
        initialProjectId={startAgentModal?.projectId ?? ""}
        initialCardCode={startAgentModal?.cardCode}
        resumeTarget={startAgentModal?.resumeTarget ?? null}
        onClose={() => setStartAgentModal(null)}
        onStarted={run => {
          setStartAgentModal(null);
          openAgentRun(run.id);
        }}
        onOpenAgentProfiles={() => {
          setStartAgentModal(null);
          openAccount("agent");
        }}
      />

      {/* Repair Target Maintenance Card Modal triggered directly from Card Dossier */}
      <CreateCardModal
        open={Boolean(repairModalCard)}
        project={projects.find(p => p.id === (dossierCard?.projectId || selectedProjectId)) || activeProject}
        prefillTargetCard={repairModalCard}
        onClose={() => setRepairModalCard(null)}
        onCreated={async () => {
          setRepairModalCard(null);
          await refreshSnapshot(true);
        }}
      />

      {/* Global ⌘K Command Palette */}
      <CommandPalette
        open={cmdkOpen}
        theme={theme}
        projects={projects}
        snapshot={snapshot}
        onClose={() => setCmdkOpen(false)}
        onToggleTheme={() => setTheme(t => (t === "dark" ? "light" : "dark"))}
        onNavigateDomain={navigateDomain}
        onSelectProject={pid => goToGalaxyOverview(pid)}
        onOpenCard={code => openCardDossier(code)}
        onOpenLeanModule={path => openLeanPath(path)}
        onOpenCollaborate={() => openAccount("workspace")}
      />

      {/* Auth Modal (unauthenticated only) */}
      <AuthModal
        open={authOpen}
        onClose={() => setAuthOpen(false)}
        onSuccess={handleAuthSuccess}
      />

      <DialogHost />
    </div>
  );
}
