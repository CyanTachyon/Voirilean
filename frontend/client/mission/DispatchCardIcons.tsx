import { jobDisplayStateLabel, sessionStatusLabel } from "../domain";
import type { CardKind, OpsJobRow } from "../schema";

export type ModelFamily =
  | "claude"
  | "openai"
  | "gemini"
  | "deepseek"
  | "kimi"
  | "qwen"
  | "glm"
  | "minimax"
  | "external";

export const MODEL_FAMILY_LABELS: Record<ModelFamily, string> = {
  claude: "Claude",
  openai: "OpenAI",
  gemini: "Gemini",
  deepseek: "DeepSeek",
  kimi: "Kimi",
  qwen: "Qwen",
  glm: "GLM",
  minimax: "MiniMax",
  external: "外部 CLI",
};

export type DispatchTone = "ochre" | "celadon" | "jade" | "plum" | "sage" | "cinnabar" | "muted";
export type StatusRingMode = "progress" | "queued" | "active";

export interface DispatchCardStatusMeta {
  label: string;
  tone: DispatchTone;
  ringMode: StatusRingMode;
  pct: number | null;
  stageSummary: string | null;
}

const FORMAL_ACCEPT_KINDS = new Set(["ACCEPTANCE", "TERMINAL_TYPECHECK"]);
const SPLIT_LIKE_KINDS = new Set(["SPLIT_TYPECHECK", "REFUTATION_CHECK"]);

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

export function inferModelFamily(model?: string | null): ModelFamily {
  const m = (model || "").trim().toLowerCase();
  if (!m) return "external";
  if (m.includes("claude") || m.includes("anthropic") || m.includes("sonnet") || m.includes("opus") || m.includes("haiku")) {
    return "claude";
  }
  if (m.includes("gemini") || m.includes("google") || m.includes("gemma")) {
    return "gemini";
  }
  if (m.includes("deepseek")) {
    return "deepseek";
  }
  if (m.includes("kimi") || m.includes("moonshot")) {
    return "kimi";
  }
  if (m.includes("qwen") || m.includes("qwq") || m.includes("tongyi")) {
    return "qwen";
  }
  if (m.includes("glm") || m.includes("zhipu") || m.includes("chatglm")) {
    return "glm";
  }
  if (m.includes("minimax") || m.includes("abab")) {
    return "minimax";
  }
  if (
    m.includes("gpt") ||
    m.includes("openai") ||
    m.includes("codex") ||
    /^o[1-9](?:[-_]|$)/.test(m) ||
    m.includes("/o1") ||
    m.includes("/o3") ||
    m.includes("/o4")
  ) {
    return "openai";
  }
  return "external";
}

export function formatModelShort(model?: string | null, reasoningEffort?: string | null): string {
  const raw = (model || "").trim();
  if (!raw) return "外部工作区";
  const slashIdx = raw.lastIndexOf("/");
  const base = slashIdx >= 0 ? raw.slice(slashIdx + 1) : raw;
  const eff = (reasoningEffort || "").trim();
  return eff && eff.toLowerCase() !== "off" ? `${base} · ${eff}` : base;
}

export function resolveExecutionBandTone(
  job: Pick<OpsJobRow, "kind" | "state" | "phase" | "activeStepLabel">,
): DispatchTone {
  const js = job.state.toLowerCase();
  if (js === "queued" || js === "dispatching") return "muted";

  const ph = (job.phase || "").toLowerCase();
  const label = job.activeStepLabel || "";

  if (ph === "axiom_audit" || label.includes("公理") || label.includes("审计")) return "jade";
  if (ph === "full_build" || label.includes("主库") || label.includes("完整构建")) return "ochre";
  if (ph === "seeding" || label.includes("缓存") || label.includes("种子")) return "plum";
  if (ph === "syncing" || ph === "source_check" || label.includes("同步源码") || label.includes("安全检查")) {
    return "sage";
  }
  if (ph === "compiling" || label.includes("编译") || label.includes("验证")) return "celadon";

  const kind = job.kind.toUpperCase();
  if (FORMAL_ACCEPT_KINDS.has(kind)) return "ochre";
  if (SPLIT_LIKE_KINDS.has(kind)) return "plum";
  return "celadon";
}

export function resolveDispatchCardStatus(
  claimState: string,
  activeJob?: Pick<OpsJobRow, "kind" | "state" | "phase"> | null,
  progress?: { label: string; pct: number | null; countText?: string } | null,
): DispatchCardStatusMeta {
  const cs = claimState.toLowerCase();
  if (activeJob) {
    const js = activeJob.state.toLowerCase();
    const kind = activeJob.kind.toUpperCase();
    const isFormal = FORMAL_ACCEPT_KINDS.has(kind);
    const isSplitLike = SPLIT_LIKE_KINDS.has(kind);
    const isQueued = js === "queued" || js === "dispatching";
    const pct = isQueued ? null : (progress?.pct ?? null);
    const stageLabel = progress?.label || jobDisplayStateLabel(js, kind, activeJob.phase);
    const stageSummary = progress?.countText ? `${stageLabel} · ${progress.countText}` : stageLabel;

    if (isQueued) {
      return {
        label: sessionStatusLabel(cs, kind, js),
        tone: isFormal ? "ochre" : isSplitLike ? "plum" : "muted",
        ringMode: "queued",
        pct: null,
        stageSummary,
      };
    }

    if (isFormal) {
      return {
        label: sessionStatusLabel(cs, kind, js),
        tone: "ochre",
        ringMode: pct != null ? "progress" : "active",
        pct,
        stageSummary,
      };
    }

    if (isSplitLike) {
      return {
        label: sessionStatusLabel(cs, kind, js),
        tone: "plum",
        ringMode: pct != null ? "progress" : "active",
        pct,
        stageSummary,
      };
    }

    return {
      label: sessionStatusLabel(cs, kind, js),
      tone: "celadon",
      ringMode: pct != null ? "progress" : "active",
      pct,
      stageSummary,
    };
  }

  if (cs === "completed") {
    return { label: "已完成", tone: "jade", ringMode: "active", pct: null, stageSummary: null };
  }
  if (cs === "aborted") {
    return { label: "已中止", tone: "muted", ringMode: "queued", pct: null, stageSummary: null };
  }
  return {
    label: sessionStatusLabel(cs, undefined, undefined),
    tone: "jade",
    ringMode: "active",
    pct: null,
    stageSummary: null,
  };
}

export function ModelBrandIcon({ model, size = 12 }: { model?: string | null; size?: number }) {
  const family = inferModelFamily(model);
  const common = {
    width: size,
    height: size,
    viewBox: "0 0 16 16",
    fill: "none",
    stroke: "currentColor",
    strokeWidth: 1.35,
    strokeLinecap: "round" as const,
    strokeLinejoin: "round" as const,
    "aria-hidden": true,
  };
  switch (family) {
    case "claude":
      return (
        <svg {...common}>
          <path d="M8 1.8v12.4M1.8 8h12.4M3.6 3.6l8.8 8.8M12.4 3.6l-8.8 8.8" />
        </svg>
      );
    case "openai":
      return (
        <svg {...common}>
          <polygon points="8,1.7 13.5,4.9 13.5,11.1 8,14.3 2.5,11.1 2.5,4.9" />
          <circle cx="8" cy="8" r="2.2" />
        </svg>
      );
    case "gemini":
      return (
        <svg {...common}>
          <path d="M8 1.6C8.45 5.45 10.55 7.55 14.4 8C10.55 8.45 8.45 10.55 8 14.4C7.55 10.55 5.45 8.45 1.6 8C5.45 7.55 7.55 5.45 8 1.6Z" />
        </svg>
      );
    case "deepseek":
      return (
        <svg {...common}>
          <path d="M2.2 10.2C4.1 6.2 7.2 4.1 11.4 4.1C12.3 4.1 13.1 4.25 13.8 4.5C12.6 8.3 9.7 11.6 5.4 11.9C4.1 12 2.9 11.4 2.2 10.2Z" />
          <circle cx="10.2" cy="7.2" r="0.8" fill="currentColor" stroke="none" />
        </svg>
      );
    case "kimi":
      return (
        <svg {...common}>
          <path d="M11.8 2.6A6 6 0 1 0 13.4 11A4.8 4.8 0 0 1 11.8 2.6Z" />
        </svg>
      );
    case "qwen":
      return (
        <svg {...common}>
          <polygon points="8,1.8 13.6,8 8,14.2 2.4,8" />
          <circle cx="8" cy="8" r="1.7" />
        </svg>
      );
    case "glm":
      return (
        <svg {...common}>
          <polygon points="8,2 13.5,12.8 2.5,12.8" />
          <path d="M5.4 9.2h5.2" />
        </svg>
      );
    case "minimax":
      return (
        <svg {...common}>
          <path d="M2 10.5C3.5 5.5 5.5 5.5 6.8 8.2C8 10.6 9.5 4.2 11 7.6C12 9.8 13 10.2 14 6" />
        </svg>
      );
    case "external":
    default:
      return (
        <svg {...common}>
          <rect x="2" y="3" width="12" height="10" rx="2" />
          <path d="M5 7l2 1.5L5 10M8.6 10h2.4" />
        </svg>
      );
  }
}

export function CardStatusRing({
  mode,
  pct,
  size = 14,
}: {
  mode: StatusRingMode;
  pct?: number | null;
  size?: number;
}) {
  if (mode === "progress" && pct != null) {
    const clamped = Math.max(0, Math.min(100, pct));
    const r = 5.2;
    const c = 2 * Math.PI * r;
    const off = c * (1 - clamped / 100);
    return (
      <svg width={size} height={size} viewBox="0 0 14 14" aria-hidden="true" className="dc-status-ring">
        <circle cx="7" cy="7" r={r} fill="none" stroke="currentColor" strokeOpacity={0.22} strokeWidth={1.5} />
        <circle
          cx="7"
          cy="7"
          r={r}
          fill="none"
          stroke="currentColor"
          strokeWidth={1.6}
          strokeLinecap="round"
          strokeDasharray={c.toFixed(2)}
          strokeDashoffset={off.toFixed(2)}
          transform="rotate(-90 7 7)"
        />
      </svg>
    );
  }
  if (mode === "queued") {
    return (
      <svg width={size} height={size} viewBox="0 0 14 14" aria-hidden="true" className="dc-status-ring">
        <circle cx="7" cy="7" r={4.9} fill="none" stroke="currentColor" strokeWidth={1.35} strokeDasharray="2.4 2.2" />
      </svg>
    );
  }
  return (
    <svg width={size} height={size} viewBox="0 0 14 14" aria-hidden="true" className="dc-status-ring">
      <circle className="dc-ring-breathe" cx="7" cy="7" r={5.2} fill="none" stroke="currentColor" strokeWidth={1.15} />
      <circle cx="7" cy="7" r={2.15} fill="currentColor" />
    </svg>
  );
}

export function CardKindGlyph({ kind }: { kind: CardKind }) {
  const common = {
    width: 10,
    height: 10,
    viewBox: "0 0 12 12",
    fill: "none",
    stroke: "currentColor",
    strokeWidth: 1.25,
    "aria-hidden": true,
    style: { flexShrink: 0 },
  };
  switch (kind) {
    case "TERMINAL":
      return (
        <svg {...common}>
          <polygon points="6,1.2 10.6,6 6,10.8 1.4,6" />
          <circle cx="6" cy="6" r="1.4" fill="currentColor" stroke="none" />
        </svg>
      );
    case "MILESTONE":
      return (
        <svg {...common}>
          <polygon points="6,1.5 10.4,4.2 10.4,7.8 6,10.5 1.6,7.8 1.6,4.2" />
        </svg>
      );
    case "SPEC":
      return (
        <svg {...common}>
          <rect x="2" y="2" width="8" height="8" rx="1.5" />
        </svg>
      );
    case "GENESIS":
      return (
        <svg {...common}>
          <circle cx="6" cy="6" r="4" />
          <circle cx="6" cy="6" r="1.2" fill="currentColor" stroke="none" />
        </svg>
      );
    case "MAINTENANCE":
      return (
        <svg {...common}>
          <path d="M6 1.6L10.4 9.8H1.6Z" strokeLinejoin="round" />
        </svg>
      );
    case "PROOF":
    default:
      return (
        <svg {...common}>
          <circle cx="6" cy="6" r="3.4" />
        </svg>
      );
  }
}
