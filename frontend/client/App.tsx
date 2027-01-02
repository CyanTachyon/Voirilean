import { lazy, memo, Suspense, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type MouseEvent as ReactMouseEvent, type ReactNode } from "react";
import { createPortal, flushSync } from "react-dom";
import { ArrowLeft, ArrowUpRight, Check, ChevronDown, Code2, FolderOpen, Grid2x2, Layers, Moon, Network, Orbit, Search, Sparkles, Sun, Table2 } from "lucide-react";
import { CreateCardModal } from "./admin/CreateCardModal";
import { ApiError, apiFetch, getToken, readStorage, setToken, writeStorage } from "./api";
import { AuthModal } from "./AuthModal";
import { CommandPalette } from "./CommandPalette";
import { confirmDialog, DialogHost } from "./DialogHost";
import { toast, ToastHost } from "./ToastHost";
import { compareProjects, isProjectAdmin } from "./domain";
import { SlidingTabs } from "./FormControls";
import { useMediaQuery } from "./hooks";
import { LeanLoadingOverlay } from "./lean/LeanShared";
import { prefersReducedMotion } from "./mathCore";
import type { ResumeAgentTarget } from "./mission/AgentRunDrawer";
import type { JobDrawerView } from "./mission/JobDetailDrawer";
import { domains, parseInitialLocation, replaceQueryParams, viewURL, type AccountTab, type CardViewMode, type DomainId, type LeanViewMode, type ProjectSubview, type ViewId } from "./navigation";
import type { ActiveClaimRow, OpsJobRow, PanelCardDetailResponse, ProjectCardItem, ProjectListResponse, ProjectSummary, UserProfile } from "./schema";
import "./spatial/dayNightTransition.css";
import { LandingOverlay } from "./spatial/LandingOverlay";
import type { SpatialCameraCommand, SpatialSceneProps, SpatialScope, ThemeMode } from "./spatial/SpatialSceneAdapter";
import { SpatialTelemetryBar } from "./spatial/SpatialTelemetryBar";
import "./spatial/spatialOverlay.css";
import { useSnapshot, useUniverseCardGraphs } from "./useSnapshot";
import { useSseConnectionState } from "./useSseEvents";


function applyThemeDom(root: HTMLElement, next: ThemeMode) {
  root.setAttribute("data-theme", next);
  const meta = document.querySelector('meta[name="theme-color"]');
  if (meta) meta.setAttribute("content", next === "dark" ? "#060709" : "#f8f9fa");
}

const AccountView = lazy(() => import("./AccountView").then(m => ({ default: m.AccountView })));
const TopographyCanvas = lazy(() => import("./topography/TopographyCanvas").then(m => ({ default: m.TopographyCanvas })));
const CosmosCanvas = lazy(() => import("./cosmos/CosmosCanvas").then(m => ({ default: m.CosmosCanvas })));
const CardPracticalViews = lazy(() => import("./cosmos/CardPracticalViews").then(m => ({ default: m.CardPracticalViews })));
const ProjectOverviewEditor = lazy(() => import("./ProjectOverviewEditor").then(m => ({ default: m.ProjectOverviewEditor })));
const ProjectDocsDrive = lazy(() => import("./ProjectDocsDrive").then(m => ({ default: m.ProjectDocsDrive })));
const LeanAtlasView = lazy(() => import("./lean/LeanAtlasView").then(m => ({ default: m.LeanAtlasView })));
const MissionControlView = lazy(() => import("./mission/MissionControlView").then(m => ({ default: m.MissionControlView })));
const ComputeGridView = lazy(() => import("./grid/ComputeGridView").then(m => ({ default: m.ComputeGridView })));
const Leaderboard = lazy(() => import("./Leaderboard").then(m => ({ default: m.Leaderboard })));
const StatsView = lazy(() => import("./stats/StatsView").then(m => ({ default: m.StatsView })));
const AdminPanel = lazy(() => import("./AdminPanel").then(m => ({ default: m.AdminPanel })));
const CardDossierDrawer = lazy(() => import("./dossier/CardDossierDrawer").then(m => ({ default: m.CardDossierDrawer })));
const SessionJobsDrawer = lazy(() => import("./mission/SessionJobsDrawer").then(m => ({ default: m.SessionJobsDrawer })));
const JobDetailDrawer = lazy(() => import("./mission/JobDetailDrawer").then(m => ({ default: m.JobDetailDrawer })));
const AgentRunDrawer = lazy(() => import("./mission/AgentRunDrawer").then(m => ({ default: m.AgentRunDrawer })));
const StartAgentModal = lazy(() => import("./mission/AgentRunDrawer").then(m => ({ default: m.StartAgentModal })));

const THEME_KEY = "voirilean_theme";
const THEME_TRANSITION_DURATION_MS = 300;
const STANDBY_REALM_EVICT_MS = 180_000;

interface FrozenRealmSlotProps {
  kind: ThemeMode;
  active: boolean;
  sceneProps: SpatialSceneProps;
  fallback: ReactNode;
}

const FrozenRealmSlot = memo(function FrozenRealmSlot({ kind, active, sceneProps, fallback }: FrozenRealmSlotProps) {
  const props: SpatialSceneProps = {
    ...sceneProps,
    active,
    suspended: sceneProps.suspended || !active,
    cameraCmd: active ? sceneProps.cameraCmd : null,
  };
  return (
    <div className={`vl-spatial-slot ${active ? "is-active" : "is-inactive"}`} aria-hidden={!active} inert={!active || undefined}>
      <Suspense fallback={active ? fallback : null}>
        {kind === "light" ? <TopographyCanvas {...props} /> : <CosmosCanvas {...props} />}
      </Suspense>
    </div>
  );
}, (prev, next) => !prev.active && !next.active && prev.kind === next.kind);

interface SpatialRealmHostProps {
  theme: ThemeMode;
  isMobile: boolean;
  sceneProps: SpatialSceneProps;
  fallback: ReactNode;
  vtSuspendRef: { current: ((paused: boolean) => void) | null };
  warmRealmsRef: { current: Record<ThemeMode, boolean> };
}

function SpatialRealmHost({ theme, isMobile, sceneProps, fallback, vtSuspendRef, warmRealmsRef }: SpatialRealmHostProps) {
  const [vtSuspended, setVtSuspended] = useState(false);
  const [warm, setWarm] = useState<Record<ThemeMode, boolean>>(() => ({ light: theme === "light", dark: theme === "dark" }));
  const showLight = theme === "light" || (!isMobile && warm.light);
  const showDark = theme === "dark" || (!isMobile && warm.dark);
  warmRealmsRef.current = { light: showLight, dark: showDark };

  useEffect(() => {
    vtSuspendRef.current = setVtSuspended;
    return () => {
      vtSuspendRef.current = null;
      warmRealmsRef.current = { light: false, dark: false };
    };
  }, [vtSuspendRef, warmRealmsRef]);

  useEffect(() => {
    if (isMobile) {
      setWarm(prev => (prev.light === (theme === "light") && prev.dark === (theme === "dark") ? prev : { light: theme === "light", dark: theme === "dark" }));
      return;
    }
    setWarm(prev => (prev[theme] ? prev : { ...prev, [theme]: true }));
    const opposite: ThemeMode = theme === "light" ? "dark" : "light";
    if (!warm[opposite]) return;
    const timer = window.setTimeout(() => {
      setWarm({ light: theme === "light", dark: theme === "dark" });
    }, STANDBY_REALM_EVICT_MS);
    return () => window.clearTimeout(timer);
  }, [theme, isMobile, warm.light, warm.dark]);

  const hostProps = useMemo(() => (vtSuspended ? { ...sceneProps, suspended: true } : sceneProps), [sceneProps, vtSuspended]);

  return (
    <div className="vl-spatial-stage-host">
      {showLight && <FrozenRealmSlot kind="light" active={theme === "light"} sceneProps={hostProps} fallback={fallback} />}
      {showDark && <FrozenRealmSlot kind="dark" active={theme === "dark"} sceneProps={hostProps} fallback={fallback} />}
    </div>
  );
}

const preloadSpatialRealm = (target: ThemeMode) =>
  target === "light"
    ? import("./topography/TopographyCanvas")
    : import("./cosmos/CosmosCanvas");

function waitForNextFrames(count = 2, maxWaitMs = 140): Promise<void> {
  return new Promise(resolve => {
    let done = false;
    let remaining = count;
    let rafId = 0;
    const finish = () => {
      if (done) return;
      done = true;
      window.clearTimeout(timer);
      if (rafId) window.cancelAnimationFrame(rafId);
      resolve();
    };
    const timer = window.setTimeout(finish, maxWaitMs);
    const step = () => {
      if (done) return;
      remaining -= 1;
      if (remaining <= 0) finish();
      else rafId = window.requestAnimationFrame(step);
    };
    rafId = window.requestAnimationFrame(step);
  });
}

function readStoredTheme(): ThemeMode | null {
  const v = readStorage(THEME_KEY);
  return v === "light" || v === "dark" ? v : null;
}

function readInitialTheme(): ThemeMode {
  const stored = readStoredTheme();
  if (stored) return stored;
  if (typeof window !== "undefined" && window.matchMedia?.("(prefers-color-scheme: light)").matches) {
    return "light";
  }
  return "dark";
}

type ProjectViewMode = "3d" | "2d" | "list";
const CARD_MODE_MAP: Record<ProjectViewMode, CardViewMode> = { "3d": "cosmos", "2d": "dag", list: "table" };
const LEAN_MODE_MAP: Record<ProjectViewMode, LeanViewMode> = { "3d": "constellation", "2d": "spectral", list: "treemap" };
const fromCardMode = (m: CardViewMode): ProjectViewMode => (m === "dag" ? "2d" : m === "table" ? "list" : "3d");
const fromLeanMode = (m: LeanViewMode): ProjectViewMode => (m === "spectral" ? "2d" : m === "treemap" ? "list" : "3d");

interface DossierTarget {
  projectId: string;
  cardCode: string;
  initialTab?: "overview" | "sessions" | "notes";
  highlightJobId?: string | null;
  highlightSessionId?: string | null;
  expandedSessionIds?: string[];
  initialDetail?: PanelCardDetailResponse | null;
}

interface ReturnToCardState { target: DossierTarget; history: DossierTarget[]; expandedSessionIds: string[]; }

export default function App() {
  const initial = useMemo(() => parseInitialLocation(), []);
  const initialInGalaxy = Boolean(initial.projectId || initial.card || initial.doc || initial.sub !== "cards" || initial.cardMode !== "cosmos");
  const initialHasDeepLink = Boolean(initial.view !== "cosmos" || initialInGalaxy || initial.job);

  const [theme, setTheme] = useState<ThemeMode>(readInitialTheme);
  const activeTransitionRef = useRef<ViewTransition | null>(null);
  const transitionSeqRef = useRef(0);
  const spatialVtSuspendRef = useRef<((paused: boolean) => void) | null>(null);
  const warmRealmsRef = useRef<Record<ThemeMode, boolean>>({ light: false, dark: false });
  const preloadedRealmsRef = useRef<Record<ThemeMode, boolean>>({ light: false, dark: false });
  const [domain, setDomain] = useState<ViewId>(initial.view);
  const [accountTab, setAccountTab] = useState<AccountTab>(initial.accountTab);
  const [onboardingPane, setOnboardingPane] = useState<"workspace" | "mcp" | "worker" | null>(null);
  const [subview, setSubview] = useState<ProjectSubview>(initial.sub);
  const [viewMode, setViewMode] = useState<ProjectViewMode>(() =>
    initial.sub === "lean" ? fromLeanMode(initial.leanMode) : fromCardMode(initial.cardMode),
  );
  const cardMode = CARD_MODE_MAP[viewMode];
  const leanMode = LEAN_MODE_MAP[viewMode];
  const [landingActive, setLandingActive] = useState<boolean>(() => !initialHasDeepLink && !getToken());

  // Unified spatial scope & camera commands shared between Topbar, TopographyCanvas, and CosmosCanvas
  const [cosmosScope, setCosmosScope] = useState<"universe" | "galaxy">(initialInGalaxy ? "galaxy" : "universe");
  const cmdSeqRef = useRef(0);
  const [cameraCmd, setCameraCmd] = useState<SpatialCameraCommand | null>(null);

  const dispatchCamera = useCallback(
    (kind: SpatialCameraCommand["kind"], cardCode?: string) => {
      cmdSeqRef.current += 1;
      setCameraCmd({ seq: cmdSeqRef.current, kind, cardCode });
    },
    [],
  );

  const consumeCameraCmd = useCallback((seq: number) => {
    setCameraCmd(cur => (cur && cur.seq === seq ? null : cur));
  }, []);

  useEffect(() => {
    if (cosmosScope === "galaxy") {
      setCameraCmd(cur => (cur?.kind === "universe" ? null : cur));
    }
  }, [cosmosScope]);

  const [projects, setProjects] = useState<ProjectSummary[]>([]);
  const [projectsLoaded, setProjectsLoaded] = useState(false);
  const [selectedProjectId, setSelectedProjectId] = useState<string>(initial.projectId);

  const [user, setUser] = useState<UserProfile | null>(null);
  const [authChecking, setAuthChecking] = useState(() => Boolean(getToken()));
  const [authVersion, setAuthVersion] = useState(0);
  const [authOpen, setAuthOpen] = useState(false);
  const [cmdkOpen, setCmdkOpen] = useState(false);
  const [govProjectId, setGovProjectId] = useState<string | null>(null);
  const [govResetSeq, setGovResetSeq] = useState(0);
  const isMobileViewport = useMediaQuery("(max-width: 768px)");
  const [crumbMenuOpen, setCrumbMenuOpen] = useState(false);
  const [crumbMenuPos, setCrumbMenuPos] = useState<{ top: number; left: number } | null>(null);
  const crumbBtnRef = useRef<HTMLButtonElement | null>(null);
  const crumbMenuRef = useRef<HTMLDivElement | null>(null);

  // Cross-view deep links
  const [dossierCard, setDossierCard] = useState<DossierTarget | null>(
    initial.card && initial.projectId ? { projectId: initial.projectId, cardCode: initial.card } : null,
  );
  const [dossierHistory, setDossierHistory] = useState<DossierTarget[]>([]);
  const [dossierMaximized, setDossierMaximized] = useState(false);
  const [sessionDrawer, setSessionDrawer] = useState<{
    sessionId: string;
    fallbackClaim?: ActiveClaimRow | null;
  } | null>(null);
  const [jobDrawer, setJobDrawer] = useState<{
    jobId: string;
    view: JobDrawerView;
    fallbackJob?: OpsJobRow | null;
    returnToSession?: { sessionId: string; fallbackClaim?: ActiveClaimRow | null } | null;
    returnToCard?: ReturnToCardState | null;
  } | null>(initial.job ? { jobId: initial.job, view: "overview" } : null);
  const [leanDocTarget, setLeanDocTarget] = useState<{ path: string; line?: number } | null>(initial.doc ? { path: initial.doc, line: initial.line } : null);
  const [repairModalCard, setRepairModalCard] = useState<ProjectCardItem | null>(null);
  const [agentRunId, setAgentRunId] = useState<string | null>(null);
  const [startAgentModal, setStartAgentModal] = useState<{ projectId: string; cardCode?: string | null; resumeTarget?: ResumeAgentTarget | null } | null>(null);
  const [leaderboardRefresh, setLeaderboardRefresh] = useState(0);

  const isSpatialStage = domain === "cosmos" && subview === "cards" && cardMode === "cosmos";
  const isLean3D = domain === "cosmos" && subview === "lean" && leanMode === "constellation";
  const isImmersive3D = isSpatialStage || isLean3D;
  const isDarkHud = isImmersive3D && theme === "dark";

  // Follow OS color scheme dynamically when user has not explicitly locked a theme override
  useEffect(() => {
    if (typeof window === "undefined" || !window.matchMedia) return;
    const mq = window.matchMedia("(prefers-color-scheme: light)");
    const onChange = (ev: MediaQueryListEvent) => {
      if (readStoredTheme()) return;
      setTheme(ev.matches ? "light" : "dark");
    };
    mq.addEventListener("change", onChange);
    return () => mq.removeEventListener("change", onChange);
  }, []);

  // Apply theme attribute to document root atomically before paint
  useLayoutEffect(() => {
    const root = document.documentElement;
    const prev = root.getAttribute("data-theme");
    const isVt = root.classList.contains("theme-transitioning");
    if (!isVt && prev && prev !== theme) {
      root.classList.add("theme-switching");
    }
    applyThemeDom(root, theme);
    if (!isVt && prev && prev !== theme) {
      void root.offsetHeight;
      const raf = window.requestAnimationFrame(() => root.classList.remove("theme-switching"));
      return () => {
        window.cancelAnimationFrame(raf);
        root.classList.remove("theme-switching");
      };
    }
  }, [theme]);

  const preloadOppositeRealm = useCallback(() => {
    if (!isSpatialStage) return;
    const next: ThemeMode = theme === "dark" ? "light" : "dark";
    if (preloadedRealmsRef.current[next]) return;
    preloadedRealmsRef.current[next] = true;
    void preloadSpatialRealm(next).catch(() => {
      preloadedRealmsRef.current[next] = false;
    });
  }, [isSpatialStage, theme]);

  const toggleTheme = useCallback(
    async (origin?: { x: number; y: number }) => {
      const prevTransition = activeTransitionRef.current;
      if (prevTransition) {
        activeTransitionRef.current = null;
        try {
          prevTransition.skipTransition();
        } catch {}
      }
      const seq = ++transitionSeqRef.current;
      const root = document.documentElement;
      const current: ThemeMode = root.getAttribute("data-theme") === "light" ? "light" : theme === "light" ? "light" : "dark";
      const next: ThemeMode = current === "dark" ? "light" : "dark";
      writeStorage(THEME_KEY, next);

      const applyDomAndState = () => {
        flushSync(() => {
          setTheme(next);
        });
        applyThemeDom(root, next);
      };

      const cleanupTransition = () => {
        if (seq !== transitionSeqRef.current) return;
        root.classList.remove("theme-transitioning");
        root.style.removeProperty("--vt-x");
        root.style.removeProperty("--vt-y");
        root.style.removeProperty("--vt-r");
        root.style.removeProperty("--vt-duration");
        spatialVtSuspendRef.current?.(false);
      };

      if (!origin || prefersReducedMotion() || typeof document.startViewTransition !== "function") {
        cleanupTransition();
        applyDomAndState();
        return;
      }

      const wasTargetWarm = isSpatialStage && warmRealmsRef.current[next];
      try {
        if (isSpatialStage && !wasTargetWarm) {
          preloadedRealmsRef.current[next] = true;
          await preloadSpatialRealm(next).catch(() => {
            preloadedRealmsRef.current[next] = false;
          });
          if (seq !== transitionSeqRef.current) return;
        }
        const { x, y } = origin;
        const radius = Math.hypot(Math.max(x, window.innerWidth - x), Math.max(y, window.innerHeight - y));
        root.style.setProperty("--vt-x", `${x}px`);
        root.style.setProperty("--vt-y", `${y}px`);
        root.style.setProperty("--vt-r", `${Math.ceil(radius)}px`);
        root.style.setProperty("--vt-duration", `${THEME_TRANSITION_DURATION_MS}ms`);
        root.classList.add("theme-transitioning");
        const transition = document.startViewTransition(async () => {
          applyDomAndState();
          if (isSpatialStage && !wasTargetWarm) await waitForNextFrames(1, 160);
        });
        activeTransitionRef.current = transition;
        transition.ready
          .then(() => {
            if (seq === transitionSeqRef.current) spatialVtSuspendRef.current?.(true);
          })
          .catch(() => {});
        transition.finished
          .catch(() => {})
          .finally(() => {
            if (activeTransitionRef.current === transition) activeTransitionRef.current = null;
            cleanupTransition();
          });
      } catch {
        activeTransitionRef.current = null;
        cleanupTransition();
        if (seq === transitionSeqRef.current) applyDomAndState();
      }
    },
    [theme, isSpatialStage],
  );

  const handleThemeToggleClick = useCallback(
    (e: ReactMouseEvent<HTMLButtonElement>) => {
      const rect = e.currentTarget.getBoundingClientRect();
      void toggleTheme({ x: rect.left + rect.width / 2, y: rect.top + rect.height / 2 });
    },
    [toggleTheme],
  );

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
      setAuthChecking(false);
      return;
    }
    try {
      const me = await apiFetch<UserProfile>("/api/user/me");
      setUser(me);
      setLandingActive(false);
    } catch {
      setUser(null);
    } finally {
      setAuthChecking(false);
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
      setDomain(cur => {
        if (cur === "governance") {
          history.replaceState(null, "", viewURL("cosmos"));
          return "cosmos";
        }
        return cur;
      });
      void loadProjects();
    };
    window.addEventListener("voirilean:auth-expired", onAuthExpired);
    return () => window.removeEventListener("voirilean:auth-expired", onAuthExpired);
  }, [loadProjects]);

  const inProjectView =
    domain === "cosmos" &&
    (cosmosScope === "galaxy" || subview !== "cards" || cardMode !== "cosmos");

  // Eagerly prefetch CardPracticalViews so 3D -> 2D switch runs without Suspense flash
  useEffect(() => {
    if (inProjectView) void import("./cosmos/CardPracticalViews");
  }, [inProjectView]);

  // Warm primary top-level view chunks once idle so switching tabs rarely flashes Suspense fallback
  useEffect(() => {
    const timer = window.setTimeout(() => {
      void import("./mission/MissionControlView");
      void import("./grid/ComputeGridView");
      void import("./Leaderboard");
      void import("./stats/StatsView");
      void import("./AdminPanel");
      void import("./AccountView");
      void import("./dossier/CardDossierDrawer");
      void import("./mission/SessionJobsDrawer");
      void import("./mission/JobDetailDrawer");
      void import("./mission/AgentRunDrawer");
    }, 900);
    return () => window.clearTimeout(timer);
  }, []);

  // Reset scroll position when switching project subviews / modes so headers are never occluded under sticky dock
  useEffect(() => {
    if (domain === "cosmos" && inProjectView) {
      window.scrollTo?.(0, 0);
    }
  }, [domain, inProjectView, selectedProjectId, subview, cardMode, leanMode]);

  const needsSnapshot =
    (domain === "cosmos" || cmdkOpen || Boolean(dossierCard)) &&
    (projectsLoaded || Boolean(selectedProjectId));
  const { snapshot, loading: snapshotLoading, connection, refresh: refreshSnapshot } = useSnapshot(
    needsSnapshot,
    selectedProjectId || undefined,
    authVersion,
    subview !== "lean" && !cmdkOpen,
  );
  const isProjectSwitching = Boolean(selectedProjectId && snapshot && snapshot.project.id !== selectedProjectId);
  const effectiveSnapshotLoading = snapshotLoading || isProjectSwitching;
  const hubConnection = useSseConnectionState();
  const showLiveBadge = domain === "cosmos" || domain === "mission" || domain === "grid" || hubConnection === "live";
  const effectiveLiveConn = inProjectView ? connection : hubConnection;
  const universeGraphs = useUniverseCardGraphs(
    isSpatialStage && projectsLoaded,
    projects,
    snapshot,
    authVersion,
    needsSnapshot ? selectedProjectId || undefined : undefined,
  );

  const activeProject = useMemo(() => projects.find(p => p.id === selectedProjectId) || null, [projects, selectedProjectId]);

  // Sync URL query params (keep `/` completely clean while at Universe Galaxy Cluster!)
  useEffect(() => {
    const inDocsView = inProjectView && subview === "docs";
    replaceQueryParams({
      view: domain === "cosmos" ? null : domain,
      tab: domain === "account" && accountTab !== "security" ? accountTab : null,
      projectId: inProjectView ? selectedProjectId || null : null,
      sub: inProjectView && subview !== "cards" ? subview : null,
      cardMode: inProjectView && subview === "cards" && cardMode !== "cosmos" ? cardMode : null,
      leanMode: inProjectView && subview === "lean" && leanMode !== "constellation" ? leanMode : null,
      doc: inDocsView ? leanDocTarget?.path || null : null,
      line: inDocsView && leanDocTarget?.line ? String(leanDocTarget.line) : null,
      card: dossierCard?.cardCode || null,
      job: jobDrawer?.jobId || null,
      ...(domain !== "governance" ? { sec: null, gProject: null, ptab: null, sg: null } : {}),
      ...(domain !== "mission" ? { mtab: null, mfilter: null, mwin: null, q: null } : {}),
      ...(domain !== "grid" ? { mine: null } : {}),
      ...(domain !== "stats" ? { gran: null, range: null, userId: null, model: null, sproj: null, tscope: null } : {}),
      ...(!(inProjectView && subview === "overview") ? { omode: null } : {}),
    });
  }, [domain, accountTab, inProjectView, selectedProjectId, subview, cardMode, leanMode, leanDocTarget?.path, leanDocTarget?.line, dossierCard?.cardCode, jobDrawer?.jobId]);

  useEffect(() => {
    if (!crumbMenuOpen) { setCrumbMenuPos(null); return; }
    const updatePos = () => {
      const r = crumbBtnRef.current?.getBoundingClientRect();
      if (!r) { setCrumbMenuOpen(false); return; }
      setCrumbMenuPos({ top: Math.round(r.bottom + 8), left: Math.max(8, Math.min(Math.round(r.left), Math.max(8, window.innerWidth - 268))) });
    };
    updatePos();
    const onDown = (e: MouseEvent) => {
      const t = e.target as Node;
      if (crumbMenuRef.current?.contains(t) || crumbBtnRef.current?.contains(t)) return;
      setCrumbMenuOpen(false);
      crumbBtnRef.current?.blur();
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      e.preventDefault();
      e.stopPropagation();
      setCrumbMenuOpen(false);
    };
    const onScrollOrResize = () => updatePos();
    document.addEventListener("mousedown", onDown);
    window.addEventListener("keydown", onKey, true);
    window.addEventListener("resize", onScrollOrResize);
    window.addEventListener("scroll", onScrollOrResize, true);
    return () => {
      document.removeEventListener("mousedown", onDown);
      window.removeEventListener("keydown", onKey, true);
      window.removeEventListener("resize", onScrollOrResize);
      window.removeEventListener("scroll", onScrollOrResize, true);
    };
  }, [crumbMenuOpen]);

  useEffect(() => {
    const onPop = () => {
      const next = parseInitialLocation();
      setDomain(next.view);
      setAccountTab(next.accountTab);
      if (next.projectId) {
        setSelectedProjectId(next.projectId);
        setCosmosScope("galaxy");
        setLandingActive(false);
      } else if (next.sub === "cards" && next.cardMode === "cosmos") {
        setCosmosScope("universe");
        if (next.view !== "cosmos") setLandingActive(false);
      } else if (next.view !== "cosmos") {
        setLandingActive(false);
      }
      setSubview(next.sub);
      setViewMode(next.sub === "lean" ? fromLeanMode(next.leanMode) : fromCardMode(next.cardMode));
    };
    window.addEventListener("popstate", onPop);
    return () => window.removeEventListener("popstate", onPop);
  }, []);

  const goToUniverseCluster = useCallback(() => {
    setLandingActive(false);
    setDomain("cosmos");
    setSubview("cards");
    setViewMode("3d");
    setCosmosScope("universe");
    setDossierCard(null);
    dispatchCamera("universe");
  }, [dispatchCamera]);

  const navigateDomain = useCallback((next: DomainId, params?: Record<string, string | undefined>) => {
    setLandingActive(false);
    if (next === "cosmos" && !params) {
      history.pushState(null, "", viewURL("cosmos"));
      goToUniverseCluster();
      window.scrollTo?.(0, 0);
      return;
    }
    if (next === "governance" && !params && domain === "governance" && govProjectId) {
      setGovResetSeq(s => s + 1);
      window.scrollTo?.(0, 0);
      return;
    }
    history.pushState(null, "", viewURL(next, params));
    setDomain(next);
    window.scrollTo?.(0, 0);
  }, [domain, govProjectId, goToUniverseCluster]);

  const openAccount = useCallback((tab: AccountTab = "security", pane?: "workspace" | "mcp" | "worker") => {
    if (!user) {
      setAuthOpen(true);
      return;
    }
    setLandingActive(false);
    history.pushState(null, "", viewURL("account", tab === "security" ? undefined : { tab }));
    setDomain("account");
    setAccountTab(tab);
    setOnboardingPane(pane ?? null);
    window.scrollTo?.(0, 0);
  }, [user]);

  const goToGalaxyOverview = useCallback(
    (pid?: string) => {
      const targetId = pid || selectedProjectId || projects[0]?.id || "";
      if (targetId && targetId !== selectedProjectId) setSelectedProjectId(targetId);
      setLandingActive(false);
      setDomain("cosmos");
      setSubview("cards");
      setViewMode("3d");
      setCosmosScope("galaxy");
      dispatchCamera("project");
    },
    [dispatchCamera, projects, selectedProjectId],
  );

  const closeAllDrawers = useCallback((preserveCardContext = false) => {
    setDossierCard(null);
    if (!preserveCardContext) {
      setDossierHistory([]);
      setDossierMaximized(false);
    }
    setSessionDrawer(null);
    setJobDrawer(null);
    setAgentRunId(null);
  }, []);

  const openCardDossier = useCallback(
    (
      cardCode: string,
      projectId?: string,
      opts?: {
        tab?: "overview" | "sessions" | "notes";
        highlightJobId?: string;
        highlightSessionId?: string | null;
        initialDetail?: PanelCardDetailResponse | null;
      },
    ) => {
      const pid = projectId || selectedProjectId || projects[0]?.id || "";
      if (!pid) return;
      setLandingActive(false);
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
      setLandingActive(false);
      setDomain("cosmos");
      setSubview("cards");
      setViewMode("3d");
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
      returnToCard: ReturnToCardState | null = null,
    ) => {
      closeAllDrawers(Boolean(returnToCard));
      setJobDrawer({ jobId, view, fallbackJob, returnToSession, returnToCard });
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
    setLandingActive(false);
    setDomain("cosmos");
    setCosmosScope("galaxy");
    setSubview("docs");
    setLeanDocTarget({ path, line });
  }, []);

  const handleLeanDocChange = useCallback((path: string | null, line?: number) => {
    setLeanDocTarget(prev => {
      if (!path) return prev === null ? prev : null;
      if (prev && prev.path === path && prev.line === line) return prev;
      return { path, line };
    });
  }, []);

  const handleLogout = async () => {
    if (!(await confirmDialog({
      title: "退出登录",
      message: "确定要退出当前账号吗？",
      confirmLabel: "退出登录",
      danger: true,
    }))) return;
    setToken(null);
    setUser(null);
    setAuthVersion(v => v + 1);
    if (domain === "account" || domain === "governance") {
      history.pushState(null, "", viewURL("cosmos"));
      setDomain("cosmos");
    }
    void loadProjects();
  };

  const handleAuthSuccess = (mode: "login" | "register") => {
    setLandingActive(false);
    setAuthVersion(v => v + 1);
    void loadUser();
    void loadProjects();
    if (mode === "register") {
      history.pushState(null, "", viewURL("account", { tab: "onboarding" }));
      setDomain("account");
      setAccountTab("onboarding");
      setOnboardingPane("workspace");
      window.scrollTo?.(0, 0);
    }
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

  const handleSpatialScopeChange = useCallback(
    (scope: SpatialScope) => {
      setCosmosScope(scope === "project" ? "galaxy" : "universe");
      if (scope === "project") setLandingActive(false);
    },
    [],
  );

  const isUniverseOverview =
    domain === "cosmos" && subview === "cards" && cardMode === "cosmos" && cosmosScope === "universe";

  const handleBrandClick = useCallback(() => {
    if (isUniverseOverview) {
      setLandingActive(v => !v);
    } else {
      setLandingActive(false);
      goToUniverseCluster();
    }
  }, [isUniverseOverview, goToUniverseCluster]);

  const canAccessGovernance = Boolean(user && (user.permission === "ADMIN" || user.adminProjectIds.length > 0));

  const visibleDomains = useMemo(() => (canAccessGovernance ? domains : domains.filter(d => d.id !== "governance")), [canAccessGovernance]);

  useEffect(() => {
    if (!authChecking && domain === "governance" && !canAccessGovernance) {
      history.replaceState(null, "", viewURL("cosmos"));
      setDomain("cosmos");
      toast.info("当前账号暂无治理权限");
    }
  }, [authChecking, domain, canAccessGovernance]);

  const pendingApprovalProjectIds = useMemo(() => {
    if (
      snapshot?.project.id &&
      snapshot.nodes.some(n => n.status === "pending_approval" || n.status === "needs_human_review")
    ) {
      return [snapshot.project.id];
    }
    return [];
  }, [snapshot?.project.id, snapshot?.nodes]);

  const hasPendingGovernance = useMemo(
    () =>
      pendingApprovalProjectIds.length > 0 ||
      (snapshot?.project.pendingDependencyRequests ?? 0) > 0 ||
      projects.some(p => (p.pendingDependencyRequests ?? 0) > 0),
    [pendingApprovalProjectIds.length, snapshot?.project.pendingDependencyRequests, projects],
  );

  const fallback = (
    <div className="vl-page-skeleton" role="status" aria-label="正在载入视图">
      <span className="vl-skel-bar is-short" />
      <span className="vl-skel-bar is-title" />
      <div className="vl-skel-grid">
        <span className="vl-skel-card" />
        <span className="vl-skel-card" />
        <span className="vl-skel-card" />
      </div>
    </div>
  );

  const spatialOccluded = Boolean(dossierCard || sessionDrawer || jobDrawer || agentRunId || startAgentModal || repairModalCard || cmdkOpen || authOpen);

  const spatialSceneProps: SpatialSceneProps = useMemo(
    () => ({
      projects,
      activeProjectId: selectedProjectId,
      snapshot,
      universeGraphs,
      scope: cosmosScope === "galaxy" ? "project" : "universe",
      landingActive: isUniverseOverview && landingActive,
      suspended: spatialOccluded,
      cameraCmd,
      onConsumeCameraCmd: consumeCameraCmd,
      onScopeChange: handleSpatialScopeChange,
      onSelectProject: pid => setSelectedProjectId(pid),
      onOpenDossier: (code, detail) => openCardDossier(code, undefined, { initialDetail: detail }),
      onSwitchTo2D: () => {
        setCosmosScope("galaxy");
        setSubview("cards");
        setViewMode("2d");
      },
    }),
    [
      projects,
      selectedProjectId,
      snapshot,
      universeGraphs,
      cosmosScope,
      isUniverseOverview,
      landingActive,
      spatialOccluded,
      cameraCmd,
      consumeCameraCmd,
      handleSpatialScopeChange,
      openCardDossier,
    ],
  );

  const spatialLoadingLabel = theme === "light" ? "正在加载昼山全景…" : "正在加载星图空间…";
  const spatialFallback = (
    <div className="vl-spatial-fallback">
      <LeanLoadingOverlay dark={theme === "dark"} label={spatialLoadingLabel} />
    </div>
  );

  return (
    <div className={`vl-shell${isImmersive3D ? " is-cosmos is-spatial" : ""}${isUniverseOverview && landingActive ? " is-landing" : ""}`}>
      {/* Single-Row Floating Capsule Header */}
      <header className={`vl-topbar ${isDarkHud ? "cosmos-hud-dark" : ""}`}>
        {/* Left Capsule: Brand + Live Breadcrumb (No Project Dropdown!) */}
        <div className="vl-capsule vl-glass vl-topbar-left">
          <button
            type="button"
            className="vl-brand-btn"
            onClick={handleBrandClick}
            title={
              isUniverseOverview
                ? landingActive
                  ? "进入 Voirilean 总览全景"
                  : "返回 Voirilean 封面"
                : "返回 Voirilean 总览全景"
            }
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
                <span className="vl-crumb-sep" aria-hidden="true">/</span>
                <span className="vl-crumb-btn active">星系群全景</span>
              </>
            ) : (
              <>
                {activeProject && (
                  <>
                    <span className="vl-crumb-sep" aria-hidden="true">/</span>
                    {projects.length > 1 ? (
                      <div className="vl-crumb-menu-wrap">
                        <button
                          ref={crumbBtnRef}
                          type="button"
                          className="vl-crumb-btn vl-crumb-project active"
                          aria-haspopup="menu"
                          aria-expanded={crumbMenuOpen}
                          onClick={() => setCrumbMenuOpen(v => !v)}
                          title={`切换项目（${activeProject.id} · ${activeProject.title}）`}
                        >
                          <ArrowLeft size={12} className="vl-crumb-mobile-arrow" />
                          <span className="vl-crumb-label">{activeProject.title}</span>
                          <ChevronDown size={12} style={{ opacity: 0.72, flexShrink: 0 }} />
                        </button>
                        {crumbMenuOpen && crumbMenuPos && createPortal(
                          <div
                            ref={crumbMenuRef}
                            className={`vl-crumb-menu vl-glass${isDarkHud ? " cosmos-hud-dark" : ""}`}
                            role="menu"
                            aria-label="切换项目"
                            style={{ position: "fixed", top: crumbMenuPos.top, left: crumbMenuPos.left }}
                          >
                            {projects.map(p => (
                              <button
                                key={p.id}
                                type="button"
                                role="menuitem"
                                className={`vl-crumb-menu-item${p.id === activeProject.id ? " active" : ""}`}
                                onClick={() => {
                                  setCrumbMenuOpen(false);
                                  crumbBtnRef.current?.blur();
                                  if (p.id !== activeProject.id) setSelectedProjectId(p.id);
                                  else if (subview !== "cards" || cardMode !== "cosmos") goToGalaxyOverview(p.id);
                                }}
                              >
                                <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8, width: "100%" }}>
                                  <span style={{ fontWeight: 600 }}>{p.title}</span>
                                  {p.id === activeProject.id && <Check size={13} style={{ flexShrink: 0 }} />}
                                </div>
                                <span className="vl-crumb-menu-sub mono">{p.id}</span>
                              </button>
                            ))}
                          </div>,
                          document.body,
                        )}
                      </div>
                    ) : (
                      <span className="vl-crumb-btn vl-crumb-project active" title={`${activeProject.id} · ${activeProject.title}`}>
                        <span className="vl-crumb-label">{activeProject.title}</span>
                      </span>
                    )}
                  </>
                )}
                <span className="vl-crumb-sep" aria-hidden="true">/</span>
                <SlidingTabs<ProjectSubview>
                  variant="dock-inline"
                  className="vl-topbar-subtabs"
                  ariaLabel="项目主视角"
                  value={subview === "overview" || subview === "docs" ? null : subview}
                  onChange={next => {
                    setCosmosScope("galaxy");
                    setSubview(next);
                  }}
                  items={[
                    { value: "cards", label: <><Layers size={13} /> 任务卡</> },
                    { value: "lean", label: <><Code2 size={13} /> Lean 代码</> },
                  ]}
                />
              </>
            )
          ) : (
            <>
              <span className="vl-crumb-sep" aria-hidden="true">/</span>
              <span className={`vl-crumb-btn${domain === "governance" && govProjectId ? "" : " active"}`}>
                {domain === "account" ? "设置" : domains.find(d => d.id === domain)?.title}
              </span>
              {domain === "governance" && govProjectId && (
                <>
                  <span className="vl-crumb-sep vl-crumb-sub" aria-hidden="true">/</span>
                  <span className="vl-crumb-btn vl-crumb-sub active mono">{govProjectId}</span>
                </>
              )}
            </>
          )}
        </div>

        {/* Center Capsule: ALL 5 Top-Level Domains Centered via 3-Column Grid (Desktop only — single nav landmark) */}
        {!isMobileViewport && (
          <div className="vl-capsule vl-glass vl-domain-nav-capsule">
            <SlidingTabs
              variant="domain"
              role="navigation"
              ariaLabel="主领域导航"
              value={domain === "account" ? null : domain}
              onChange={navigateDomain}
              items={visibleDomains.map(d => ({
                value: d.id,
                title: d.id === "cosmos" && domain === "cosmos" && inProjectView ? "返回多项目星系群全景" : d.title,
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
          </div>
        )}

        {/* Right Capsule: Global Utilities ONLY (Live SSE · ⌘K · Theme · User) */}
        <div className="vl-topbar-right">
          <div className="vl-capsule vl-glass">
            {showLiveBadge && (
              <span className="vl-sse-pill" title={ effectiveLiveConn === "live" ? "实时推送通道已连接 · 自动同步任务卡、作业与算力状态" : "正在自动重连实时推送通道" }>
                <span className={`vl-dot dot-${effectiveLiveConn}`} />
                <span>{effectiveLiveConn === "live" ? "实时" : "重连"}</span>
              </span>
            )}
            <button type="button" className="vl-kbd-btn" onClick={() => setCmdkOpen(true)} title="全局检索 (⌘K)" aria-label="全局检索">
              <Search size={14} />
              <span>检索</span>
              <kbd>⌘K</kbd>
            </button>

            <button
              type="button"
              className="icon-button vl-theme-toggle-btn"
              title={theme === "dark" ? "切换至浅色模式" : "切换至深色模式"}
              onPointerEnter={preloadOppositeRealm}
              onFocus={preloadOppositeRealm}
              onClick={handleThemeToggleClick}
              aria-label={theme === "dark" ? "切换为浅色主题" : "切换为深色主题"}
            >
              <span className="vl-theme-icon-slot" aria-hidden="true">
                <span className={`vl-theme-icon${theme === "dark" ? " is-visible" : ""}`}>
                  <Sun size={15} />
                </span>
                <span className={`vl-theme-icon${theme === "light" ? " is-visible" : ""}`}>
                  <Moon size={14} />
                </span>
              </span>
            </button>

            {user ? (
              <button
                type="button"
                className={`vlm-btn vlm-btn-ghost vl-topbar-user${domain === "account" ? " active" : ""}`}
                onClick={() => openAccount("security")}
                title={`设置 · ${user.displayName || user.username} (@${user.username} · ${user.permission})`}
              >
                {user.displayName || user.username}
              </button>
            ) : authChecking ? (
              <span className="vl-topbar-user-skel" aria-hidden="true" />
            ) : (
              <button type="button" className="vlm-btn vlm-btn-cta vl-topbar-cta vl-login-cta" onClick={() => setAuthOpen(true)}>
                <span className="vl-login-full">参与协作</span>
                <span className="vl-login-short">协作</span>
                <ArrowUpRight size={13} strokeWidth={1.75} />
              </button>
            )}
          </div>
        </div>
      </header>

      {/* Main Content Area */}
      <main>
        {/* Left-Edge Vertical Icon-Only Mode Rail (OUTSIDE Suspense so lazy route loads NEVER hide/remount it!) */}
        {domain === "cosmos" && !isUniverseOverview && (subview === "cards" || subview === "lean") && (
          <div
            className={`vl-mode-rail vl-glass${isDarkHud ? " cosmos-hud-dark" : ""}`}
            role="toolbar"
            aria-label={subview === "cards" ? "任务卡视图模式" : "Lean 代码视图模式"}
          >
            <SlidingTabs<ProjectViewMode>
              variant="rail"
              ariaLabel={subview === "cards" ? "任务卡展示模式" : "Lean 代码展示模式"}
              value={viewMode}
              onChange={next => {
                setViewMode(next);
                if (next === "3d") setCosmosScope("galaxy");
              }}
              items={[
                { value: "3d", label: <Sparkles size={16} />, title: subview === "cards" ? "3D 视图" : "3D 星群" },
                { value: "2d", label: <Network size={16} />, title: subview === "cards" ? "2D 拓扑" : "2D 模块图" },
                {
                  value: "list",
                  label: subview === "cards" ? <Table2 size={16} /> : <Grid2x2 size={16} />,
                  title: subview === "cards" ? "卡片清单" : "模块分布",
                },
              ]}
            />
          </div>
        )}

        {/* Dual-Realm Spatial Canvas: Lazy first mount, desktop warm-standby with 180s eviction */}
        {isSpatialStage && (
          <>
            <SpatialRealmHost
              theme={theme}
              isMobile={isMobileViewport}
              sceneProps={spatialSceneProps}
              fallback={spatialFallback}
              vtSuspendRef={spatialVtSuspendRef}
              warmRealmsRef={warmRealmsRef}
            />

            {!projectsLoaded && !(isUniverseOverview && landingActive) && (
              <LeanLoadingOverlay dark={theme === "dark"} label={spatialLoadingLabel} />
            )}

            {isUniverseOverview && (
              <LandingOverlay
                active={landingActive}
                theme={theme}
                projects={projects}
                authenticated={Boolean(user)}
                onEnterOverview={() => setLandingActive(false)}
                onJoinCollaborate={() => setAuthOpen(true)}
              />
            )}

            {!(isUniverseOverview && landingActive) && (
              <SpatialTelemetryBar
                theme={theme}
                scope={cosmosScope === "galaxy" ? "project" : "universe"}
                projects={projects}
                activeProject={activeProject}
                snapshot={snapshot}
                universeGraphs={universeGraphs}
                onOpenFrontierCard={(pid, code) => openCardDossier(code, pid)}
                onOpenOverview={() => {
                  setCosmosScope("galaxy");
                  setSubview("overview");
                }}
                onOpenDocs={() => {
                  setCosmosScope("galaxy");
                  setSubview("docs");
                }}
                onSwitchTo2D={() => {
                  setCosmosScope("galaxy");
                  setSubview("cards");
                  setViewMode("2d");
                }}
              />
            )}
          </>
        )}

        <Suspense fallback={fallback}>

          {domain === "cosmos" && subview === "cards" && cardMode !== "cosmos" && (
            <CardPracticalViews
              snapshot={snapshot}
              loading={effectiveSnapshotLoading}
              mode={cardMode}
              onOpenDossier={code => openCardDossier(code)}
              onLocateIn3D={code => locateIn3D(code)}
            />
          )}

          {domain === "cosmos" && subview === "lean" && (
            <LeanAtlasView
              snapshot={snapshot}
              loading={effectiveSnapshotLoading}
              theme={theme}
              mode={leanMode}
              suspended={spatialOccluded}
              onChangeMode={m => setViewMode(fromLeanMode(m))}
              onOpenFile={openLeanPath}
              onOpenCardDossier={code => openCardDossier(code)}
              onOpenOverview={() => {
                setCosmosScope("galaxy");
                setSubview("overview");
              }}
              onOpenDocs={() => {
                setCosmosScope("galaxy");
                setSubview("docs");
              }}
            />
          )}

          {domain === "cosmos" && subview === "overview" && (
            <ProjectOverviewEditor
              variant="page"
              project={activeProject}
              snapshot={snapshot}
              user={user}
              onOpenLeanPath={(path, line) => openLeanPath(path, line)}
              onOpenDocs={() => {
                setCosmosScope("galaxy");
                setSubview("docs");
              }}
              onSaved={() => void refreshSnapshot(true)}
            />
          )}

          {domain === "cosmos" && subview === "docs" && activeProject && (
            <section className="vl-main-workspace full-bleed vlm-page" style={{ gap: 12 }} aria-label="项目文件">
              <div className="vlm-masthead-top" style={{ paddingBottom: 10, borderBottom: "1px solid var(--vl-m-line)" }}>
                <div className="vlm-stack" style={{ gap: 2 }}>
                  <div className="vlm-eyebrow" style={{ textTransform: "none" }}>{activeProject.title} · 项目源码、文档与数学笔记只读浏览</div>
                  <h1 className="vlm-masthead-title">项目文件</h1>
                </div>
                {isProjectAdmin(user, activeProject.id) && (
                  <button
                    type="button"
                    className="vlm-btn vlm-btn-sm"
                    onClick={() => navigateDomain("governance", { gProject: activeProject.id, ptab: "docs" })}
                    title="前往治理中心管理项目全仓文件（上传、新建、重命名与删除）"
                  >
                    <FolderOpen size={13} /> 前往治理管理文件 ↗
                  </button>
                )}
              </div>
              <ProjectDocsDrive
                projectId={activeProject.id}
                moduleRoot={activeProject.moduleRoot}
                initialPath={leanDocTarget?.path}
                initialLine={leanDocTarget?.line}
                readOnly
                onSelectFile={handleLeanDocChange}
                onChanged={() => void refreshSnapshot(true)}
              />
            </section>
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
              onOpenWorkerBundle={() => openAccount("onboarding", "worker")}
            />
          )}

          {domain === "people" && (
            <div className="vl-main-workspace">
              <Leaderboard
                projects={projects}
                user={user}
                refreshKey={leaderboardRefresh}
                authVersion={authVersion}
                onSelect={(code, pid) => openCardDossier(code, pid)}
              />
            </div>
          )}

          {domain === "stats" && (
            <div className="vl-main-workspace">
              <StatsView projects={projects} user={user} authVersion={authVersion} />
            </div>
          )}

          {domain === "governance" && canAccessGovernance && (
            <div className="vl-main-workspace">
              <AdminPanel
                user={user}
                projects={projects}
                hasPendingProjects={hasPendingGovernance}
                pendingApprovalProjectIds={pendingApprovalProjectIds}
                resetProjectSeq={govResetSeq}
                onActiveProjectChange={setGovProjectId}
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
              initialOnboardingPane={onboardingPane}
              onConsumeOnboardingPane={() => setOnboardingPane(null)}
              onChangeTab={setAccountTab}
              onUserUpdated={() => void loadUser()}
              onNavigateDomain={navigateDomain}
              onRequestLogin={() => setAuthOpen(true)}
              onLogout={() => void handleLogout()}
            />
          )}
        </Suspense>
      </main>

      {/* Mobile Bottom Domain Tab Bar (Adaptive 5-col public / 6-col admin) */}
      {isMobileViewport && (
        <nav
          className={`vl-mobile-nav ${isDarkHud ? "cosmos-hud-dark" : ""}`}
          style={{ gridTemplateColumns: `repeat(${visibleDomains.length}, 1fr)` }}
          aria-label="主领域导航"
        >
          {visibleDomains.map(d => (
            <button
              key={d.id}
              type="button"
              className={domain === d.id ? "active" : ""}
              title={d.id === "cosmos" && domain === "cosmos" && inProjectView ? "返回多项目星系群全景" : d.title}
              onClick={() => navigateDomain(d.id)}
            >
              <d.icon size={17} />
              <span>{d.shortTitle}</span>
              {d.id === "governance" && hasPendingGovernance && (
                <span className="vl-dot dot-pending vl-mobile-nav-dot" aria-hidden="true" />
              )}
            </button>
          ))}
        </nav>
      )}

      {/* Wide 760px / Fullscreen Drawers & Start Agent Modal */}
      <Suspense fallback={null}>
        {dossierCard && (
          <CardDossierDrawer
            projectId={dossierCard.projectId || selectedProjectId}
            cardCode={dossierCard.cardCode}
            initialTab={dossierCard.initialTab}
            highlightJobId={dossierCard.highlightJobId}
            highlightSessionId={dossierCard.highlightSessionId}
            initialExpandedSessionIds={dossierCard.expandedSessionIds}
            initialDetail={dossierCard.initialDetail || null}
            snapshot={snapshot}
            user={user}
            maximized={dossierMaximized}
            onToggleMaximized={() => setDossierMaximized(v => !v)}
            previousCardCode={dossierHistory[dossierHistory.length - 1]?.cardCode ?? null}
            onBackCard={() => {
              const prev = dossierHistory[dossierHistory.length - 1];
              if (!prev) return;
              setDossierHistory(h => h.slice(0, -1));
              setDossierCard(prev);
            }}
            onClose={() => {
              setDossierCard(null);
              setDossierHistory([]);
              setDossierMaximized(false);
            }}
            onSelectCard={code =>
              setDossierCard(prev => {
                if (prev && prev.cardCode !== code) {
                  setDossierHistory(h => [...h.slice(-15), prev]);
                }
                return { projectId: prev?.projectId || selectedProjectId, cardCode: code };
              })
            }
            onLocateIn3D={code => locateIn3D(code, dossierCard.projectId || selectedProjectId)}
            onOpenJobDetail={(jobId, returnTab, expandedIds) =>
              openJobDetail(
                jobId,
                "overview",
                null,
                null,
                {
                  target: { ...dossierCard, initialTab: returnTab || dossierCard.initialTab },
                  history: dossierHistory,
                  expandedSessionIds: expandedIds || [],
                },
              )
            }
            onOpenLeanPath={(path, line) => openLeanPath(path, line)}
            onRequestRepairCard={card => setRepairModalCard(card)}
            onLaunchAgent={(pid, code) => launchAgent(pid, code)}
            onChanged={() => {
              void loadProjects();
              void refreshSnapshot(true);
            }}
          />
        )}

      {/* Global Wide 760px / Fullscreen Session Jobs Drawer */}
      {sessionDrawer && (
          <SessionJobsDrawer
            sessionId={sessionDrawer.sessionId}
            fallbackClaim={sessionDrawer.fallbackClaim || null}
            authVersion={authVersion}
            maximized={dossierMaximized}
            onToggleMaximized={() => setDossierMaximized(v => !v)}
            onClose={() => setSessionDrawer(null)}
            onOpenJobDetail={jobId => openJobDetail(jobId, "overview", null, sessionDrawer)}
            onOpenCardDossier={(code, pid, opts) => openCardDossier(code, pid, opts)}
          />
        )}

      {/* Global Wide 760px / Fullscreen Job Detail & Streaming Log Drawer */}
      {jobDrawer && (
          <JobDetailDrawer
            jobId={jobDrawer.jobId}
            initialView={jobDrawer.view || "overview"}
            fallbackJob={jobDrawer.fallbackJob || null}
            user={user}
            authVersion={authVersion}
            maximized={dossierMaximized}
            onToggleMaximized={() => setDossierMaximized(v => !v)}
            onClose={() => {
              setJobDrawer(null);
              setDossierHistory([]);
              setDossierMaximized(false);
            }}
            onBackToSession={
              jobDrawer.returnToSession
                ? () => reopenSessionDrawer(jobDrawer.returnToSession!)
                : undefined
            }
            onBackToCard={
              jobDrawer.returnToCard
                ? () => {
                    const ret = jobDrawer.returnToCard!;
                    setJobDrawer(null);
                    setDossierHistory(ret.history);
                    setDossierCard({ ...ret.target, expandedSessionIds: ret.expandedSessionIds });
                  }
                : undefined
            }
            onOpenCardDossier={(code, pid, opts) => openCardDossier(code, pid, opts)}
            onJobMutated={() => {
              void loadProjects();
              void refreshSnapshot(true);
            }}
          />
        )}

      {/* Global Wide 760px / Fullscreen Built-in Agent Run Drawer */}
      {agentRunId && (
          <AgentRunDrawer
            runId={agentRunId}
            authVersion={authVersion}
            currentUserId={user?.id ?? null}
            onClose={() => setAgentRunId(null)}
            onOpenCardDossier={(code, pid) => openCardDossier(code, pid)}
          />
        )}

      {/* Start Built-in Agent Modal */}
      {startAgentModal && (
          <StartAgentModal
            open
            user={user}
            projects={projects}
            initialProjectId={startAgentModal.projectId}
            initialCardCode={startAgentModal.cardCode}
            resumeTarget={startAgentModal.resumeTarget ?? null}
            onClose={() => setStartAgentModal(null)}
            onStarted={run => {
              setStartAgentModal(null);
              openAgentRun(run.id);
            }}
            onOpenAgentProfiles={() => {
              setStartAgentModal(null);
              openAccount("llm");
            }}
          />
        )}
      </Suspense>

      {/* Repair Target Maintenance Card Modal triggered directly from Card Dossier */}
      <CreateCardModal
        open={Boolean(repairModalCard)}
        project={projects.find(p => p.id === (dossierCard?.projectId || selectedProjectId)) || activeProject}
        existingCards={repairModalCard ? [repairModalCard] : []}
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
        canAccessGovernance={canAccessGovernance}
        loadingModules={effectiveSnapshotLoading && (isProjectSwitching || (snapshot?.modules.length ?? 0) === 0)}
        projects={projects}
        snapshot={snapshot}
        onClose={() => setCmdkOpen(false)}
        onToggleTheme={() => void toggleTheme()}
        onNavigateDomain={navigateDomain}
        onSelectProject={pid => goToGalaxyOverview(pid)}
        onOpenCard={code => openCardDossier(code)}
        onOpenLeanModule={path => openLeanPath(path)}
        onOpenCollaborate={() => openAccount("onboarding")}
      />

      {/* Auth Modal (unauthenticated only) */}
      <AuthModal open={authOpen} onClose={() => setAuthOpen(false)} onSuccess={handleAuthSuccess} />

      <DialogHost />
      <ToastHost />
    </div>
  );
}
