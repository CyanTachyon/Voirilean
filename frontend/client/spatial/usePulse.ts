import { useCallback, useMemo, useRef, useState } from "react";
import { ApiError, fetchGlobalPulse } from "../api";
import { setBoundedCache } from "../format";
import type { GlobalPulseResponse, ProgressNode, ProjectSummary } from "../schema";
import { useSseEvents } from "../useSseEvents";

const PULSE_EVENTS = [
  "project_changed",
  "jobs_changed",
  "workers_changed",
  "agent_runs_changed",
] as const;

const pulseSwrCache = new Map<number, GlobalPulseResponse>();

export interface FrontierCardItem {
  code: string;
  title: string;
  kind: string;
  status: string;
}

export function extractFrontierCards(
  nodes: readonly ProgressNode[] | undefined,
  limit = 12,
): FrontierCardItem[] {
  if (!nodes?.length) return [];
  const actives = nodes
    .filter(n => n.status === "active")
    .sort((a, b) => b.priority - a.priority || a.id.localeCompare(b.id));
  const readies = nodes
    .filter(n => n.status === "ready")
    .sort((a, b) => b.priority - a.priority || a.id.localeCompare(b.id));
  return [...actives, ...readies].slice(0, limit).map(n => ({
    code: n.id,
    title: n.title,
    kind: n.cardKind,
    status: n.status,
  }));
}

/**
 * Graceful fallback pulse derived purely from already-loaded projects
 * whenever `/api/pulse` is still loading or temporarily unreachable.
 */
function buildFallbackPulse(projects: ProjectSummary[]): GlobalPulseResponse {
  let activeAgentsCount = 0;
  let onlineWorkersCount = 0;
  for (const p of projects) {
    activeAgentsCount += p.activeSessions || 0;
    onlineWorkersCount = Math.max(onlineWorkersCount, p.readyWorkers || 0);
  }
  return {
    totalTokens: 0,
    tokensPerHour: 0,
    activeAgentsCount,
    onlineWorkersCount,
  };
}

export function usePulse(
  enabled: boolean,
  authVersion: number,
  projects: ProjectSummary[],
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

  const fallbackPulse = useMemo(() => buildFallbackPulse(projects), [projects]);

  const pulse = livePulse ?? (projects.length > 0 ? fallbackPulse : null);

  return { pulse };
}
