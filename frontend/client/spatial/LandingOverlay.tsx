import { useMemo, useRef } from "react";
import { ArrowDown, ArrowUpRight, ChevronUp } from "lucide-react";
import type { GlobalPulseResponse, ProjectSummary } from "../schema";
import type { ThemeMode } from "./SpatialSceneAdapter";
import { useLandingLift } from "./useLandingLift";
import { formatCompactTokens } from "./usePulse";

interface LandingOverlayProps {
  active: boolean;
  theme: ThemeMode;
  projects: ProjectSummary[];
  pulse: GlobalPulseResponse | null;
  authenticated: boolean;
  onEnterOverview: () => void;
  onJoinCollaborate: () => void;
}

export function LandingOverlay({
  active,
  theme,
  projects,
  pulse,
  authenticated,
  onEnterOverview,
  onJoinCollaborate,
}: LandingOverlayProps) {
  const stageRef = useRef<HTMLElement | null>(null);
  const { commit } = useLandingLift({
    stageRef,
    enabled: active,
    onCommitStart: onEnterOverview,
  });

  const metrics = useMemo(() => {
    const activeProjects = projects.filter(p => p.status === "ACTIVE").length;
    const completedCards = pulse?.totalCompletedCards ?? projects.reduce((s, p) => s + p.completedCards, 0);
    const totalCards = pulse?.totalCards ?? projects.reduce((s, p) => s + p.totalCards, 0);
    const onlineWorkers = pulse?.onlineWorkersCount ?? Math.max(0, ...projects.map(p => p.readyWorkers || 0));
    const activeAgents = pulse?.activeAgentsCount ?? projects.reduce((s, p) => s + (p.activeSessions || 0), 0);
    const tokensPerHour = pulse?.tokensPerHour ?? 0;
    const totalTokens = pulse?.totalTokens ?? 0;
    return { activeProjects, completedCards, totalCards, onlineWorkers, activeAgents, tokensPerHour, totalTokens };
  }, [projects, pulse]);

  return (
    <section
      ref={stageRef}
      className={`vl-landing${active ? " is-active" : " is-dismissed"}`}
      data-phase="idle"
      aria-label="Voirilean 实时形式化协作空间"
      aria-hidden={!active}
    >
      <div className="vl-landing-veil" aria-hidden="true" />

      <div className="vl-landing-content">
        <div className="vl-landing-eyebrow mono">
          <span className={`vl-dot ${metrics.activeAgents > 0 ? "dot-active" : "dot-completed"}`} />
          <span>VOIRILEAN</span>
          <span className="vl-landing-dot-sep" aria-hidden="true">·</span>
          <span>{theme === "light" ? "昼山 · 微光地形" : "夜宇 · 曜石星海"}</span>
        </div>

        <h1 className="vl-landing-title">群智共证的形式化空间</h1>
        <p className="vl-landing-sub">
          分布式算力、自主 Agent 与 Lean 4 形式化验证在此汇流，实时刻画每一个前沿命题的推进脉络。
        </p>

        <div className="vl-landing-metrics" aria-label="平台实时脉搏">
          <div className="vl-landing-metric">
            <span className="vl-landing-metric-label">活跃项目</span>
            <strong className="vl-landing-metric-val mono">{metrics.activeProjects.toLocaleString()}</strong>
          </div>
          <div className="vl-landing-metric">
            <span className="vl-landing-metric-label">已证任务卡</span>
            <strong className="vl-landing-metric-val mono">
              {metrics.completedCards.toLocaleString()}
              {metrics.totalCards > 0 && (
                <span className="vl-landing-metric-sub">/{metrics.totalCards.toLocaleString()}</span>
              )}
            </strong>
          </div>
          <div className="vl-landing-metric">
            <span className="vl-landing-metric-label">在线算力</span>
            <strong className="vl-landing-metric-val mono">{metrics.onlineWorkers.toLocaleString()}</strong>
          </div>
          <div className="vl-landing-metric">
            <span className="vl-landing-metric-label">
              {metrics.tokensPerHour > 0 ? "思维流" : "活跃 Agent"}
            </span>
            <strong className="vl-landing-metric-val mono">
              {metrics.tokensPerHour > 0
                ? `${formatCompactTokens(metrics.tokensPerHour)}/h`
                : metrics.activeAgents.toLocaleString()}
            </strong>
          </div>
        </div>

        <div className="vl-landing-actions">
          <button
            type="button"
            className="vl-btn primary vl-landing-cta"
            onClick={commit}
            tabIndex={active ? 0 : -1}
          >
            <span>进入总览</span>
            <ArrowDown size={14} strokeWidth={2} />
          </button>

          {!authenticated && (
            <button
              type="button"
              className="vl-btn vl-landing-secondary"
              onClick={onJoinCollaborate}
              tabIndex={active ? 0 : -1}
            >
              <span>参与协作</span>
              <ArrowUpRight size={14} strokeWidth={1.75} />
            </button>
          )}
        </div>
      </div>

      <button
        type="button"
        className="vl-landing-cue"
        onClick={commit}
        tabIndex={active ? 0 : -1}
        aria-label="上滑进入全景总览"
        title="上滑或点击进入全景总览"
      >
        <ChevronUp className="vl-landing-cue-chev" size={16} strokeWidth={1.6} aria-hidden="true" />
        <span className="vl-landing-cue-thread" aria-hidden="true">
          <span className="vl-landing-cue-thread-fill" />
        </span>
      </button>
    </section>
  );
}
