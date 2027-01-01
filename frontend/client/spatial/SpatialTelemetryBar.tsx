import { useEffect, useMemo, useRef, useState } from "react";
import { BookOpen, ChevronDown, ChevronUp, FolderOpen, Network } from "lucide-react";
import { CARD_KIND_LABELS, CARD_STATUS_META } from "../domain";
import type { FrontierCardPulse, GlobalPulseResponse, ProjectSummary, Snapshot } from "../schema";
import type { SpatialScope, ThemeMode } from "./SpatialSceneAdapter";
import { formatCompactTokens } from "./usePulse";

interface SpatialTelemetryBarProps {
  theme: ThemeMode;
  scope: SpatialScope;
  projects: ProjectSummary[];
  activeProject: ProjectSummary | null;
  snapshot: Snapshot | null;
  pulse: GlobalPulseResponse | null;
  onOpenFrontierCard: (projectId: string, cardCode: string) => void;
  onOpenOverview: () => void;
  onOpenDocs: () => void;
  onSwitchTo2D: () => void;
}

interface IndexedFrontierCard extends FrontierCardPulse {
  projectId: string;
  projectTitle: string;
  normalizedStatus: string;
}

export function SpatialTelemetryBar({
  theme,
  scope,
  projects,
  activeProject,
  snapshot,
  pulse,
  onOpenFrontierCard,
  onOpenOverview,
  onOpenDocs,
  onSwitchTo2D,
}: SpatialTelemetryBarProps) {
  const [popoverOpen, setPopoverOpen] = useState(false);
  const dockRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    setPopoverOpen(false);
  }, [scope, activeProject?.id]);

  useEffect(() => {
    if (!popoverOpen) return;
    const onDown = (e: MouseEvent) => {
      if (dockRef.current?.contains(e.target as Node)) return;
      setPopoverOpen(false);
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.stopPropagation();
        setPopoverOpen(false);
      }
    };
    document.addEventListener("mousedown", onDown);
    window.addEventListener("keydown", onKey, true);
    return () => {
      document.removeEventListener("mousedown", onDown);
      window.removeEventListener("keydown", onKey, true);
    };
  }, [popoverOpen]);

  const projectTitleById = useMemo(
    () => new Map(projects.map(p => [p.id, p.title])),
    [projects],
  );

  const frontierItems = useMemo<IndexedFrontierCard[]>(() => {
    const out: IndexedFrontierCard[] = [];
    const seen = new Set<string>();
    const pulseProjects = pulse?.projects || [];

    for (const pp of pulseProjects) {
      if (scope === "project" && activeProject && pp.projectId !== activeProject.id) continue;
      const title = projectTitleById.get(pp.projectId) || pp.projectId;
      for (const c of pp.frontierCards || []) {
        const key = `${pp.projectId}:${c.code}`;
        if (seen.has(key)) continue;
        seen.add(key);
        out.push({
          ...c,
          projectId: pp.projectId,
          projectTitle: title,
          normalizedStatus: c.status.toLowerCase(),
        });
      }
    }

    // Supplement from active project snapshot if in L2 and pulse has none yet
    if (scope === "project" && out.length === 0 && snapshot && activeProject && snapshot.project.id === activeProject.id) {
      const actives = snapshot.nodes.filter(n => n.status === "active");
      const readies = snapshot.nodes
        .filter(n => n.status === "ready")
        .sort((a, b) => b.priority - a.priority);
      for (const n of [...actives, ...readies].slice(0, 12)) {
        out.push({
          code: n.id,
          title: n.title,
          kind: n.cardKind,
          status: n.status,
          projectId: activeProject.id,
          projectTitle: activeProject.title,
          normalizedStatus: n.status,
        });
      }
    }

    out.sort((a, b) => {
      const aAct = a.normalizedStatus === "active" ? 0 : 1;
      const bAct = b.normalizedStatus === "active" ? 0 : 1;
      return aAct - bAct;
    });
    return out;
  }, [pulse?.projects, scope, activeProject, snapshot, projectTitleById]);

  const activeFrontierCount = useMemo(
    () => frontierItems.filter(f => f.normalizedStatus === "active").length,
    [frontierItems],
  );

  const snapshotMatches = Boolean(activeProject && snapshot && snapshot.project.id === activeProject.id);
  const projectCompleted =
    snapshotMatches && snapshot
      ? snapshot.nodes.filter(n => n.status === "completed").length
      : activeProject?.completedCards ?? 0;
  const projectTotal =
    snapshotMatches && snapshot
      ? snapshot.nodes.filter(n => n.status !== "canceled" && n.status !== "error").length
      : activeProject?.totalCards ?? 0;
  const projectPct =
    projectTotal > 0
      ? projectCompleted >= projectTotal
        ? 100
        : Math.min(99, Math.round((projectCompleted / projectTotal) * 100))
      : 0;

  const totalCompleted = pulse?.totalCompletedCards ?? projects.reduce((s, p) => s + p.completedCards, 0);
  const totalCards = pulse?.totalCards ?? projects.reduce((s, p) => s + p.totalCards, 0);
  const activeAgents = pulse?.activeAgentsCount ?? 0;
  const onlineWorkers = pulse?.onlineWorkersCount ?? 0;
  const tokensPerHour = pulse?.tokensPerHour ?? 0;
  const totalTokens = pulse?.totalTokens ?? 0;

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
            <span className="vl-frontier-popover-hint">
              {activeFrontierCount > 0 ? `${activeFrontierCount} 张活跃攻坚` : "就绪前沿候选"}
            </span>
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
                    }}
                  >
                    <span className={`vl-dot ${isExploring ? "dot-pending_approval" : "dot-ready"}`} />
                    <span className="vl-frontier-row-main">
                      <span className="vl-frontier-row-top">
                        <code className="vl-frontier-code">{item.code}</code>
                        {scope === "universe" && (
                          <span className="vl-frontier-proj">{item.projectTitle}</span>
                        )}
                      </span>
                      <span className="vl-frontier-title">{item.title}</span>
                    </span>
                    <span className="vl-frontier-meta">
                      <span>{CARD_KIND_LABELS[item.kind.toUpperCase()] || item.kind}</span>
                      <span className="vl-frontier-status">
                        {isExploring ? "探索中" : statusMeta?.label || item.status}
                      </span>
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
              title={`累计消耗 ${formatCompactTokens(totalTokens)} Token · 近 1 小时 ${formatCompactTokens(tokensPerHour)} Token`}
            >
              <span className={`vl-dot ${tokensPerHour > 0 || activeAgents > 0 ? "dot-active" : "dot-queued"}`} />
              <span className="vl-telemetry-val mono">
                {tokensPerHour > 0
                  ? `${formatCompactTokens(tokensPerHour)} tok/h`
                  : totalTokens > 0
                    ? `${formatCompactTokens(totalTokens)} tok`
                    : "0 tok/h"}
              </span>
            </span>

            <span className="vl-telemetry-sep" aria-hidden="true" />

            <span className="vl-telemetry-seg" title={`全平台已证 ${totalCompleted.toLocaleString()} / ${totalCards.toLocaleString()} 张任务卡`}>
              <span className="vl-telemetry-label">任务卡</span>
              <strong className="vl-telemetry-val mono">
                {totalCompleted.toLocaleString()}/{totalCards.toLocaleString()}
              </strong>
            </span>

            <span className="vl-telemetry-sep vl-telemetry-hide-sm" aria-hidden="true" />

            <span
              className="vl-telemetry-seg vl-telemetry-hide-sm"
              title={`活跃 Agent ${activeAgents} · 在线算力节点 ${onlineWorkers}`}
            >
              <span className="vl-telemetry-label">活跃 Agent</span>
              <strong className="vl-telemetry-val mono">{activeAgents.toLocaleString()}</strong>
            </span>

            <span className="vl-telemetry-sep" aria-hidden="true" />

            <button
              type="button"
              className={`vl-frontier-trigger${popoverOpen ? " is-open" : ""}`}
              aria-expanded={popoverOpen}
              onClick={() => setPopoverOpen(v => !v)}
              title="查看并直达前沿探索中的任务卡"
            >
              <span className={`vl-dot dot-pending_approval${activeFrontierCount > 0 ? " is-pulsing" : ""}`} />
              <span>前沿探索中</span>
              <strong className="mono">{frontierItems.length}</strong>
              {popoverOpen ? <ChevronDown size={12} /> : <ChevronUp size={12} />}
            </button>

            <span className="vl-telemetry-sep vl-telemetry-hide-md" aria-hidden="true" />

            <div className="vl-telemetry-legend vl-telemetry-hide-md" aria-hidden="true">
              <span><i className={`vl-dot ${theme === "light" ? "dot-ink" : "dot-completed"}`} /> 已证</span>
              <span><i className="vl-dot dot-pending_approval" /> 探索中</span>
              <span><i className="vl-dot dot-error" /> 阻塞</span>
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
              title="查看当前项目前沿探索中的任务卡"
            >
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
