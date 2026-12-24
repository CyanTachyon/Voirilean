import { useCallback, useEffect, useRef, useState, type Dispatch, type SetStateAction } from "react";
import { ApiError, apiFetch, sseEventsUrl } from "./api";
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
let hubSource: EventSource | null = null;
let hubAuthVersion: number | null = null;
let hubConnection: SseConnectionState = "connecting";
let hubLastConnectedRev: string | undefined = undefined;
let visibilityBound = false;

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
}

function syncHub() {
  if (subscribers.size === 0) {
    closeHub();
    return;
  }
  if (!visibilityBound) {
    document.addEventListener("visibilitychange", onVisibilityChange);
    visibilityBound = true;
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
  const activeAbort = useRef<AbortController | null>(null);
  const inflight = useRef(false);
  const again = useRef(false);
  const reqSeq = useRef(0);

  const triggerRefresh = useCallback(async (force = false): Promise<void> => {
    if (inflight.current && !force) {
      again.current = true;
      return;
    }
    if (force) activeAbort.current?.abort();
    const ac = new AbortController();
    activeAbort.current = ac;
    const seq = ++reqSeq.current;
    inflight.current = true;
    again.current = false;
    try {
      await onRefreshRef.current(ac.signal, force);
    } finally {
      if (seq === reqSeq.current) {
        inflight.current = false;
        if (again.current && !ac.signal.aborted) {
          again.current = false;
          void triggerRefresh(false);
        }
      }
    }
  }, []);

  useEffect(() => {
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
      onRefresh: () => void triggerRefresh(false),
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
      subscribers.delete(sub);
      syncHub();
      activeAbort.current?.abort();
      inflight.current = false;
      again.current = false;
    };
  }, [enabled, projectId, eventsKey, authVersion, triggerRefresh]);

  return { connection, refresh: triggerRefresh };
}

export function useSseResource<T>({
  url,
  events,
  projectId,
  enabled = true,
  authVersion = 0,
  timeoutMs = 25_000,
  errorMessage = "数据暂时无法更新。",
  validate,
  onJobProgress,
}: {
  url: string;
  events: readonly string[];
  projectId?: string;
  enabled?: boolean;
  authVersion?: number;
  timeoutMs?: number;
  errorMessage?: string;
  validate?: (value: T) => boolean;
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
  const [data, setData] = useState<T>();
  const [dataUrl, setDataUrl] = useState<string>("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const validateRef = useRef(validate);
  validateRef.current = validate;

  useEffect(() => {
    if (!enabled) setBusy(false);
  }, [enabled]);

  const onRefresh = useCallback(async (signal: AbortSignal) => {
    setBusy(true);
    try {
      const next = await apiFetch<T>(url, {
        cache: "no-store",
        signal: AbortSignal.any([signal, AbortSignal.timeout(timeoutMs)]),
      });
      if (validateRef.current && !validateRef.current(next)) throw new Error(errorMessage);
      if (!signal.aborted) {
        setData(next);
        setDataUrl(url);
        setError("");
      }
    } catch (err) {
      if (!signal.aborted) {
        if (err instanceof ApiError && err.status === 401) {
          setData(undefined);
          setDataUrl("");
        }
        setError(err instanceof Error && err.message ? err.message : errorMessage);
      }
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }, [url, timeoutMs, errorMessage]);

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
