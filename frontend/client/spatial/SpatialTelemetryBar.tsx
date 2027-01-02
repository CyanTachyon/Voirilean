import { useEffect, useMemo, useRef, useState } from "react";
import { BookOpen, ChevronDown, ChevronUp, FolderOpen, Network } from "lucide-react";
import { CARD_KIND_LABELS, CARD_STATUS_META } from "../domain";
import { computeProgressIntPercent } from "../format";
import type { ProgressNode, ProjectSummary, Snapshot } from "../schema";
import type { UniverseCardGraph } from "../useSnapshot";
import type { SpatialScope, ThemeMode } from "./SpatialSceneAdapter";

interface FrontierCardItem { code: string; title: string; kind: string; status: string; }

function extractFrontierCards(nodes: readonly ProgressNode[] | undefined, limit = 12): FrontierCardItem[] {
  if (!nodes?.length) return [];
  const actives = nodes.filter(n => n.status === "active").sort((a, b) => b.priority - a.priority || a.id.localeCompare(b.id));
  const readies = nodes.filter(n => n.status === "ready").sort((a, b) => b.priority - a.priority || a.id.localeCompare(b.id));
  return [...actives, ...readies].slice(0, limit).map(n => ({ code: n.id, title: n.title, kind: n.cardKind, status: n.status }));
}

interface SpatialTelemetryBarProps {
  theme: ThemeMode;
  scope: SpatialScope;
  projects: ProjectSummary[];
  activeProject: ProjectSummary | null;
  snapshot: Snapshot | null;
  universeGraphs: Record<string, UniverseCardGraph>;
  onOpenFrontierCard: (projectId: string, cardCode: string) => void;
  onOpenOverview: () => void;
  onOpenDocs: () => void;
  onSwitchTo2D: () => void;
}

interface IndexedFrontierCard extends FrontierCardItem { projectId: string; projectTitle: string; normalizedStatus: string; }

export function SpatialTelemetryBar({ theme, scope, projects, activeProject, snapshot, universeGraphs, onOpenFrontierCard, onOpenOverview, onOpenDocs, onSwitchTo2D }: SpatialTelemetryBarProps) {
  const [popoverOpen, setPopoverOpen] = useState(false);
  const dockRef = useRef<HTMLDivElement | null>(null);
  useEffect(() => { setPopoverOpen(false); }, [scope, activeProject?.id]);
  useEffect(() => {
    if (!popoverOpen) return;
    const onDown = (e: MouseEvent) => {
      if (dockRef.current?.contains(e.target as Node)) return;
      setPopoverOpen(false);
    };
    const onKey = (e: KeyboardEvent) => { if (e.key === "Escape") { e.stopPropagation(); setPopoverOpen(false); } };
    document.addEventListener("mousedown", onDown);
    window.addEventListener("keydown", onKey, true);
    return () => {
      document.removeEventListener("mousedown", onDown);
      window.removeEventListener("keydown", onKey, true);
    };
  }, [popoverOpen]);
  const frontierItems = useMemo<IndexedFrontierCard[]>(() => {
    const out: IndexedFrontierCard[] = [];
    const seen = new Set<string>();
    const appendProject = (p: ProjectSummary) => {
      const nodes = snapshot?.project.id === p.id ? snapshot.nodes : universeGraphs[p.id]?.nodes;
      for (const c of extractFrontierCards(nodes, 12)) {
        const key = `${p.id}:${c.code}`;
        if (seen.has(key)) continue;
        seen.add(key);
        out.push({ ...c, projectId: p.id, projectTitle: p.title, normalizedStatus: c.status.toLowerCase() });
      }
    };
    if (scope === "project" && activeProject) {
      appendProject(activeProject);
    } else {
      for (const p of projects) {
        if (p.status === "ARCHIVED") continue;
        appendProject(p);
      }
    }
    out.sort((a, b) => {
      const aAct = a.normalizedStatus === "active" ? 0 : 1;
      const bAct = b.normalizedStatus === "active" ? 0 : 1;
      return aAct - bAct;
    });
    return out;
  }, [projects, scope, activeProject, snapshot, universeGraphs]);
  const activeFrontierCount = useMemo(() => frontierItems.filter(f => f.normalizedStatus === "active").length, [frontierItems]);
  const snapshotMatches = Boolean(activeProject && snapshot && snapshot.project.id === activeProject.id);
  const projectCompleted = snapshotMatches && snapshot ? snapshot.nodes.filter(n => n.status === "completed").length : (activeProject?.completedCards ?? 0);
  const projectTotal = snapshotMatches && snapshot ? snapshot.nodes.filter(n => n.status !== "canceled" && n.status !== "error").length : (activeProject?.totalCards ?? 0);
  const projectPct = computeProgressIntPercent(projectCompleted, projectTotal);
  const totalCompleted = projects.reduce((s, p) => s + p.completedCards, 0);
  const totalCards = projects.reduce((s, p) => s + p.totalCards, 0);
  const activeSessions = projects.reduce((s, p) => s + (p.activeSessions || 0), 0);
  const onlineWorkers = Math.max(0, ...projects.map(p => p.readyWorkers || 0));
  const activeCardsCount = useMemo(() => {
    const seen = new Set<string>();
    let hasLoadedGraph = false;
    let count = 0;
    for (const p of projects) {
      if (p.status === "ARCHIVED") continue;
      const nodes = snapshot?.project.id === p.id ? snapshot.nodes : universeGraphs[p.id]?.nodes;
      if (!nodes) continue;
      hasLoadedGraph = true;
      for (const n of nodes) {
        if (n.status.toLowerCase() !== "active") continue;
        const key = `${p.id}:${n.id}`;
        if (seen.has(key)) continue;
        seen.add(key);
        count += 1;
      }
    }
    return hasLoadedGraph ? count : activeSessions;
  }, [projects, snapshot, universeGraphs, activeSessions]);
  return (
    <div ref={dockRef} className="vl-telemetry-dock" role="region" aria-label="空间实时遥测">
      {popoverOpen && (
        <div className="vl-frontier-popover vl-glass" role="dialog" aria-label="前沿探索中任务卡">
          <div className="vl-frontier-popover-head">
            <div className="vl-frontier-popover-title">
              <span className="vl-dot dot-pending_approval" />
              <strong>前沿探索中</strong>
              <span className="vl-frontier-popover-count mono">{frontierItems.length}</span>
            </div>
            <span className="vl-frontier-popover-hint">{activeFrontierCount > 0 ? `${activeFrontierCount} 张活跃攻坚` : "就绪前沿候选"}</span>
          </div>

          {frontierItems.length === 0 ? (
            <div className="vl-frontier-empty">当前暂无推进中的前沿卡片。</div>
          ) : (
            <div className="vl-frontier-list">
              {frontierItems.slice(0, 20).map(item => {
                const statusMeta = CARD_STATUS_META[item.normalizedStatus as keyof typeof CARD_STATUS_META];
                const isExploring = item.normalizedStatus === "active";
                return (
                  <button
                    key={`${item.projectId}:${item.code}`}
                    type="button"
                    className="vl-frontier-row"
                    onClick={() => {
                      setPopoverOpen(false);
                      onOpenFrontierCard(item.projectId, item.code);
                    }}>
                    <span className={`vl-dot ${isExploring ? "dot-pending_approval" : "dot-ready"}`} />
                    <span className="vl-frontier-row-main">
                      <span className="vl-frontier-row-top">
                        <code className="vl-frontier-code">{item.code}</code>
                        {scope === "universe" && <span className="vl-frontier-proj">{item.projectTitle}</span>}
                      </span>
                      <span className="vl-frontier-title">{item.title}</span>
                    </span>
                    <span className="vl-frontier-meta">
                      <span>{CARD_KIND_LABELS[item.kind.toUpperCase()] || item.kind}</span>
                      <span className="vl-frontier-status">{isExploring ? "探索中" : statusMeta?.label || item.status}</span>
                    </span>
                  </button>
                );
              })}
            </div>
          )}
        </div>
      )}

      <div className="vl-telemetry-bar vl-glass">
        {scope === "universe" ? (
          <>
            <span
              className="vl-telemetry-seg"
              title={`当前进行中任务卡 ${activeCardsCount.toLocaleString()} 张 · 活跃会话 ${activeSessions.toLocaleString()} · 在线算力 ${onlineWorkers.toLocaleString()}`}>
              <span className={`vl-dot ${activeCardsCount > 0 || activeSessions > 0 ? "dot-active" : "dot-queued"}`} />
              <span className="vl-telemetry-label">进行中</span>
              <strong className="vl-telemetry-val mono">{activeCardsCount.toLocaleString()} 卡</strong>
            </span>

            <span className="vl-telemetry-sep" aria-hidden="true" />

            <span className="vl-telemetry-seg" title={`全平台已证 ${totalCompleted.toLocaleString()} / ${totalCards.toLocaleString()} 张任务卡`}>
              <span className="vl-telemetry-label">任务卡</span>
              <strong className="vl-telemetry-val mono">
                {totalCompleted.toLocaleString()}/{totalCards.toLocaleString()}
              </strong>
            </span>

            <span className="vl-telemetry-sep vl-telemetry-hide-sm" aria-hidden="true" />

            <span className="vl-telemetry-seg vl-telemetry-hide-sm" title={`活跃会话 ${activeSessions} · 在线算力节点 ${onlineWorkers}`}>
              <span className="vl-telemetry-label">活跃会话</span>
              <strong className="vl-telemetry-val mono">{activeSessions.toLocaleString()}</strong>
            </span>

            <span className="vl-telemetry-sep" aria-hidden="true" />

            <button
              type="button"
              className={`vl-frontier-trigger${popoverOpen ? " is-open" : ""}`}
              aria-expanded={popoverOpen}
              onClick={() => setPopoverOpen(v => !v)}
              title="查看并直达前沿探索中的任务卡">
              <span className={`vl-dot dot-pending_approval${activeFrontierCount > 0 ? " is-pulsing" : ""}`} />
              <span>前沿探索中</span>
              <strong className="mono">{frontierItems.length}</strong>
              {popoverOpen ? <ChevronDown size={12} /> : <ChevronUp size={12} />}
            </button>

            <span className="vl-telemetry-sep vl-telemetry-hide-md" aria-hidden="true" />

            <div className="vl-telemetry-legend vl-telemetry-hide-md" aria-hidden="true">
              <span>
                <i className={`vl-dot ${theme === "light" ? "dot-ink" : "dot-completed"}`} /> 已证
              </span>
              <span>
                <i className="vl-dot dot-pending_approval" /> 探索中
              </span>
              <span>
                <i className="vl-dot dot-error" /> 阻塞
              </span>
            </div>
          </>
        ) : (
          <>
            <span className="vl-telemetry-seg vl-telemetry-proj-title" title={activeProject?.title || ""}>
              <strong>{activeProject?.title || "项目空间"}</strong>
              <span className="vl-telemetry-val mono">
                {projectCompleted.toLocaleString()}/{projectTotal.toLocaleString()} ({projectPct}%)
              </span>
            </span>

            <span className="vl-telemetry-sep" aria-hidden="true" />

            <button
              type="button"
              className={`vl-frontier-trigger${popoverOpen ? " is-open" : ""}`}
              aria-expanded={popoverOpen}
              onClick={() => setPopoverOpen(v => !v)}
              title="查看当前项目前沿探索中的任务卡">
              <span className={`vl-dot dot-pending_approval${activeFrontierCount > 0 ? " is-pulsing" : ""}`} />
              <span>前沿</span>
              <strong className="mono">{frontierItems.length}</strong>
              {popoverOpen ? <ChevronDown size={12} /> : <ChevronUp size={12} />}
            </button>

            <span className="vl-telemetry-sep" aria-hidden="true" />

            <div className="vl-telemetry-actions">
              <button type="button" className="vl-telemetry-action-btn" onClick={onOpenOverview} title="查看项目总纲">
                <BookOpen size={13} strokeWidth={1.75} />
                <span>总纲</span>
              </button>
              <button type="button" className="vl-telemetry-action-btn" onClick={onOpenDocs} title="只读浏览项目源码与笔记">
                <FolderOpen size={13} strokeWidth={1.75} />
                <span>文件</span>
              </button>
              <button type="button" className="vl-telemetry-action-btn vl-telemetry-only-mobile" onClick={onSwitchTo2D} title="切换 2D 依赖拓扑">
                <Network size={13} strokeWidth={1.75} />
                <span>2D</span>
              </button>
            </div>
          </>
        )}
      </div>
    </div>
  );
}
