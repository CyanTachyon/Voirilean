function formatDuration(seconds: number | null | undefined, full: boolean): string {
  if (seconds == null || !Number.isFinite(seconds) || seconds < 0) return "—";
  const n = full ? Math.floor(seconds) : Math.round(seconds);
  if (n < 60) return `${n} 秒`;
  const minutes = Math.floor(n / 60);
  const secs = n % 60;
  if (minutes < 60) return `${minutes} 分 ${secs} 秒`;
  const hours = Math.floor(minutes / 60);
  const mins = minutes % 60;
  if (hours < 24) return full ? `${hours} 小时 ${mins} 分 ${secs} 秒` : `${hours} 小时 ${mins} 分`;
  const days = Math.floor(hours / 24);
  return full ? `${days} 天 ${hours % 24} 小时 ${mins} 分 ${secs} 秒` : `${days} 天 ${hours % 24} 小时`;
}

export function duration(seconds: number | null | undefined): string {
  return formatDuration(seconds, false);
}

export function durationMs(ms: number | null | undefined): string {
  if (ms == null || !Number.isFinite(ms) || ms < 0) return "—";
  return duration(ms < 1000 && ms > 0 ? 1 : ms / 1000);
}

export function liveDuration(seconds: number | null | undefined): string {
  return formatDuration(seconds, true);
}

export function compactDuration(seconds: number | null | undefined): string {
  if (seconds == null || !Number.isFinite(seconds) || seconds < 0) return "—";
  const n = Math.round(seconds);
  if (n < 60) return `${n}秒`;
  const minutes = Math.floor(n / 60);
  const secs = n % 60;
  if (minutes < 60) return `${minutes}分${String(secs).padStart(2, "0")}秒`;
  const hours = Math.floor(minutes / 60);
  return `${hours}时${String(minutes % 60).padStart(2, "0")}分`;
}

export function formatCompactElapsed(sec?: number | null): string {
  if (sec == null || !Number.isFinite(sec)) return "—";
  const total = Math.max(0, Math.floor(sec));
  if (total < 60) return `${total}s`;
  if (total < 3600) {
    const m = Math.floor(total / 60);
    const s = total % 60;
    return `${m}m ${s}s`;
  }
  if (total < 86400) {
    const h = Math.floor(total / 3600);
    const m = Math.floor((total % 3600) / 60);
    return `${h}h ${m}m`;
  }
  const d = Math.floor(total / 86400);
  const h = Math.floor((total % 86400) / 3600);
  return `${d}d ${h}h`;
}

export function compactSpan(sec: number): string {
  const s = Math.max(60, Math.round(sec));
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  return h > 0 ? (m > 0 ? `${h}h ${m}m` : `${h}h`) : `${Math.max(1, m)}m`;
}

export function fmtShare(part: number, total: number): string {
  if (total <= 0 || part <= 0) return "0.0%";
  const pct = (part / total) * 100;
  return pct >= 100 ? "100%" : `${pct < 0.1 ? "<0.1" : pct.toFixed(1)}%`;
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

export function formatDateTime(value?: string | null): string {
  if (!value) return "—";
  const ts = Date.parse(value);
  return Number.isFinite(ts) ? new Date(ts).toLocaleString("zh-CN", { hour12: false }) : "—";
}

export function compactDateTime(value?: string | null): string {
  if (!value) return "—";
  const ms = Date.parse(value);
  return Number.isFinite(ms) ? clockTime(Math.floor(ms / 1000), true) : "—";
}

export function parseEpochSec(raw?: string | number | null): number | null {
  if (raw == null || raw === "") return null;
  if (typeof raw === "number") return Number.isFinite(raw) && raw > 0 ? raw : null;
  const ms = Date.parse(raw);
  return Number.isFinite(ms) && ms > 0 ? Math.floor(ms / 1000) : null;
}

export function splitDelimitedList(raw: string): string[] {
  return raw.split(/[\n,]/).map(s => s.trim()).filter(Boolean);
}

export function clockTimeMs(ms?: number | null): string {
  if (ms == null || !Number.isFinite(ms) || ms <= 0) return "";
  return new Date(ms).toLocaleTimeString("zh-CN", { hour12: false });
}

export function formatSandboxMemMb(mb: number): string {
  return mb >= 1024 && mb % 256 === 0 ? `${mb % 1024 === 0 ? mb / 1024 : (mb / 1024).toFixed(1)} GiB` : `${mb} MiB`;
}

export function setBoundedCache<K, V>(cache: Map<K, V>, key: K, value: V, limit: number): void {
  if (cache.size >= limit && !cache.has(key)) {
    const first = cache.keys().next().value;
    if (first !== undefined) cache.delete(first);
  }
  cache.set(key, value);
}

export function formatBytes(v?: number | null, allowZero = false): string {
  if (v == null || !Number.isFinite(v) || (!allowZero && v <= 0) || v < 0) return "—";
  const units = ["B", "KiB", "MiB", "GiB", "TiB"];
  let n = v, i = 0;
  while (n >= 1024 && i < units.length - 1) { n /= 1024; i++; }
  return `${n.toFixed(i ? 1 : 0)} ${units[i]}`;
}

export function formatTokens(n: number): string {
  if (!Number.isFinite(n) || n <= 0) return "0";
  if (n >= 1_000_000_000) return `${(n / 1_000_000_000).toFixed(2)}B`;
  if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(2)}M`;
  if (n >= 1_000) return `${(n / 1_000).toFixed(1)}k`;
  return String(Math.round(n));
}

export function computeProgressPercent(current: number, total: number): number {
  if (!Number.isFinite(current) || !Number.isFinite(total) || total <= 0) return 0;
  if (current <= 0) return 0;
  if (current >= total) return 100;
  const rounded = Math.round((current / total) * 1000) / 10;
  return Math.max(0, Math.min(99.9, rounded));
}

export function computeProgressIntPercent(done: number, total: number): number {
  if (!Number.isFinite(done) || !Number.isFinite(total) || total <= 0 || done <= 0) return 0;
  return done >= total ? 100 : Math.min(99, Math.round((done / total) * 100));
}

export function formatProgressPercent(pct: number): string {
  return `${pct.toFixed(Number.isInteger(pct) ? 0 : 1)}%`;
}

export function errorMessage(err: unknown): string {
  return err instanceof Error ? err.message : String(err);
}

export function finishedJobDurationMs(j: {
  waitMs?: number | null;
  durationMs?: number | null;
  createdAt?: number | null;
  finishedAt?: number | null;
}): number | null {
  if (j.waitMs != null && j.durationMs != null) return Math.max(0, j.waitMs + j.durationMs);
  if (j.finishedAt != null && j.createdAt != null && j.createdAt > 0) {
    return Math.max(0, (j.finishedAt - j.createdAt) * 1000);
  }
  return j.durationMs != null ? Math.max(0, j.durationMs) : null;
}

export function matchesQuery(normalizedQuery: string, ...fields: Array<string | null | undefined>): boolean {
  return !normalizedQuery || fields.some(f => Boolean(f && f.toLowerCase().includes(normalizedQuery)));
}

export function maskEmail(email: string): string {
  const at = email.indexOf("@");
  if (at <= 0) return email;
  const local = email.slice(0, at);
  const domain = email.slice(at + 1);
  if (domain.toLowerCase() === "localhost") return email;
  const shown = local.length <= 2 ? local.slice(0, 1) : local.slice(0, 2);
  return `${shown}•••@${domain}`;
}

export function middleTruncate(text: string, max = 32): string {
  if (text.length <= max) return text;
  const tail = Math.max(8, Math.floor((max - 1) * 0.48));
  const head = Math.max(6, max - 1 - tail);
  return `${text.slice(0, head)}…${text.slice(-tail)}`;
}

export function middleTruncatePath(path: string, max = 46): string {
  if (path.length <= max) return path;
  const parts = path.split("/");
  if (parts.length <= 2) return `${path.slice(0, Math.max(6, max - 14))}…${path.slice(-13)}`;
  const tail = parts.slice(-2).join("/");
  if (tail.length + 6 >= max) {
    const file = parts[parts.length - 1]!;
    return file.length + 2 <= max ? `…/${file}` : `…/${middleTruncate(file, Math.max(12, max - 2))}`;
  }
  return `${parts[0]}/…/${tail}`;
}

export function appendCappedText(
  prev: string,
  chunk: string,
  maxChars = 1_500_000,
): { text: string; truncated: boolean } {
  if (!chunk) return { text: prev, truncated: false };
  const combined = prev + chunk;
  if (combined.length <= maxChars) return { text: combined, truncated: false };
  const cutStart = combined.length - maxChars;
  const nextNl = combined.indexOf("\n", cutStart);
  const start = nextNl >= 0 && nextNl < combined.length - 1 ? nextNl + 1 : cutStart;
  return { text: combined.slice(start), truncated: true };
}

export interface FourStageTiming { w: number; p: number; b: number; a: number; sum: number; overheadMs: number; denom: number; }

export function computeFourStageTiming(
  waitMs?: number | null,
  prepareMs?: number | null,
  buildMs?: number | null,
  auditMs?: number | null,
  totalMs?: number | null,
): FourStageTiming {
  const w = Math.max(0, waitMs || 0);
  const p = Math.max(0, prepareMs || 0);
  const b = Math.max(0, buildMs || 0);
  const a = Math.max(0, auditMs || 0);
  const sum = w + p + b + a;
  const overheadMs = totalMs != null && totalMs > sum + 200 ? totalMs - sum : 0;
  return { w, p, b, a, sum, overheadMs, denom: Math.max(1, sum, totalMs || 0) };
}
