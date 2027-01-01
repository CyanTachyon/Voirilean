import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ApiError, apiFetch, apiFetchWithHeaders } from "./api";
import { setBoundedCache } from "./format";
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

function areModulesEquivalent(a: readonly LeanModule[], b: readonly LeanModule[]): boolean {
  if (a === b) return true;
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    const x = a[i]!;
    const y = b[i]!;
    if (
      x.id !== y.id ||
      x.blobHash !== y.blobHash ||
      x.declarationCount !== y.declarationCount ||
      x.imports.length !== y.imports.length ||
      x.taskIds.length !== y.taskIds.length
    ) {
      return false;
    }
  }
  return true;
}

function tryHydrateModules(
  snap: Snapshot,
  cache: { projectId: string; stateVersion: number; modules: LeanModule[] } | null,
): Snapshot | null {
  if (
    snap.modules.length === 0 &&
    cache &&
    cache.projectId === snap.project.id &&
    cache.stateVersion === snap.stateVersion &&
    cache.modules.length > 0
  ) {
    return { ...snap, modules: cache.modules };
  }
  return null;
}

export function useSnapshot(enabled = true, projectId?: string, authVersion = 0, omitModules = false) {
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [loading, setLoading] = useState(false);
  const [loadedModulesKey, setLoadedModulesKey] = useState("");
  const [error, setError] = useState("");
  const etag = useRef<string | undefined>(undefined);
  const etagOmitRef = useRef<boolean>(omitModules);
  const snapshotRef = useRef<Snapshot | null>(null);
  snapshotRef.current = snapshot;
  const modulesCacheRef = useRef<{ projectId: string; stateVersion: number; modules: LeanModule[] } | null>(null);

  const prevAuthRef = useRef(authVersion);
  useEffect(() => {
    const authChanged = prevAuthRef.current !== authVersion;
    prevAuthRef.current = authVersion;
    const sameLoaded = !authChanged && Boolean(projectId && snapshotRef.current?.project.id === projectId);
    if (!sameLoaded) {
      etag.current = undefined;
      etagOmitRef.current = omitModules;
    }
    setError("");
  }, [projectId, authVersion]);

  const onRefresh = useCallback(async (signal: AbortSignal) => {
    const qs = new URLSearchParams();
    if (projectId) qs.set("projectId", projectId);
    if (omitModules) qs.set("omitModules", "1");
    const sendEtag = etagOmitRef.current === omitModules ? etag.current : undefined;
    const cur = snapshotRef.current;
    const hasWarmData = Boolean(
      cur &&
      (!projectId || cur.project.id === projectId) &&
      (omitModules || cur.modules.length > 0),
    );
    if (!hasWarmData) setLoading(true);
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
            if (!omitModules && cur) {
              setLoadedModulesKey(`${cur.project.id}:${cur.stateVersion}`);
            }
            setError("");
            return;
          }
          let data = res.data!;
          if (!omitModules) {
            if (cur && cur.project.id === data.project.id && data.modules.length > 0 && areModulesEquivalent(cur.modules, data.modules)) {
              data = { ...data, modules: cur.modules };
            }
            modulesCacheRef.current = { projectId: data.project.id, stateVersion: data.stateVersion, modules: data.modules };
            setLoadedModulesKey(`${data.project.id}:${data.stateVersion}`);
          } else {
            data = tryHydrateModules(data, modulesCacheRef.current) || data;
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

  const { connection, refresh } = useSseEvents({
    enabled,
    projectId: projectId || undefined,
    events: SNAPSHOT_EVENTS,
    authVersion,
    onRefresh,
  });

  // Immediately fetch full Lean modules whenever entering Lean view while current snapshot lacks them
  useEffect(() => {
    if (!enabled || omitModules) return;
    const cur = snapshotRef.current;
    if (cur && (!projectId || cur.project.id === projectId)) {
      const hydrated = tryHydrateModules(cur, modulesCacheRef.current);
      if (hydrated) {
        setSnapshot(hydrated);
        setLoadedModulesKey(`${hydrated.project.id}:${hydrated.stateVersion}`);
        return;
      }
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

  const modulesPending = Boolean(
    !omitModules &&
      enabled &&
      snapshot &&
      (!projectId || snapshot.project.id === projectId) &&
      snapshot.modules.length === 0 &&
      loadedModulesKey !== `${snapshot.project.id}:${snapshot.stateVersion}`,
  );

  return { snapshot, loading: loading || modulesPending, connection, error, refresh };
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
  const graphsRef = useRef(graphs);
  graphsRef.current = graphs;
  const etagsRef = useRef<Record<string, string>>({});
  const skipActiveRef = useRef<string | undefined>(skipActiveProjectId);
  skipActiveRef.current = skipActiveProjectId;
  const projectCardsByIdRef = useRef<Record<string, number>>({});
  projectCardsByIdRef.current = Object.fromEntries(projects.map(p => [p.id, p.totalCards]));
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
    async (signal: AbortSignal, force: boolean) => {
      const ids = projectIdsKey ? projectIdsKey.split(",").filter(Boolean) : [];
      if (!ids.length) return;
      const delayMs = force && Object.keys(graphsRef.current).length === 0 ? 0 : 160;
      if (delayMs > 0) {
        await new Promise<void>(resolve => {
          const t = window.setTimeout(resolve, delayMs);
          signal.addEventListener("abort", () => { window.clearTimeout(t); resolve(); }, { once: true });
        });
        if (signal.aborted) return;
      }
      const targets = ids
        .filter(
          pid =>
            (!skipActiveRef.current || pid !== skipActiveRef.current) &&
            (!force || !graphsRef.current[pid]),
        )
        .sort((a, b) => (projectCardsByIdRef.current[b] ?? 0) - (projectCardsByIdRef.current[a] ?? 0));
      const BATCH_SIZE = 6;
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
    events: UNIVERSE_EVENTS,
    authVersion,
    onRefresh,
  });

  return graphs;
}

export function useModuleDetails(snapshot: Snapshot | null, selected?: LeanModule) {
  const cache = useRef(new Map<string, LeanModule>());
  const [loaded, setLoaded] = useState<LeanModule | null>(null);
  const [error, setError] = useState("");
  const projectId = snapshot?.project.id || "";
  const target = selected ? snapshot?.modules.find(m => m.id === selected.id) : undefined;
  const key = target ? `${projectId}:${snapshot?.stateVersion ?? 0}:${target.id}:${target.blobHash}` : "";

  useEffect(() => {
    if (!target) {
      setLoaded(null);
      setError("");
      return;
    }
    const cacheKey = `${projectId}:${target.id}:${target.blobHash}`;
    const cached = cache.current.get(cacheKey);
    if (cached || target.declarationCount === 0) {
      setLoaded(cached ?? target);
      setError("");
      return;
    }
    let active = true;
    setError("");
    void (async () => {
      try {
        const qs = new URLSearchParams({ id: target.id });
        if (projectId) qs.set("projectId", projectId);
        const value = await apiFetch<LeanModule>(`/api/module?${qs}`);
        if (value.id !== target.id || !Array.isArray(value.declarations)) throw new Error("声明接口返回无效数据");
        if (value.blobHash !== target.blobHash) throw new Error("源码正在更新，稍后重新选择节点");
        setBoundedCache(cache.current, cacheKey, value, 32);
        if (active) setLoaded(value);
      } catch (cause) {
        if (active) setError(String(cause));
      }
    })();
    return () => { active = false; };
  }, [key]);

  const modules = useMemo(() => {
    const list = snapshot?.modules || [];
    if (!loaded) return list;
    return list.map(m => (m.id === loaded.id && m.blobHash === loaded.blobHash ? { ...m, declarations: loaded.declarations } : m));
  }, [snapshot?.modules, loaded]);

  const loading = !error && Boolean(target && target.declarationCount > 0 && (!loaded || loaded.id !== target.id || loaded.blobHash !== target.blobHash || !loaded.declarations.length));

  return { modules, error, loading };
}
