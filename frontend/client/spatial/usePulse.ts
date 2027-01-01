import { useCallback, useMemo, useRef, useState } from "react";
import { ApiError, fetchGlobalPulse } from "../api";
import type {
  FrontierCardPulse,
  GlobalPulseResponse,
  ProjectPulseSummary,
  ProjectSummary,
  Snapshot,
} from "../schema";
import { useSseEvents } from "../useSseEvents";

const PULSE_EVENTS = [
  "project_changed",
  "jobs_changed",
  "workers_changed",
  "agent_runs_changed",
] as const;

const pulseSwrCache = new Map<number, GlobalPulseResponse>();

export function formatCompactTokens(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value) || value <= 0) return "0";
  if (value < 1_000) return Math.round(value).toLocaleString();
  if (value < 10_000) return `${(value / 1_000).toFixed(1)}k`;
  if (value < 1_000_000) return `${Math.round(value / 1_000)}k`;
  if (value < 10_000_000) return `${(value / 1_000_000).toFixed(2)}M`;
  if (value < 1_000_000_000) return `${(value / 1_000_000).toFixed(1)}M`;
  return `${(value / 1_000_000_000).toFixed(2)}B`;
}

/**
 * Graceful fallback pulse derived purely from already-loaded projects & active snapshot
 * whenever `/api/pulse` is still loading or temporarily unreachable.
 */
export function buildFallbackPulse(
  projects: ProjectSummary[],
  snapshot: Snapshot | null,
): GlobalPulseResponse {
  let totalCompletedCards = 0;
  let totalCards = 0;
  let activeAgentsCount = 0;
  let onlineWorkersCount = 0;

  const maxSessions = Math.max(1, ...projects.map(p => p.activeSessions || 0));

  const projectSummaries: ProjectPulseSummary[] = projects.map(p => {
    totalCompletedCards += p.completedCards || 0;
    totalCards += p.totalCards || 0;
    activeAgentsCount += p.activeSessions || 0;
    onlineWorkersCount = Math.max(onlineWorkersCount, p.readyWorkers || 0);

    let frontierCards: FrontierCardPulse[] = [];
    if (snapshot && snapshot.project.id === p.id) {
      const actives = snapshot.nodes.filter(n => n.status === "active");
      const readies = snapshot.nodes
        .filter(n => n.status === "ready")
        .sort((a, b) => b.priority - a.priority);
      frontierCards = [...actives, ...readies].slice(0, 12).map(n => ({
        code: n.id,
        title: n.title,
        kind: n.cardKind,
        status: n.status,
      }));
    }

    const activeWeight =
      p.activeSessions > 0
        ? Math.min(1, Math.max(0.25, p.activeSessions / maxSessions))
        : p.status === "ACTIVE"
          ? 0.08
          : 0.0;

    return {
      projectId: p.id,
      activeWeight,
      activeSessions: p.activeSessions || 0,
      activeJobs: 0,
      frontierCards,
    };
  });

  return {
    totalTokens: 0,
    tokensPerHour: 0,
    activeAgentsCount,
    onlineWorkersCount,
    activeJobsCount: 0,
    totalCompletedCards,
    totalCards,
    projects: projectSummaries,
  };
}

export function usePulse(
  enabled: boolean,
  authVersion: number,
  projects: ProjectSummary[],
  snapshot: Snapshot | null,
) {
  const [livePulse, setLivePulse] = useState<GlobalPulseResponse | null>(
    () => pulseSwrCache.get(authVersion) ?? null,
  );
  const reqSeqRef = useRef(0);

  const onRefresh = useCallback(
    async (signal: AbortSignal) => {
      const seq = ++reqSeqRef.current;
      try {
        const next = await fetchGlobalPulse(
          AbortSignal.any([signal, AbortSignal.timeout(15_000)]),
        );
        if (seq !== reqSeqRef.current || signal.aborted) return;
        pulseSwrCache.set(authVersion, next);
        setLivePulse(next);
      } catch (err) {
        if (seq !== reqSeqRef.current || signal.aborted) return;
        if (err instanceof ApiError && err.status === 401) {
          pulseSwrCache.delete(authVersion);
          setLivePulse(null);
        }
      }
    },
    [authVersion],
  );

  useSseEvents({
    enabled,
    events: PULSE_EVENTS,
    authVersion,
    sseDebounceMs: 450,
    onRefresh,
  });

  const fallbackPulse = useMemo(
    () => buildFallbackPulse(projects, snapshot),
    [projects, snapshot],
  );

  const pulse = livePulse ?? (projects.length > 0 ? fallbackPulse : null);

  return { pulse };
}
