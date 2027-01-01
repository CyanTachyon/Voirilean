import { useCallback, useMemo, useRef, useState } from "react";
import { ApiError, fetchGlobalPulse } from "../api";
import { setBoundedCache } from "../format";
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

export function extractSnapshotFrontierCards(
  snapshot: Snapshot | null,
  projectId: string,
  limit = 12,
): FrontierCardPulse[] {
  if (!snapshot || snapshot.project.id !== projectId) return [];
  const actives = snapshot.nodes.filter(n => n.status === "active");
  const readies = snapshot.nodes
    .filter(n => n.status === "ready")
    .sort((a, b) => b.priority - a.priority);
  return [...actives, ...readies].slice(0, limit).map(n => ({
    code: n.id,
    title: n.title,
    kind: n.cardKind,
    status: n.status,
  }));
}

/**
 * Graceful fallback pulse derived purely from already-loaded projects & active snapshot
 * whenever `/api/pulse` is still loading or temporarily unreachable.
 */
function buildFallbackPulse(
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

    const frontierCards = extractSnapshotFrontierCards(snapshot, p.id);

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
        setBoundedCache(pulseSwrCache, authVersion, next, 4);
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
    sseDebounceMs: 3000,
    onRefresh,
  });

  const fallbackPulse = useMemo(
    () => buildFallbackPulse(projects, snapshot),
    [projects, snapshot],
  );

  const pulse = livePulse ?? (projects.length > 0 ? fallbackPulse : null);

  return { pulse };
}
