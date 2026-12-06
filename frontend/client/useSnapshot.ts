import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ApiError, apiFetch, apiFetchWithHeaders } from "./api";
import type { LeanModule, ProgressNode, Snapshot } from "./schema";
import { useSseEvents } from "./useSseEvents";

const SNAPSHOT_EVENTS = ["project_changed", "workers_changed"] as const;

export function useSnapshot(enabled = true, projectId?: string, authVersion = 0) {
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [error, setError] = useState("");
  const etag = useRef<string | undefined>(undefined);

  useEffect(() => {
    etag.current = undefined;
    if (!enabled) {
      setSnapshot(null);
      setError("");
    }
  }, [enabled, projectId, authVersion]);

  const onRefresh = useCallback(async (signal: AbortSignal) => {
    try {
      const qs = new URLSearchParams({ view: "overview" });
      if (projectId) qs.set("projectId", projectId);
      const res = await apiFetchWithHeaders<Snapshot>(`/api/snapshot?${qs}`, {
        cache: "no-store",
        signal: AbortSignal.any([signal, AbortSignal.timeout(60_000)]),
        headers: etag.current ? { "If-None-Match": etag.current } : {},
      });
      if (signal.aborted) return;
      if (res.status === 304) {
        setError("");
        return;
      }
      const data = res.data!;
      etag.current = res.headers.get("ETag") || `"v${data.stateVersion}"`;
      setSnapshot(data);
      setError("");
    } catch (cause) {
      if (signal.aborted) return;
      if (cause instanceof ApiError && cause.status === 401) {
        etag.current = undefined;
        setSnapshot(null);
      }
      setError(cause instanceof Error ? cause.message : String(cause));
    }
  }, [projectId]);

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

  return { snapshot, connection, error, refresh };
}

export function useModuleDetails(snapshot: Snapshot | null, selected?: ProgressNode | LeanModule) {
  const cache = useRef(new Map<string, LeanModule>());
  const [loaded, setLoaded] = useState<LeanModule[]>([]);
  const [error, setError] = useState("");
  const projectId = snapshot?.project.id || "";
  const ids = selected ? ("declarations" in selected ? [selected.id] : selected.modules) : [];
  const targets = (snapshot?.modules || []).filter(module => ids.includes(module.id));
  const key = [
    projectId,
    snapshot?.stateVersion ?? 0,
    ...targets.map(module => `${module.id}:${module.blobHash || snapshot?.stateVersion}`),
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
          const cacheKey = `${projectId}:${module.id}:${module.blobHash || snapshot?.stateVersion}`;
          const cached = cache.current.get(cacheKey);
          if (cached) return cached;
          if (!module.declarationIndex || (module.declarationCount ?? 0) === 0) return module;
          const qs = new URLSearchParams({ id: module.id });
          if (projectId) qs.set("projectId", projectId);
          const value = await apiFetch<LeanModule>(`/api/module?${qs}`, { signal: controller.signal });
          if (value.id !== module.id || !Array.isArray(value.declarations)) throw new Error("声明接口返回无效数据");
          if (module.blobHash && value.blobHash !== module.blobHash) throw new Error("源码正在更新，稍后重新选择节点");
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
      return cached && (!module.blobHash || cached.blobHash === module.blobHash)
        ? { ...module, declarations: cached.declarations }
        : module;
    });
  }, [snapshot?.modules, loaded]);

  const loading = useMemo(() => {
    if (error) return false;
    const byId = new Map(modules.map(m => [m.id, m]));
    return targets.some(
      module => module.declarationIndex && !byId.get(module.id)?.declarations.length && (module.declarationCount || 0) > 0,
    );
  }, [error, targets, modules]);

  return { modules, error, loading };
}
