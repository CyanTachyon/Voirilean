import { computeFourStageTiming, duration, durationMs } from "./format";

const GANTT_STAGES = [
  { cls: "gantt-wait", short: "等待", title: "排队等待" },
  { cls: "gantt-prep", short: "准备", title: "编译准备" },
  { cls: "gantt-build", short: "构建", title: "构建编译" },
  { cls: "gantt-audit", short: "审计", title: "公理审计" },
] as const;

function allocateAlignedSeconds(valuesMs: readonly number[], targetSec: number): number[] {
  const exact = valuesMs.map(v => Math.max(0, v) / 1000);
  const floors = exact.map(v => Math.floor(v));
  let rem = targetSec - floors.reduce((a, b) => a + b, 0);
  const order = exact.map((v, i) => ({ i, frac: v - floors[i]!, raw: valuesMs[i]! })).filter(x => x.raw > 0).sort((a, b) => b.frac - a.frac || b.raw - a.raw);
  if (rem > 0) {
    for (let k = 0; k < order.length && rem > 0; k++, rem--) floors[order[k]!.i]! += 1;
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

export function TimingGanttBar({ waitMs, prepareMs, buildMs, auditMs, totalMs, scaleMaxMs, hideTotal = false }: {
  waitMs?: number | null; prepareMs?: number | null; buildMs?: number | null; auditMs?: number | null;
  totalMs?: number | null; scaleMaxMs?: number | null; hideTotal?: boolean;
}) {
  const { w, p, b, a, sum, overheadMs, denom } = computeFourStageTiming(waitMs, prepareMs, buildMs, auditMs, totalMs);
  const rawList = [waitMs, prepareMs, buildMs, auditMs] as const;
  const valList = [w, p, b, a] as const;
  const pct = (v: number) => `${((v / denom) * 100).toFixed(2)}%`;
  const barWidthPct = scaleMaxMs && scaleMaxMs > 0 ? Math.max(8, Math.min(100, (denom / scaleMaxMs) * 100)) : 100;
  const sumExceedsWall = totalMs != null && sum > totalMs + 500;
  const canAlign = totalMs != null && totalMs >= 1000 && !sumExceedsWall;
  const targetSec = canAlign ? Math.round(totalMs / 1000) : 0;
  const aligned = canAlign ? allocateAlignedSeconds([w, p, b, a, overheadMs], targetSec) : null;
  const stageText = (raw: number | null | undefined, idx: number) =>
    raw == null || !Number.isFinite(raw) || raw < 0 ? "—" : aligned ? duration(aligned[idx]!) : durationMs(raw);
  const showOverhead = overheadMs > 0 && (!aligned || aligned[4]! > 0);
  const exactTitle = (label: string, ms: number | null | undefined) =>
    ms != null && Number.isFinite(ms) ? `${label} ${(ms / 1000).toFixed(2)}s · ${((Math.max(0, ms) / denom) * 100).toFixed(1)}% (${Math.round(ms)} ms)` : label;

  return (
    <div className="gantt-wrap">
      <div className="gantt-bar" aria-label="多段耗时构成条">
        <div className="gantt-bar-fill" style={{ width: `${barWidthPct.toFixed(2)}%` }}>
          {GANTT_STAGES.map((st, idx) => valList[idx]! > 0 && <div key={st.cls} className={st.cls} style={{ width: pct(valList[idx]!) }} title={exactTitle(st.title, valList[idx])} />)}
          {overheadMs > 0 && <div className="gantt-other" style={{ width: pct(overheadMs) }} title={exactTitle("调度与阶段间隙", overheadMs)} />}
        </div>
      </div>
      <div className="gantt-legend mono">
        {GANTT_STAGES.map((st, idx) => (
          <span key={st.cls} title={exactTitle(st.title, rawList[idx])}><i className={st.cls} />{st.short} {stageText(rawList[idx], idx)}</span>
        ))}
        {showOverhead && <span title={exactTitle("调度与阶段间隙", overheadMs)}><i className="gantt-other" />间隙 {stageText(overheadMs, 4)}</span>}
        {!hideTotal && (
          <strong
            style={{ color: "var(--text-1)", ...(sumExceedsWall ? { borderBottom: "1px dotted var(--text-3)", cursor: "help" } : {}) }}
            title={sumExceedsWall ? "端到端墙上总耗时；各阶段存在并行重叠时分项之和可能略高于总计" : exactTitle("端到端墙上总耗时", totalMs ?? (sum || null))}
          >
            总计 {aligned ? duration(targetSec) : durationMs(totalMs ?? (sum || null))}
          </strong>
        )}
      </div>
    </div>
  );
}
