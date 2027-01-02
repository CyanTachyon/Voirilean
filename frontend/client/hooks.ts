import { useCallback, useEffect, useMemo, useRef, useState, type MouseEvent as ReactMouseEvent, type PointerEvent as ReactPointerEvent, type RefObject } from "react";
import { adminCardRollbackAction, apiFetch, cancelJob, forceCloseSession, isAbortError } from "./api";
import { acquireBodyScrollLock } from "./browser";
import { promptDialog } from "./DialogHost";
import { errorMessage } from "./format";
import type { DeclarationLink } from "./math";
import type { AgentRunStepSseEvent, EmailCodeSentResponse, LeanModule, Slice } from "./schema";
import { toast } from "./ToastHost";
import { useSseEvents } from "./useSseEvents";

export function useDeclarationLinks(modules: readonly LeanModule[] | null | undefined): DeclarationLink[] {
  return useMemo(() => (modules || []).flatMap(m => m.declarationIndex.map(d => ({ name: d.name, path: m.path, line: d.line }))), [modules]);
}

export function useNowSec(active: boolean): number {
  const [nowSec, setNowSec] = useState(() => Math.floor(Date.now() / 1000));
  useEffect(() => {
    if (!active) return;
    let timer: number | null = null;
    const stop = () => {
      if (timer !== null) {
        window.clearInterval(timer);
        timer = null;
      }
    };
    const start = () => {
      stop();
      if (document.hidden) return;
      setNowSec(Math.floor(Date.now() / 1000));
      timer = window.setInterval(() => {
        if (!document.hidden) setNowSec(Math.floor(Date.now() / 1000));
      }, 1000);
    };
    const onVisibility = () => {
      if (document.hidden) stop();
      else start();
    };
    start();
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      stop();
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, [active]);
  return nowSec;
}

export function useCooldown() {
  const [seconds, setSeconds] = useState(0);
  useEffect(() => {
    if (seconds <= 0) return;
    const timer = window.setTimeout(() => setSeconds(s => Math.max(0, s - 1)), 1000);
    return () => window.clearTimeout(timer);
  }, [seconds]);
  const start = useCallback((sec = 60) => setSeconds(Math.max(0, Math.ceil(sec))), []);
  const reset = useCallback(() => setSeconds(0), []);
  return { seconds, start, reset };
}

export function useEmailCodeSender(status: { clear: () => void; setError: (msg: string) => void }, cooldown: ReturnType<typeof useCooldown>) {
  const [sending, setSending] = useState(false);
  const refs = useRef({ status, cooldown });
  refs.current = { status, cooldown };
  const send = useCallback(async (url: string, body: Record<string, unknown>, fallbackMsg: string) => {
    refs.current.status.clear();
    setSending(true);
    try {
      const res = await apiFetch<EmailCodeSentResponse>(url, { method: "POST", body: JSON.stringify(body) });
      refs.current.cooldown.start(res.cooldownSeconds || 60);
      toast.ok(res.message || fallbackMsg);
    } catch (err) {
      refs.current.status.setError(errorMessage(err));
    } finally {
      setSending(false);
    }
  }, []);
  return { sending, send };
}

export function useAsyncStatus() {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const clear = useCallback(() => { setError(""); }, []);
  const run = useCallback(async <T,>(work: () => Promise<T>, okMsg?: string): Promise<T | undefined> => {
    setBusy(true); setError("");
    try {
      const res = await work();
      if (okMsg) toast.ok(okMsg);
      return res;
    } catch (err) {
      setError(errorMessage(err));
      return undefined;
    } finally {
      setBusy(false);
    }
  }, []);
  return { busy, error, setError, clear, run };
}

export function useMediaQuery(query: string): boolean {
  const [matches, setMatches] = useState(() => window.matchMedia(query).matches);
  useEffect(() => {
    const mq = window.matchMedia(query);
    const sync = () => setMatches(mq.matches);
    sync();
    mq.addEventListener("change", sync);
    return () => mq.removeEventListener("change", sync);
  }, [query]);
  return matches;
}

export function useBackdropDismiss(onDismiss: (e: ReactMouseEvent) => void) {
  const startedOnBackdropRef = useRef(false);
  return {
    onPointerDown: (e: ReactPointerEvent) => {
      startedOnBackdropRef.current = (e.button === 0 || e.pointerType !== "mouse") && e.target === e.currentTarget;
    },
    onPointerUp: (e: ReactPointerEvent) => {
      if (e.target !== e.currentTarget) startedOnBackdropRef.current = false;
    },
    onClick: (e: ReactMouseEvent) => {
      const ok = startedOnBackdropRef.current && e.target === e.currentTarget;
      startedOnBackdropRef.current = false;
      if (ok) onDismiss(e);
    },
  };
}

const escapeStack: Array<{ close: () => void; capture: boolean }> = [];
let escapeListenerAttached = false;

function handleGlobalEscape(e: KeyboardEvent) {
  if (e.key !== "Escape" || escapeStack.length === 0) return;
  const top = escapeStack[escapeStack.length - 1]!;
  e.preventDefault();
  e.stopPropagation();
  if (top.capture) e.stopImmediatePropagation();
  top.close();
}

function useEscapeEntry(open: boolean, onClose: () => void, capture: boolean) {
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;

  useEffect(() => {
    if (!open) return;
    const entry = { close: () => onCloseRef.current(), capture };
    escapeStack.push(entry);
    if (!escapeListenerAttached) {
      window.addEventListener("keydown", handleGlobalEscape, true);
      escapeListenerAttached = true;
    }
    return () => {
      const idx = escapeStack.lastIndexOf(entry);
      if (idx >= 0) escapeStack.splice(idx, 1);
      if (escapeStack.length === 0 && escapeListenerAttached) {
        window.removeEventListener("keydown", handleGlobalEscape, true);
        escapeListenerAttached = false;
      }
    };
  }, [open, capture]);
}

export function useDialogEscapeAndScrollLock(open: boolean, onClose: () => void, captureEscape = false) {
  useEscapeEntry(open, onClose, captureEscape);
  useEffect(() => (open ? acquireBodyScrollLock() : undefined), [open]);
}

export function useAbortableLoader<T>(
  fetcher: (signal: AbortSignal) => Promise<T>,
  onSuccess: (data: T) => void,
  onError?: (msg: string) => void,
) {
  const [loading, setLoading] = useState(false);
  const seqRef = useRef(0);
  const mountedRef = useRef(true);
  const abortRef = useRef<AbortController | null>(null);
  const fnRef = useRef({ fetcher, onSuccess, onError });
  fnRef.current = { fetcher, onSuccess, onError };

  const load = useCallback(async () => {
    abortRef.current?.abort();
    const ac = new AbortController();
    abortRef.current = ac;
    const seq = ++seqRef.current;
    const signal = ac.signal;
    setLoading(true);
    try {
      const data = await fnRef.current.fetcher(signal);
      if (mountedRef.current && seq === seqRef.current && !signal.aborted) fnRef.current.onSuccess(data);
    } catch (e) {
      if (mountedRef.current && seq === seqRef.current && !isAbortError(e, signal)) {
        fnRef.current.onError?.(errorMessage(e));
      }
    } finally {
      if (abortRef.current === ac) abortRef.current = null;
      if (mountedRef.current && seq === seqRef.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      abortRef.current?.abort();
      abortRef.current = null;
      seqRef.current += 1;
    };
  }, []);
  return { loading, load };
}

async function promptDangerAction(
  title: string,
  message: string,
  defaultValue: string,
  confirmLabel: string,
  run: (reason: string) => Promise<unknown>,
): Promise<boolean> {
  const reason = await promptDialog({ title, message, defaultValue, confirmLabel, danger: true });
  if (reason === null) return false;
  await run(reason.trim() || defaultValue);
  return true;
}

export function useKeyedAction() {
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const busyRef = useRef<string | null>(null);
  const run = useCallback(async <T,>(
    key: string,
    work: () => Promise<T>,
    opts?: { successMsg?: string; onSuccess?: (res: T) => void; onError?: (msg: string, err: unknown) => void; after?: () => Promise<unknown> | void },
  ): Promise<T | undefined> => {
    if (busyRef.current) return undefined;
    busyRef.current = key;
    setBusyKey(key);
    try {
      const res = await work();
      if (opts?.onSuccess) opts.onSuccess(res);
      else if (opts?.successMsg) toast.ok(opts.successMsg);
      if (opts?.after) await opts.after();
      return res;
    } catch (err) {
      const msg = errorMessage(err);
      if (opts?.onError) opts.onError(msg, err);
      else toast.error(msg);
      return undefined;
    } finally {
      if (busyRef.current === key) busyRef.current = null;
      setBusyKey(prev => (prev === key ? null : prev));
    }
  }, []);
  return { busyKey, run };
}

export function useDismissibleLayer(open: boolean, onClose: () => void, opts?: { listenEvent?: "click" | "mousedown" }) {
  useEscapeEntry(open, onClose, true);
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;
  const ev = opts?.listenEvent ?? "click";
  useEffect(() => {
    if (!open) return;
    const close = () => onCloseRef.current();
    window.addEventListener(ev, close);
    return () => window.removeEventListener(ev, close);
  }, [open, ev]);
}

const PORTALED_SELECT_SELECTOR = ".vl-select-popover, .vl-select-sheet-backdrop";

export function usePopoverDismiss(
  open: boolean,
  containerRef: RefObject<HTMLElement | null>,
  onClose: () => void,
  opts?: { captureEscape?: boolean; ignorePortaledSelect?: boolean },
) {
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;
  const captureEscape = opts?.captureEscape ?? false;
  const ignorePortaledSelect = opts?.ignorePortaledSelect ?? true;

  useEffect(() => {
    if (!open) return;
    const onMouseDown = (ev: MouseEvent) => {
      const target = ev.target as Element | null;
      if (!target) return;
      if (containerRef.current?.contains(target)) return;
      if (ignorePortaledSelect && target.closest(PORTALED_SELECT_SELECTOR)) return;
      onCloseRef.current();
    };
    const onKeyDown = (ev: KeyboardEvent) => {
      if (ev.key !== "Escape") return;
      if (ignorePortaledSelect && document.querySelector(PORTALED_SELECT_SELECTOR)) return;
      if (captureEscape) ev.stopPropagation();
      onCloseRef.current();
    };
    document.addEventListener("mousedown", onMouseDown);
    const keyTarget: EventTarget = captureEscape ? window : document;
    keyTarget.addEventListener("keydown", onKeyDown as EventListener, captureEscape);
    return () => {
      document.removeEventListener("mousedown", onMouseDown);
      keyTarget.removeEventListener("keydown", onKeyDown as EventListener, captureEscape);
    };
  }, [open, containerRef, captureEscape, ignorePortaledSelect]);
}

export function isEditableTarget(target: EventTarget | null, checkContentEditable = false): boolean {
  const el = target as HTMLElement | null;
  const tag = el?.tagName;
  return tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || (checkContentEditable && Boolean(el?.isContentEditable));
}

export function useInfiniteSseSlice<T extends { id: string }>({
  enabled,
  scopeKey,
  pageSize,
  events,
  authVersion,
  fetchPage,
  errorFallback,
  onAgentRunStep,
  observeSentinel = false,
}: {
  enabled: boolean;
  scopeKey: string;
  pageSize: number;
  events: readonly string[];
  authVersion: number;
  fetchPage: (begin: number, count: number, signal: AbortSignal) => Promise<Slice<T>>;
  errorFallback: string;
  onAgentRunStep?: (event: AgentRunStepSseEvent) => void;
  observeSentinel?: boolean;
}) {
  const [items, setItems] = useState<T[]>([]);
  const [totalSize, setTotalSize] = useState<number | null>(null);
  const [hasMore, setHasMore] = useState(false);
  const [initialLoading, setInitialLoading] = useState(false);
  const [loadingMore, setLoadingMore] = useState(false);
  const [error, setError] = useState("");
  const [loadedScope, setLoadedScope] = useState<string | null>(null);

  const sentinelRef = useRef<HTMLDivElement | null>(null);
  const fetchPageRef = useRef(fetchPage);
  fetchPageRef.current = fetchPage;
  const scopeKeyRef = useRef(scopeKey);
  scopeKeyRef.current = scopeKey;
  const loadedScopeRef = useRef<string | null>(null);
  const nextBeginRef = useRef(0);
  const loadingMoreRef = useRef(false);
  const loadMoreAbortRef = useRef<AbortController | null>(null);

  const refreshFirstPage = useCallback(async (signal: AbortSignal) => {
    const scopeAtStart = scopeKeyRef.current;
    if (loadedScopeRef.current !== scopeAtStart) setInitialLoading(true);
    try {
      const slice = await fetchPageRef.current(0, pageSize, signal);
      if (signal.aborted || scopeKeyRef.current !== scopeAtStart) return;
      const rows = slice.list;
      setItems(prev => {
        if (nextBeginRef.current <= pageSize || prev.length === 0) return rows;
        const firstIds = new Set(rows.map(r => r.id));
        return [...rows, ...prev.filter(r => !firstIds.has(r.id))];
      });
      if (nextBeginRef.current < rows.length) nextBeginRef.current = rows.length;
      setTotalSize(slice.totalSize);
      setHasMore(rows.length > 0 && nextBeginRef.current < slice.totalSize);
      setError("");
      loadedScopeRef.current = scopeAtStart;
      setLoadedScope(scopeAtStart);
    } catch (err) {
      if (!signal.aborted && scopeKeyRef.current === scopeAtStart) {
        setError(errorMessage(err) || errorFallback);
      }
    } finally {
      if (scopeKeyRef.current === scopeAtStart) setInitialLoading(false);
    }
  }, [pageSize, errorFallback]);

  const sse = useSseEvents({ enabled, events, authVersion, onRefresh: refreshFirstPage, onAgentRunStep });

  const prevScopeRef = useRef(scopeKey);
  useEffect(() => {
    if (prevScopeRef.current === scopeKey) return;
    prevScopeRef.current = scopeKey;
    loadMoreAbortRef.current?.abort();
    loadMoreAbortRef.current = null;
    loadingMoreRef.current = false;
    nextBeginRef.current = 0;
    setItems([]);
    setTotalSize(null);
    setHasMore(false);
    setLoadingMore(false);
    setError("");
    if (enabled) void sse.refresh(true);
  }, [scopeKey, enabled, sse.refresh]);

  useEffect(() => () => { loadMoreAbortRef.current?.abort(); }, []);

  const loadMore = useCallback(async () => {
    if (!enabled || loadingMoreRef.current || !hasMore) return;
    const scopeAtStart = scopeKeyRef.current;
    const reqBegin = nextBeginRef.current;
    loadMoreAbortRef.current?.abort();
    const ac = new AbortController();
    loadMoreAbortRef.current = ac;
    loadingMoreRef.current = true;
    setLoadingMore(true);
    setError("");
    try {
      const slice = await fetchPageRef.current(reqBegin, pageSize, ac.signal);
      if (ac.signal.aborted || scopeKeyRef.current !== scopeAtStart) return;
      const rows = slice.list;
      setItems(prev => {
        if (rows.length === 0) return prev;
        const seen = new Set(prev.map(r => r.id));
        const merged = [...prev];
        for (const r of rows) {
          if (!seen.has(r.id)) {
            seen.add(r.id);
            merged.push(r);
          }
        }
        return merged;
      });
      const nextBegin = slice.begin + rows.length;
      nextBeginRef.current = nextBegin;
      setTotalSize(slice.totalSize);
      setHasMore(rows.length > 0 && nextBegin < slice.totalSize);
    } catch (err) {
      if (!ac.signal.aborted && scopeKeyRef.current === scopeAtStart) {
        setError(errorMessage(err) || errorFallback);
      }
    } finally {
      if (scopeKeyRef.current === scopeAtStart) {
        loadingMoreRef.current = false;
        setLoadingMore(false);
      }
    }
  }, [enabled, hasMore, pageSize, errorFallback]);

  useEffect(() => {
    if (!observeSentinel || !enabled || !hasMore || error) return;
    const el = sentinelRef.current;
    if (!el || typeof IntersectionObserver === "undefined") return;
    const observer = new IntersectionObserver(
      entries => {
        if (entries.some(e => e.isIntersecting) && !loadingMoreRef.current) {
          void loadMore();
        }
      },
      { root: null, rootMargin: "280px 0px", threshold: 0 },
    );
    observer.observe(el);
    return () => observer.disconnect();
  }, [observeSentinel, enabled, hasMore, error, loadMore, items.length]);

  return {
    items,
    setItems,
    totalSize,
    hasMore,
    initialLoading,
    loadingMore,
    error,
    loaded: loadedScope === scopeKey,
    sentinelRef,
    loadMore,
    retry: () => {
      if (items.length === 0) void sse.refresh(true);
      else void loadMore();
    },
  };
}

export type SortDir = "asc" | "desc";

export function toggleSortState<K extends string>(
  cur: { key: K; dir: SortDir },
  col: K,
  defaultDir: SortDir = "desc",
): { key: K; dir: SortDir } {
  return cur.key === col
    ? { key: col, dir: cur.dir === "desc" ? "asc" : "desc" }
    : { key: col, dir: defaultDir };
}

export function sortAriaValue(active: boolean, dir: SortDir): "ascending" | "descending" | "none" {
  return active ? (dir === "asc" ? "ascending" : "descending") : "none";
}

export function sortGlyph(active: boolean, dir: SortDir): "↑" | "↓" | "↕" {
  return active ? (dir === "asc" ? "↑" : "↓") : "↕";
}

export function useClientPagination<T>(items: readonly T[], pageSize: number, resetKey: unknown) {
  const [page, setPage] = useState(1);
  const prevKeyRef = useRef(resetKey);
  useEffect(() => { if (prevKeyRef.current !== resetKey) { prevKeyRef.current = resetKey; setPage(1); } }, [resetKey]);
  const totalPages = Math.max(1, Math.ceil(items.length / pageSize));
  const safePage = Math.min(page, totalPages);
  const pageItems = useMemo(() => items.slice((safePage - 1) * pageSize, safePage * pageSize), [items, safePage, pageSize]);
  return { page: safePage, setPage, totalPages, pageItems };
}

export function useDebouncedModuleSearch(
  projectId: string | null | undefined,
  query: string,
  opts?: { enabled?: boolean; debounceMs?: number; minLength?: number },
) {
  const enabled = opts?.enabled ?? true, debounceMs = opts?.debounceMs ?? 200, minLength = opts?.minLength ?? 1;
  const [ids, setIds] = useState<string[]>([]);
  const [loading, setLoading] = useState(false);
  const seqRef = useRef(0);
  useEffect(() => {
    const q = query.trim();
    if (!enabled || !projectId || q.length < minLength) { seqRef.current += 1; setIds([]); setLoading(false); return; }
    const seq = ++seqRef.current;
    const ctrl = new AbortController();
    setLoading(true);
    const timer = window.setTimeout(() => {
      void apiFetch<{ ids: string[] }>(`/api/module-search?projectId=${encodeURIComponent(projectId)}&q=${encodeURIComponent(q)}`, { signal: ctrl.signal })
        .then(res => { if (seq === seqRef.current && !ctrl.signal.aborted) setIds(res.ids || []); })
        .catch(() => { if (seq === seqRef.current && !ctrl.signal.aborted) setIds([]); })
        .finally(() => { if (seq === seqRef.current && !ctrl.signal.aborted) setLoading(false); });
    }, debounceMs);
    return () => { window.clearTimeout(timer); ctrl.abort(); };
  }, [enabled, projectId, query, debounceMs, minLength]);
  return { ids, loading };
}

export function shallowEqual<T extends Record<string, unknown>>(a: T, b: T): boolean {
  const keys = Object.keys(a);
  if (keys.length !== Object.keys(b).length) return false;
  return keys.every(k => Object.is(a[k], b[k]));
}

export function promptCancelJob(jobId: string, jobLabel: string, defaultReason = "在调度中心手动取消") {
  return promptDangerAction(
    "取消进行中作业",
    `确定取消进行中的作业 ${jobLabel} 吗？\n请输入取消原因：`,
    defaultReason,
    "确认取消作业",
    reason => cancelJob(jobId, reason),
  );
}

export function promptForceCloseSession(sessionId: string, sessionLabel: string, defaultReason = "管理员强制释放") {
  return promptDangerAction(
    "强制释放会话",
    `确定强制释放会话 ${sessionLabel} 吗？请输入原因：`,
    defaultReason,
    "确认释放",
    reason => forceCloseSession(sessionId, reason),
  );
}

export function promptCardRollback(
  projectId: string,
  cardCode: string,
  action: "reopen" | "rollback_split" | "rollback_to_genesis",
) {
  const isGenesis = action === "rollback_to_genesis";
  return promptDangerAction(
    isGenesis ? "回滚 TERMINAL 至 GENESIS" : `执行 ${action}`,
    isGenesis
      ? `确定将终极卡 ${cardCode} 撤销并回滚至 GENESIS 吗？\n此操作将回滚其未完成的子拆卡（保留已完成主线子卡）、删除主线中的 TERMINAL 目标文件，并重新开放 GENESIS 供重新建构。\n请输入回滚原因：`
      : `确定对 ${cardCode} 执行 ${action} 吗？请输入原因：`,
    isGenesis ? "管理员手动回滚 TERMINAL 至 GENESIS" : `管理员执行 ${action}`,
    isGenesis ? "确认退回 GENESIS" : "确认执行",
    reason => adminCardRollbackAction(projectId, cardCode, action, reason),
  );
}
