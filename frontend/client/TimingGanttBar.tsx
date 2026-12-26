import { duration, durationMs } from "./format";

function allocateAlignedSeconds(valuesMs: readonly number[], targetSec: number): number[] {
  const exact = valuesMs.map(v => Math.max(0, v) / 1000);
  const floors = exact.map(v => Math.floor(v));
  let rem = targetSec - floors.reduce((a, b) => a + b, 0);
  const order = exact
    .map((v, i) => ({ i, frac: v - floors[i]!, raw: valuesMs[i]! }))
    .filter(x => x.raw > 0)
    .sort((a, b) => b.frac - a.frac || b.raw - a.raw);
  if (rem > 0) {
    for (let k = 0; k < order.length && rem > 0; k++, rem--) {
      floors[order[k]!.i]! += 1;
    }
    if (rem > 0 && order.length > 0) floors[order[0]!.i]! += rem;
  } else if (rem < 0) {
    const desc = [...order].reverse();
    for (let k = 0; k < desc.length && rem < 0; k++) {
      const idx = desc[k]!.i;
      const take = Math.min(-rem, Math.max(0, floors[idx]!));
      floors[idx]! -= take;
      rem += take;
    }
  }
  return floors;
}

export function TimingGanttBar({
  waitMs,
  prepareMs,
  buildMs,
  auditMs,
  totalMs,
  scaleMaxMs,
  totalLabel = "总计",
  hideTotal = false,
  conditionalStages = false,
}: {
  waitMs?: number | null;
  prepareMs?: number | null;
  buildMs?: number | null;
  auditMs?: number | null;
  totalMs?: number | null;
  scaleMaxMs?: number | null;
  totalLabel?: string;
  hideTotal?: boolean;
  conditionalStages?: boolean;
}) {
  const w = Math.max(0, waitMs || 0);
  const p = Math.max(0, prepareMs || 0);
  const b = Math.max(0, buildMs || 0);
  const a = Math.max(0, auditMs || 0);
  const sum = w + p + b + a;
  const denom = Math.max(1, sum, totalMs || 0);
  const pct = (v: number) => `${((v / denom) * 100).toFixed(2)}%`;
  const barWidthPct = scaleMaxMs && scaleMaxMs > 0
    ? Math.max(8, Math.min(100, (denom / scaleMaxMs) * 100))
    : 100;
  const sumExceedsWall = totalMs != null && sum > totalMs + 500;
  const overheadMs = totalMs != null && totalMs > sum + 200 ? totalMs - sum : 0;

  const canAlign = !conditionalStages && totalMs != null && totalMs >= 1000 && !sumExceedsWall;
  const targetSec = canAlign ? Math.round(totalMs / 1000) : 0;
  const aligned = canAlign ? allocateAlignedSeconds([w, p, b, a, overheadMs], targetSec) : null;
  const stageText = (raw: number | null | undefined, idx: number): string => {
    if (raw == null || !Number.isFinite(raw) || raw < 0) return "—";
    if (aligned) return duration(aligned[idx]!);
    return durationMs(raw);
  };
  const showOverhead = overheadMs > 0 && (!aligned || aligned[4]! > 0);
  const exactTitle = (label: string, ms: number | null | undefined) =>
    ms != null && Number.isFinite(ms)
      ? `${label} ${(ms / 1000).toFixed(2)}s · ${((Math.max(0, ms) / denom) * 100).toFixed(1)}% (${Math.round(ms)} ms)`
      : label;

  return (
    <div className="gantt-wrap">
      <div className="gantt-bar" aria-label="多段耗时构成条">
        <div className="gantt-bar-fill" style={{ width: `${barWidthPct.toFixed(2)}%` }}>
          {w > 0 && <div className="gantt-wait" style={{ width: pct(w) }} title={exactTitle("排队等待", w)} />}
          {p > 0 && <div className="gantt-prep" style={{ width: pct(p) }} title={exactTitle("编译准备", p)} />}
          {b > 0 && <div className="gantt-build" style={{ width: pct(b) }} title={exactTitle("构建编译", b)} />}
          {a > 0 && <div className="gantt-audit" style={{ width: pct(a) }} title={exactTitle("公理审计", a)} />}
          {overheadMs > 0 && <div className="gantt-other" style={{ width: pct(overheadMs) }} title={exactTitle("调度与阶段间隙", overheadMs)} />}
        </div>
      </div>
      <div className="gantt-legend mono">
        <span title={exactTitle("排队等待", waitMs)}><i className="gantt-wait" />等待 {stageText(waitMs, 0)}</span>
        <span title={exactTitle("编译准备", prepareMs)}><i className="gantt-prep" />准备 {stageText(prepareMs, 1)}</span>
        <span title={exactTitle("构建编译", buildMs)}><i className="gantt-build" />构建 {stageText(buildMs, 2)}</span>
        <span title={exactTitle("公理审计", auditMs)}><i className="gantt-audit" />审计 {stageText(auditMs, 3)}</span>
        {showOverhead && <span title={exactTitle("调度与阶段间隙", overheadMs)}><i className="gantt-other" />间隙 {stageText(overheadMs, 4)}</span>}
        {!hideTotal && (
          <strong
            style={{
              color: "var(--text-1)",
              ...(conditionalStages || sumExceedsWall ? { borderBottom: "1px dotted var(--text-3)", cursor: "help" } : {}),
            }}
            title={
              conditionalStages
                ? "端到端均值统计时间窗内全部已完成作业；各分阶段仅统计抵达该阶段的样本均值，故分项之和可能高于含早退/快速失败作业的端到端均值"
                : sumExceedsWall
                  ? "端到端墙上总耗时；各阶段存在并行重叠时分项之和可能略高于总计"
                  : exactTitle("端到端墙上总耗时", totalMs ?? (sum || null))
            }
          >
            {totalLabel} {aligned ? duration(targetSec) : durationMs(totalMs ?? (sum || null))}
          </strong>
        )}
      </div>
    </div>
  );
}
