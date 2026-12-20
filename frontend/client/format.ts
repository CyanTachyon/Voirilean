export function duration(seconds: number | null | undefined): string {
  if (seconds == null || !Number.isFinite(seconds) || seconds < 0) return "—";
  const n = Math.round(seconds);
  if (n < 60) return `${n} 秒`;
  const minutes = Math.floor(n / 60);
  if (minutes < 60) return `${minutes} 分 ${n % 60} 秒`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return `${hours} 小时 ${minutes % 60} 分`;
  return `${Math.floor(hours / 24)} 天 ${hours % 24} 小时`;
}

export function durationMs(ms: number | null | undefined): string {
  if (ms == null || !Number.isFinite(ms) || ms < 0) return "—";
  return duration(ms < 1000 && ms > 0 ? 1 : ms / 1000);
}

export function liveDuration(seconds: number | null | undefined): string {
  if (seconds == null || !Number.isFinite(seconds) || seconds < 0) return "—";
  const n = Math.floor(seconds);
  if (n < 60) return `${n} 秒`;
  const minutes = Math.floor(n / 60);
  const secs = n % 60;
  if (minutes < 60) return `${minutes} 分 ${secs} 秒`;
  const hours = Math.floor(minutes / 60);
  const mins = minutes % 60;
  if (hours < 24) return `${hours} 小时 ${mins} 分 ${secs} 秒`;
  const days = Math.floor(hours / 24);
  return `${days} 天 ${hours % 24} 小时 ${mins} 分 ${secs} 秒`;
}

export function clockTime(epochSec: number | null | undefined, withSeconds = true): string {
  if (epochSec == null || !Number.isFinite(epochSec)) return "—";
  return new Date(epochSec * 1000).toLocaleString("zh-CN", {
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    ...(withSeconds ? { second: "2-digit" as const } : {}),
    hour12: false,
  });
}

export const shortClockTime = (epochSec: number | null | undefined): string => clockTime(epochSec, false);

export function formatDateTime(value?: string | null): string {
  if (!value) return "—";
  const ts = Date.parse(value);
  return Number.isFinite(ts) ? new Date(ts).toLocaleString("zh-CN", { hour12: false }) : "—";
}

export function formatTime(value?: string | null): string {
  if (!value) return "—";
  const ts = Date.parse(value);
  return Number.isFinite(ts) ? new Date(ts).toLocaleTimeString("zh-CN", { hour12: false }) : "—";
}

export function formatBytes(v?: number | null, allowZero = false): string {
  if (v == null || !Number.isFinite(v) || (!allowZero && v <= 0) || v < 0) return "—";
  const units = ["B", "KiB", "MiB", "GiB", "TiB"];
  let n = v, i = 0;
  while (n >= 1024 && i < units.length - 1) { n /= 1024; i++; }
  return `${n.toFixed(i ? 1 : 0)} ${units[i]}`;
}

export const shortPath = (path: string): string => path.split("/").at(-1) || path;

export function computeProgressPercent(current: number, total: number): number {
  if (!Number.isFinite(current) || !Number.isFinite(total) || total <= 0) return 0;
  if (current <= 0) return 0;
  if (current >= total) return 100;
  const rounded = Math.round((current / total) * 1000) / 10;
  return Math.max(0, Math.min(99.9, rounded));
}

export function formatProgressPercent(pct: number): string {
  return `${pct.toFixed(Number.isInteger(pct) ? 0 : 1)}%`;
}
