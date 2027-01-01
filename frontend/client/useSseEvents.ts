import { useCallback, useEffect, useRef, useState, type Dispatch, type SetStateAction } from "react";
import { ApiError, apiFetch, sseEventsUrl } from "./api";
import { setBoundedCache } from "./format";
import type { AgentRunStepSseEvent, JobProgressSseEvent } from "./schema";

type SseConnectionState = "connecting" | "live" | "offline";

interface SseSubscriber {
  authVersion: number;
  events: ReadonlySet<string>;
  projectId?: string;
  dirtyWhileHidden: boolean;
  onRefresh: () => void;
  onJobProgress?: (event: JobProgressSseEvent) => void;
  onAgentRunStep?: (event: AgentRunStepSseEvent) => void;
  onConnection: (state: SseConnectionState) => void;
}

const subscribers = new Set<SseSubscriber>();
const connectionListeners = new Set<(state: SseConnectionState) => void>();
let hubSource: EventSource | null = null;
let hubAuthVersion: number | null = null;
let hubConnection: SseConnectionState = "connecting";
let hubLastConnectedRev: string | undefined = undefined;
let closeHubTimer: number | null = null;
let visibilityBound = false;
let unloadBound = false;
const SSE_IDLE_CLOSE_MS = 3000;

function parseSseJson(event: Event): Record<string, unknown> | null {
  try {
    const raw = (event as MessageEvent).data;
    if (typeof raw !== "string" || !raw) return null;
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === "object" ? (parsed as Record<string, unknown>) : null;
  } catch {
    return null;
  }
}

function setHubConnection(next: SseConnectionState) {
  hubConnection = next;
  for (const sub of subscribers) {
    sub.onConnection(next);
  }
  for (const listener of connectionListeners) {
    listener(next);
  }
}

export function useSseConnectionState(): SseConnectionState {
  const [state, setState] = useState<SseConnectionState>(hubConnection);
  useEffect(() => {
    setState(hubConnection);
    connectionListeners.add(setState);
    return () => { connectionListeners.delete(setState); };
  }, []);
  return state;
}

function notifySubscriber(sub: SseSubscriber, fn: () => void) {
  if (document.hidden) sub.dirtyWhileHidden = true;
  else fn();
}

function dispatchRefreshEvent(eventName: string, evProjectId?: string) {
  for (const sub of subscribers) {
    if (!sub.events.has(eventName)) continue;
    if (eventName === "project_changed" && sub.projectId && evProjectId && sub.projectId !== evProjectId) continue;
    notifySubscriber(sub, sub.onRefresh);
  }
}

function dispatchSubscriberEvent<T>(pick: (sub: SseSubscriber) => ((ev: T) => void) | undefined, payload: T) {
  for (const sub of subscribers) {
    const fn = pick(sub);
    if (fn) notifySubscriber(sub, () => fn(payload));
  }
}

function onVisibilityChange() {
  if (document.hidden) return;
  for (const sub of subscribers) {
    if (sub.dirtyWhileHidden) {
      sub.dirtyWhileHidden = false;
      sub.onRefresh();
    }
  }
}

function closeHub() {
  if (closeHubTimer !== null) {
    window.clearTimeout(closeHubTimer);
    closeHubTimer = null;
  }
  if (hubSource) {
    hubSource.close();
    hubSource = null;
  }
  hubAuthVersion = null;
  hubConnection = "connecting";
  hubLastConnectedRev = undefined;
  if (visibilityBound) {
    document.removeEventListener("visibilitychange", onVisibilityChange);
    visibilityBound = false;
  }
  if (unloadBound && typeof window !== "undefined") {
    window.removeEventListener("pagehide", closeHub);
    unloadBound = false;
  }
}

function syncHub() {
  if (subscribers.size === 0) {
    if (hubSource && closeHubTimer === null) {
      closeHubTimer = window.setTimeout(() => {
        closeHubTimer = null;
        if (subscribers.size === 0) closeHub();
      }, SSE_IDLE_CLOSE_MS);
    }
    return;
  }
  if (closeHubTimer !== null) {
    window.clearTimeout(closeHubTimer);
    closeHubTimer = null;
  }
  if (!visibilityBound) {
    document.addEventListener("visibilitychange", onVisibilityChange);
    visibilityBound = true;
  }
  if (!unloadBound && typeof window !== "undefined") {
    window.addEventListener("pagehide", closeHub);
    unloadBound = true;
  }
  let targetAuthVersion = 0;
  for (const sub of subscribers) {
    if (sub.authVersion > targetAuthVersion) targetAuthVersion = sub.authVersion;
  }
  if (hubSource && hubAuthVersion === targetAuthVersion) {
    return;
  }
  if (hubSource) {
    hubSource.close();
    hubSource = null;
  }
  hubAuthVersion = targetAuthVersion;
  hubLastConnectedRev = undefined;
  setHubConnection("connecting");

  const source = new EventSource(sseEventsUrl("/api/events"));
  hubSource = source;

  source.onopen = () => {
    if (hubSource !== source) return;
    setHubConnection("live");
  };

  source.onerror = () => {
    if (hubSource !== source) return;
    setHubConnection("offline");
  };

  source.addEventListener("connected", event => {
    if (hubSource !== source) return;
    const data = parseSseJson(event);
    const rev = data?.revision != null ? String(data.revision) : "";
    const prev = hubLastConnectedRev;
    if (rev) hubLastConnectedRev = rev;
    if (prev !== undefined && rev && prev !== rev) {
      for (const sub of subscribers) notifySubscriber(sub, sub.onRefresh);
    }
  });

  source.addEventListener("project_changed", event => {
    if (hubSource !== source) return;
    const data = parseSseJson(event);
    dispatchRefreshEvent("project_changed", typeof data?.projectId === "string" ? data.projectId : undefined);
  });

  for (const evName of ["jobs_changed", "workers_changed", "agent_runs_changed"] as const) {
    source.addEventListener(evName, () => {
      if (hubSource === source) dispatchRefreshEvent(evName);
    });
  }

  source.addEventListener("job_progress", event => {
    if (hubSource !== source) return;
    const data = parseSseJson(event);
    if (data && typeof data.jobId === "string") dispatchSubscriberEvent(s => s.onJobProgress, data as unknown as JobProgressSseEvent);
  });

  source.addEventListener("agent_run_step", event => {
    if (hubSource !== source) return;
    const data = parseSseJson(event);
    if (data && typeof data.runId === "string") dispatchSubscriberEvent(s => s.onAgentRunStep, data as unknown as AgentRunStepSseEvent);
  });
}

interface UseSseEventsOptions {
  enabled?: boolean;
  projectId?: string;
  events: readonly string[];
  authVersion?: number;
  sseDebounceMs?: number;
  onRefresh: (signal: AbortSignal, force: boolean) => Promise<void>;
  onJobProgress?: (event: JobProgressSseEvent) => void;
  onAgentRunStep?: (event: AgentRunStepSseEvent) => void;
}

/**
 * Shared global single-connection SSE hook with coalesced refresh & in-memory job_progress delivery.
 * All mounted views/drawers reuse one EventSource("/api/events") with zero polling timers.
 */
export function useSseEvents({
  enabled = true,
  projectId,
  events,
  authVersion = 0,
  sseDebounceMs = 350,
  onRefresh,
  onJobProgress,
  onAgentRunStep,
}: UseSseEventsOptions) {
  const [connection, setConnection] = useState<SseConnectionState>(hubConnection);
  const onRefreshRef = useRef(onRefresh);
  onRefreshRef.current = onRefresh;
  const onJobProgressRef = useRef(onJobProgress);
  onJobProgressRef.current = onJobProgress;
  const onAgentRunStepRef = useRef(onAgentRunStep);
  onAgentRunStepRef.current = onAgentRunStep;

  const eventsKey = events.join(",");
  const mountedRef = useRef(true);
  const inflight = useRef(false);
  const inflightAbortRef = useRef<AbortController | null>(null);
  const again = useRef(false);
  const reqSeq = useRef(0);
  const debounceTimerRef = useRef<number | null>(null);

  const clearDebounce = () => {
    if (debounceTimerRef.current != null) {
      window.clearTimeout(debounceTimerRef.current);
      debounceTimerRef.current = null;
    }
  };

  const triggerRefresh = useCallback(async (force = false): Promise<void> => {
    if (force) {
      clearDebounce();
      inflightAbortRef.current?.abort();
      inflightAbortRef.current = null;
    } else if (inflight.current) {
      again.current = true;
      return;
    }
    const ac = new AbortController();
    inflightAbortRef.current = ac;
    const seq = ++reqSeq.current;
    inflight.current = true;
    again.current = false;
    try {
      await onRefreshRef.current(ac.signal, force);
    } finally {
      if (inflightAbortRef.current === ac) {
        inflightAbortRef.current = null;
      }
      if (seq === reqSeq.current) {
        inflight.current = false;
        if (again.current && mountedRef.current && !ac.signal.aborted) {
          again.current = false;
          if (sseDebounceMs > 0) {
            clearDebounce();
            debounceTimerRef.current = window.setTimeout(() => {
              debounceTimerRef.current = null;
              void triggerRefresh(false);
            }, sseDebounceMs);
          } else {
            void triggerRefresh(false);
          }
        }
      }
    }
  }, [sseDebounceMs]);

  const scheduleSseRefresh = useCallback(() => {
    if (sseDebounceMs <= 0) {
      void triggerRefresh(false);
      return;
    }
    if (inflight.current) {
      again.current = true;
      return;
    }
    clearDebounce();
    debounceTimerRef.current = window.setTimeout(() => {
      debounceTimerRef.current = null;
      void triggerRefresh(false);
    }, sseDebounceMs);
  }, [sseDebounceMs, triggerRefresh]);

  useEffect(() => {
    mountedRef.current = true;
    if (!enabled) {
      setConnection("offline");
      return;
    }
    const eventSet = new Set(eventsKey ? eventsKey.split(",") : []);
    const sub: SseSubscriber = {
      authVersion,
      events: eventSet,
      projectId,
      dirtyWhileHidden: false,
      onRefresh: scheduleSseRefresh,
      onJobProgress: onJobProgressRef.current
        ? ev => onJobProgressRef.current?.(ev)
        : undefined,
      onAgentRunStep: onAgentRunStepRef.current
        ? ev => onAgentRunStepRef.current?.(ev)
        : undefined,
      onConnection: setConnection,
    };
    subscribers.add(sub);
    setConnection(hubConnection);
    syncHub();
    void triggerRefresh(true);

    return () => {
      mountedRef.current = false;
      clearDebounce();
      inflightAbortRef.current?.abort();
      inflightAbortRef.current = null;
      subscribers.delete(sub);
      syncHub();
      reqSeq.current++;
      inflight.current = false;
      again.current = false;
    };
  }, [enabled, projectId, eventsKey, authVersion, triggerRefresh, scheduleSseRefresh]);

  return { connection, refresh: triggerRefresh };
}

const sseResourceCache = new Map<string, unknown>();

export function useSseResource<T>({
  url,
  events,
  projectId,
  enabled = true,
  authVersion = 0,
  timeoutMs = 25_000,
  sseDebounceMs = 350,
  errorMessage = "数据暂时无法更新。",
  validate,
  onLoaded,
  onJobProgress,
}: {
  url: string;
  events: readonly string[];
  projectId?: string;
  enabled?: boolean;
  authVersion?: number;
  timeoutMs?: number;
  sseDebounceMs?: number;
  errorMessage?: string;
  validate?: (value: T) => boolean;
  onLoaded?: (value: T) => void;
  onJobProgress?: (event: JobProgressSseEvent, setData: Dispatch<SetStateAction<T | undefined>>) => void;
}): {
  data: T | undefined;
  setData: Dispatch<SetStateAction<T | undefined>>;
  dataUrl: string;
  error: string;
  setError: Dispatch<SetStateAction<string>>;
  busy: boolean;
  connection: SseConnectionState;
  refresh: (force?: boolean) => Promise<void>;
} {
  const cacheKey = `${authVersion}:${url}`;
  const [data, setData] = useState<T | undefined>(() => sseResourceCache.get(cacheKey) as T | undefined);
  const [dataUrl, setDataUrl] = useState<string>(() => (sseResourceCache.has(cacheKey) ? url : ""));
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const validateRef = useRef(validate);
  validateRef.current = validate;
  const onLoadedRef = useRef(onLoaded);
  onLoadedRef.current = onLoaded;

  const resSeqRef = useRef(0);
  useEffect(() => {
    if (sseResourceCache.has(cacheKey)) {
      setData(sseResourceCache.get(cacheKey) as T);
      setDataUrl(url);
    }
    if (!enabled) {
      resSeqRef.current++;
      setBusy(false);
    }
    return () => { resSeqRef.current++; };
  }, [enabled, url, cacheKey]);

  const onRefresh = useCallback(async (signal: AbortSignal) => {
    const seq = ++resSeqRef.current;
    setBusy(true);
    try {
      const next = await apiFetch<T>(url, {
        cache: "no-store",
        signal: AbortSignal.any([signal, AbortSignal.timeout(timeoutMs)]),
      });
      if (validateRef.current && !validateRef.current(next)) throw new Error(errorMessage);
      if (seq === resSeqRef.current && !signal.aborted) {
        setBoundedCache(sseResourceCache, cacheKey, next, 32);
        setData(next);
        setDataUrl(url);
        setError("");
        onLoadedRef.current?.(next);
      }
    } catch (err) {
      if (seq === resSeqRef.current && !signal.aborted) {
        if (err instanceof ApiError && err.status === 401) {
          sseResourceCache.delete(cacheKey);
          setData(undefined);
          setDataUrl("");
        }
        setError(err instanceof Error && err.message ? err.message : errorMessage);
      }
    } finally {
      if (seq === resSeqRef.current && !signal.aborted) setBusy(false);
    }
  }, [url, cacheKey, timeoutMs, errorMessage]);

  const onJobProgressRef = useRef(onJobProgress);
  onJobProgressRef.current = onJobProgress;
  const wrappedJobProgress = useCallback(
    (event: JobProgressSseEvent) => {
      onJobProgressRef.current?.(event, setData);
    },
    [],
  );

  const sse = useSseEvents({
    enabled,
    projectId,
    events,
    authVersion,
    sseDebounceMs,
    onRefresh,
    onJobProgress: onJobProgress ? wrappedJobProgress : undefined,
  });
  const prevUrlRef = useRef(url);
  useEffect(() => {
    if (prevUrlRef.current !== url) {
      prevUrlRef.current = url;
      if (enabled) void sse.refresh(true);
    }
  }, [enabled, url, sse.refresh]);

  return { data, setData, dataUrl, error, setError, busy, connection: sse.connection, refresh: sse.refresh };
}
