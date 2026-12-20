import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ApiError, apiFetch, apiFetchWithHeaders } from "./api";
import type { LeanModule, ProgressNode, ProjectSummary, Snapshot } from "./schema";
import { useSseEvents } from "./useSseEvents";

const SNAPSHOT_EVENTS = ["project_changed", "workers_changed"] as const;
const UNIVERSE_EVENTS = ["project_changed"] as const;

export interface UniverseCardGraph {
  projectId: string;
  stateVersion: number;
  nodes: ProgressNode[];
  edges: { source: string; target: string }[];
}

export function useSnapshot(enabled = true, projectId?: string, authVersion = 0, omitModules = false) {
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const etag = useRef<string | undefined>(undefined);
  const etagOmitRef = useRef<boolean>(omitModules);
  const snapshotRef = useRef<Snapshot | null>(null);
  snapshotRef.current = snapshot;
  const modulesCacheRef = useRef<{ projectId: string; stateVersion: number; modules: LeanModule[] } | null>(null);

  useEffect(() => {
    etag.current = undefined;
    etagOmitRef.current = omitModules;
    setError("");
  }, [projectId, authVersion]);

  const onRefresh = useCallback(async (signal: AbortSignal) => {
    const qs = new URLSearchParams();
    if (projectId) qs.set("projectId", projectId);
    if (omitModules) {
      qs.set("omitModules", "1");
    } else {
      qs.set("view", "overview");
    }
    const sendEtag = etagOmitRef.current === omitModules ? etag.current : undefined;
    setLoading(true);
    try {
      let attempt = 0;
      while (true) {
        try {
          const res = await apiFetchWithHeaders<Snapshot>(`/api/snapshot?${qs}`, {
            cache: "no-store",
            signal: AbortSignal.any([signal, AbortSignal.timeout(60_000)]),
            headers: sendEtag ? { "If-None-Match": sendEtag } : {},
          });
          if (signal.aborted) return;
          if (res.status === 304) {
            setError("");
            return;
          }
          let data = res.data!;
          if (!omitModules) {
            modulesCacheRef.current = {
              projectId: data.project.id,
              stateVersion: data.stateVersion,
              modules: data.modules,
            };
          } else if (data.modules.length === 0) {
            const cached = modulesCacheRef.current;
            if (
              cached &&
              cached.projectId === data.project.id &&
              cached.stateVersion === data.stateVersion &&
              cached.modules.length > 0
            ) {
              data = { ...data, modules: cached.modules };
            }
          }
          etag.current = res.headers.get("ETag") || undefined;
          etagOmitRef.current = omitModules;
          setSnapshot(data);
          setError("");
          return;
        } catch (cause) {
          if (signal.aborted) return;
          if (attempt === 0 && cause instanceof ApiError && cause.status >= 500) {
            attempt++;
            await new Promise<void>(resolve => {
              const t = window.setTimeout(resolve, 700);
              signal.addEventListener("abort", () => {
                window.clearTimeout(t);
                resolve();
              }, { once: true });
            });
            if (signal.aborted) return;
            continue;
          }
          throw cause;
        }
      }
    } catch (cause) {
      if (signal.aborted) return;
      if (cause instanceof ApiError && cause.status === 401) {
        etag.current = undefined;
        modulesCacheRef.current = null;
        setSnapshot(null);
      }
      setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      if (!signal.aborted) setLoading(false);
    }
  }, [projectId, omitModules]);

  const ssePath = projectId ? `/api/events?projectId=${encodeURIComponent(projectId)}` : "/api/events";
  const { connection, refresh } = useSseEvents({
    enabled,
    path: ssePath,
    events: SNAPSHOT_EVENTS,
    authVersion,
    pollMs: 15_000,
    pollOnlyWhenOffline: true,
    onRefresh,
  });

  // Immediately fetch full Lean modules whenever entering Lean view while current snapshot lacks them
  useEffect(() => {
    if (!enabled || omitModules) return;
    const cur = snapshotRef.current;
    const cached = modulesCacheRef.current;
    if (
      cur &&
      (!projectId || cur.project.id === projectId) &&
      cur.modules.length === 0 &&
      cached &&
      cached.projectId === cur.project.id &&
      cached.stateVersion === cur.stateVersion &&
      cached.modules.length > 0
    ) {
      setSnapshot({ ...cur, modules: cached.modules });
      return;
    }
    const missingModulesForTarget =
      !cur ||
      (Boolean(projectId) && cur.project.id !== projectId) ||
      (cur.modules.length === 0 && etagOmitRef.current);
    if (missingModulesForTarget) {
      etag.current = undefined;
      void refresh(true);
    }
  }, [enabled, projectId, omitModules, refresh]);

  return { snapshot, loading, connection, error, refresh };
}

/**
 * Fetches & caches real card graphs (nodes + edges, omitting heavy Lean modules) for ALL projects
 * so the 3D Universe Galaxy Cluster renders every project's real cards at true scale with zero fake spirals.
 */
export function useUniverseCardGraphs(
  enabled: boolean,
  projects: ProjectSummary[],
  activeSnapshot: Snapshot | null,
  authVersion = 0,
  skipActiveProjectId?: string,
): Record<string, UniverseCardGraph> {
  const [graphs, setGraphs] = useState<Record<string, UniverseCardGraph>>({});
  const etagsRef = useRef<Record<string, string>>({});
  const skipActiveRef = useRef<string | undefined>(skipActiveProjectId);
  skipActiveRef.current = skipActiveProjectId;
  const projectIdsKey = useMemo(() => projects.map(p => p.id).join(","), [projects]);

  useEffect(() => {
    etagsRef.current = {};
  }, [authVersion]);

  // Immediately mirror active project's live snapshot into the universe graph map
  useEffect(() => {
    const pid = activeSnapshot?.project.id;
    if (!pid || !activeSnapshot) return;
    setGraphs(prev => {
      const existing = prev[pid];
      if (existing && existing.stateVersion === activeSnapshot.stateVersion && existing.nodes.length === activeSnapshot.nodes.length) {
        return prev;
      }
      return {
        ...prev,
        [pid]: {
          projectId: pid,
          stateVersion: activeSnapshot.stateVersion,
          nodes: activeSnapshot.nodes,
          edges: activeSnapshot.edges,
        },
      };
    });
  }, [activeSnapshot]);

  const onRefresh = useCallback(
    async (signal: AbortSignal) => {
      const ids = projectIdsKey ? projectIdsKey.split(",").filter(Boolean) : [];
      if (!ids.length) return;
      const targets = ids.filter(pid => !skipActiveRef.current || pid !== skipActiveRef.current);
      const BATCH_SIZE = 3;
      for (let i = 0; i < targets.length; i += BATCH_SIZE) {
        if (signal.aborted) return;
        const batch = targets.slice(i, i + BATCH_SIZE);
        await Promise.all(
          batch.map(async pid => {
            if (signal.aborted) return;
            if (skipActiveRef.current && pid === skipActiveRef.current) return;
            try {
              const qs = new URLSearchParams({
                omitModules: "1",
                projectId: pid,
              });
              const prevEtag = etagsRef.current[pid];
              const res = await apiFetchWithHeaders<Snapshot>(`/api/snapshot?${qs}`, {
                cache: "no-store",
                signal: AbortSignal.any([signal, AbortSignal.timeout(45_000)]),
                headers: prevEtag ? { "If-None-Match": prevEtag } : {},
              });
              if (signal.aborted || res.status === 304 || !res.data) return;
              const nextEtag = res.headers.get("ETag");
              if (nextEtag) etagsRef.current[pid] = nextEtag;
              const nextGraph: UniverseCardGraph = {
                projectId: pid,
                stateVersion: res.data.stateVersion,
                nodes: res.data.nodes,
                edges: res.data.edges,
              };
              setGraphs(prev => ({ ...prev, [pid]: nextGraph }));
            } catch {
              // ignore individual background galaxy failure so other galaxies still populate
            }
          }),
        );
      }
    },
    [projectIdsKey],
  );

  useSseEvents({
    enabled: enabled && projectIdsKey.length > 0,
    path: "/api/events",
    events: UNIVERSE_EVENTS,
    authVersion,
    pollMs: 30_000,
    pollOnlyWhenOffline: true,
    onRefresh,
  });

  return graphs;
}

export function useModuleDetails(snapshot: Snapshot | null, selected?: LeanModule) {
  const cache = useRef(new Map<string, LeanModule>());
  const [loaded, setLoaded] = useState<LeanModule[]>([]);
  const [error, setError] = useState("");
  const projectId = snapshot?.project.id || "";
  const ids = selected ? [selected.id] : [];
  const targets = (snapshot?.modules || []).filter(module => ids.includes(module.id));
  const key = [
    projectId,
    snapshot?.stateVersion ?? 0,
    ...targets.map(module => `${module.id}:${module.blobHash}`),
  ].join("|");

  useEffect(() => {
    if (targets.length === 0) {
      setLoaded([]);
      setError("");
      return;
    }
    const controller = new AbortController();
    setError("");
    const load = async () => {
      try {
        const modules = await Promise.all(targets.map(async module => {
          const cacheKey = `${projectId}:${module.id}:${module.blobHash}`;
          const cached = cache.current.get(cacheKey);
          if (cached) return cached;
          if (module.declarationCount === 0) return module;
          const qs = new URLSearchParams({ id: module.id });
          if (projectId) qs.set("projectId", projectId);
          const value = await apiFetch<LeanModule>(`/api/module?${qs}`, { signal: controller.signal });
          if (value.id !== module.id || !Array.isArray(value.declarations)) throw new Error("声明接口返回无效数据");
          if (value.blobHash !== module.blobHash) throw new Error("源码正在更新，稍后重新选择节点");
          if (cache.current.size >= 32) cache.current.delete(cache.current.keys().next().value!);
          cache.current.set(cacheKey, value);
          return value;
        }));
        if (!controller.signal.aborted) setLoaded(modules);
      } catch (cause) {
        if (!controller.signal.aborted) setError(String(cause));
      }
    };
    void load();
    return () => controller.abort();
  }, [key]);

  const modules = useMemo(() => {
    const byId = new Map(loaded.map(m => [m.id, m]));
    return (snapshot?.modules || []).map(module => {
      const cached = byId.get(module.id);
      return cached && cached.blobHash === module.blobHash
        ? { ...module, declarations: cached.declarations }
        : module;
    });
  }, [snapshot?.modules, loaded]);

  const loading = useMemo(() => {
    if (error) return false;
    const byId = new Map(modules.map(m => [m.id, m]));
    return targets.some(
      module => module.declarationCount > 0 && !byId.get(module.id)?.declarations.length,
    );
  }, [error, targets, modules]);

  return { modules, error, loading };
}
