import { useCallback, useEffect, useRef, useState } from "react";
import { ApiError, apiFetch, sseEventsUrl } from "./api";

type SseConnectionState = "connecting" | "live" | "offline";

interface UseSseEventsOptions {
  enabled?: boolean;
  path?: string;
  events: readonly string[];
  authVersion?: number;
  pollMs?: number;
  pollOnlyWhenOffline?: boolean;
  onRefresh: (signal: AbortSignal, force: boolean) => Promise<void>;
}

/**
 * Shared SSE + visibilitychange + coalesced-refresh hook.
 * Guarantees at most one in-flight request at a time, queues one trailing refresh if an
 * SSE event arrives while busy, reconnects when authVersion changes, and aborts on unmount.
 */
export function useSseEvents({
  enabled = true,
  path = "/api/events",
  events,
  authVersion = 0,
  pollMs = 30_000,
  pollOnlyWhenOffline = false,
  onRefresh,
}: UseSseEventsOptions) {
  const [connection, setConnection] = useState<SseConnectionState>("connecting");
  const onRefreshRef = useRef(onRefresh);
  onRefreshRef.current = onRefresh;

  const eventsKey = events.join(",");
  const activeAbort = useRef<AbortController | null>(null);
  const inflight = useRef(false);
  const again = useRef(false);
  const connected = useRef(false);
  const lastSseRev = useRef<string | undefined>(undefined);
  const reqSeq = useRef(0);

  const triggerRefresh = useCallback(async (force = false): Promise<void> => {
    if (inflight.current && !force) {
      again.current = true;
      return;
    }
    if (force) activeAbort.current?.abort();
    const controller = new AbortController();
    activeAbort.current = controller;
    const seq = ++reqSeq.current;
    inflight.current = true;
    try {
      await onRefreshRef.current(controller.signal, force);
    } finally {
      if (seq === reqSeq.current) {
        inflight.current = false;
        if (again.current) {
          again.current = false;
          void triggerRefresh(false);
        }
      }
    }
  }, []);

  useEffect(() => {
    if (!enabled) {
      activeAbort.current?.abort();
      inflight.current = false;
      again.current = false;
      connected.current = false;
      return;
    }

    lastSseRev.current = undefined;
    setConnection("connecting");
    void triggerRefresh(true);

    const source = new EventSource(sseEventsUrl(path));
    source.onopen = () => {
      connected.current = true;
      setConnection("live");
    };
    source.onerror = () => {
      connected.current = false;
      setConnection("offline");
    };
    source.addEventListener("connected", (event) => {
      try {
        const value = JSON.parse((event as MessageEvent).data);
        const rev = value?.revision != null ? String(value.revision) : "";
        const prev = lastSseRev.current;
        if (rev) lastSseRev.current = rev;
        if (prev !== undefined && rev && prev !== rev) {
          void triggerRefresh(false);
        }
      } catch {
        // ignore
      }
    });

    const handleEvent = (event: Event) => {
      if (document.hidden) return;
      try {
        const value = JSON.parse((event as MessageEvent).data);
        const rev = String(value?.revision || "");
        if (rev && lastSseRev.current === rev) return;
        if (rev) lastSseRev.current = rev;
      } catch {
        // fallback to refresh
      }
      void triggerRefresh(false);
    };

    const eventNames = eventsKey ? eventsKey.split(",") : [];
    for (const name of eventNames) {
      source.addEventListener(name, handleEvent);
    }

    const onVisibility = () => {
      if (!document.hidden) void triggerRefresh(false);
    };
    document.addEventListener("visibilitychange", onVisibility);

    const timer = pollMs > 0
      ? window.setInterval(() => {
          if (document.hidden) return;
          if (!pollOnlyWhenOffline || !connected.current) {
            void triggerRefresh(false);
          }
        }, pollMs)
      : 0;

    return () => {
      if (timer) window.clearInterval(timer);
      document.removeEventListener("visibilitychange", onVisibility);
      source.close();
      connected.current = false;
      activeAbort.current?.abort();
      inflight.current = false;
      again.current = false;
    };
  }, [enabled, path, eventsKey, authVersion, pollMs, pollOnlyWhenOffline, triggerRefresh]);

  return { connection, refresh: triggerRefresh };
}

export function useSseResource<T>({
  url,
  events,
  enabled = true,
  authVersion = 0,
  pollMs = 30_000,
  timeoutMs = 25_000,
  errorMessage = "数据暂时无法更新。",
  validate,
}: {
  url: string;
  events: readonly string[];
  enabled?: boolean;
  authVersion?: number;
  pollMs?: number;
  timeoutMs?: number;
  errorMessage?: string;
  validate?: (value: T) => boolean;
}) {
  const [data, setData] = useState<T>();
  const [dataUrl, setDataUrl] = useState<string>("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const validateRef = useRef(validate);
  validateRef.current = validate;
  const reqSeqRef = useRef(0);

  useEffect(() => {
    if (!enabled) setBusy(false);
  }, [enabled]);

  const onRefresh = useCallback(async (signal: AbortSignal) => {
    const seq = ++reqSeqRef.current;
    setBusy(true);
    try {
      const next = await apiFetch<T>(url, {
        cache: "no-store",
        signal: AbortSignal.any([signal, AbortSignal.timeout(timeoutMs)]),
      });
      if (validateRef.current && !validateRef.current(next)) throw new Error(errorMessage);
      if (!signal.aborted && reqSeqRef.current === seq) {
        setData(next);
        setDataUrl(url);
        setError("");
      }
    } catch (err) {
      if (!signal.aborted && reqSeqRef.current === seq) {
        if (err instanceof ApiError && err.status === 401) {
          setData(undefined);
          setDataUrl("");
        }
        setError(err instanceof Error && err.message ? err.message : errorMessage);
      }
    } finally {
      if (reqSeqRef.current === seq) setBusy(false);
    }
  }, [url, timeoutMs, errorMessage]);

  const sse = useSseEvents({ enabled, events, authVersion, pollMs, onRefresh });
  const prevUrlRef = useRef(url);
  useEffect(() => {
    if (prevUrlRef.current !== url) {
      prevUrlRef.current = url;
      if (enabled) void sse.refresh(true);
    }
  }, [enabled, url, sse.refresh]);

  return { data, dataUrl, error, setError, busy, connection: sse.connection, refresh: sse.refresh };
}
