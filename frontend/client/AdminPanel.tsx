import { useCallback, useEffect, useState } from "react";
import { ArrowLeft, FileText, FolderKanban, GitBranch, GitCommitHorizontal, Layers, Lock, Plus, RefreshCw, Settings, Shield, UserCheck, Users as UsersIcon } from "lucide-react";
import { apiFetch, isAbortError } from "./api";
import { buildCacheBadgeMeta, isProjectAdmin } from "./domain";
import { errorMessage } from "./format";
import { SlidingTabs } from "./FormControls";
import { ProjectDocsDrive } from "./ProjectDocsDrive";
import { ProjectOverviewEditor } from "./ProjectOverviewEditor";
import type { ProjectCardItem, ProjectSummary, RebuildProjectResponse, UserProfile } from "./schema";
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

export function AdminPanel({
  user,
  projects,
  onProjectCreated,
  onRefreshSnapshot,
  onRefreshUser,
  onOpenJobLog,
}: {
  user: UserProfile | null;
  projects: ProjectSummary[];
  onProjectCreated: (project: ProjectSummary) => void;
  onRefreshSnapshot: () => void;
  onRefreshUser?: () => void;
  onOpenJobLog?: (jobId: string) => void;
}) {
  const [section, setSection] = useState<AdminSection>("projects");
  const [editingProjectId, setEditingProjectId] = useState<string | null>(null);
  const [projectTab, setProjectTab] = useState<ProjectConfigTab>("docs");

  const [projectCards, setProjectCards] = useState<ProjectCardItem[] | null>(null);
  const [overviewRefreshKey, setOverviewRefreshKey] = useState(0);
  const [jumpFilePath, setJumpFilePath] = useState<string | null>(null);

  const [createProjectOpen, setCreateProjectOpen] = useState(false);
  const [createCardOpen, setCreateCardOpen] = useState(false);
  const [repairTargetCard, setRepairTargetCard] = useState<ProjectCardItem | null>(null);

  const [message, setMessage] = useState("");
  const [error, setError] = useState("");
  const [rebuildingProjectId, setRebuildingProjectId] = useState<string | null>(null);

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
    if (editingProjectId && !projects.some(p => p.id === editingProjectId)) {
      setEditingProjectId(null);
    }
  }, [editingProjectId, projects]);

  const loadProjectCards = useCallback(async (pid: string, signal?: AbortSignal) => {
    try {
      const cardsList = await apiFetch<ProjectCardItem[]>(`/api/projects/${encodeURIComponent(pid)}/cards`, { signal });
      if (signal?.aborted) return;
      setProjectCards(cardsList);
    } catch (err) {
      if (isAbortError(err, signal)) return;
      setError(errorMessage(err));
    }
  }, []);

  useEffect(() => {
    if (!editingProjectId) {
      setProjectCards(null);
      return;
    }
    const ac = new AbortController();
    void loadProjectCards(editingProjectId, ac.signal);
    return () => ac.abort();
  }, [editingProjectId, loadProjectCards]);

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

  const openCreateCard = (repairCard: ProjectCardItem | null = null) => {
    setRepairTargetCard(repairCard);
    setCreateCardOpen(true);
  };

  const handleRebuildProject = useCallback(async (project: ProjectSummary, clean = false) => {
    setRebuildingProjectId(project.id);
    setError("");
    setMessage("");
    try {
      const res = await apiFetch<RebuildProjectResponse>(
        `/api/admin/projects/${encodeURIComponent(project.id)}/rebuild`,
        { method: "POST", body: JSON.stringify({ clean }) },
      );
      const modeLabel = clean ? "强制全量重编" : "重编译校验与缓存预热";
      setMessage(
        `已为 ${project.id} 提交${modeLabel}作业 ${res.jobId.slice(0, 8)}（Lean Rev #${res.targetLeanRevisionSeq}）${res.warning ? `（提示：${res.warning}）` : ""}`,
      );
      onRefreshSnapshot();
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setRebuildingProjectId(null);
    }
  }, [onRefreshSnapshot]);

  const activeRebuildLabel = activeProject ? buildCacheBadgeMeta(activeProject.buildCache).rebuildLabel : null;

  const attentionCount = (projectCards || []).filter(
    n => n.status === "pending_approval" || n.status === "needs_human_review",
  ).length;

  return (
    <section className="vl-panel" aria-label="管理员控制台">
      <div className={`vl-panel-head${section === "projects" && activeProject ? " is-project-open" : ""}`}>
        <div>
          <div className="eyebrow">{isGlobalAdmin ? "ADMINISTRATION · MULTI-PROJECT" : "PROJECT ADMINISTRATION"}</div>
          <h1>
            <Shield size={20} />
            <span>
              {activeProject && section === "projects"
                ? `项目配置 · ${activeProject.title}`
                : isGlobalAdmin ? "系统与项目管理" : "项目管理"}
            </span>
          </h1>
        </div>
        {isGlobalAdmin && (
          <div className="vl-panel-actions">
            <SlidingTabs<AdminSection>
              variant="tabs"
              ariaLabel="治理模块切换"
              value={section}
              onChange={setSection}
              items={[
                { value: "projects", label: <><FolderKanban size={14} /> 项目管理</> },
                { value: "users", label: <><UsersIcon size={14} /> 用户与权限</> },
                { value: "settings", label: <><Settings size={14} /> 系统设置</> },
              ]}
            />
          </div>
        )}
      </div>

      {error && <p className="vl-error" role="alert">{error}</p>}
      {message && <p className="vl-success" role="status">{message}</p>}

      {section === "projects" && !activeProject && (
        <ProjectListView
          projects={projects}
          user={user}
          canCreateProject={canCreateProject}
          rebuildingProjectId={rebuildingProjectId}
          onCreateProject={canCreateProject ? () => setCreateProjectOpen(true) : undefined}
          onOpenProject={openProjectConfig}
          onRebuildProject={p => { void handleRebuildProject(p, false); }}
        />
      )}

      {section === "projects" && activeProject && (
        <div className="vl-project-workspace">
          <div className="vl-workspace-topbar">
            <div className="vl-workspace-ident">
              <button type="button" className="vl-btn" onClick={() => setEditingProjectId(null)}>
                <ArrowLeft size={14} /> 返回项目列表
              </button>
              <code>{activeProject.id}</code>
              {activeProject.moduleRoot && <span className="vl-badge">{activeProject.moduleRoot}</span>}
              <span className="vl-badge">{activeProject.status}</span>
              <span className="muted" style={{ fontSize: 12 }}>
                {activeProject.leanToolchain} · Rev #{activeProject.headRevisionSeq}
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
              { value: "overview", title: "项目总纲 (OVERVIEW.md)", label: <><FileText size={14} /> 总纲</> },
              { value: "git", title: "Git 单向同步镜像", label: <><GitCommitHorizontal size={14} /> Git</> },
              { value: "admins", title: "项目管理员", label: <><UserCheck size={14} /> 管理员</> },
              { value: "settings", title: "基本信息与自治策略", label: <><Settings size={14} /> 设置</> },
            ]}
          />

          {projectTab === "docs" && (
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
          )}

          {projectTab === "cards" && (
            <CardsTab
              projectId={activeProject.id}
              cards={projectCards}
              readOnly={readOnlyActive}
              onOpenCreateCard={() => openCreateCard(null)}
              onOpenRepairCard={card => openCreateCard(card)}
              onOpenProjectFile={openProjectFile}
              onActionDone={async msg => {
                setMessage(msg);
                onRefreshSnapshot();
                await loadProjectCards(activeProject.id);
              }}
              onError={setError}
            />
          )}

          {projectTab === "dependencies" && (
            <ProjectDependenciesTab
              project={activeProject}
              allProjects={projects}
              readOnly={readOnlyActive}
              onChanged={msg => {
                setMessage(msg);
                onRefreshSnapshot();
              }}
              onError={setError}
            />
          )}

          {projectTab === "overview" && (
            <ProjectOverviewEditor
              variant="tab"
              project={activeProject}
              readOnly={readOnlyActive}
              refreshKey={overviewRefreshKey}
              onSaved={msg => {
                setMessage(msg);
                onRefreshSnapshot();
              }}
              onError={setError}
            />
          )}

          {projectTab === "git" && (
            <ProjectGitTab
              project={activeProject}
              readOnly={readOnlyActive}
              onMessage={setMessage}
              onError={setError}
            />
          )}

          {projectTab === "admins" && (
            <ProjectAdminsTab
              project={activeProject}
              currentUser={user}
              readOnly={readOnlyActive}
              onChanged={msg => {
                setMessage(msg);
                onRefreshUser?.();
              }}
              onError={setError}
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
                setMessage(msg);
                onRefreshSnapshot();
              }}
              onRefreshSnapshot={onRefreshSnapshot}
              onError={setError}
            />
          )}
        </div>
      )}

      {isGlobalAdmin && section === "users" && (
        <UsersTab onError={setError} />
      )}

      {isGlobalAdmin && section === "settings" && (
        <SystemSettingsTab currentUser={user} onMessage={setMessage} onError={setError} />
      )}

      {canCreateProject && (
        <CreateProjectModal
          open={createProjectOpen}
          existingProjects={projects}
          onClose={() => setCreateProjectOpen(false)}
          onCreated={created => {
            setMessage(`已创建项目 ${created.id}，并自动生成 GENESIS 初始卡片`);
            setError("");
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
            setMessage(`已在 ${activeProject.id} 创建任务卡 ${code}`);
            setError("");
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
