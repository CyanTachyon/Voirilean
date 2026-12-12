import { lazy, Suspense, useEffect, useMemo, useState } from "react";
import { Activity, AlertTriangle, ArrowUpRight, Check, ChevronRight, Code2, GitBranch, List, Maximize2, Minimize2, Network, Search, X } from "lucide-react";
import { apiFetch } from "./api";
import { acquireBodyScrollLock } from "./browser";
import { CARD_STATUS_META, CARD_STATUS_NAMES, deriveCardGroup, GROUP_NAMES } from "./domain";
import { shortPath } from "./format";
import { VlSelect } from "./FormControls";
import type { GraphItem, GraphLink } from "./GraphView";
import { ViewBoundary, type DocumentTarget } from "./InspectorPanel";
import type { ProgressNode, ProjectSummary, Snapshot } from "./schema";
import { projectScope } from "./scope";
import { HolderNames } from "./TaskHolders";

const GraphView = lazy(() => import("./GraphView").then(m => ({ default: m.GraphView })));

type GraphMode = "tasks" | "modules";

export function ProjectPage({
  projects,
  selectedProjectId,
  snapshot,
  error,
  selection,
  filterResetKey,
  expanded,
  onSelectProject,
  onClearSelection,
  onToggleExpanded,
  onSelectNode,
  onOpenDoc,
  onRetry,
}: {
  projects: ProjectSummary[];
  selectedProjectId: string;
  snapshot: Snapshot | null;
  error: string;
  selection?: string;
  filterResetKey: number;
  expanded: boolean;
  onSelectProject: (nextId: string) => void;
  onClearSelection: () => void;
  onToggleExpanded: () => void;
  onSelectNode: (id: string) => void;
  onOpenDoc: (target: DocumentTarget) => void;
  onRetry: () => void;
}) {
  const [mode, setMode] = useState<GraphMode>("tasks");
  const [displayMode, setDisplayMode] = useState<"graph" | "list">("graph");
  const [query, setQuery] = useState("");
  const [statusFilter, setStatusFilter] = useState("all");
  const [group, setGroup] = useState("all");

  useEffect(() => {
    if (!expanded) return;
    setDisplayMode("graph");
    const mq = window.matchMedia("(max-width: 768px)");
    let release: (() => void) | null = null;
    const syncLock = () => {
      if (mq.matches) {
        if (!release) release = acquireBodyScrollLock();
      } else if (release) {
        release();
        release = null;
      }
    };
    syncLock();
    mq.addEventListener("change", syncLock);
    return () => {
      mq.removeEventListener("change", syncLock);
      release?.();
    };
  }, [expanded]);

  useEffect(() => {
    setGroup("all");
    setStatusFilter("all");
    setQuery("");
  }, [selectedProjectId]);

  useEffect(() => {
    if (!filterResetKey) return;
    setMode("tasks");
    setGroup("all");
    setStatusFilter("all");
    setQuery("");
  }, [filterResetKey]);

  const changeMode = (next: GraphMode) => {
    setMode(next);
    setGroup("all");
    setStatusFilter("all");
    onClearSelection();
  };

  const scope = useMemo(() => projectScope(snapshot), [snapshot]);
  const [moduleMatches, setModuleMatches] = useState<string[]>([]);

  useEffect(() => {
    const trimmed = query.trim();
    if (!trimmed || !snapshot?.modules.some(m => m.declarationIndex)) {
      setModuleMatches([]);
      return;
    }
    const controller = new AbortController();
    const timer = setTimeout(async () => {
      try {
        const qs = new URLSearchParams({ q: trimmed.slice(0, 200) });
        if (snapshot.project.id) qs.set("projectId", snapshot.project.id);
        const value = await apiFetch<{ ids: string[] }>(`/api/module-search?${qs}`, { signal: controller.signal });
        if (!controller.signal.aborted && Array.isArray(value.ids)) setModuleMatches(value.ids);
      } catch {
        if (!controller.signal.aborted) setModuleMatches([]);
      }
    }, 180);
    return () => { clearTimeout(timer); controller.abort(); };
  }, [query, snapshot?.stateVersion, snapshot?.project.id]);

  const tasks = scope.tasks;
  const active = scope.held;
  const families = useMemo(
    () => Array.from(new Set(tasks.map(item => deriveCardGroup(item.cardKind, item.id)))).sort(),
    [tasks],
  );

  // Build base graph structure independent of text search query, with O(1) module lookup.
  const baseGraph = useMemo(() => {
    if (!snapshot) return { nodes: [] as GraphItem[], edges: [] as GraphLink[], taskModuleIds: new Map<string, string[]>() };
    const byTask = new Map(snapshot.nodes.map(item => [item.id, item]));
    if (mode === "modules") {
      const nodes: GraphItem[] = scope.modules.map(item => {
        const owners = item.taskIds.map(id => byTask.get(id)).filter((owner): owner is ProgressNode => !!owner);
        const status = owners.some(owner => owner.status === "completed")
          ? "completed"
          : owners.find(owner => ["active", "ready"].includes(owner.status))?.status || "blocked";
        const leanName = item.id.replace(/^(?:src|test)\./, "");
        return {
          id: item.id,
          title: leanName,
          status,
          searchText: item.declarationIndex
            ? item.declarationIndex.map(d => d.name).join(" ")
            : item.declarations.map(d => `${d.name} ${d.signature}`).join(" "),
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
      const edges: GraphLink[] = scope.modules.flatMap(item =>
        item.imports
          .map(dep => byImportName.get(dep))
          .filter((srcId): srcId is string => !!srcId && srcId !== item.id)
          .map(srcId => ({ source: srcId, target: item.id }))
      );
      return { nodes, edges, taskModuleIds: new Map<string, string[]>() };
    }

    const moduleById = new Map(snapshot.modules.map(m => [m.id, m]));
    const items = tasks.filter(item => group === "all" || deriveCardGroup(item.cardKind, item.id) === group);
    const ids = new Set(items.map(item => item.id));
    const taskModuleIds = new Map<string, string[]>();
    const nodes: GraphItem[] = items.map(item => {
      taskModuleIds.set(item.id, item.modules);
      const itemGroup = deriveCardGroup(item.cardKind, item.id);
      return {
        id: item.id,
        title: item.title,
        searchText: item.modules.flatMap(id => {
          const m = moduleById.get(id);
          if (!m) return [];
          return m.declarationIndex
            ? m.declarationIndex.map(d => d.name)
            : m.declarations.map(d => `${d.name} ${d.signature}`);
        }).join(" "),
        status: item.status,
        kind: item.cardKind,
        group: itemGroup,
        subtitle: item.targetPath ? shortPath(item.targetPath) : (item.modules.length ? `${item.modules.length} 个模块` : item.cardKind),
      };
    });
    const edges = snapshot.edges.filter(edge => ids.has(edge.source) && ids.has(edge.target));
    return { nodes, edges, taskModuleIds };
  }, [snapshot, mode, group, scope, tasks]);

  const extraMatchIds = useMemo(() => {
    if (!moduleMatches.length || !query.trim()) return undefined;
    const matchSet = new Set(moduleMatches);
    if (mode === "modules") return matchSet;
    const matchedTasks = new Set<string>();
    for (const [taskId, modIds] of baseGraph.taskModuleIds) {
      if (modIds.some(mid => matchSet.has(mid))) matchedTasks.add(taskId);
    }
    return matchedTasks;
  }, [baseGraph.taskModuleIds, mode, moduleMatches, query]);

  const filteredListItems = useMemo(() => {
    const needle = query.trim().toLocaleLowerCase();
    return baseGraph.nodes.filter(item => {
      if (statusFilter !== "all" && item.status !== statusFilter) return false;
      if (!needle) return true;
      if (extraMatchIds?.has(item.id)) return true;
      return [item.id, item.title, item.subtitle, item.group, item.searchText]
        .filter(Boolean)
        .join(" ")
        .toLocaleLowerCase()
        .includes(needle);
    });
  }, [baseGraph.nodes, statusFilter, query, extraMatchIds]);

  return (
    <>
      <div className="project-heading">
        <div className="project-heading-main">
          <h1>{snapshot?.project.title || "项目情况"}</h1>
          {snapshot?.project.id && (
            <span className="project-tag">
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
              onChange={onSelectProject}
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
      <section className="project-panel" aria-label="项目目标与任务状态">
        <div className="project-panel-heading">
          <div>
            <span className="project-eyebrow">当前项目 · {snapshot?.project.slug || "未选择"}</span>
            <h2>{snapshot?.project.goal || "请在管理控制台创建一个形式化项目"}</h2>
          </div>
          {snapshot?.project.id && <button className="project-document" data-inspector-trigger="true" onClick={() => onOpenDoc({ path: "OVERVIEW.md" })}>全项目计划<ArrowUpRight size={14} /></button>}
        </div>
        <div className="project-summary">
          <span><strong>{scope.pending.length}</strong> 未完成卡片</span>
          <span><strong>{scope.ready.length}</strong> 可领取</span>
          <span><strong>{scope.held.length}</strong> 进行中</span>
          <span><strong>{scope.blocked.length}</strong> 待依赖</span>
          <span><strong>{scope.integrated.length}</strong> 已集成</span>
          {scope.attention.length > 0 && <span><strong>{scope.attention.length}</strong> 需人工/审批</span>}
        </div>
        <div className="project-ready">
          <div className="project-row-label">可领取卡片</div>
          <div>
            {scope.ready.length ? scope.ready.slice(0, 8).map(item => (
              <button key={item.id} data-inspector-trigger="true" onClick={() => onSelectNode(item.id)}>
                <code>{item.id}</code><span>{item.title}</span><ArrowUpRight size={12} />
              </button>
            )) : <span className="project-empty">当前没有可直接领取的卡片。</span>}
          </div>
        </div>
      </section>
      <div className="metric-strip" aria-label="项目统计">
        <div><span className="metric-icon complete"><Check size={17} /></span><strong>{snapshot ? scope.integrated.length : "—"}</strong><span>已集成卡片</span></div>
        <div><span className="metric-icon active"><Activity size={17} /></span><strong>{snapshot ? scope.held.length : "—"}</strong><span>进行中</span></div>
        <div><span className="metric-icon declarations"><Code2 size={17} /></span><strong>{snapshot ? scope.declarations : "—"}</strong><span>源码声明</span></div>
        <div><span className="metric-icon modules"><GitBranch size={17} /></span><strong>{snapshot ? scope.modules.length : "—"}</strong><span>Lean 模块</span></div>
      </div>
      {error && <div className="notice error-notice">{error} <button type="button" onClick={onRetry}>重试</button></div>}
      <section className="graph-section">
        <div className="graph-controls">
          <div className="segment graph-view-switch" role="group" aria-label="展示方式">
            <button
              type="button"
              aria-pressed={displayMode === "graph"}
              onClick={() => setDisplayMode("graph")}
            >
              <Network size={13} /> 图谱
            </button>
            <button
              type="button"
              aria-pressed={displayMode === "list"}
              onClick={() => {
                if (expanded) onToggleExpanded();
                setDisplayMode("list");
              }}
            >
              <List size={13} /> 列表
            </button>
          </div>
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
              onChange={v => changeMode(v as GraphMode)}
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
                  ...families.map(letter => ({ value: letter, label: GROUP_NAMES[letter] || `分组 ${letter}` })),
                ]}
                onChange={setGroup}
              />
            </div>
          )}
        </div>
        <div className="graph-toolbar">
          <div className="graph-title">
            {displayMode === "graph" ? <Network size={17} /> : <List size={17} />}
            <strong>{mode === "tasks" ? (displayMode === "graph" ? "任务依赖 DAG" : "任务卡片列表") : (displayMode === "graph" ? "模块依赖图" : "Lean 模块列表")}</strong>
            <span>{displayMode === "list" ? `${filteredListItems.length} / ${baseGraph.nodes.length}` : `${baseGraph.nodes.length} 节点`}</span>
          </div>
          <div className="graph-actions">
            <label className="search">
              <Search size={15} />
              <input aria-label="搜索节点或命题" maxLength={200} placeholder="搜索节点、声明…" value={query} onChange={e => setQuery(e.target.value)} />
              {query && <button type="button" onClick={() => setQuery("")} aria-label="清除搜索"><X size={12} /></button>}
            </label>
            <VlSelect
              size="sm"
              ariaLabel="筛选节点状态"
              value={statusFilter}
              options={[
                { value: "all", label: "全部状态" },
                ...Object.entries(CARD_STATUS_NAMES)
                  .map(([value, label]) => ({ value, label })),
              ]}
              onChange={setStatusFilter}
            />
            {displayMode === "graph" && (
              <button
                type="button"
                className={expanded ? "graph-expand-btn is-expanded" : "icon-button graph-expand-btn"}
                onClick={onToggleExpanded}
                aria-label={expanded ? "退出专注模式" : "专注模式"}
                title={expanded ? "退出专注模式" : "专注模式"}
              >
                {expanded ? <Minimize2 size={16} /> : <Maximize2 size={16} />}
                {expanded && <span className="graph-expand-label">退出专注</span>}
              </button>
            )}
          </div>
        </div>
        {displayMode === "graph" ? (
          <div className="graph-canvas">
            <ViewBoundary label="依赖图" resetKey={`${selectedProjectId}:${mode}:${group}`}>
              <Suspense fallback={<div className="loading-state" role="status">正在载入依赖图…</div>}>
                <GraphView
                  loading={!snapshot}
                  graphKey={`${selectedProjectId}:${mode}:${group}`}
                  nodes={baseGraph.nodes}
                  edges={baseGraph.edges}
                  selectedId={selection}
                  onSelect={onSelectNode}
                  onClearSelection={onClearSelection}
                  query={query}
                  extraMatchIds={extraMatchIds}
                  statusFilter={statusFilter}
                />
              </Suspense>
            </ViewBoundary>
          </div>
        ) : (
          <div className="project-card-list" role="list" aria-label={mode === "tasks" ? "任务卡片列表" : "Lean 模块列表"}>
            {!snapshot ? (
              <div className="project-card-list-empty">正在载入项目卡片…</div>
            ) : filteredListItems.length === 0 ? (
              <div className="project-card-list-empty">当前筛选条件下暂无匹配项，可清除搜索或切换状态查看全部。</div>
            ) : (
              filteredListItems.map(item => {
                const statusLabel = CARD_STATUS_META[item.status]?.label || CARD_STATUS_NAMES[item.status] || item.status;
                const selected = item.id === selection;
                return (
                  <button
                    key={item.id}
                    type="button"
                    role="listitem"
                    data-inspector-trigger="true"
                    className={`project-card-row status-${item.status}${selected ? " is-selected" : ""}`}
                    onClick={() => onSelectNode(item.id)}
                  >
                    <div className="project-card-row-top">
                      <code>{item.id}</code>
                      <span className={`status-pill status-${item.status}`}><i />{statusLabel}</span>
                      <ChevronRight size={15} className="project-card-row-chevron" aria-hidden="true" />
                    </div>
                    <strong className="project-card-row-title">{item.title}</strong>
                    {item.subtitle && <span className="project-card-row-sub">{item.subtitle}</span>}
                  </button>
                );
              })
            )}
          </div>
        )}
        <div className="graph-footer">
          <div className="legend">
            {["completed", "active", "ready", "blocked", "pending_approval", "needs_human_review", "error", "canceled"].map(status => (
              <span key={status}><i className={`legend-${status}`} />{CARD_STATUS_NAMES[status]}</span>
            ))}
          </div>
          {displayMode === "graph" && <span>拖动平移 · 滚轮缩放 · 点击查看 Targets / Notes / Feedback</span>}
        </div>
      </section>
      <section className="activity-strip">
        <div className="activity-heading"><span className="pulse-dot" /><strong>正在推进</strong><span>{active.length} 个活跃任务</span></div>
        <div className="active-tasks">
          {active.length ? active.map(item => (
            <button key={item.id} data-inspector-trigger="true" onClick={() => onSelectNode(item.id)}>
              <span>{item.id}</span>{item.title}<HolderNames task={item.id} sessions={snapshot?.sessions || []} /><ArrowUpRight size={13} />
            </button>
          )) : <span className="muted">当前没有活跃会话。</span>}
        </div>
      </section>
      <footer className="page-footer"><span>固定项目结构：Specs / Targets / Impl / notes · 每张卡锁定目标与公理边界。</span></footer>
    </>
  );
}
