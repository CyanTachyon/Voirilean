import { useCallback, useEffect, useRef, useState } from "react";
import { ArrowLeft, ArrowUpRight, ChevronDown, ChevronRight, FileText, FolderKanban, GitBranch, GitCommitHorizontal, Layers, Lock, Plus, RefreshCw, Settings, Shield, UserCheck, Users as UsersIcon } from "lucide-react";
import { apiFetch } from "./api";
import { badgeToneClass, buildCacheBadgeMeta, CARD_KIND_LABELS, isProjectAdmin, PROJECT_STATUS_LABELS, projectStatusTone } from "./domain";
import { errorMessage, formatBytes } from "./format";
import { SlidingTabs } from "./FormControls";
import { replaceQueryParams } from "./navigation";
import { ProjectDocsDrive } from "./ProjectDocsDrive";
import { ProjectOverviewEditor } from "./ProjectOverviewEditor";
import { toast } from "./ToastHost";
import type { AdminInboxResponse, ProjectCardItem, ProjectSummary, RebuildProjectResponse, UserProfile } from "./schema";
import "./admin/settingsAdmin.css";
import { CardsTab } from "./admin/CardsTab";
import { CreateCardModal } from "./admin/CreateCardModal";
import { CreateProjectModal } from "./admin/CreateProjectModal";
import { ProjectAdminsTab } from "./admin/ProjectAdminsTab";
import { ProjectDependenciesTab } from "./admin/ProjectDependenciesTab";
import { ProjectGitTab } from "./admin/ProjectGitTab";
import { ProjectListView } from "./admin/ProjectListView";
import { ProjectSettingsTab } from "./admin/ProjectSettingsTab";
import { SystemSettingsTab } from "./admin/SystemSettingsTab";
import { UsersTab } from "./admin/UsersTab";

type AdminSection = "projects" | "users" | "settings";
type ProjectConfigTab = "docs" | "cards" | "dependencies" | "overview" | "git" | "admins" | "settings";
type SettingsGroup = "auth" | "mail" | "system" | "runtime" | "agent";

const ADMIN_SECTIONS: readonly AdminSection[] = ["projects", "users", "settings"];
const PROJECT_TABS: readonly ProjectConfigTab[] = ["docs", "cards", "dependencies", "overview", "git", "admins", "settings"];
const SETTINGS_GROUPS: readonly SettingsGroup[] = ["auth", "mail", "system", "runtime", "agent"];

function readGovLocation() {
  const qs = new URLSearchParams(location.search);
  const sec = ADMIN_SECTIONS.find(s => s === qs.get("sec")) || "projects";
  const gProject = qs.get("gProject")?.trim() || null;
  const rawPtab = qs.get("ptab") === "deps" ? "dependencies" : qs.get("ptab");
  const ptab = PROJECT_TABS.find(t => t === rawPtab) || "docs";
  const sg = SETTINGS_GROUPS.find(g => g === qs.get("sg")) || "auth";
  return { sec, gProject, ptab, sg };
}

export function AdminPanel({
  user,
  projects,
  inbox = null,
  hasPendingProjects = false,
  pendingApprovalProjectIds = [],
  resetProjectSeq = 0,
  onProjectCreated,
  onRefreshSnapshot,
  onRefreshUser,
  onOpenJobLog,
  onActiveProjectChange,
}: {
  user: UserProfile | null;
  projects: ProjectSummary[];
  inbox?: AdminInboxResponse | null;
  hasPendingProjects?: boolean;
  pendingApprovalProjectIds?: readonly string[];
  resetProjectSeq?: number;
  onProjectCreated: (project: ProjectSummary) => void;
  onRefreshSnapshot: () => void;
  onRefreshUser?: () => void;
  onOpenJobLog?: (jobId: string) => void;
  onActiveProjectChange?: (projectId: string | null) => void;
}) {
  const initGov = readGovLocation();
  const [section, setSection] = useState<AdminSection>(initGov.sec);
  const [editingProjectId, setEditingProjectId] = useState<string | null>(initGov.gProject);
  const [projectTab, setProjectTab] = useState<ProjectConfigTab>(initGov.ptab);
  const [settingsGroup, setSettingsGroup] = useState<SettingsGroup>(initGov.sg);

  const [projectCards, setProjectCards] = useState<ProjectCardItem[] | null>(null);
  const [overviewRefreshKey, setOverviewRefreshKey] = useState(0);
  const [jumpFilePath, setJumpFilePath] = useState<string | null>(null);

  const [createProjectOpen, setCreateProjectOpen] = useState(false);
  const [createCardOpen, setCreateCardOpen] = useState(false);
  const [repairTargetCard, setRepairTargetCard] = useState<ProjectCardItem | null>(null);

  const [rebuildingProjectId, setRebuildingProjectId] = useState<string | null>(null);
  const [inboxOpen, setInboxOpen] = useState(true);

  const isGlobalAdmin = user?.permission === "ADMIN";
  const canCreateProject = isGlobalAdmin || Boolean(user?.canCreateProject);
  const activeProject = editingProjectId ? projects.find(p => p.id === editingProjectId) || null : null;
  const canManageActive = activeProject ? isProjectAdmin(user, activeProject.id) : false;
  const readOnlyActive = !canManageActive;

  useEffect(() => {
    if (!isGlobalAdmin && section !== "projects") {
      setSection("projects");
    }
  }, [isGlobalAdmin, section]);

  useEffect(() => {
    if (editingProjectId && projects.length > 0 && !projects.some(p => p.id === editingProjectId)) {
      setEditingProjectId(null);
    }
  }, [editingProjectId, projects]);

  useEffect(() => {
    onActiveProjectChange?.(section === "projects" ? (activeProject?.id ?? null) : null);
  }, [section, activeProject?.id, onActiveProjectChange]);

  useEffect(() => () => {
    onActiveProjectChange?.(null);
  }, [onActiveProjectChange]);

  useEffect(() => {
    const id = requestAnimationFrame(() => window.scrollTo?.(0, 0));
    return () => cancelAnimationFrame(id);
  }, [editingProjectId, section]);

  useEffect(() => {
    replaceQueryParams({
      sec: section === "projects" ? null : section,
      gProject: section === "projects" ? editingProjectId : null,
      ptab: section === "projects" && editingProjectId && projectTab !== "docs" ? projectTab : null,
      sg: section === "settings" && settingsGroup !== "auth" ? settingsGroup : null,
    });
  }, [section, editingProjectId, projectTab, settingsGroup]);

  const cardsSeqRef = useRef(0);
  const loadProjectCards = useCallback(async (pid: string) => {
    const seq = ++cardsSeqRef.current;
    try {
      const cardsList = await apiFetch<ProjectCardItem[]>(`/api/projects/${encodeURIComponent(pid)}/cards`);
      if (seq !== cardsSeqRef.current) return;
      setProjectCards(cardsList);
    } catch (err) {
      if (seq !== cardsSeqRef.current) return;
      toast.error(errorMessage(err));
    }
  }, []);

  useEffect(() => {
    if (!editingProjectId) {
      cardsSeqRef.current += 1;
      setProjectCards(null);
      return;
    }
    void loadProjectCards(editingProjectId);
    return () => { cardsSeqRef.current += 1; };
  }, [editingProjectId, loadProjectCards]);

  const openProjectConfig = (p: ProjectSummary) => {
    setJumpFilePath(null);
    setEditingProjectId(p.id);
    setProjectTab("docs");
    window.scrollTo?.(0, 0);
  };

  const openProjectTabById = (projectId: string, nextTab: ProjectConfigTab) => {
    setJumpFilePath(null);
    setSection("projects");
    setEditingProjectId(projectId);
    setProjectTab(nextTab);
    window.scrollTo?.(0, 0);
  };

  const openProjectFile = (path: string) => {
    setJumpFilePath(path);
    setProjectTab("docs");
  };

  const openCreateCard = (repairCard: ProjectCardItem | null = null) => {
    setRepairTargetCard(repairCard);
    setCreateCardOpen(true);
  };

  useEffect(() => {
    if (!resetProjectSeq) return;
    setEditingProjectId(null);
    setSection("projects");
    window.scrollTo?.(0, 0);
  }, [resetProjectSeq]);

  const handleRebuildProject = useCallback(async (project: ProjectSummary, clean = false) => {
    setRebuildingProjectId(project.id);
    try {
      const res = await apiFetch<RebuildProjectResponse>(
        `/api/admin/projects/${encodeURIComponent(project.id)}/rebuild`,
        { method: "POST", body: JSON.stringify({ clean }) },
      );
      const modeLabel = clean ? "强制全量重编" : "重编译校验与缓存预热";
      toast.ok(
        `已为 ${project.id} 提交${modeLabel}作业 ${res.jobId.slice(0, 8)}（Lean Rev #${res.targetLeanRevisionSeq}）${res.warning ? `（提示：${res.warning}）` : ""}`,
      );
      onRefreshSnapshot();
    } catch (err) {
      toast.error(errorMessage(err));
    } finally {
      setRebuildingProjectId(null);
    }
  }, [onRefreshSnapshot]);

  const activeRebuildLabel = activeProject ? buildCacheBadgeMeta(activeProject.buildCache).rebuildLabel : null;

  const attentionCount = (projectCards || []).filter(
    n => n.status === "pending_approval" || n.status === "needs_human_review",
  ).length;
  const showInbox = Boolean(
    !(section === "projects" && activeProject) &&
    inbox &&
    inbox.totalPendingCount > 0,
  );

  return (
    <section className="vl-panel vl-gov-panel" aria-label="管理员控制台">
      <div className={`vl-panel-head${section === "projects" && activeProject ? " is-project-open" : ""}`}>
        <div>
          {section === "projects" && activeProject && (
            <div className="eyebrow">{activeProject.id}</div>
          )}
          <h1>
            <Shield size={20} />
            <span>
              {activeProject && section === "projects"
                ? `治理 · ${activeProject.title}`
                : section === "users"
                  ? "治理 · 用户与权限"
                  : section === "settings"
                    ? "治理 · 系统设置"
                    : "治理"}
            </span>
          </h1>
        </div>
        {isGlobalAdmin && !(section === "projects" && activeProject) && (
          <div className="vl-panel-actions">
            <SlidingTabs<AdminSection>
              variant="tabs"
              ariaLabel="治理模块切换"
              value={section}
              onChange={next => {
                setSection(next);
                window.scrollTo?.(0, 0);
              }}
              items={[
                {
                  value: "projects",
                  label: (
                    <>
                      <FolderKanban size={14} /> 项目管理
                      {hasPendingProjects && <span className="vl-dot dot-pending" />}
                    </>
                  ),
                },
                { value: "users", label: <><UsersIcon size={14} /> 用户与权限</> },
                { value: "settings", label: <><Settings size={14} /> 系统设置</> },
              ]}
            />
          </div>
        )}
      </div>

      {showInbox && inbox && (
        <div className="sa-inbox" role="region" aria-label="待办审批收件箱">
          <button
            type="button"
            className="sa-inbox-head"
            aria-expanded={inboxOpen}
            onClick={() => setInboxOpen(v => !v)}
          >
            <span className="sa-inbox-head-left">
              <span className="sa-dot tone-warn" aria-hidden="true" />
              <span className="sa-inbox-title">待办审批收件箱</span>
              <span className="sa-pill is-strong">{inbox.totalPendingCount}</span>
              <span className="sa-inbox-summary">
                {inbox.pendingCards.length > 0 && `待审卡片 ${inbox.pendingCards.length}`}
                {inbox.pendingCards.length > 0 && inbox.dependencyRequests.length > 0 && " · "}
                {inbox.dependencyRequests.length > 0 && `依赖申请 ${inbox.dependencyRequests.length}`}
              </span>
            </span>
            <span className="sa-inbox-toggle">
              {inboxOpen ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
              <span>{inboxOpen ? "收起" : "展开"}</span>
            </span>
          </button>

          {inboxOpen && (
            <div className="sa-inbox-body">
              {inbox.pendingCards.length > 0 && (
                <>
                  <div className="sa-inbox-group">
                    <span>待审 / 需人工复核任务卡</span>
                    <span>{inbox.pendingCards.length}</span>
                  </div>
                  {inbox.pendingCards.map(item => {
                    const isReview = item.status.toUpperCase() === "NEEDS_HUMAN_REVIEW";
                    return (
                      <div className="sa-inbox-row" key={`${item.projectId}:${item.cardCode}`}>
                        <div className="sa-inbox-main">
                          <div className="sa-inbox-row-top">
                            <span className={`sa-dot ${isReview ? "tone-danger" : "tone-warn"}`} aria-hidden="true" />
                            <code className="sa-inbox-code">{item.cardCode}</code>
                            <span className="sa-inbox-row-title">{item.title}</span>
                          </div>
                          <div className="sa-inbox-meta">
                            <span>{item.projectTitle || item.projectId}</span>
                            <span className="sa-pill">{CARD_KIND_LABELS[item.kind] || item.kind}</span>
                            <span className="sa-pill">{isReview ? "需人工复核" : "待审批"}</span>
                          </div>
                        </div>
                        <button
                          type="button"
                          className="vl-btn sm sa-inbox-action"
                          onClick={() => openProjectTabById(item.projectId, "cards")}
                        >
                          前往审核 <ArrowUpRight size={12} />
                        </button>
                      </div>
                    );
                  })}
                </>
              )}

              {inbox.dependencyRequests.length > 0 && (
                <>
                  <div className="sa-inbox-group">
                    <span>跨项目依赖变更申请</span>
                    <span>{inbox.dependencyRequests.length}</span>
                  </div>
                  {inbox.dependencyRequests.map(req => (
                    <div className="sa-inbox-row" key={req.id}>
                      <div className="sa-inbox-main">
                        <div className="sa-inbox-row-top">
                          <span className="sa-dot tone-warn" aria-hidden="true" />
                          <span className="sa-inbox-row-title">
                            {req.projectTitle || req.projectId} → <code className="sa-inbox-code">{req.dependsOnProjectId}</code>
                          </span>
                        </div>
                        <div className="sa-inbox-meta">
                          {req.requestedByUsername && <span>申请人 @{req.requestedByUsername}</span>}
                          {req.reason && <span className="sa-inbox-reason">· {req.reason}</span>}
                        </div>
                      </div>
                      <button
                        type="button"
                        className="vl-btn sm sa-inbox-action"
                        onClick={() => openProjectTabById(req.projectId, "dependencies")}
                      >
                        前往审批 <ArrowUpRight size={12} />
                      </button>
                    </div>
                  ))}
                </>
              )}
            </div>
          )}
        </div>
      )}

      {section === "projects" && !activeProject && (
        <ProjectListView
          projects={projects}
          user={user}
          canCreateProject={canCreateProject}
          rebuildingProjectId={rebuildingProjectId}
          pendingApprovalProjectIds={pendingApprovalProjectIds}
          onCreateProject={canCreateProject ? () => setCreateProjectOpen(true) : undefined}
          onOpenProject={openProjectConfig}
          onRebuildProject={p => { void handleRebuildProject(p, false); }}
        />
      )}

      {section === "projects" && activeProject && (
        <div className="vl-project-workspace">
          <div className="vl-workspace-topbar">
            <div className="vl-workspace-ident">
              <button
                type="button"
                className="vl-btn"
                onClick={() => {
                  setEditingProjectId(null);
                  window.scrollTo?.(0, 0);
                }}
              >
                <ArrowLeft size={14} /> 返回项目列表
              </button>
              <code>{activeProject.id}</code>
              {activeProject.moduleRoot && <span className="vl-badge">{activeProject.moduleRoot}</span>}
              <span className={badgeToneClass(projectStatusTone(activeProject.status))}>{PROJECT_STATUS_LABELS[activeProject.status] || activeProject.status}</span>
              <span
                className="muted"
                style={{ fontSize: 12 }}
                title="全仓总修订号（文档更新亦递增）；仅 Lean 代码变动会推进主线 Lean 版本号"
              >
                {activeProject.leanToolchain} · 全仓 Rev #{activeProject.headRevisionSeq}
              </span>
            </div>
            <div className="vl-drive-actions">
              {canManageActive ? (
                <>
                  <button
                    type="button"
                    className="vl-btn"
                    disabled={rebuildingProjectId === activeProject.id || Boolean(activeRebuildLabel)}
                    title="触发全量 Lean 编译校验、公理审计并预热中央共享产物缓存"
                    onClick={() => { void handleRebuildProject(activeProject, false); }}
                  >
                    <RefreshCw size={14} />{" "}
                    {activeRebuildLabel
                      ? `重编译中 (${activeRebuildLabel})`
                      : rebuildingProjectId === activeProject.id
                        ? "提交中…"
                        : "重编译预热"}
                  </button>
                  <button type="button" className="vl-btn primary" onClick={() => openCreateCard(null)}>
                    <Plus size={14} /> 创建任务卡
                  </button>
                </>
              ) : (
                <span className="vl-readonly-badge">
                  <Lock size={12} /> 只读浏览（非本项目管理员）
                </span>
              )}
            </div>
          </div>

          <SlidingTabs<ProjectConfigTab>
            variant="tabs"
            className="vl-panel-tabs"
            ariaLabel="项目配置页签"
            value={projectTab}
            onChange={next => {
              if (next === "docs") setJumpFilePath(null);
              setProjectTab(next);
            }}
            items={[
              { value: "docs", title: "项目文件", label: <><FileText size={14} /> 文件</> },
              {
                value: "cards",
                title: "任务卡与审批",
                label: (
                  <>
                    <Layers size={14} /> 任务卡
                    {attentionCount > 0 && <span className="vl-pill-alert">{attentionCount}</span>}
                  </>
                ),
              },
              {
                value: "dependencies",
                title: "项目间依赖与申请审批",
                label: (
                  <>
                    <GitBranch size={14} /> 依赖
                    {(activeProject.pendingDependencyRequests ?? 0) > 0 && (
                      <span className="vl-pill-alert">{activeProject.pendingDependencyRequests}</span>
                    )}
                  </>
                ),
              },
              { value: "overview", title: "项目总纲配置 (OVERVIEW.md)", label: <><FileText size={14} /> 总纲配置</> },
              { value: "git", title: "Git 单向同步镜像", label: <><GitCommitHorizontal size={14} /> Git</> },
              { value: "admins", title: "项目管理员", label: <><UserCheck size={14} /> 管理员</> },
              { value: "settings", title: "项目基本信息与自治策略", label: <><Settings size={14} /> 项目设置</> },
            ]}
          />

          {projectTab === "docs" && (
            <>
              <div className="vl-repo-summary-bar">
                <span>仓库全量文件管理 · 支持 <code>docs/</code> 上传、新建、重命名与删除，并可核查 <code>src/</code> 与构建配置</span>
                <span className="mono">
                  docs {activeProject.codeStats.docFiles.toLocaleString()} 份 ({formatBytes(activeProject.codeStats.docBytes)}) · Lean {activeProject.codeStats.leanFiles.toLocaleString()} 文件
                </span>
              </div>
              <ProjectDocsDrive
                projectId={activeProject.id}
                moduleRoot={activeProject.moduleRoot}
                initialPath={jumpFilePath}
                readOnly={readOnlyActive}
                onChanged={() => {
                  onRefreshSnapshot();
                  setOverviewRefreshKey(k => k + 1);
                }}
              />
            </>
          )}

          {projectTab === "cards" && (
            <CardsTab
              projectId={activeProject.id}
              cards={projectCards}
              readOnly={readOnlyActive}
              onOpenRepairCard={card => openCreateCard(card)}
              onOpenProjectFile={openProjectFile}
              onActionDone={async msg => {
                toast.ok(msg);
                onRefreshSnapshot();
                await loadProjectCards(activeProject.id);
              }}
              onError={toast.error}
            />
          )}

          {projectTab === "dependencies" && (
            <ProjectDependenciesTab
              project={activeProject}
              allProjects={projects}
              readOnly={readOnlyActive}
              onChanged={msg => {
                toast.ok(msg);
                onRefreshSnapshot();
              }}
              onError={toast.error}
            />
          )}

          {projectTab === "overview" && (
            <ProjectOverviewEditor
              variant="tab"
              project={activeProject}
              readOnly={readOnlyActive}
              refreshKey={overviewRefreshKey}
              onSaved={msg => {
                toast.ok(msg);
                onRefreshSnapshot();
              }}
              onError={toast.error}
            />
          )}

          {projectTab === "git" && (
            <ProjectGitTab
              project={activeProject}
              readOnly={readOnlyActive}
              onMessage={toast.ok}
              onError={toast.error}
            />
          )}

          {projectTab === "admins" && (
            <ProjectAdminsTab
              project={activeProject}
              currentUser={user}
              readOnly={readOnlyActive}
              onChanged={msg => {
                toast.ok(msg);
                onRefreshUser?.();
              }}
              onError={toast.error}
            />
          )}

          {projectTab === "settings" && (
            <ProjectSettingsTab
              project={activeProject}
              readOnly={readOnlyActive}
              rebuilding={rebuildingProjectId === activeProject.id}
              onRebuild={clean => handleRebuildProject(activeProject, clean)}
              onOpenJobLog={onOpenJobLog}
              onSaved={msg => {
                toast.ok(msg);
                onRefreshSnapshot();
              }}
              onRefreshSnapshot={onRefreshSnapshot}
              onError={toast.error}
            />
          )}
        </div>
      )}

      {isGlobalAdmin && section === "users" && (
        <UsersTab currentUserId={user?.id ?? null} onError={toast.error} />
      )}

      {isGlobalAdmin && section === "settings" && (
        <SystemSettingsTab
          currentUser={user}
          group={settingsGroup}
          onChangeGroup={setSettingsGroup}
          onMessage={toast.ok}
          onError={toast.error}
        />
      )}

      {canCreateProject && (
        <CreateProjectModal
          open={createProjectOpen}
          existingProjects={projects}
          onClose={() => setCreateProjectOpen(false)}
          onCreated={created => {
            toast.ok(`已创建项目 ${created.id}，并自动生成 GENESIS 初始卡片`);
            setCreateProjectOpen(false);
            onProjectCreated(created);
            setEditingProjectId(created.id);
            setProjectTab("docs");
            onRefreshSnapshot();
            onRefreshUser?.();
          }}
        />
      )}

      {canManageActive && (
        <CreateCardModal
          open={createCardOpen}
          project={activeProject}
          existingCards={projectCards || []}
          prefillTargetCard={repairTargetCard}
          onClose={() => { setCreateCardOpen(false); setRepairTargetCard(null); }}
          onCreated={async code => {
            if (!activeProject) return;
            toast.ok(`已在 ${activeProject.id} 创建任务卡 ${code}`);
            setCreateCardOpen(false);
            setRepairTargetCard(null);
            onRefreshSnapshot();
            await loadProjectCards(activeProject.id);
          }}
        />
      )}
    </section>
  );
}
