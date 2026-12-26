import { useCallback, useEffect, useMemo, useRef, useState, type MouseEvent as ReactMouseEvent, type PointerEvent as ReactPointerEvent } from "react";
import { adminCardRollbackAction, cancelJob, forceCloseSession, isAbortError } from "./api";
import { acquireBodyScrollLock } from "./browser";
import { promptDialog } from "./DialogHost";
import { errorMessage } from "./format";
import type { DeclarationLink } from "./math";
import type { LeanModule } from "./schema";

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
  const [notice, setNotice] = useState("");
  const clear = useCallback(() => { setError(""); setNotice(""); }, []);
  const run = useCallback(async <T,>(work: () => Promise<T>, okMsg?: string): Promise<T | undefined> => {
    setBusy(true); setError(""); setNotice("");
    try {
      const res = await work();
      if (okMsg) setNotice(okMsg);
      return res;
    } catch (err) {
      setError(errorMessage(err));
      return undefined;
    } finally {
      setBusy(false);
    }
  }, []);
  return { busy, error, notice, setError, setNotice, clear, run };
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

export function useDialogEscapeAndScrollLock(open: boolean, onClose: () => void, captureEscape = false) {
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;

  useEffect(() => {
    if (!open) return;
    const release = acquireBodyScrollLock();
    const entry = { close: () => onCloseRef.current(), capture: captureEscape };
    escapeStack.push(entry);
    if (!escapeListenerAttached) {
      window.addEventListener("keydown", handleGlobalEscape, true);
      escapeListenerAttached = true;
    }
    return () => {
      release();
      const idx = escapeStack.lastIndexOf(entry);
      if (idx >= 0) escapeStack.splice(idx, 1);
      if (escapeStack.length === 0 && escapeListenerAttached) {
        window.removeEventListener("keydown", handleGlobalEscape, true);
        escapeListenerAttached = false;
      }
    };
  }, [open, captureEscape]);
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
