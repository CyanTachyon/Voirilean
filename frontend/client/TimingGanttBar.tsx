import { durationMs } from "./format";

export function TimingGanttBar({
  waitMs,
  prepareMs,
  buildMs,
  auditMs,
  totalMs,
}: {
  waitMs?: number | null;
  prepareMs?: number | null;
  buildMs?: number | null;
  auditMs?: number | null;
  totalMs?: number | null;
}) {
  const w = Math.max(0, waitMs || 0);
  const p = Math.max(0, prepareMs || 0);
  const b = Math.max(0, buildMs || 0);
  const a = Math.max(0, auditMs || 0);
  const sum = w + p + b + a;
  const denom = Math.max(1, sum, totalMs || 0);
  const pct = (v: number) => `${((v / denom) * 100).toFixed(2)}%`;

  return (
    <div className="gantt-wrap">
      <div className="gantt-bar" aria-label="四段耗时甘特条">
        {w > 0 && <div className="gantt-wait" style={{ width: pct(w) }} title={`排队等待 ${durationMs(w)}`} />}
        {p > 0 && <div className="gantt-prep" style={{ width: pct(p) }} title={`编译准备 ${durationMs(p)}`} />}
        {b > 0 && <div className="gantt-build" style={{ width: pct(b) }} title={`构建编译 ${durationMs(b)}`} />}
        {a > 0 && <div className="gantt-audit" style={{ width: pct(a) }} title={`公理审计 ${durationMs(a)}`} />}
      </div>
      <div className="gantt-legend mono">
        <span><i className="gantt-wait" />等待 {durationMs(waitMs)}</span>
        <span><i className="gantt-prep" />准备 {durationMs(prepareMs)}</span>
        <span><i className="gantt-build" />构建 {durationMs(buildMs)}</span>
        <span><i className="gantt-audit" />审计 {durationMs(auditMs)}</span>
        <strong style={{ color: "var(--text-1)" }}>总计 {durationMs(totalMs ?? (sum || null))}</strong>
      </div>
    </div>
  );
}
