import { ACCEPTANCE_JOB_KINDS, isActiveJobState, isQueuedJobState, JOB_PHASE_PROGRESS, jobDisplayStateLabel, jobStateLabel, LAKE_COMPILE_STEP_LABELS, sessionStatusLabel, SPLIT_JOB_KINDS } from "../domain";
import { computeFourStageTiming, computeProgressPercent, durationMs, formatCompactElapsed, formatProgressPercent } from "../format";
import type { CardKind, OpsJobRow } from "../schema";
import type { ExitOutcome } from "./dispatchExitMotion";

export { formatCompactElapsed };

export type ModelFamily = "claude" | "openai" | "gemini" | "deepseek" | "kimi" | "qwen" | "glm" | "minimax" | "external";

export const MODEL_FAMILY_LABELS: Record<ModelFamily, string> = {
  claude: "Claude", openai: "OpenAI", gemini: "Gemini", deepseek: "DeepSeek",
  kimi: "Kimi", qwen: "Qwen", glm: "GLM", minimax: "MiniMax", external: "外部 CLI",
};

type DispatchTone = "ochre" | "celadon" | "jade" | "plum" | "sage" | "cinnabar" | "muted";
type StatusRingMode = "progress" | "queued" | "active";

export function vlmToneClass(tone: string): string {
  const clean = tone.replace(/^tone-/, "");
  return clean === "sage" ? "dc-tone-sage" : `vlm-tone-${clean}`;
}

export interface DispatchCardStatusMeta { label: string; tone: DispatchTone; ringMode: StatusRingMode; pct: number | null; stageSummary: string | null; }

export interface JobStageProgress { label: string; pct: number | null; countText?: string; countWithPctText?: string; fractionText?: string; }

export function computeJobStageProgress(j: OpsJobRow, opts?: { handleQueued?: boolean }): JobStageProgress {
  if (opts?.handleQueued && isQueuedJobState(j.state)) return { label: "排队中", pct: null };
  const hasCounts = j.activeStepProgressTotal != null && j.activeStepProgressTotal > 0 && j.activeStepProgressCurrent != null;
  if (j.activeStepLabel) {
    if (hasCounts) {
      if (isActiveJobState(j.state) && ((j.phase || "").toLowerCase() === "seeding" || j.activeStepLabel === "同步构建缓存") && j.activeStepProgressUnit === "modules") {
        return { label: j.activeStepLabel, pct: null };
      }
      const cur = j.activeStepProgressCurrent!;
      const tot = j.activeStepProgressTotal!;
      const capAt99 = isActiveJobState(j.state) && LAKE_COMPILE_STEP_LABELS.has(j.activeStepLabel) && cur >= tot;
      if (capAt99 && tot <= 1) return { label: j.activeStepLabel, pct: null };
      const pct = capAt99 ? Math.min(99.9, computeProgressPercent(cur, tot)) : computeProgressPercent(cur, tot);
      const frac = `${cur.toLocaleString()} / ${tot.toLocaleString()}`;
      const pctStr = formatProgressPercent(pct);
      return { label: j.activeStepLabel, pct, countText: frac, countWithPctText: `${frac} (${pctStr})`, fractionText: `${frac} · ${pctStr}` };
    }
    if (LAKE_COMPILE_STEP_LABELS.has(j.activeStepLabel)) return { label: j.activeStepLabel, pct: 0, countWithPctText: "0%", fractionText: "0%" };
    return { label: j.activeStepLabel, pct: null };
  }
  const ph = (j.phase || "").toLowerCase();
  const fallback = JOB_PHASE_PROGRESS[ph];
  if (fallback) return { label: fallback[1], pct: fallback[0], fractionText: formatProgressPercent(fallback[0]) };
  const display = opts?.handleQueued ? jobDisplayStateLabel(j.state, j.kind, j.phase) : "";
  return { label: display || jobStateLabel(j.state, j.kind), pct: null };
}

export interface JobTimingSegments { w: number; p: number; b: number; a: number; sum: number; overheadMs: number; denom: number; metaParts: string[]; breakdownTitle: string | undefined; }

export function computeJobTimingSegments(j: Pick<OpsJobRow, "waitMs" | "prepareMs" | "buildMs" | "auditMs">, totalDurMs: number | null): JobTimingSegments {
  const t = computeFourStageTiming(j.waitMs, j.prepareMs, j.buildMs, j.auditMs, totalDurMs);
  const metaParts: string[] = [];
  if (t.w > 0) metaParts.push(`等待 ${durationMs(t.w)}`);
  if (t.p > 0) metaParts.push(`准备 ${durationMs(t.p)}`);
  if (t.b > 0) metaParts.push(`构建 ${durationMs(t.b)}`);
  if (t.a > 0) metaParts.push(`审计 ${durationMs(t.a)}`);
  const nonNullParts = ([["等待", j.waitMs], ["准备", j.prepareMs], ["构建", j.buildMs], ["审计", j.auditMs]] as const)
    .filter(([, v]) => v != null)
    .map(([label, v]) => `${label} ${durationMs(v)}`);
  return { ...t, metaParts, breakdownTitle: nonNullParts.length > 0 ? nonNullParts.join(" · ") : undefined };
}

export function exitOutcomeTone(outcome: ExitOutcome): "jade" | "cinnabar" | "muted" {
  return outcome === "succeeded" ? "jade" : outcome === "failed" ? "cinnabar" : "muted";
}

export function DispatchProgressBar({ className, pct, indeterminate = false, fillToFull = false, fillFromPct, zeroWidth = false }: {
  className: string; pct: number | null; indeterminate?: boolean; fillToFull?: boolean; fillFromPct?: number; zeroWidth?: boolean;
}) {
  const from = fillFromPct != null ? Math.max(0, Math.min(100, fillFromPct)) : 35;
  const style = fillToFull || fillFromPct != null
    ? ({ width: "100%", "--dc-fill-from": `${from}%` } as import("react").CSSProperties)
    : zeroWidth ? { width: "0%" } : pct != null ? { width: `${Math.max(0, Math.min(100, pct))}%` } : undefined;
  return (
    <div className={`${className}${indeterminate ? " is-indeterminate" : ""}`}>
      <i className={fillToFull ? "is-fill-to-full" : undefined} style={style} />
    </div>
  );
}

export function JobStageBar({ timing, className }: { timing: JobTimingSegments; className: string }) {
  const { w, p, b, a, overheadMs, denom } = timing;
  const pct = (v: number) => `${((v / denom) * 100).toFixed(2)}%`;
  return (
    <div className={className} aria-label="四阶段耗时构成">
      {w > 0 && <i className="g-w" style={{ width: pct(w) }} />}
      {p > 0 && <i className="g-p" style={{ width: pct(p) }} />}
      {b > 0 && <i className="g-b" style={{ width: pct(b) }} />}
      {a > 0 && <i className="g-a" style={{ width: pct(a) }} />}
      {overheadMs > 0 && <i className="g-o" style={{ width: pct(overheadMs) }} />}
    </div>
  );
}

const MODEL_FAMILY_RULES: ReadonlyArray<[ModelFamily, RegExp]> = [
  ["claude", /claude|anthropic|sonnet|opus|haiku/],
  ["gemini", /gemini|google|gemma/],
  ["deepseek", /deepseek/],
  ["kimi", /kimi|moonshot/],
  ["qwen", /qwen|qwq|tongyi/],
  ["glm", /glm|zhipu|chatglm/],
  ["minimax", /minimax|abab/],
  ["openai", /gpt|openai|codex|(?:^|\/)o[1-9](?:[-_]|$)|\/o[134]/],
];

export function inferModelFamily(model?: string | null): ModelFamily {
  const m = (model || "").trim().toLowerCase();
  if (!m) return "external";
  return MODEL_FAMILY_RULES.find(([, re]) => re.test(m))?.[0] ?? "external";
}

export function formatModelShort(model?: string | null, reasoningEffort?: string | null): string {
  const raw = (model || "").trim();
  if (!raw) return "外部工作区";
  const slashIdx = raw.lastIndexOf("/");
  const base = slashIdx >= 0 ? raw.slice(slashIdx + 1) : raw;
  const eff = (reasoningEffort || "").trim();
  return eff && eff.toLowerCase() !== "off" ? `${base} · ${eff}` : base;
}

export function resolveExecutionBandTone(job: Pick<OpsJobRow, "kind" | "state" | "phase" | "activeStepLabel">): DispatchTone {
  const js = job.state.toLowerCase();
  if (js === "queued" || js === "dispatching") return "muted";
  const ph = (job.phase || "").toLowerCase();
  const label = job.activeStepLabel || "";
  if (ph === "axiom_audit" || label.includes("公理") || label.includes("审计")) return "jade";
  if (ph === "full_build" || label.includes("主库") || label.includes("完整构建")) return "ochre";
  if (ph === "seeding" || label.includes("缓存") || label.includes("种子")) return "plum";
  if (ph === "syncing" || ph === "source_check" || label.includes("同步源码") || label.includes("安全检查")) return "sage";
  if (ph === "compiling" || label.includes("编译") || label.includes("验证")) return "celadon";
  const kind = job.kind.toUpperCase();
  return ACCEPTANCE_JOB_KINDS.has(kind) ? "ochre" : SPLIT_JOB_KINDS.has(kind) ? "plum" : "celadon";
}

export function resolveDispatchCardStatus(
  claimState: string,
  activeJob?: Pick<OpsJobRow, "kind" | "state" | "phase"> | null,
  progress?: { label: string; pct: number | null; countText?: string } | null
): DispatchCardStatusMeta {
  const cs = claimState.toLowerCase();
  if (activeJob) {
    const js = activeJob.state.toLowerCase();
    const kind = activeJob.kind.toUpperCase();
    const isFormal = ACCEPTANCE_JOB_KINDS.has(kind);
    const isSplitLike = SPLIT_JOB_KINDS.has(kind);
    const isQueued = js === "queued" || js === "dispatching";
    const pct = isQueued ? null : (progress?.pct ?? null);
    const stageLabel = progress?.label || jobDisplayStateLabel(js, kind, activeJob.phase);
    const stageSummary = progress?.countText ? `${stageLabel} · ${progress.countText}` : stageLabel;
    const tone: DispatchTone = isFormal ? "ochre" : isSplitLike ? "plum" : isQueued ? "muted" : "celadon";
    return { label: sessionStatusLabel(cs, kind, js), tone, ringMode: isQueued ? "queued" : pct != null ? "progress" : "active", pct, stageSummary };
  }
  if (cs === "completed") return { label: "已完成", tone: "jade", ringMode: "active", pct: null, stageSummary: null };
  if (cs === "aborted") return { label: "已中止", tone: "muted", ringMode: "queued", pct: null, stageSummary: null };
  return { label: sessionStatusLabel(cs, undefined, undefined), tone: "jade", ringMode: "active", pct: null, stageSummary: null };
}

const MODEL_ICON_BODY: Record<ModelFamily, import("react").ReactNode> = {
  claude: <path d="M8 1.8v12.4M1.8 8h12.4M3.6 3.6l8.8 8.8M12.4 3.6l-8.8 8.8" />,
  openai: <><polygon points="8,1.7 13.5,4.9 13.5,11.1 8,14.3 2.5,11.1 2.5,4.9" /><circle cx="8" cy="8" r="2.2" /></>,
  gemini: <path d="M8 1.6C8.45 5.45 10.55 7.55 14.4 8C10.55 8.45 8.45 10.55 8 14.4C7.55 10.55 5.45 8.45 1.6 8C5.45 7.55 7.55 5.45 8 1.6Z" />,
  deepseek: <><path d="M2.2 10.2C4.1 6.2 7.2 4.1 11.4 4.1C12.3 4.1 13.1 4.25 13.8 4.5C12.6 8.3 9.7 11.6 5.4 11.9C4.1 12 2.9 11.4 2.2 10.2Z" /><circle cx="10.2" cy="7.2" r="0.8" fill="currentColor" stroke="none" /></>,
  kimi: <path d="M11.8 2.6A6 6 0 1 0 13.4 11A4.8 4.8 0 0 1 11.8 2.6Z" />,
  qwen: <><polygon points="8,1.8 13.6,8 8,14.2 2.4,8" /><circle cx="8" cy="8" r="1.7" /></>,
  glm: <><polygon points="8,2 13.5,12.8 2.5,12.8" /><path d="M5.4 9.2h5.2" /></>,
  minimax: <path d="M2 10.5C3.5 5.5 5.5 5.5 6.8 8.2C8 10.6 9.5 4.2 11 7.6C12 9.8 13 10.2 14 6" />,
  external: <><rect x="2" y="3" width="12" height="10" rx="2" /><path d="M5 7l2 1.5L5 10M8.6 10h2.4" /></>,
};

export function ModelBrandIcon({ model, size = 12 }: { model?: string | null; size?: number }) {
  const family = inferModelFamily(model);
  return (
    <svg width={size} height={size} viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.35} strokeLinecap="round" strokeLinejoin="round" aria-hidden={true}>
      {MODEL_ICON_BODY[family]}
    </svg>
  );
}

export function CardStatusRing({ mode, pct, size = 14 }: { mode: StatusRingMode; pct?: number | null; size?: number }) {
  const isProg = mode === "progress" && pct != null;
  const r = 5.2, c = 2 * Math.PI * r;
  return (
    <svg width={size} height={size} viewBox="0 0 14 14" aria-hidden="true" className="dc-status-ring">
      {isProg ? (
        <>
          <circle cx="7" cy="7" r={r} fill="none" stroke="currentColor" strokeOpacity={0.22} strokeWidth={1.5} />
          <circle cx="7" cy="7" r={r} fill="none" stroke="currentColor" strokeWidth={1.6} strokeLinecap="round" strokeDasharray={c.toFixed(2)} strokeDashoffset={(c * (1 - Math.max(0, Math.min(100, pct)) / 100)).toFixed(2)} transform="rotate(-90 7 7)" />
        </>
      ) : mode === "queued" ? (
        <circle cx="7" cy="7" r={4.9} fill="none" stroke="currentColor" strokeWidth={1.35} strokeDasharray="2.4 2.2" />
      ) : (
        <>
          <circle className="dc-ring-breathe" cx="7" cy="7" r={r} fill="none" stroke="currentColor" strokeWidth={1.15} />
          <circle cx="7" cy="7" r={2.15} fill="currentColor" />
        </>
      )}
    </svg>
  );
}

const CARD_KIND_GLYPH: Record<CardKind, import("react").ReactNode> = {
  TERMINAL: <><polygon points="6,1.2 10.6,6 6,10.8 1.4,6" /><circle cx="6" cy="6" r="1.4" fill="currentColor" stroke="none" /></>,
  MILESTONE: <polygon points="6,1.5 10.4,4.2 10.4,7.8 6,10.5 1.6,7.8 1.6,4.2" />,
  SPEC: <rect x="2" y="2" width="8" height="8" rx="1.5" />,
  GENESIS: <><circle cx="6" cy="6" r="4" /><circle cx="6" cy="6" r="1.2" fill="currentColor" stroke="none" /></>,
  MAINTENANCE: <path d="M6 1.6L10.4 9.8H1.6Z" strokeLinejoin="round" />,
  PROOF: <circle cx="6" cy="6" r="3.4" />,
};

export function CardKindGlyph({ kind }: { kind: CardKind }) {
  return (
    <svg width={10} height={10} viewBox="0 0 12 12" fill="none" stroke="currentColor" strokeWidth={1.25} aria-hidden={true} style={{ flexShrink: 0 }}>
      {CARD_KIND_GLYPH[kind] ?? CARD_KIND_GLYPH.PROOF}
    </svg>
  );
}

const EXIT_OVERLAY_D: Record<ExitOutcome, string> = { succeeded: "M17 28.5L24.5 36L39.5 20", failed: "M20 20L36 36M36 20L20 36", cancelled: "M19 28H37" };

const BAND_COMPLETE_D: Record<ExitOutcome, string> = { succeeded: "M4 10.5l4 4 8-8.5", failed: "M5.5 5.5l9 9M14.5 5.5l-9 9", cancelled: "M5 10h10" };

export function CardExitOverlay({ outcome, compact = false }: { outcome: ExitOutcome; compact?: boolean }) {
  const iconSize = compact ? 52 : 66;
  return (
    <div className={`dc-exit-overlay is-${outcome}${compact ? " is-compact" : ""}`} aria-hidden="true">
      <svg width={iconSize} height={iconSize} viewBox="0 0 56 56" fill="none">
        <circle className="dc-exit-ring" cx="28" cy="28" r="22" />
        <path className="dc-exit-stroke" d={EXIT_OVERLAY_D[outcome]} />
      </svg>
    </div>
  );
}

export function BandCompleteOverlay({ outcome, label, elapsedText }: { outcome: ExitOutcome; label: string; elapsedText?: string | null }) {
  return (
    <div className={`dc-band-complete-ov is-${outcome}`} aria-hidden="true">
      <svg width="14" height="14" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="2.4" strokeLinecap="round" strokeLinejoin="round">
        <path className="dc-band-stroke" d={BAND_COMPLETE_D[outcome]} />
      </svg>
      <span className="vlm-trunc">{label}{elapsedText ? ` · ${elapsedText}` : ""}</span>
    </div>
  );
}
