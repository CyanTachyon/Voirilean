import { useCallback, useEffect, useMemo, useRef, useState, type MouseEvent as ReactMouseEvent, type PointerEvent as ReactPointerEvent } from "react";
import { adminCardRollbackAction, apiFetch, cancelJob, forceCloseSession, isAbortError } from "./api";
import { acquireBodyScrollLock } from "./browser";
import { promptDialog } from "./DialogHost";
import { errorMessage } from "./format";
import type { DeclarationLink } from "./math";
import type { LeanModule } from "./schema";
import { toast } from "./ToastHost";

export function useDeclarationLinks(modules: readonly LeanModule[] | null | undefined): DeclarationLink[] {
  return useMemo(
    () => (modules || []).flatMap(m => m.declarationIndex.map(d => ({ name: d.name, path: m.path, line: d.line }))),
    [modules],
  );
}

export function useNowSec(active: boolean): number {
  const [nowSec, setNowSec] = useState(() => Math.floor(Date.now() / 1000));
  useEffect(() => {
    if (!active) return;
    setNowSec(Math.floor(Date.now() / 1000));
    const timer = window.setInterval(() => setNowSec(Math.floor(Date.now() / 1000)), 1000);
    return () => window.clearInterval(timer);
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
  const fnRef = useRef({ fetcher, onSuccess, onError });
  fnRef.current = { fetcher, onSuccess, onError };

  const load = useCallback(async () => {
    const seq = ++seqRef.current;
    const signal = new AbortController().signal;
    setLoading(true);
    try {
      const data = await fnRef.current.fetcher(signal);
      if (mountedRef.current && seq === seqRef.current) fnRef.current.onSuccess(data);
    } catch (e) {
      if (mountedRef.current && seq === seqRef.current && !isAbortError(e, signal)) {
        fnRef.current.onError?.(errorMessage(e));
      }
    } finally {
      if (mountedRef.current && seq === seqRef.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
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
  const run = useCallback(
    async <T,>(
      key: string,
      work: () => Promise<T>,
      opts?: {
        successMsg?: string;
        onSuccess?: (res: T) => void;
        onError?: (msg: string, err: unknown) => void;
        after?: () => Promise<unknown> | void;
      },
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
    },
    [],
  );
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

export function useClientPagination<T>(items: readonly T[], pageSize: number, resetKey: unknown) {
  const [page, setPage] = useState(1);
  const prevKeyRef = useRef(resetKey);
  useEffect(() => {
    if (prevKeyRef.current !== resetKey) {
      prevKeyRef.current = resetKey;
      setPage(1);
    }
  }, [resetKey]);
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
  const enabled = opts?.enabled ?? true;
  const debounceMs = opts?.debounceMs ?? 200;
  const minLength = opts?.minLength ?? 1;
  const [ids, setIds] = useState<string[]>([]);
  const [loading, setLoading] = useState(false);
  const seqRef = useRef(0);

  useEffect(() => {
    const q = query.trim();
    if (!enabled || !projectId || q.length < minLength) {
      seqRef.current += 1;
      setIds([]);
      setLoading(false);
      return;
    }
    const seq = ++seqRef.current;
    const ctrl = new AbortController();
    setLoading(true);
    const timer = window.setTimeout(() => {
      void apiFetch<{ ids: string[] }>(
        `/api/module-search?projectId=${encodeURIComponent(projectId)}&q=${encodeURIComponent(q)}`,
        { signal: ctrl.signal },
      )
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

export function promptCancelJob(jobId: string, jobLabel: string, defaultReason = "在运行台手动取消") {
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
