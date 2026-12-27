import { useCallback, useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { AlertCircle, AlertTriangle, CheckCircle2, Info, X } from "lucide-react";

export type ToastTone = "ok" | "error" | "warn" | "info";

interface ToastPayload {
  tone: ToastTone;
  message: string;
  durationMs: number;
}

interface ToastItem extends ToastPayload {
  id: number;
  createdAt: number;
  leaving: boolean;
}

type ToastListener = (payload: ToastPayload) => void;

const MAX_TOASTS = 3;
const DEDUPE_MS = 1500;
const LEAVE_MS = 160;
const DEFAULT_DURATION: Record<ToastTone, number> = { ok: 3500, info: 3500, warn: 5000, error: 5000 };

const listeners = new Set<ToastListener>();
let nextId = 1;

function emit(tone: ToastTone, message: string, durationMs?: number) {
  const clean = message.trim();
  if (!clean) return;
  const payload: ToastPayload = { tone, message: clean, durationMs: durationMs ?? DEFAULT_DURATION[tone] };
  for (const fn of listeners) {
    fn(payload);
    break;
  }
}

export const toast = {
  ok: (message: string, durationMs?: number) => emit("ok", message, durationMs),
  error: (message: string, durationMs?: number) => emit("error", message, durationMs),
  warn: (message: string, durationMs?: number) => emit("warn", message, durationMs),
  info: (message: string, durationMs?: number) => emit("info", message, durationMs),
};

const TONE_ICON = {
  ok: CheckCircle2,
  error: AlertCircle,
  warn: AlertTriangle,
  info: Info,
} as const;

export function ToastHost() {
  const [items, setItems] = useState<ToastItem[]>([]);
  const timersRef = useRef<Map<number, { timer: number; remaining: number; startedAt: number }>>(new Map());

  const dismiss = useCallback((id: number) => {
    const entry = timersRef.current.get(id);
    if (entry) {
      window.clearTimeout(entry.timer);
      timersRef.current.delete(id);
    }
    setItems(prev => prev.map(t => (t.id === id ? { ...t, leaving: true } : t)));
    window.setTimeout(() => {
      setItems(prev => prev.filter(t => t.id !== id));
    }, LEAVE_MS);
  }, []);

  const armTimer = useCallback((id: number, ms: number) => {
    const prev = timersRef.current.get(id);
    if (prev) window.clearTimeout(prev.timer);
    const timer = window.setTimeout(() => dismiss(id), ms);
    timersRef.current.set(id, { timer, remaining: ms, startedAt: Date.now() });
  }, [dismiss]);

  const pauseTimer = useCallback((id: number) => {
    const entry = timersRef.current.get(id);
    if (!entry) return;
    window.clearTimeout(entry.timer);
    entry.remaining = Math.max(400, entry.remaining - (Date.now() - entry.startedAt));
    entry.timer = 0;
  }, []);

  const resumeTimer = useCallback((id: number) => {
    const entry = timersRef.current.get(id);
    if (!entry || entry.timer !== 0) return;
    armTimer(id, entry.remaining);
  }, [armTimer]);

  useEffect(() => {
    const onEmit: ToastListener = payload => {
      const now = Date.now();
      let targetId = 0;
      let droppedIds: number[] = [];
      setItems(prev => {
        const dup = prev.find(t => !t.leaving && t.tone === payload.tone && t.message === payload.message && now - t.createdAt < DEDUPE_MS);
        if (dup) {
          targetId = dup.id;
          return prev.map(t => (t.id === dup.id ? { ...t, createdAt: now } : t));
        }
        targetId = nextId++;
        const next: ToastItem[] = [{ ...payload, id: targetId, createdAt: now, leaving: false }, ...prev];
        if (next.length > MAX_TOASTS) {
          droppedIds = next.slice(MAX_TOASTS).map(t => t.id);
          return next.slice(0, MAX_TOASTS);
        }
        return next;
      });
      for (const did of droppedIds) {
        const e = timersRef.current.get(did);
        if (e) { window.clearTimeout(e.timer); timersRef.current.delete(did); }
      }
      if (targetId) armTimer(targetId, payload.durationMs);
    };
    listeners.add(onEmit);
    return () => {
      listeners.delete(onEmit);
      for (const e of timersRef.current.values()) window.clearTimeout(e.timer);
      timersRef.current.clear();
    };
  }, [armTimer]);

  if (!items.length || typeof document === "undefined") return null;

  return createPortal(
    <div className="vl-toast-stack" aria-live="polite" aria-relevant="additions text">
      {items.map(item => {
        const Icon = TONE_ICON[item.tone];
        return (
          <div
            key={item.id}
            className={`vl-toast tone-${item.tone}${item.leaving ? " is-leaving" : ""}`}
            role={item.tone === "error" || item.tone === "warn" ? "alert" : "status"}
            onMouseEnter={() => pauseTimer(item.id)}
            onMouseLeave={() => resumeTimer(item.id)}
          >
            <Icon size={15} className="vl-toast-icon" aria-hidden="true" />
            <span className="vl-toast-msg">{item.message}</span>
            <button
              type="button"
              className="vl-toast-close"
              aria-label="关闭提示"
              onClick={() => dismiss(item.id)}
            >
              <X size={13} />
            </button>
          </div>
        );
      })}
    </div>,
    document.body,
  );
}
