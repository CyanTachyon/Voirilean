import { useCallback, useEffect, useRef, useState, type FormEvent } from "react";
import { ArrowLeft, Copy, ExternalLink, FileCode, FileText, FolderKanban, Layers, Plus, Settings, Shield, Users as UsersIcon, X } from "lucide-react";
import { apiFetch, type AdminUserView, type ApprovalReviewFile, type CardApprovalContext, type ProjectSummary, type Slice, type UserProfile } from "./api";
import { ProjectDocsDrive } from "./ProjectDocsDrive";
import { VlCheckbox, VlSelect } from "./FormControls";
import type { Snapshot } from "./schema";

type AdminSection = "projects" | "users";
type ProjectConfigTab = "docs" | "cards" | "overview" | "settings";

function buildLakefileTemplate(
  slugVal: string,
  toolchainVal: string,
  withMathlib: boolean,
  revOverride: string
): string {
  const pkgName = (slugVal.trim() || "voirilean_project").replace(/[^a-zA-Z0-9_]/g, "_");
  const rawTc = toolchainVal.trim() || "leanprover/lean4:v4.16.0";
  const inferredRev = rawTc.includes(":") ? rawTc.slice(rawTc.lastIndexOf(":") + 1).trim() : rawTc;
  const rev = revOverride.trim() || inferredRev || "v4.16.0";
  const mathlibBlock = withMathlib
    ? `\n[leanOptions]\npp.unicode.fun = true\nrelaxedAutoImplicit = false\n\n[[require]]\nname = "mathlib"\ngit = "https://github.com/leanprover-community/mathlib4.git"\nrev = "${rev}"`
    : "";
  return [
    `name = "${pkgName}"`,
    `version = "0.1.0"`,
    `defaultTargets = ["Main"]${mathlibBlock}`,
    "",
    `[[lean_lib]]`,
    `name = "Specs"`,
    `srcDir = "src"`,
    "",
    `[[lean_lib]]`,
    `name = "Targets"`,
    `srcDir = "src"`,
    "",
    `[[lean_lib]]`,
    `name = "Impl"`,
    `srcDir = "src"`,
    "",
    `[[lean_lib]]`,
    `name = "Main"`,
    `srcDir = "src"`,
    "",
    `[[lean_lib]]`,
    `name = "Test"`,
    `srcDir = "test"`,
    "",
  ].join("\n");
}

export function AdminPanel({
  user,
  projects,
  onRefreshSnapshot,
}: {
  user: UserProfile | null;
  projects: ProjectSummary[];
  onRefreshSnapshot: () => void;
}) {
  const [section, setSection] = useState<AdminSection>("projects");
  const [editingProjectId, setEditingProjectId] = useState<string | null>(null);
  const [projectTab, setProjectTab] = useState<ProjectConfigTab>("docs");

  const [usersSlice, setUsersSlice] = useState<Slice<AdminUserView> | null>(null);
  const [projectSnap, setProjectSnap] = useState<Snapshot | null>(null);

  // Modals
  const [createProjectOpen, setCreateProjectOpen] = useState(false);
  const [createCardOpen, setCreateCardOpen] = useState(false);

  // Create project form
  const [slug, setSlug] = useState("");
  const [projTitle, setProjTitle] = useState("");
  const [projGoal, setProjGoal] = useState("");
  const [projToolchain, setProjToolchain] = useState("leanprover/lean4:v4.16.0");
  const [projOverview, setProjOverview] = useState("");
  const [useMathlib, setUseMathlib] = useState(false);
  const [mathlibRev, setMathlibRev] = useState("");
  const [showAdvancedDeps, setShowAdvancedDeps] = useState(false);
  const [customLakefile, setCustomLakefile] = useState("");
  const [customManifest, setCustomManifest] = useState("");
  const [createModalError, setCreateModalError] = useState("");
  const [maxChildren, setMaxChildren] = useState(32);
  const [maxDepth, setMaxDepth] = useState(10);
  const [invalidThreshold, setInvalidThreshold] = useState(3);
  const [dedupInvalid, setDedupInvalid] = useState(false);
  const [requireApproval, setRequireApproval] = useState(true);
  const [autoRollbackGenesis, setAutoRollbackGenesis] = useState(false);
  const [requireNotes, setRequireNotes] = useState(true);

  // Create card form
  const [cardCode, setCardCode] = useState("");
  const [cardTitle, setCardTitle] = useState("");
  const [cardKind, setCardKind] = useState<"SPEC" | "PROOF" | "MATH" | "DESIGN" | "MAINTENANCE">("PROOF");
  const [cardDeps, setCardDeps] = useState("");
  const [cardPaths, setCardPaths] = useState("src/Impl/CustomLemma.lean");
  const [cardTargetCode, setCardTargetCode] = useState("");
  const [cardScope, setCardScope] = useState("");
  const [cardDesc, setCardDesc] = useState("");
  const [createCardError, setCreateCardError] = useState("");
  const [creatingProject, setCreatingProject] = useState(false);
  const [creatingCard, setCreatingCard] = useState(false);
  const [actionBusy, setActionBusy] = useState<Record<string, boolean>>({});

  // Approval & File navigation state
  const [jumpFilePath, setJumpFilePath] = useState<string | null>(null);
  const [approvalContexts, setApprovalContexts] = useState<Record<string, CardApprovalContext>>({});
  const [approvalLoaded, setApprovalLoaded] = useState<Record<string, boolean>>({});
  const [activeReviewFilePath, setActiveReviewFilePath] = useState<Record<string, string>>({});
  const [reviewReasons, setReviewReasons] = useState<Record<string, string>>({});
  const [copiedPath, setCopiedPath] = useState<string | null>(null);

  // OVERVIEW.md editor
  const [overviewContent, setOverviewContent] = useState("");
  const [overviewSaved, setOverviewSaved] = useState("");
  const [overviewSaving, setOverviewSaving] = useState(false);

  // Project settings editor
  const [cfgTitle, setCfgTitle] = useState("");
  const [cfgGoal, setCfgGoal] = useState("");
  const [cfgStatus, setCfgStatus] = useState<"INITIALIZING" | "ACTIVE" | "COMPLETED" | "ARCHIVED">("ACTIVE");
  const [cfgToolchain, setCfgToolchain] = useState("");
  const [cfgMaxChildren, setCfgMaxChildren] = useState(32);
  const [cfgMaxDepth, setCfgMaxDepth] = useState(10);
  const [cfgInvalidThreshold, setCfgInvalidThreshold] = useState(3);
  const [cfgDedupInvalid, setCfgDedupInvalid] = useState(false);
  const [cfgRequireApproval, setCfgRequireApproval] = useState(true);
  const [cfgAutoRollbackGenesis, setCfgAutoRollbackGenesis] = useState(false);
  const [cfgRequireNotes, setCfgRequireNotes] = useState(true);
  const [cfgSaving, setCfgSaving] = useState(false);

  const [message, setMessage] = useState("");
  const [error, setError] = useState("");

  const activeProject = editingProjectId ? projects.find(p => p.id === editingProjectId) || null : null;
  const projectsRef = useRef(projects);
  projectsRef.current = projects;

  const syncSettingsForm = useCallback((p: ProjectSummary) => {
    setCfgTitle(p.title);
    setCfgGoal(p.goal);
    setCfgStatus(p.status);
    setCfgToolchain(p.leanToolchain);
    setCfgMaxChildren(p.config.maxChildrenPerSplit);
    setCfgMaxDepth(p.config.maxSplitDepth);
    setCfgInvalidThreshold(p.config.invalidStatementThreshold);
    setCfgDedupInvalid(p.config.deduplicateInvalidBySameUser);
    setCfgRequireApproval(p.config.requireTerminalApproval);
    setCfgAutoRollbackGenesis(p.config.autoRollbackGenesis);
    setCfgRequireNotes(p.config.requireCardNotes);
  }, []);

  const loadUsers = useCallback(async () => {
    if (!user || user.permission !== "ADMIN") return;
    try {
      const slice = await apiFetch<Slice<AdminUserView>>("/api/admin/users?begin=0&count=100");
      setUsersSlice(slice);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  }, [user]);

  const loadProjectDetails = useCallback(async (pid: string, signal?: AbortSignal) => {
    try {
      const [snap, ov] = await Promise.all([
        apiFetch<Snapshot>(`/api/snapshot?projectId=${encodeURIComponent(pid)}`, { signal }),
        apiFetch<{ content: string }>(`/api/project/overview?projectId=${encodeURIComponent(pid)}`, { signal }).catch(() => ({ content: "" })),
      ]);
      if (signal?.aborted) return;
      setProjectSnap(snap);
      setOverviewContent(ov.content || "");
      setOverviewSaved(ov.content || "");
    } catch {
      // ignore abort/fetch error
    }
  }, []);

  useEffect(() => {
    void loadUsers();
  }, [loadUsers]);

  useEffect(() => {
    if (!editingProjectId) {
      setProjectSnap(null);
      setApprovalContexts({});
      setApprovalLoaded({});
      return;
    }
    const found = projectsRef.current.find(p => p.id === editingProjectId);
    if (found) {
      syncSettingsForm(found);
    }
    const ac = new AbortController();
    setApprovalContexts({});
    setApprovalLoaded({});
    void loadProjectDetails(editingProjectId, ac.signal);
    return () => ac.abort();
  }, [editingProjectId, loadProjectDetails, syncSettingsForm]);

  useEffect(() => {
    if (!createProjectOpen && !createCardOpen) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        setCreateProjectOpen(false);
        setCreateCardOpen(false);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [createProjectOpen, createCardOpen]);

  useEffect(() => {
    if (!editingProjectId || !projectSnap) return;
    const targets = projectSnap.nodes.filter(
      n => n.status === "pending_approval" || n.status === "needs_human_review"
    );
    if (targets.length === 0) return;
    let cancelled = false;
    void (async () => {
      const next: Record<string, CardApprovalContext> = {};
      const loadedFlags: Record<string, boolean> = {};
      await Promise.all(
        targets.map(async n => {
          try {
            const ctx = await apiFetch<CardApprovalContext>(
              `/api/cards/${encodeURIComponent(n.id)}/approval-context?projectId=${encodeURIComponent(editingProjectId)}`
            );
            next[n.id] = ctx;
          } catch {
            // ignore partial context failure
          } finally {
            loadedFlags[n.id] = true;
          }
        })
      );
      if (!cancelled) {
        setApprovalContexts(prev => ({ ...prev, ...next }));
        setApprovalLoaded(prev => ({ ...prev, ...loadedFlags }));
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [editingProjectId, projectSnap]);

  if (!user || user.permission !== "ADMIN") {
    return (
      <section className="vl-panel">
        <h2>系统管理</h2>
        <p className="muted">仅管理员可以创建项目、管理项目文件、审批 TERMINAL 卡片与配置用户能力。</p>
      </section>
    );
  }

  const openProjectConfig = (p: ProjectSummary) => {
    setError("");
    setMessage("");
    setJumpFilePath(null);
    setEditingProjectId(p.id);
    setProjectTab("docs");
  };

  const openProjectFile = (path: string) => {
    setJumpFilePath(path);
    setProjectTab("docs");
  };

  const createProject = async (e: FormEvent) => {
    e.preventDefault();
    if (creatingProject) return;
    setCreatingProject(true);
    setError("");
    setMessage("");
    setCreateModalError("");
    try {
      const created = await apiFetch<ProjectSummary>("/api/admin/projects", {
        method: "POST",
        body: JSON.stringify({
          slug: slug.trim(),
          title: projTitle.trim(),
          goal: projGoal.trim(),
          leanToolchain: projToolchain.trim(),
          overviewMarkdown: projOverview.trim() || null,
          useMathlib: !customLakefile.trim() && useMathlib,
          mathlibRev: mathlibRev.trim() || null,
          lakefileToml: customLakefile.trim() || null,
          lakeManifestJson: customManifest.trim() || null,
          config: {
            maxChildrenPerSplit: Number(maxChildren),
            maxSplitDepth: Number(maxDepth),
            invalidStatementThreshold: Number(invalidThreshold),
            deduplicateInvalidBySameUser: dedupInvalid,
            requireTerminalApproval: requireApproval,
            autoRollbackGenesis,
            requireCardNotes: requireNotes,
            autoGenerateImports: true,
            allowSorryPaths: [],
          },
        }),
      });
      setMessage(`已创建项目 ${created.slug}，并自动生成 GENESIS 初始卡片`);
      setCreateProjectOpen(false);
      setSlug("");
      setProjTitle("");
      setProjGoal("");
      setProjOverview("");
      setUseMathlib(false);
      setMathlibRev("");
      setShowAdvancedDeps(false);
      setCustomLakefile("");
      setCustomManifest("");
      setCreateModalError("");
      setEditingProjectId(created.id);
      setProjectTab("docs");
      onRefreshSnapshot();
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      setCreateModalError(msg);
      setError(msg);
    } finally {
      setCreatingProject(false);
    }
  };

  const createCard = async (e: FormEvent) => {
    e.preventDefault();
    if (!activeProject || creatingCard) return;
    setCreatingCard(true);
    setError("");
    setMessage("");
    setCreateCardError("");
    try {
      const dependsOn = cardDeps.split(",").map(s => s.trim()).filter(Boolean);
      const ownedPaths = cardPaths.split(/[\n,]/).map(s => s.trim()).filter(Boolean);
      await apiFetch("/api/admin/cards", {
        method: "POST",
        body: JSON.stringify({
          projectId: activeProject.id,
          code: cardCode.trim(),
          title: cardTitle.trim(),
          kind: cardKind,
          groupCode: cardCode.trim().slice(0, 1).toUpperCase() || "G",
          dependsOn,
          ownedPaths,
          targetCode: cardTargetCode.trim() || null,
          scope: cardScope,
          description: cardDesc,
        }),
      });
      setMessage(`已在 ${activeProject.slug} 创建任务卡 ${cardCode.trim()}`);
      setCreateCardOpen(false);
      setCardCode("");
      setCardTitle("");
      setCardDeps("");
      setCardTargetCode("");
      setCardScope("");
      setCardDesc("");
      setCreateCardError("");
      onRefreshSnapshot();
      await loadProjectDetails(activeProject.id);
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      setCreateCardError(msg);
      setError(msg);
    } finally {
      setCreatingCard(false);
    }
  };

  const saveOverview = async () => {
    if (!activeProject) return;
    setOverviewSaving(true);
    setError("");
    setMessage("");
    try {
      await apiFetch(`/api/admin/projects/${encodeURIComponent(activeProject.id)}/overview`, {
        method: "PUT",
        body: JSON.stringify({ content: overviewContent }),
      });
      setOverviewSaved(overviewContent);
      setMessage(`已更新项目 ${activeProject.slug} 的 OVERVIEW.md`);
      onRefreshSnapshot();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setOverviewSaving(false);
    }
  };

  const saveProjectConfig = async (e: FormEvent) => {
    e.preventDefault();
    if (!activeProject) return;
    setCfgSaving(true);
    setError("");
    setMessage("");
    try {
      await apiFetch(`/api/admin/projects/${encodeURIComponent(activeProject.id)}/config`, {
        method: "PATCH",
        body: JSON.stringify({
          title: cfgTitle.trim(),
          goal: cfgGoal.trim(),
          status: cfgStatus,
          leanToolchain: cfgToolchain.trim(),
          maxChildrenPerSplit: Number(cfgMaxChildren),
          maxSplitDepth: Number(cfgMaxDepth),
          invalidStatementThreshold: Number(cfgInvalidThreshold),
          deduplicateInvalidBySameUser: cfgDedupInvalid,
          requireTerminalApproval: cfgRequireApproval,
          autoRollbackGenesis: cfgAutoRollbackGenesis,
          requireCardNotes: cfgRequireNotes,
        }),
      });
      setMessage(`已保存项目 ${activeProject.slug} 的配置与自治策略`);
      onRefreshSnapshot();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setCfgSaving(false);
    }
  };

  const approveTerminal = async (cardCode: string, approved: boolean) => {
    if (!activeProject || actionBusy[cardCode]) return;
    setActionBusy(prev => ({ ...prev, [cardCode]: true }));
    setError("");
    setMessage("");
    const customReason = (reviewReasons[cardCode] || "").trim();
    try {
      await apiFetch(`/api/cards/${encodeURIComponent(cardCode)}/approve?projectId=${encodeURIComponent(activeProject.id)}`, {
        method: "POST",
        body: JSON.stringify({
          approved,
          reason: customReason || (approved ? "Approved via AdminPanel" : "Rejected via AdminPanel"),
        }),
      });
      setMessage(approved ? `已审批通过 TERMINAL (${cardCode})` : `已拒绝并将项目退回 GENESIS`);
      onRefreshSnapshot();
      await loadProjectDetails(activeProject.id);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setActionBusy(prev => ({ ...prev, [cardCode]: false }));
    }
  };

  const rollbackAction = async (cardCode: string, action: string) => {
    if (!activeProject || actionBusy[cardCode]) return;
    setActionBusy(prev => ({ ...prev, [cardCode]: true }));
    setError("");
    setMessage("");
    const customReason = (reviewReasons[cardCode] || "").trim();
    try {
      await apiFetch(`/api/admin/cards/${encodeURIComponent(cardCode)}/rollback?projectId=${encodeURIComponent(activeProject.id)}`, {
        method: "POST",
        body: JSON.stringify({ action, reason: customReason || `Admin action: ${action}` }),
      });
      setMessage(`已对 ${cardCode} 执行 ${action}`);
      onRefreshSnapshot();
      await loadProjectDetails(activeProject.id);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setActionBusy(prev => ({ ...prev, [cardCode]: false }));
    }
  };

  const copyReviewCode = async (path: string, content: string) => {
    try {
      await navigator.clipboard.writeText(content);
      setCopiedPath(path);
      setTimeout(() => setCopiedPath(null), 1800);
    } catch {
      setError("剪贴板复制失败，请在「项目文件」中查看或下载。");
    }
  };

  const patchUser = async (u: AdminUserView, patch: Record<string, unknown>) => {
    setError("");
    try {
      await apiFetch(`/api/admin/users/${u.id}`, {
        method: "PATCH",
        body: JSON.stringify(patch),
      });
      await loadUsers();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const pendingApprovals = (projectSnap?.nodes || []).filter(n => n.status === "pending_approval");
  const humanReviews = (projectSnap?.nodes || []).filter(n => n.status === "needs_human_review");

  return (
    <section className="vl-panel" aria-label="管理员控制台">
      <div className="vl-panel-head">
        <div>
          <div className="eyebrow">ADMINISTRATION · MULTI-PROJECT</div>
          <h1>
            <Shield size={20} />
            <span>{activeProject && section === "projects" ? `项目配置 · ${activeProject.title}` : "系统与项目管理"}</span>
          </h1>
        </div>
        <div className="vl-panel-actions">
          <div className="vl-nav-tabs">
            <button
              type="button"
              className={section === "projects" ? "active" : ""}
              onClick={() => setSection("projects")}
            >
              <FolderKanban size={14} /> 项目管理 ({projects.length})
            </button>
            <button
              type="button"
              className={section === "users" ? "active" : ""}
              onClick={() => setSection("users")}
            >
              <UsersIcon size={14} /> 用户与权限 ({usersSlice?.totalSize ?? 0})
            </button>
          </div>
          {section === "projects" && !activeProject && (
            <button type="button" className="vl-btn primary" onClick={() => { setCreateModalError(""); setCreateProjectOpen(true); }}>
              <Plus size={15} /> 新建项目
            </button>
          )}
        </div>
      </div>

      {error && <p className="vl-error" role="alert">{error}</p>}
      {message && <p className="vl-success" role="status">{message}</p>}

      {section === "projects" && !activeProject && (
        <div className="vl-project-grid">
          {projects.length === 0 ? (
            <div className="vl-card-box">
              <p className="muted">暂无形式化项目，请点击右上角「新建项目」创建一个项目。</p>
            </div>
          ) : (
            projects.map(p => {
              const pct = p.totalCards > 0 ? Math.round((p.completedCards / p.totalCards) * 100) : 0;
              return (
                <article
                  key={p.id}
                  className="vl-project-card"
                  onClick={() => openProjectConfig(p)}
                >
                  <div className="vl-campaign-item-head">
                    <div>
                      <strong>{p.title}</strong>
                      <code style={{ marginLeft: 8 }}>{p.slug}</code>
                    </div>
                    <span className="vl-badge">{p.status}</span>
                  </div>
                  <p>{p.goal}</p>
                  <div className="vl-progress-track" aria-hidden="true">
                    <div className="vl-progress-fill" style={{ width: `${pct}%` }} />
                  </div>
                  <div className="vl-campaign-meta">
                    <span>Toolchain: {p.leanToolchain}</span>
                    <span>卡片进度: {p.completedCards}/{p.totalCards}</span>
                    <span>活跃会话: {p.activeSessions}</span>
                    <span>就绪节点: {p.readyWorkers}</span>
                    <span>Revision #{p.headRevisionSeq}</span>
                  </div>
                  <div className="vl-campaign-item-actions" onClick={e => e.stopPropagation()}>
                    <button type="button" className="vl-btn primary" onClick={() => openProjectConfig(p)}>
                      <Settings size={13} /> 进入项目配置
                    </button>
                  </div>
                </article>
              );
            })
          )}
        </div>
      )}

      {section === "projects" && activeProject && (
        <div className="vl-project-workspace">
          <div className="vl-workspace-topbar">
            <div className="vl-workspace-ident">
              <button type="button" className="vl-btn" onClick={() => setEditingProjectId(null)}>
                <ArrowLeft size={14} /> 返回项目列表
              </button>
              <code>{activeProject.slug}</code>
              <span className="vl-badge">{activeProject.status}</span>
              <span className="muted" style={{ fontSize: 12 }}>
                {activeProject.leanToolchain} · Lock {activeProject.runtimeLockSha256.slice(0, 12)} · Rev #{activeProject.headRevisionSeq}
              </span>
            </div>
            <div className="vl-drive-actions">
              <button type="button" className="vl-btn primary" onClick={() => { setCreateCardError(""); setCreateCardOpen(true); }}>
                <Plus size={14} /> 创建任务卡
              </button>
            </div>
          </div>

          <div className="vl-subtabs">
            <button type="button" className={projectTab === "docs" ? "active" : ""} onClick={() => { setJumpFilePath(null); setProjectTab("docs"); }}>
              <FileText size={14} /> 项目文件
            </button>
            <button type="button" className={projectTab === "cards" ? "active" : ""} onClick={() => setProjectTab("cards")}>
              <Layers size={14} /> 任务卡与审批 ({projectSnap?.nodes.length ?? activeProject.totalCards})
              {(pendingApprovals.length + humanReviews.length) > 0 && (
                <span className="vl-pill-alert">{pendingApprovals.length + humanReviews.length}</span>
              )}
            </button>
            <button type="button" className={projectTab === "overview" ? "active" : ""} onClick={() => setProjectTab("overview")}>
              <FileText size={14} /> 项目总纲 (OVERVIEW.md)
            </button>
            <button type="button" className={projectTab === "settings" ? "active" : ""} onClick={() => setProjectTab("settings")}>
              <Settings size={14} /> 基本信息与自治策略
            </button>
          </div>

          {projectTab === "docs" && (
            <ProjectDocsDrive
              projectId={activeProject.id}
              projectSlug={activeProject.slug}
              initialPath={jumpFilePath}
              onChanged={() => {
                onRefreshSnapshot();
                void loadProjectDetails(activeProject.id);
              }}
            />
          )}

          {projectTab === "cards" && (
            <div className="vl-card-box">
              {(pendingApprovals.length > 0 || humanReviews.length > 0) && (
                <div>
                  <h4>待人工审批 / 异常干预（含完整 TCB 代码核验）</h4>
                  <div className="vl-campaign-list">
                    {[...pendingApprovals, ...humanReviews].map(c => {
                      const isApproval = c.status === "pending_approval";
                      const ctx = approvalContexts[c.id];
                      const reviewFiles: { file: ApprovalReviewFile; role: string }[] = [];
                      if (ctx?.targetFile) reviewFiles.push({ file: ctx.targetFile, role: "锁定目标契约" });
                      if (ctx?.specFiles) {
                        for (const sf of ctx.specFiles) {
                          reviewFiles.push({ file: sf, role: "TCB 公共定义" });
                        }
                      }
                      const chosenPath = activeReviewFilePath[c.id];
                      const activeItem = reviewFiles.find(x => x.file.path === chosenPath) || reviewFiles[0] || null;
                      return (
                        <article className="vl-review-panel" key={c.id}>
                          <div className="vl-campaign-item-head">
                            <div>
                              <strong>{c.id} · {c.title}</strong>
                              {ctx?.card.targetPath && (
                                <code style={{ marginLeft: 8 }}>{ctx.card.targetPath}</code>
                              )}
                            </div>
                            <span className="vl-badge">{isApproval ? "PENDING_APPROVAL" : "NEEDS_HUMAN_REVIEW"}</span>
                          </div>

                          <div className="vl-review-meta">
                            {(ctx?.card.description || c.scope) && (
                              <p>{ctx?.card.description || c.scope}</p>
                            )}
                            {ctx?.genesisReview && (
                              <p className="muted">GENESIS 审查摘要：{ctx.genesisReview}</p>
                            )}
                            {ctx && ctx.specCards.length > 0 && (
                              <div className="vl-review-spec-cards">
                                <span>前置 SPEC 定义卡：</span>
                                {ctx.specCards.map(sc => (
                                  <span className="vl-badge" key={sc.code}>
                                    {sc.code} ({sc.status}) · {sc.ownedPaths.filter(p => p.startsWith("src/Specs/")).join(", ")}
                                  </span>
                                ))}
                              </div>
                            )}
                          </div>

                          {reviewFiles.length > 0 ? (
                            <div className="vl-review-code-box">
                              <div className="vl-review-tabs">
                                {reviewFiles.map(({ file, role }) => (
                                  <button
                                    key={file.path}
                                    type="button"
                                    className={`vl-review-tab ${activeItem?.file.path === file.path ? "active" : ""}`}
                                    onClick={() => setActiveReviewFilePath(prev => ({ ...prev, [c.id]: file.path }))}
                                  >
                                    <FileCode size={13} />
                                    <span>{file.path}</span>
                                    <small>{role}</small>
                                  </button>
                                ))}
                              </div>

                              {activeItem && (
                                <>
                                  <div className="vl-drive-preview-head" style={{ padding: "8px 12px" }}>
                                    <code>{activeItem.file.path}</code>
                                    <div className="vl-drive-actions">
                                      <button
                                        type="button"
                                        className="vl-btn"
                                        onClick={() => void copyReviewCode(activeItem.file.path, activeItem.file.content)}
                                      >
                                        <Copy size={12} /> {copiedPath === activeItem.file.path ? "已复制" : "复制代码"}
                                      </button>
                                      <button
                                        type="button"
                                        className="vl-btn"
                                        onClick={() => openProjectFile(activeItem.file.path)}
                                      >
                                        <ExternalLink size={12} /> 在项目文件中查看
                                      </button>
                                    </div>
                                  </div>
                                  <div className="vl-code-viewer vl-review-viewer">
                                    {activeItem.file.content.split("\n").map((lineText, idx) => (
                                      <div className="vl-code-line" key={idx}>
                                        <span className="vl-code-ln">{idx + 1}</span>
                                        <span className="vl-code-text">{lineText || " "}</span>
                                      </div>
                                    ))}
                                  </div>
                                </>
                              )}
                            </div>
                          ) : (
                            <p className="muted" style={{ margin: 0 }}>
                              {approvalLoaded[c.id] ? "暂无可预览的 Target/Specs 代码" : "正在加载待审 Lean 目标与 Specs 代码…"}
                            </p>
                          )}

                          {ctx && ctx.card.feedbacks.length > 0 && (
                            <div className="vl-review-feedbacks">
                              <strong>历史反馈 / 报错依据：</strong>
                              {ctx.card.feedbacks.map(fb => (
                                <div className="vl-review-fb-item" key={fb.id}>
                                  <span className="vl-badge">{fb.kind}{fb.reason ? ` · ${fb.reason}` : ""}</span>
                                  <span>{fb.message}</span>
                                </div>
                              ))}
                            </div>
                          )}

                          <div className="vl-review-reason-row">
                            <input
                              type="text"
                              placeholder={isApproval ? "填写审批意见 / 拒绝退回原因（可选）" : "填写人工处理备注（可选）"}
                              value={reviewReasons[c.id] || ""}
                              onChange={e => setReviewReasons(prev => ({ ...prev, [c.id]: e.target.value }))}
                            />
                            <div className="vl-campaign-item-actions">
                              {isApproval ? (
                                <>
                                  <button type="button" className="primary" disabled={!!actionBusy[c.id]} onClick={() => void approveTerminal(c.id, true)}>审批通过 TERMINAL</button>
                                  <button type="button" className="danger" disabled={!!actionBusy[c.id]} onClick={() => void approveTerminal(c.id, false)}>拒绝并退回 GENESIS</button>
                                </>
                              ) : (
                                <>
                                  <button type="button" disabled={!!actionBusy[c.id]} onClick={() => void rollbackAction(c.id, "reopen")}>清零计数并重新开放</button>
                                  {c.cardKind === "TERMINAL" && (
                                    <button type="button" className="danger" disabled={!!actionBusy[c.id]} onClick={() => void rollbackAction(c.id, "rollback_to_genesis")}>回退到 GENESIS</button>
                                  )}
                                </>
                              )}
                            </div>
                          </div>
                        </article>
                      );
                    })}
                  </div>
                </div>
              )}

              <div className="vl-drive-toolbar">
                <h3>项目任务卡 ({projectSnap?.nodes.length ?? 0})</h3>
                <button type="button" className="vl-btn primary" onClick={() => setCreateCardOpen(true)}>
                  <Plus size={14} /> 创建独立卡片
                </button>
              </div>
              <div className="vl-user-table-wrap">
                <table className="vl-user-table">
                  <thead>
                    <tr>
                      <th>代号</th>
                      <th>标题</th>
                      <th>类型</th>
                      <th>状态</th>
                      <th>前置依赖</th>
                      <th>目标契约</th>
                    </tr>
                  </thead>
                  <tbody>
                    {(projectSnap?.nodes || []).map(n => {
                      const targetViewPath = n.targetPath || n.paths?.[0];
                      return (
                        <tr key={n.id}>
                          <td><code>{n.id}</code></td>
                          <td>{n.title}</td>
                          <td><span className="vl-badge">{n.cardKind || "PROOF"}</span></td>
                          <td>{n.status}</td>
                          <td>{n.dependsOn.length ? n.dependsOn.join(", ") : "—"}</td>
                          <td>
                            {targetViewPath ? (
                              <button type="button" className="vl-link-btn" onClick={() => openProjectFile(targetViewPath)}>
                                <code>{targetViewPath}</code>
                              </button>
                            ) : "—"}
                          </td>
                        </tr>
                      );
                    })}
                    {(!projectSnap || projectSnap.nodes.length === 0) && (
                      <tr><td colSpan={6} className="muted">暂无卡片。</td></tr>
                    )}
                  </tbody>
                </table>
              </div>
            </div>
          )}

          {projectTab === "overview" && (
            <div className="vl-card-box">
              <div className="vl-drive-toolbar">
                <div>
                  <h3>项目总纲 (OVERVIEW.md)</h3>
                  <small className="muted">Agent 通过 <code>vl.sh doc --project {activeProject.slug} OVERVIEW.md</code> 与看板「全项目计划」直接阅读此文档。</small>
                </div>
                <div className="vl-drive-actions">
                  <label className="vl-btn" style={{ cursor: "pointer" }}>
                    <FileText size={13} /> 导入本地 .md
                    <input
                      type="file"
                      accept=".md,.markdown,.txt"
                      style={{ display: "none" }}
                      onChange={async e => {
                        const f = e.target.files?.[0];
                        if (f) {
                          setOverviewContent(await f.text());
                          e.target.value = "";
                        }
                      }}
                    />
                  </label>
                  <button
                    type="button"
                    className="vl-btn primary"
                    disabled={overviewSaving || overviewContent === overviewSaved}
                    onClick={() => void saveOverview()}
                  >
                    {overviewSaving ? "保存中…" : "保存总纲"}
                  </button>
                </div>
              </div>
              <textarea
                className="vl-drive-editor"
                style={{ minHeight: 380 }}
                value={overviewContent}
                onChange={e => setOverviewContent(e.target.value)}
                spellCheck={false}
              />
            </div>
          )}

          {projectTab === "settings" && (
            <div className="vl-card-box">
              <form className="vl-form" onSubmit={saveProjectConfig}>
                <h3>项目配置与自治策略 ({activeProject.slug})</h3>
                <div className="vl-stat-row">
                  <label><span>项目标题</span><input required value={cfgTitle} onChange={e => setCfgTitle(e.target.value)} /></label>
                  <label>
                    <span>项目状态</span>
                    <VlSelect
                      ariaLabel="项目状态"
                      value={cfgStatus}
                      options={[
                        { value: "INITIALIZING", label: "INITIALIZING" },
                        { value: "ACTIVE", label: "ACTIVE" },
                        { value: "COMPLETED", label: "COMPLETED" },
                        { value: "ARCHIVED", label: "ARCHIVED" },
                      ]}
                      onChange={v => setCfgStatus(v as typeof cfgStatus)}
                    />
                  </label>
                  <label><span>Lean 工具链</span><input required value={cfgToolchain} onChange={e => setCfgToolchain(e.target.value)} /></label>
                </div>
                <label><span>总目标描述 (Goal)</span><textarea required rows={3} value={cfgGoal} onChange={e => setCfgGoal(e.target.value)} /></label>
                <div className="vl-stat-row">
                  <label><span>单次 Split 最大子卡数</span><input type="number" min={1} max={100} value={cfgMaxChildren} onChange={e => setCfgMaxChildren(Number(e.target.value))} /></label>
                  <label><span>最大拆卡深度</span><input type="number" min={1} max={32} value={cfgMaxDepth} onChange={e => setCfgMaxDepth(Number(e.target.value))} /></label>
                  <label><span>连续命题错误回滚阈值</span><input type="number" min={1} max={20} value={cfgInvalidThreshold} onChange={e => setCfgInvalidThreshold(Number(e.target.value))} /></label>
                </div>
                <VlCheckbox checked={cfgRequireApproval} onChange={setCfgRequireApproval} label="提交 TERMINAL 后需人工审批 (requireTerminalApproval)" />
                <VlCheckbox checked={cfgDedupInvalid} onChange={setCfgDedupInvalid} label="INVALID_STATEMENT 按同用户去重 (deduplicateInvalidBySameUser)" />
                <VlCheckbox checked={cfgAutoRollbackGenesis} onChange={setCfgAutoRollbackGenesis} label="TERMINAL 连续错误自动退回 GENESIS" />
                <VlCheckbox checked={cfgRequireNotes} onChange={setCfgRequireNotes} label="验收强制要求非空 notes/<Code>.tex" />
                <div className="vl-form-actions">
                  <button type="submit" className="primary" disabled={cfgSaving}>{cfgSaving ? "保存中…" : "保存配置"}</button>
                </div>
              </form>
            </div>
          )}
        </div>
      )}

      {section === "users" && (
        <div className="vl-card-box">
          <h3>用户列表与 Agent 自主权限 ({usersSlice?.totalSize ?? 0})</h3>
          <div className="vl-user-table-wrap">
            <table className="vl-user-table">
              <thead>
                <tr>
                  <th>用户</th>
                  <th>角色与能力开关</th>
                  <th>账号操作</th>
                </tr>
              </thead>
              <tbody>
                {(usersSlice?.list || []).map(u => (
                  <tr key={u.id}>
                    <td><strong>{u.username}</strong><br /><small className="muted">{u.displayName} · {u.disabled ? "已禁用" : "正常"}</small></td>
                    <td>
                      <div style={{ display: "flex", flexWrap: "wrap", gap: "8px 14px", alignItems: "center" }}>
                        <span className="vl-badge">{u.permission}</span>
                        <VlCheckbox checked={u.canCreateCard} onChange={v => void patchUser(u, { canCreateCard: v })} label="允许建卡 (canCreateCard)" />
                        <VlCheckbox checked={u.canSplitCard} onChange={v => void patchUser(u, { canSplitCard: v })} label="允许拆卡 (canSplitCard)" />
                        <VlCheckbox checked={u.canApproveTerminal} onChange={v => void patchUser(u, { canApproveTerminal: v })} label="允许审批 TERMINAL" />
                      </div>
                    </td>
                    <td>
                      <button type="button" onClick={() => void patchUser(u, { permission: u.permission === "ADMIN" ? "USER" : "ADMIN" })}>
                        {u.permission === "ADMIN" ? "降为 USER" : "设为 ADMIN"}
                      </button>
                      <button type="button" onClick={() => void patchUser(u, { disabled: !u.disabled })}>
                        {u.disabled ? "启用" : "禁用"}
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {createProjectOpen && (
        <div className="vl-modal-backdrop" onClick={() => setCreateProjectOpen(false)}>
          <div className="vl-modal vl-modal-wide" role="dialog" aria-modal="true" aria-label="新建形式化项目" onClick={e => e.stopPropagation()}>
            <div className="vl-modal-head">
              <h3>新建形式化项目（自动初始化固定目录与 GENESIS 卡）</h3>
              <button type="button" className="icon-button" onClick={() => setCreateProjectOpen(false)} aria-label="关闭"><X size={16} /></button>
            </div>
            <form className="vl-form" onSubmit={createProject}>
              <div className="vl-stat-row">
                <label><span>Slug (项目标识)</span><input required value={slug} onChange={e => setSlug(e.target.value)} placeholder="如 zagier-squares" /></label>
                <label><span>项目标题</span><input required value={projTitle} onChange={e => setProjTitle(e.target.value)} placeholder="如 Zagier Two-Squares" /></label>
                <label><span>Lean 工具链</span><input required value={projToolchain} onChange={e => setProjToolchain(e.target.value)} /></label>
              </div>
              <label><span>总目标描述 (Goal)</span><textarea required rows={2} value={projGoal} onChange={e => setProjGoal(e.target.value)} placeholder="简述最终需要形式化的核心数学定理..." /></label>
              <label><span>OVERVIEW.md 初始总纲（可选，创建后亦可在项目页面编辑）</span><textarea rows={3} value={projOverview} onChange={e => setProjOverview(e.target.value)} /></label>

              <div className="vl-dep-box">
                <div className="vl-dep-head">
                  <strong>Lean 依赖配置</strong>
                  <button
                    type="button"
                    className="vl-btn"
                    onClick={() => setShowAdvancedDeps(v => !v)}
                  >{showAdvancedDeps ? "收起高级依赖配置" : "高级依赖配置（自定义 lakefile.toml / lake-manifest.json）"}</button>
                </div>
                <VlCheckbox
                  disabled={!!customLakefile.trim()}
                  checked={useMathlib}
                  onChange={setUseMathlib}
                  label={`启用 Mathlib 依赖${customLakefile.trim() ? "（当前由下方自定义 lakefile.toml 接管）" : ""}`}
                />
                {useMathlib && !customLakefile.trim() && (
                  <div className="vl-dep-sub">
                    <label>
                      <span>Mathlib 版本 Tag (rev)</span>
                      <input
                        value={mathlibRev}
                        onChange={e => setMathlibRev(e.target.value)}
                        placeholder={`留空默认与工具链一致（如 ${projToolchain.includes(":") ? projToolchain.slice(projToolchain.lastIndexOf(":") + 1) : "v4.16.0"}）`}
                      />
                    </label>
                    <p className="vl-dep-hint">
                      算力节点（含中央内置执行器）在拉取工具链与依赖后，会自动执行 <code>lake update --keep-toolchain</code> 与 <code>lake exe cache get</code> 拉取预编译 <code>.olean</code> 缓存，避免从零编译 Mathlib。
                    </p>
                  </div>
                )}

                {showAdvancedDeps && (
                  <div className="vl-dep-advanced">
                    <div>
                      <div className="vl-dep-head">
                        <span>自定义 <code>lakefile.toml</code>（可选；须保留 Specs/Targets/Impl/Main/Test 五个 <code>[[lean_lib]]</code>）</span>
                        <div className="vl-drive-actions">
                          <button
                            type="button"
                            className="vl-btn"
                            onClick={() => setCustomLakefile(buildLakefileTemplate(slug, projToolchain, useMathlib, mathlibRev))}
                          >填入模板</button>
                          <label className="vl-btn" style={{ cursor: "pointer" }}>
                            导入文件
                            <input
                              type="file"
                              accept=".toml,.txt"
                              style={{ display: "none" }}
                              onChange={async e => {
                                const f = e.target.files?.[0];
                                if (f) {
                                  setCustomLakefile(await f.text());
                                  e.target.value = "";
                                }
                              }}
                            />
                          </label>
                        </div>
                      </div>
                      <textarea
                        className="vl-code-textarea"
                        rows={7}
                        spellCheck={false}
                        value={customLakefile}
                        onChange={e => setCustomLakefile(e.target.value)}
                        placeholder="留空则按上方选项自动生成默认 5 库 lakefile.toml；如需引入 batteries / aesop 等任意依赖可在此编辑"
                      />
                    </div>

                    <div>
                      <div className="vl-dep-head">
                        <span>锁定 <code>lake-manifest.json</code>（可选，留空由节点首次供给时自动解析）</span>
                        <label className="vl-btn" style={{ cursor: "pointer" }}>
                          导入文件
                          <input
                            type="file"
                            accept=".json"
                            style={{ display: "none" }}
                            onChange={async e => {
                              const f = e.target.files?.[0];
                              if (f) {
                                setCustomManifest(await f.text());
                                e.target.value = "";
                              }
                            }}
                          />
                        </label>
                      </div>
                      <textarea
                        className="vl-code-textarea"
                        rows={4}
                        spellCheck={false}
                        value={customManifest}
                        onChange={e => setCustomManifest(e.target.value)}
                        placeholder='{"version": "1.1.0", "packagesDir": ".lake/packages", "packages": [...]}'
                      />
                    </div>
                  </div>
                )}
              </div>

              <div className="vl-stat-row">
                <label><span>单次 Split 最大子卡</span><input type="number" min={1} max={100} value={maxChildren} onChange={e => setMaxChildren(Number(e.target.value))} /></label>
                <label><span>最大拆卡深度</span><input type="number" min={1} max={32} value={maxDepth} onChange={e => setMaxDepth(Number(e.target.value))} /></label>
                <label><span>报错回退阈值</span><input type="number" min={1} max={20} value={invalidThreshold} onChange={e => setInvalidThreshold(Number(e.target.value))} /></label>
              </div>
              <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fit,minmax(240px,1fr))", gap: 8 }}>
                <VlCheckbox checked={requireApproval} onChange={setRequireApproval} label="TERMINAL 需人工审批" />
                <VlCheckbox checked={dedupInvalid} onChange={setDedupInvalid} label="INVALID_STATEMENT 同用户去重" />
                <VlCheckbox checked={autoRollbackGenesis} onChange={setAutoRollbackGenesis} label="TERMINAL 错误自动退回 GENESIS" />
                <VlCheckbox checked={requireNotes} onChange={setRequireNotes} label="强制填写 notes/<Code>.tex" />
              </div>
              {createModalError && <p className="vl-error" role="alert">{createModalError}</p>}
              <div className="vl-form-actions">
                <button type="button" onClick={() => setCreateProjectOpen(false)} disabled={creatingProject}>取消</button>
                <button type="submit" className="primary" disabled={creatingProject}>{creatingProject ? "创建中…" : "创建项目"}</button>
              </div>
            </form>
          </div>
        </div>
      )}

      {createCardOpen && activeProject && (
        <div className="vl-modal-backdrop" onClick={() => setCreateCardOpen(false)}>
          <div className="vl-modal vl-modal-wide" role="dialog" aria-modal="true" aria-label="创建任务卡" onClick={e => e.stopPropagation()}>
            <div className="vl-modal-head">
              <h3>在项目 {activeProject.slug} 创建独立任务卡</h3>
              <button type="button" className="icon-button" onClick={() => setCreateCardOpen(false)} aria-label="关闭"><X size={16} /></button>
            </div>
            <form className="vl-form" onSubmit={createCard}>
              <div className="vl-stat-row">
                <label><span>卡片代号 Code</span><input required value={cardCode} onChange={e => setCardCode(e.target.value)} placeholder="如 L01" /></label>
                <label><span>标题</span><input required value={cardTitle} onChange={e => setCardTitle(e.target.value)} /></label>
                <label><span>类型</span>
                <VlSelect
                  ariaLabel="任务卡类型"
                  value={cardKind}
                  options={[
                    { value: "PROOF", label: "PROOF" },
                    { value: "SPEC", label: "SPEC (公共定义)" },
                    { value: "MATH", label: "MATH" },
                    { value: "DESIGN", label: "DESIGN" },
                    { value: "MAINTENANCE", label: "MAINTENANCE" },
                  ]}
                  onChange={v => {
                    const nextKind = v as typeof cardKind;
                    setCardKind(nextKind);
                    if (nextKind === "SPEC" && cardPaths === "src/Impl/CustomLemma.lean") {
                      setCardPaths("src/Specs/CustomDefs.lean");
                    } else if (nextKind !== "SPEC" && cardPaths === "src/Specs/CustomDefs.lean") {
                      setCardPaths("src/Impl/CustomLemma.lean");
                    }
                  }}
                /></label>
              </div>
              <label><span>前置依赖（逗号分隔代号）</span><input value={cardDeps} onChange={e => setCardDeps(e.target.value)} placeholder="如 C01, C02" /></label>
              <label><span>{cardKind === "SPEC" ? "ownedPaths (SPEC 卡须含至少一个 src/Specs/*.lean，可选辅助 src/Impl/)" : "ownedPaths (必须位于 src/Impl/)"}</span><textarea required rows={2} value={cardPaths} onChange={e => setCardPaths(e.target.value)} /></label>
              <label><span>锁定目标 Lean 代码 (src/Targets/&lt;Code&gt;.lean)</span><textarea required rows={4} value={cardTargetCode} onChange={e => setCardTargetCode(e.target.value)} placeholder="import Impl.CustomLemma&#10;&#10;theorem verify_l01 : ..." /></label>
              <label><span>范围摘要</span><input value={cardScope} onChange={e => setCardScope(e.target.value)} /></label>
              <label><span>详细描述</span><textarea rows={2} value={cardDesc} onChange={e => setCardDesc(e.target.value)} /></label>
              {createCardError && <p className="vl-error" role="alert">{createCardError}</p>}
              <div className="vl-form-actions">
                <button type="button" onClick={() => setCreateCardOpen(false)} disabled={creatingCard}>取消</button>
                <button type="submit" className="primary" disabled={creatingCard}>{creatingCard ? "创建中…" : "创建任务卡"}</button>
              </div>
            </form>
          </div>
        </div>
      )}
    </section>
  );
}
