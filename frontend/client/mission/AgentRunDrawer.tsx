import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent, type KeyboardEvent } from "react";
import DOMPurify from "dompurify";
import { ArrowUp, Bot, Brain, Check, ChevronDown, ChevronRight, Eye, Play, Square, XCircle } from "lucide-react";
import { apiFetch, isAbortError, readStorage, writeStorage } from "../api";
import { isProjectAdmin } from "../domain";
import { clockTimeMs, errorMessage, formatSandboxMemMb, formatTokens, liveDuration } from "../format";
import { VlCheckbox, VlSelect } from "../FormControls";
import { useDismissibleLayer, useKeyedAction, useNowSec } from "../hooks";
import { renderMarkdownMath, sanitizeReadingHtml } from "../math";
import { Modal } from "../Modal";
import type {
  AgentRunEventDto, AgentRunEventsSlice, AgentRunStepSseEvent,
  AgentRunSummary, AgentSandboxNodeView, CatalogProviderView, ProjectSummary, UserLlmProfileView, UserProfile,
} from "../schema";
import { SlideOverDrawer } from "../SlideOverDrawer";
import { useSseEvents } from "../useSseEvents";
import "./agentRun.css";

const RUN_EVENTS = ["agent_runs_changed"] as const;
const RESUME_WATCH_EVENTS = ["agent_runs_changed", "project_changed", "jobs_changed"] as const;
const LAUNCH_PREFS_KEY = "vl:agentLaunchPrefs";
const FALLBACK_THINKING_LEVELS = ["off", "low", "medium", "high", "xhigh", "max"];
const PAGE_EVENTS_LIMIT = 80;
const CUSTOM_MODEL_VALUE = "__custom__";
const AUTO_MAINTENANCE_PROMPT =
  "如遇问题，并且问题可以通过发布维护卡解决，则自行发布维护卡，无需确认。发布后放弃当前领取的卡片。";
const CTX_RING_R = 7.5;
const CTX_RING_CIRC = 2 * Math.PI * CTX_RING_R;

type LaunchPrefMap = Record<string, { model: string; reasoningEffort: string }>;

const ROUND_OUTCOME_META: Record<string, { label: string; tone: string; dotColor: string }> = {
  RUNNING: { label: "运行中", tone: "info", dotColor: "var(--dot-active)" },
  INTERRUPTED: { label: "已中断", tone: "warn", dotColor: "var(--dot-pending)" },
  COMPLETED: { label: "完成", tone: "ok", dotColor: "var(--dot-completed)" },
  SPLIT: { label: "已拆卡", tone: "ok", dotColor: "var(--dot-completed)" },
  REFUTED: { label: "已证伪", tone: "ok", dotColor: "var(--dot-completed)" },
  INVALID_STATEMENT: { label: "命题错误", tone: "warn", dotColor: "var(--dot-pending)" },
  TOO_HARD: { label: "太难放弃", tone: "muted", dotColor: "var(--dot-blocked)" },
  GIVEN_UP: { label: "已放弃", tone: "muted", dotColor: "var(--dot-blocked)" },
  STOPPED: { label: "已停止", tone: "muted", dotColor: "var(--dot-blocked)" },
  FAILED: { label: "失败", tone: "danger", dotColor: "var(--dot-error)" },
};

const AGENT_STATUS_META: Record<AgentRunSummary["status"], { label: string; cls: string }> = {
  RUNNING: { label: "运行中", cls: "vl-badge tone-info" },
  WAITING: { label: "等待新卡", cls: "vl-badge tone-warn" },
  STARTING: { label: "启动中", cls: "vl-badge tone-warn" },
  QUEUED: { label: "启动中", cls: "vl-badge tone-warn" },
  COMPLETED: { label: "已完成", cls: "vl-badge tone-ok" },
  STOPPED: { label: "已停止", cls: "vl-badge tone-muted" },
  FAILED: { label: "失败", cls: "vl-badge tone-danger" },
};

const ROUND_TONE_TO_MINERAL: Record<string, string> = {
  ok: "vlm-tone-jade",
  info: "vlm-tone-celadon",
  warn: "vlm-tone-ochre",
  danger: "vlm-tone-cinnabar",
  muted: "vlm-tone-muted",
};

const AGENT_STATUS_TONE: Record<AgentRunSummary["status"], string> = {
  RUNNING: "is-celadon",
  WAITING: "is-ochre",
  STARTING: "is-ochre",
  QUEUED: "is-ochre",
  COMPLETED: "is-jade",
  STOPPED: "is-muted",
  FAILED: "is-cinnabar",
};

export const isAgentRunActive = (s: AgentRunSummary["status"]): boolean =>
  s === "QUEUED" || s === "STARTING" || s === "RUNNING" || s === "WAITING";

export const roundOutcomeMeta = (status: string): { label: string; tone: string; dotColor: string } =>
  ROUND_OUTCOME_META[status] || { label: status, tone: "muted", dotColor: "var(--dot-blocked)" };

export const agentStatusBadge = (status: AgentRunSummary["status"]) => AGENT_STATUS_META[status];

export function formatAgentStopReason(reason: string | null | undefined): string {
  if (!reason) return "";
  const r = reason.trim();
  const low = r.toLowerCase();
  if (low === "completed") return "已完成";
  if (low === "server_restarted") return "服务端重启导致运行中断";
  if (low === "user_stopped" || low === "stopped_by_user") return "已手动停止";
  if (low === "consecutive_tool_errors_limit") return "工具连续报错达到上限";
  if (low === "max_steps_reached" || low === "step_limit_reached") return "已达最大步数上限";
  if (low === "token_budget_exceeded" || low === "max_tokens_reached") return "已达 Token 预算上限";
  if (low === "timeout" || low === "max_duration_reached") return "已达最长运行时长上限";
  if (low === "no_cards_available" || low === "no_ready_cards") return "暂无可领取卡片";
  if (low.includes("unix domain path too long")) return "沙箱通信路径过长，启动失败";
  if (low.includes("llm_error") && low.includes("429")) return "模型接口触发限流 (429)，请稍后重试";
  if (low.includes("llm_error")) return "模型调用异常，请查看运行记录详情";
  return r;
}

export function applyAgentRunStep(prev: AgentRunSummary, ev: AgentRunStepSseEvent): AgentRunSummary {
  return {
    ...prev,
    status: ev.status, stepCount: ev.stepCount, cardsCompleted: ev.cardsCompleted,
    promptTokens: ev.promptTokens, completionTokens: ev.completionTokens, cachedTokens: ev.cachedTokens,
    cacheWriteTokens: ev.cacheWriteTokens, contextTokens: ev.contextTokens,
    currentSessionId: ev.currentSessionId !== undefined ? ev.currentSessionId : prev.currentSessionId,
    targetCardCode: ev.targetCardCode !== undefined ? ev.targetCardCode : prev.targetCardCode,
    workerNodeId: ev.workerNodeId !== undefined ? ev.workerNodeId : prev.workerNodeId,
    workerNodeName: ev.workerNodeName !== undefined ? ev.workerNodeName : prev.workerNodeName,
    elapsedMs: ev.elapsedMs !== undefined && ev.elapsedMs !== null ? ev.elapsedMs : prev.elapsedMs,
    startedAt: ev.startedAt !== undefined && ev.startedAt !== null ? ev.startedAt : prev.startedAt,
    stopReason: ev.stopReason !== undefined ? ev.stopReason : prev.stopReason,
    rounds: ev.rounds ?? prev.rounds,
  };
}

export function totalRunTokens(r?: Pick<AgentRunSummary, "promptTokens" | "completionTokens" | "cachedTokens" | "cacheWriteTokens"> | null): number {
  return r ? (r.promptTokens || 0) + (r.completionTokens || 0) + (r.cachedTokens || 0) + (r.cacheWriteTokens || 0) : 0;
}

export function agentRunElapsedSec(run: Pick<AgentRunSummary, "status" | "startedAt" | "finishedAt" | "createdAt" | "elapsedMs">, nowSec: number): number | null {
  const baseSec = Math.max(0, Math.round((run.elapsedMs || 0) / 1000));
  const startMs = Date.parse(run.startedAt || run.createdAt);
  if (isAgentRunActive(run.status)) {
    const segSec = Number.isFinite(startMs) ? Math.max(0, Math.floor(nowSec - startMs / 1000)) : 0;
    return baseSec + segSec;
  }
  if (baseSec > 0) return baseSec;
  if (!Number.isFinite(startMs)) return null;
  const endMs = run.finishedAt ? Date.parse(run.finishedAt) : NaN;
  return Number.isFinite(endMs) ? Math.max(0, Math.round((endMs - startMs) / 1000)) : null;
}

const fmtCpu = (n: number) => (Number.isInteger(n) ? String(n) : String(+n.toFixed(2)));
const fmtEventTs = clockTimeMs;
const fmtMem = formatSandboxMemMb;
const fmtRange = (min: number, max: number, fmt: (v: number) => string) => (min === max ? fmt(min) : `${fmt(min)}–${fmt(max)}`);

export type DurationUnit = "m" | "h" | "d";
const DURATION_UNIT_FACTOR: Record<DurationUnit, number> = { m: 1, h: 60, d: 1440 };
const DURATION_UNIT_OPTIONS: Array<{ value: DurationUnit; label: string }> = [
  { value: "m", label: "分钟" },
  { value: "h", label: "小时" },
  { value: "d", label: "天" },
];

export function durationInputToMinutes(raw: string, unit: DurationUnit): { minutes: number | null; error?: string } {
  const s = raw.trim();
  if (!s) return { minutes: null };
  if (unit === "m" && !/^\d+$/.test(s)) return { minutes: null, error: "总时长上限选择分钟时仅允许输入正整数" };
  const val = Number(s);
  if (!Number.isFinite(val) || val <= 0) return { minutes: null, error: "总时长上限必须大于 0" };
  const minutes = Math.round(val * DURATION_UNIT_FACTOR[unit]);
  if (minutes < 1) return { minutes: null, error: "总时长上限换算后不能少于 1 分钟" };
  return { minutes };
}
const isSandboxSelectable = (s: AgentSandboxNodeView) => s.backend === "DOCKER" && s.imageReady && s.freeSlots > 0;
const readLaunchPrefs = (): LaunchPrefMap => { try { return JSON.parse(readStorage(LAUNCH_PREFS_KEY) || "{}") as LaunchPrefMap; } catch { return {}; } };
const levelsFor = (cat: CatalogProviderView | null | undefined, modelId: string) =>
  cat?.models.find(m => m.id === modelId.trim())?.thinkingLevels ?? FALLBACK_THINKING_LEVELS;

function AgentMarkdownBody({ text }: { text: string }) {
  const html = useMemo(() => sanitizeReadingHtml(renderMarkdownMath(text).html, DOMPurify), [text]);
  return <div className="ar-msg-assistant-body" dangerouslySetInnerHTML={{ __html: html }} />;
}

function TokenBreakdownBody({ run, includeContext }: { run: AgentRunSummary; includeContext: boolean }) {
  const inputTok = run.promptTokens || 0, cacheRead = run.cachedTokens || 0, cacheWrite = run.cacheWriteTokens || 0, outputTok = run.completionTokens || 0;
  const totalTok = totalRunTokens(run);
  const totalInput = inputTok + cacheRead + cacheWrite;
  const hitPct = totalInput > 0 ? ((cacheRead / totalInput) * 100).toFixed(1) : "0.0";
  const ctxTok = run.contextTokens || 0;
  const ctxWin = run.contextWindow && run.contextWindow > 0 ? run.contextWindow : null;
  const ctxPct = ctxWin ? Math.min(100, (ctxTok / ctxWin) * 100) : null;
  const budgetPct = run.maxTotalTokens > 0 ? Math.min(100, (totalTok / run.maxTotalTokens) * 100) : null;
  const barTone = (pct: number) => (pct >= 85 ? "tone-danger" : pct >= 65 ? "tone-warn" : "");

  return (
    <div className="agent-token-popover-body">
      {includeContext && (
        <div className="agent-token-section">
          <div className="agent-token-head">
            <span>当前上下文</span>
            <strong className="mono">{ctxWin ? `${formatTokens(ctxTok)} / ${formatTokens(ctxWin)} (${ctxPct!.toFixed(1)}%)` : `${formatTokens(ctxTok)}（窗口未知）`}</strong>
          </div>
          {ctxPct != null && <div className="agent-token-bar"><span className={barTone(ctxPct)} style={{ width: `${ctxPct.toFixed(1)}%` }} /></div>}
        </div>
      )}
      <div className="agent-token-grid">
        <span>总消耗（含缓存）</span><strong className="mono">{totalTok.toLocaleString()}</strong>
        <span>输入（未命中缓存）</span><span className="mono">{inputTok.toLocaleString()}</span>
        <span>缓存读取</span><span className="mono">{cacheRead.toLocaleString()}</span>
        {cacheWrite > 0 && <><span>缓存写入</span><span className="mono">{cacheWrite.toLocaleString()}</span></>}
        <span>输出（含推理）</span><span className="mono">{outputTok.toLocaleString()}</span>
        <span>缓存命中率</span><strong className="mono">{hitPct}%</strong>
      </div>
      {budgetPct != null && (
        <div className="agent-token-section">
          <div className="agent-token-head">
            <span>预算用量</span>
            <span className="mono">{formatTokens(totalTok)} / {formatTokens(run.maxTotalTokens)} ({budgetPct.toFixed(1)}%)</span>
          </div>
          <div className="agent-token-bar"><span className={barTone(budgetPct)} style={{ width: `${budgetPct.toFixed(1)}%` }} /></div>
        </div>
      )}
    </div>
  );
}

export interface ResumeAgentTarget {
  projectId: string;
  cardCode: string;
  resumeSessionId: string;
  profileId?: string;
  model?: string;
  reasoningEffort?: string;
  workerNodeId?: string;
  autoGiveUpOnFailure?: boolean;
  maxSteps?: number;
  maxTotalTokens?: number;
}

export function StartAgentModal({
  open, user = null, projects, initialProjectId, initialCardCode, resumeTarget = null, onClose, onStarted, onOpenAgentProfiles,
}: {
  open: boolean; user?: UserProfile | null; projects: ProjectSummary[]; initialProjectId?: string | null; initialCardCode?: string | null;
  resumeTarget?: ResumeAgentTarget | null;
  onClose: () => void; onStarted: (run: AgentRunSummary) => void; onOpenAgentProfiles: () => void;
}) {
  const isResume = Boolean(resumeTarget);
  const [profiles, setProfiles] = useState<UserLlmProfileView[]>([]);
  const [providers, setProviders] = useState<CatalogProviderView[]>([]);
  const [sandboxes, setSandboxes] = useState<AgentSandboxNodeView[]>([]);
  const [loading, setLoading] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [customModelMode, setCustomModelMode] = useState(false);
  const [nodePickerOpen, setNodePickerOpen] = useState(false);
  const [budgetOpen, setBudgetOpen] = useState(false);
  const [error, setError] = useState("");
  const activeProjects = useMemo(() => projects.filter(p => p.status !== "ARCHIVED"), [projects]);
  const [form, setForm] = useState({
    targeted: Boolean(initialCardCode),
    projectId: initialCardCode ? (initialProjectId || "") : "",
    cardCode: initialCardCode || "", profileId: "", model: "", reasoningEffort: "", workerNodeId: "",
    waitWhenIdle: true, autoGiveUpOnFailure: true, autoMaintenance: false, maxCards: "10", maxSteps: "0", maxTokensM: "0",
    maxDurationValue: "6", maxDurationUnit: "h" as DurationUnit, extraInstruction: "",
  });
  const canAutoMaintenance = isProjectAdmin(user, form.projectId);

  const pickProfileDefaults = useCallback((
    pid: string, pList: UserLlmProfileView[], catList: CatalogProviderView[],
    override?: { model?: string; reasoningEffort?: string },
  ) => {
    const cat = catList.find(c => c.id === pList.find(x => x.id === pid)?.provider);
    const saved = readLaunchPrefs()[pid];
    const model = override?.model || saved?.model || cat?.defaultModelId || cat?.models[0]?.id || "";
    const levels = levelsFor(cat, model);
    const wantEffort = override?.model ? override.reasoningEffort : saved?.reasoningEffort;
    const effort = wantEffort && levels.includes(wantEffort) ? wantEffort : (!override?.model && levels.includes("medium") ? "medium" : "");
    setCustomModelMode(Boolean(cat && cat.models.length > 0 && model && !cat.models.some(m => m.id === model)));
    return { profileId: pid, model, reasoningEffort: effort };
  }, []);

  useEffect(() => {
    if (!open) return;
    const nextTargeted = Boolean(resumeTarget || initialCardCode);
    const nextProject = resumeTarget
      ? resumeTarget.projectId
      : nextTargeted ? (initialProjectId || activeProjects[0]?.id || "") : (initialProjectId || "");
    setForm(f => ({
      ...f,
      targeted: nextTargeted,
      projectId: nextProject,
      cardCode: resumeTarget ? resumeTarget.cardCode : (initialCardCode || ""),
      waitWhenIdle: true,
      autoGiveUpOnFailure: resumeTarget?.autoGiveUpOnFailure ?? true,
      autoMaintenance: false,
      maxCards: "10",
      maxSteps: resumeTarget?.maxSteps != null ? String(resumeTarget.maxSteps) : "0",
      maxTokensM: resumeTarget?.maxTotalTokens != null ? String(resumeTarget.maxTotalTokens > 0 ? +(resumeTarget.maxTotalTokens / 1e6).toFixed(2) : 0) : "0",
      maxDurationValue: "6",
      maxDurationUnit: "h",
      extraInstruction: "",
    }));
    setError(""); setLoading(true); setNodePickerOpen(false); setBudgetOpen(false);
    const ac = new AbortController();
    void Promise.all([
      apiFetch<UserLlmProfileView[]>("/api/agent/profiles", { signal: ac.signal }),
      apiFetch<CatalogProviderView[]>("/api/agent/providers", { signal: ac.signal }),
      apiFetch<AgentSandboxNodeView[]>("/api/agent/sandboxes", { signal: ac.signal }),
    ]).then(([pList, catList, sList]) => {
      if (ac.signal.aborted) return;
      const ps = pList || [], cs = catList || [], ss = sList || [];
      setProfiles(ps); setProviders(cs); setSandboxes(ss);
      setForm(f => {
        const preferredWorker = resumeTarget?.workerNodeId ?? f.workerNodeId;
        const workerNodeId = preferredWorker && ss.some(s => s.id === preferredWorker && isSandboxSelectable(s)) ? preferredWorker : "";
        if (!ps.length) return { ...f, workerNodeId };
        const hasResumeProfile = Boolean(resumeTarget?.profileId && ps.some(x => x.id === resumeTarget.profileId));
        const nextPid = hasResumeProfile ? resumeTarget!.profileId! : (ps.some(x => x.id === f.profileId) ? f.profileId : ps[0].id);
        return { ...f, workerNodeId, ...pickProfileDefaults(nextPid, ps, cs, hasResumeProfile ? resumeTarget! : undefined) };
      });
    }).catch(err => { if (!isAbortError(err, ac.signal)) setError(errorMessage(err)); })
      .finally(() => { if (!ac.signal.aborted) setLoading(false); });
    return () => ac.abort();
  }, [open, initialProjectId, initialCardCode, resumeTarget, activeProjects, pickProfileDefaults]);

  const selectedProvider = useMemo(() => providers.find(c => c.id === profiles.find(p => p.id === form.profileId)?.provider) || null, [providers, profiles, form.profileId]);
  const modelOptions = useMemo(() => selectedProvider?.models.map(m => ({
    value: m.id,
    label: m.id,
    meta: (m.reasoning || m.vision) ? (
      <>
        {m.reasoning && <span title="支持推理"><Brain size={13} aria-label="推理" /></span>}
        {m.vision && <span title="支持视觉"><Eye size={13} aria-label="视觉" /></span>}
      </>
    ) : undefined,
  })) || [], [selectedProvider]);
  const selectedModelInfo = useMemo(() => selectedProvider?.models.find(m => m.id === form.model.trim()) || null, [selectedProvider, form.model]);
  const supportedEfforts = useMemo(() => levelsFor(selectedProvider, form.model), [selectedProvider, form.model]);
  const projectOptions = useMemo(() => {
    const items = activeProjects.map(p => ({ value: p.id, label: `${p.id} · ${p.title}` }));
    return form.targeted ? items : [{ value: "", label: "全部项目（全局自动选卡）" }, ...items];
  }, [activeProjects, form.targeted]);

  const sortedSandboxes = useMemo(
    () => [...sandboxes].sort((a, b) => Number(isSandboxSelectable(b)) - Number(isSandboxSelectable(a)) || b.freeSlots - a.freeSlots || a.nodeName.localeCompare(b.nodeName)),
    [sandboxes],
  );
  const availSandboxes = useMemo(() => sortedSandboxes.filter(isSandboxSelectable), [sortedSandboxes]);
  const autoStats = useMemo(() => {
    if (!availSandboxes.length) return null;
    const cpus = availSandboxes.map(s => s.cpuCores), mems = availSandboxes.map(s => s.memoryMb), pids = availSandboxes.map(s => s.pidsLimit);
    return {
      count: availSandboxes.length,
      totalFree: availSandboxes.reduce((sum, s) => sum + s.freeSlots, 0),
      totalSlots: availSandboxes.reduce((sum, s) => sum + s.configuredSlots, 0),
      cpuText: `${fmtRange(Math.min(...cpus), Math.max(...cpus), fmtCpu)} 核`,
      memText: fmtRange(Math.min(...mems), Math.max(...mems), fmtMem),
      pidsText: `${fmtRange(Math.min(...pids), Math.max(...pids), String)} pids`,
    };
  }, [availSandboxes]);

  const selectedSandbox = useMemo(
    () => (form.workerNodeId ? sortedSandboxes.find(s => s.id === form.workerNodeId) || null : null),
    [form.workerNodeId, sortedSandboxes],
  );
  const sandboxSummary = selectedSandbox
    ? {
        name: selectedSandbox.nodeName,
        free: `${selectedSandbox.freeSlots}/${selectedSandbox.configuredSlots} 空闲`,
        spec: `${fmtCpu(selectedSandbox.cpuCores)} 核`,
        ok: isSandboxSelectable(selectedSandbox),
      }
    : {
        name: "自动选择",
        free: autoStats ? `${autoStats.totalFree}/${autoStats.totalSlots} 空闲` : "暂无可用",
        spec: autoStats ? `${autoStats.count} 台 · ${autoStats.cpuText}` : "请在算力网开启沙箱",
        ok: Boolean(autoStats),
      };
  const durationUnitLabel = DURATION_UNIT_OPTIONS.find(o => o.value === form.maxDurationUnit)?.label || "小时";
  const budgetSummary = useMemo(() => {
    const stepsNum = Number(form.maxSteps);
    const tokensNum = Number(form.maxTokensM);
    const parts = [
      form.maxSteps.trim() === "" || !Number.isFinite(stepsNum) || stepsNum <= 0 ? "步数不限" : `${stepsNum} 步`,
      form.maxTokensM.trim() === "" || !Number.isFinite(tokensNum) || tokensNum <= 0 ? "Token 不限" : `${tokensNum}M`,
      form.maxDurationValue.trim() ? `${form.maxDurationValue.trim()} ${durationUnitLabel}` : "时长不限",
    ];
    if (!form.targeted) parts.push(`${form.maxCards || "10"} 卡`);
    if (!form.targeted && !form.waitWhenIdle) parts.push("不自动挂起");
    if (!form.autoGiveUpOnFailure) parts.push("保留异常会话");
    if (canAutoMaintenance && form.autoMaintenance) parts.push("允许维护卡");
    return parts.join(" · ");
  }, [form.maxSteps, form.maxTokensM, form.maxDurationValue, durationUnitLabel, form.targeted, form.maxCards, form.waitWhenIdle, form.autoGiveUpOnFailure, canAutoMaintenance, form.autoMaintenance]);

  const handleModelChange = (nextModel: string) => {
    const levels = levelsFor(selectedProvider, nextModel);
    setForm(f => ({ ...f, model: nextModel, reasoningEffort: f.reasoningEffort && levels.includes(f.reasoningEffort) ? f.reasoningEffort : "" }));
  };

  const handleDurationUnitChange = (nextUnit: DurationUnit) => {
    setForm(f => {
      const cur = Number(f.maxDurationValue.trim());
      if (!f.maxDurationValue.trim() || !Number.isFinite(cur) || cur <= 0) return { ...f, maxDurationUnit: nextUnit };
      const mins = cur * DURATION_UNIT_FACTOR[f.maxDurationUnit];
      const converted = nextUnit === "m"
        ? String(Math.max(1, Math.round(mins)))
        : String(Math.max(0.01, +(mins / DURATION_UNIT_FACTOR[nextUnit]).toFixed(2)));
      return { ...f, maxDurationUnit: nextUnit, maxDurationValue: converted };
    });
  };

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (submitting || !form.profileId || !form.model.trim() || (form.targeted && !form.projectId)) return;
    const dur = durationInputToMinutes(form.maxDurationValue, form.maxDurationUnit);
    if (dur.error) { setError(dur.error); return; }
    setSubmitting(true); setError("");
    const effectiveEffort = supportedEfforts.length > 0 && form.reasoningEffort ? form.reasoningEffort : null;
    const extraParts = [
      form.extraInstruction.trim(),
      ...(canAutoMaintenance && form.autoMaintenance ? [AUTO_MAINTENANCE_PROMPT] : []),
    ].filter(Boolean);
    try {
      const prefs = readLaunchPrefs();
      prefs[form.profileId] = { model: form.model.trim(), reasoningEffort: effectiveEffort || "" };
      writeStorage(LAUNCH_PREFS_KEY, JSON.stringify(prefs));
      const run = await apiFetch<AgentRunSummary>("/api/agent/runs", {
        method: "POST",
        body: JSON.stringify({
          projectId: form.projectId || null, profileId: form.profileId,
          model: form.model.trim(), reasoningEffort: effectiveEffort,
          targetCardCode: form.targeted && !isResume ? form.cardCode.trim() : null,
          resumeSessionId: resumeTarget?.resumeSessionId || null,
          workerNodeId: form.workerNodeId || null,
          waitWhenIdle: form.targeted ? false : form.waitWhenIdle,
          autoGiveUpOnFailure: form.autoGiveUpOnFailure,
          maxCards: form.targeted ? 1 : (Number(form.maxCards) || 10),
          maxSteps: form.maxSteps.trim() === "" ? 0 : Number(form.maxSteps),
          maxTotalTokens: form.maxTokensM.trim() === "" ? 0 : Math.round(Number(form.maxTokensM) * 1_000_000),
          maxDurationMinutes: dur.minutes,
          extraInstruction: extraParts.length ? extraParts.join("\n") : null,
        }),
      });
      onStarted(run);
    } catch (err) { setError(errorMessage(err)); } finally { setSubmitting(false); }
  };

  return (
    <Modal
      open={open}
      modalClassName="ar-modal"
      title={resumeTarget ? `续跑会话 · ${resumeTarget.cardCode}` : initialCardCode ? `攻克卡片 · ${initialCardCode}` : "启动托管 Agent"}
      ariaLabel="启动托管 Agent"
      onClose={onClose}
      footer={!loading && profiles.length > 0 ? (
        <>
          <span className={`ar-modal-foot-hint${availSandboxes.length === 0 ? " is-warn" : ""}`}>
            {availSandboxes.length === 0
              ? "当前无可用云电脑沙箱节点"
              : form.autoGiveUpOnFailure ? "异常时自动释放未验收会话" : "异常时保留当前会话锁"}
          </span>
          <div className="ar-modal-foot-acts">
            <button type="button" className="vlm-btn" onClick={onClose} disabled={submitting}>取消</button>
            <button type="submit" form="start-agent-form" className="vlm-btn vlm-btn-cta" disabled={submitting || availSandboxes.length === 0}>
              {submitting ? (isResume ? "续跑中…" : "启动中…") : (isResume ? "确认续跑" : "启动托管 Agent")}
            </button>
          </div>
        </>
      ) : undefined}
    >
      <form id="start-agent-form" className="vl-form ar-form" onSubmit={handleSubmit}>
        {loading ? <p className="ar-muted" style={{ padding: "18px 0" }}>正在加载厂商账号、模型目录与可用云电脑节点…</p> : profiles.length === 0 ? (
          <div className="ar-empty-state vlm-stack vlm-gap-md">
            <p className="ar-muted" style={{ margin: 0, lineHeight: 1.6 }}>尚未配置厂商账号，请先在「个人中心 → 托管 Agent」中添加至少一个厂商 API Key 或 OAuth 订阅。</p>
            <div className="vl-form-actions"><button type="button" className="vlm-btn vlm-btn-cta" onClick={() => { onClose(); onOpenAgentProfiles(); }}>前往配置厂商账号</button></div>
          </div>
        ) : (
          <>
            {resumeTarget && (
              <div className="ar-resume-meta">
                <span className="ar-accent">继承会话 <code className="vlm-mono">{resumeTarget.resumeSessionId.slice(0, 8)}</code></span>
                <span className="ar-sep">·</span>
                <span className="vlm-mono">{resumeTarget.projectId}</span>
                <span className="ar-sep">·</span>
                <span>仅继承云端虚拟层已有改动</span>
              </div>
            )}
            <div className="ar-kv-list">
              {!isResume && (
                <div className="ar-kv">
                  <span className="ar-kv-k">任务目标</span>
                  <div className="ar-kv-v">
                    <div className="vlm-utabs ar-mode-tabs" role="tablist" aria-label="目标方式">
                      <button
                        type="button" role="tab" aria-selected={!form.targeted}
                        className={`vlm-utab${!form.targeted ? " is-active" : ""}`}
                        onClick={() => setForm(f => ({ ...f, targeted: false }))}
                      >自动领卡</button>
                      <button
                        type="button" role="tab" aria-selected={form.targeted}
                        className={`vlm-utab${form.targeted ? " is-active" : ""}`}
                        onClick={() => setForm(f => ({ ...f, targeted: true, projectId: f.projectId || initialProjectId || activeProjects[0]?.id || "" }))}
                      >指定单卡</button>
                    </div>
                    <span className="ar-sep">·</span>
                    <VlSelect size="sm" className="ar-ghost-select ar-project-select" ariaLabel="目标项目" value={form.projectId} onChange={v => setForm(f => ({ ...f, projectId: v }))} options={projectOptions} />
                    {form.targeted && (
                      <input required className="ar-inline-input is-card vlm-mono" value={form.cardCode} onChange={e => setForm(f => ({ ...f, cardCode: e.target.value }))} placeholder="卡号，如 P01" aria-label="目标卡号" />
                    )}
                  </div>
                </div>
              )}

              <div className="ar-kv">
                <span className="ar-kv-k">模型与推理</span>
                <div className="ar-kv-v">
                  <VlSelect size="sm" className="ar-ghost-select" ariaLabel="厂商账号" value={form.profileId} onChange={pid => setForm(f => ({ ...f, ...pickProfileDefaults(pid, profiles, providers) }))} options={profiles.map(p => ({ value: p.id, label: `${p.name} (${p.provider})` }))} />
                  <span className="ar-sep">/</span>
                  {modelOptions.length > 0 && (
                    <VlSelect
                      size="sm"
                      className="ar-ghost-select ar-model-select vlm-mono"
                      ariaLabel="选择模型"
                      searchable searchPlaceholder="搜索模型…"
                      value={customModelMode || !modelOptions.some(m => m.value === form.model) ? CUSTOM_MODEL_VALUE : form.model}
                      onChange={v => {
                        if (v === CUSTOM_MODEL_VALUE) { setCustomModelMode(true); if (modelOptions.some(m => m.value === form.model)) handleModelChange(""); }
                        else { setCustomModelMode(false); handleModelChange(v); }
                      }}
                      options={[...modelOptions, { value: CUSTOM_MODEL_VALUE, label: "自定义模型 ID…" }]}
                    />
                  )}
                  {(modelOptions.length === 0 || customModelMode) && (
                    <input
                      required autoFocus={customModelMode}
                      className="ar-inline-input is-model vlm-mono"
                      aria-label={modelOptions.length === 0 ? "模型 ID" : "自定义模型 ID"}
                      value={form.model}
                      onChange={e => handleModelChange(e.target.value)}
                      placeholder="如 gpt-5 / glm-5.4"
                    />
                  )}
                  <span className="ar-sep">·</span>
                  {selectedModelInfo && supportedEfforts.length === 0 ? (
                    <span className="ar-muted">思考不支持</span>
                  ) : (
                    <VlSelect
                      size="sm"
                      className="ar-ghost-select"
                      ariaLabel="思考强度"
                      value={form.reasoningEffort}
                      onChange={v => setForm(f => ({ ...f, reasoningEffort: v }))}
                      options={[{ value: "", label: "思考：默认" }, ...supportedEfforts.map(lvl => ({ value: lvl, label: `思考：${lvl}` }))]}
                    />
                  )}
                </div>
              </div>

              <div className={`ar-kv${nodePickerOpen ? " is-top" : ""}`}>
                <span className="ar-kv-k">沙箱节点</span>
                <div className="ar-kv-v">
                  <span className="ar-node-current">
                    <span className={`vlm-dot ${sandboxSummary.ok ? "is-jade" : "is-cinnabar"}`} />
                    <span className="ar-node-current-name">{sandboxSummary.name}</span>
                  </span>
                  <span className="ar-muted vlm-mono">{sandboxSummary.free}</span>
                  <span className="ar-sep">·</span>
                  <span className="ar-muted vlm-mono">{sandboxSummary.spec}</span>
                  <button
                    type="button"
                    className={`ar-toggle-btn${nodePickerOpen ? " is-open" : ""}`}
                    aria-expanded={nodePickerOpen}
                    onClick={() => setNodePickerOpen(v => !v)}
                  >
                    {nodePickerOpen ? "收起" : "切换节点"} <ChevronDown size={13} />
                  </button>
                </div>
                {nodePickerOpen && (
                  <div className="ar-sub-panel">
                    <div className="ar-node-list" role="radiogroup" aria-label="选择云电脑沙箱节点">
                      <button
                        type="button" role="radio" aria-checked={form.workerNodeId === ""} disabled={!autoStats}
                        className={`ar-node-opt${form.workerNodeId === "" && autoStats ? " is-selected" : ""}`}
                        onClick={() => { setForm(f => ({ ...f, workerNodeId: "" })); setNodePickerOpen(false); }}
                      >
                        <span className="ar-node-opt-main">
                          <span className="ar-node-opt-name">自动选择</span>
                          <span className="ar-node-opt-spec vlm-mono">{autoStats ? `${autoStats.count} 台 · ${autoStats.cpuText} · ${autoStats.memText}` : "请在算力网开启沙箱"}</span>
                        </span>
                        <span className={`ar-node-opt-stat vlm-mono ${autoStats ? "vlm-tone-jade" : "vlm-tone-cinnabar"}`}>
                          <span className={`vlm-dot ${autoStats ? "is-jade" : "is-cinnabar"}`} />
                          {autoStats ? `${autoStats.totalFree}/${autoStats.totalSlots}` : "无可用"}
                        </span>
                      </button>
                      {sortedSandboxes.map(s => {
                        const selectable = isSandboxSelectable(s);
                        const stat = selectable
                          ? { text: `${s.freeSlots}/${s.configuredSlots}`, tone: "vlm-tone-jade", dot: "is-jade" }
                          : s.backend !== "DOCKER"
                            ? { text: "无 Docker", tone: "vlm-tone-cinnabar", dot: "is-cinnabar" }
                            : !s.imageReady
                              ? { text: "镜像构建中", tone: "vlm-tone-ochre", dot: "is-ochre" }
                              : { text: "已满", tone: "vlm-tone-muted", dot: "" };
                        return (
                          <button
                            key={s.id} type="button" role="radio"
                            aria-checked={selectable && form.workerNodeId === s.id}
                            disabled={!selectable}
                            className={`ar-node-opt${selectable && form.workerNodeId === s.id ? " is-selected" : ""}`}
                            onClick={() => { setForm(f => ({ ...f, workerNodeId: s.id })); setNodePickerOpen(false); }}
                          >
                            <span className="ar-node-opt-main">
                              <span className="ar-node-opt-name" title={s.nodeName}>{s.nodeName}</span>
                              <span className="ar-node-opt-spec vlm-mono">{fmtCpu(s.cpuCores)} 核 · {fmtMem(s.memoryMb)} · {s.pidsLimit} pids</span>
                            </span>
                            <span className={`ar-node-opt-stat vlm-mono ${stat.tone}`}>
                              <span className={`vlm-dot${stat.dot ? ` ${stat.dot}` : ""}`} />
                              {stat.text}
                            </span>
                          </button>
                        );
                      })}
                    </div>
                  </div>
                )}
              </div>

              <div className={`ar-kv${budgetOpen ? " is-top" : ""}`}>
                <span className="ar-kv-k">预算与策略</span>
                <div className="ar-kv-v">
                  <span className="ar-summary-line vlm-mono" title={budgetSummary}>{budgetSummary}</span>
                  <button
                    type="button"
                    className={`ar-toggle-btn${budgetOpen ? " is-open" : ""}`}
                    aria-expanded={budgetOpen}
                    onClick={() => setBudgetOpen(v => !v)}
                  >
                    {budgetOpen ? "收起" : "调整"} <ChevronDown size={13} />
                  </button>
                </div>
                {budgetOpen && (
                  <div className="ar-sub-panel">
                    <div className="ar-budget-row">
                      <span className="ar-budget-field">
                        <span>步数上限</span>
                        <input type="number" min={0} className="ar-inline-input is-num vlm-mono" aria-label="总步数上限（0 = 不限）" value={form.maxSteps} onChange={e => setForm(f => ({ ...f, maxSteps: e.target.value }))} />
                      </span>
                      <span className="ar-budget-field">
                        <span>Token (M)</span>
                        <input type="number" min={0} step="any" className="ar-inline-input is-num vlm-mono" aria-label="总 Token 预算（M，0 = 不限）" value={form.maxTokensM} onChange={e => setForm(f => ({ ...f, maxTokensM: e.target.value }))} />
                      </span>
                      <span className="ar-budget-field">
                        <span>时长</span>
                        <input
                          type="number"
                          className="ar-inline-input is-num vlm-mono"
                          aria-label="总时长上限"
                          min={form.maxDurationUnit === "m" ? 1 : 0.01}
                          step={form.maxDurationUnit === "m" ? 1 : "any"}
                          inputMode={form.maxDurationUnit === "m" ? "numeric" : "decimal"}
                          value={form.maxDurationValue}
                          onKeyDown={e => {
                            if (form.maxDurationUnit === "m" && (e.key === "." || e.key === "e" || e.key === "E" || e.key === "-")) e.preventDefault();
                          }}
                          onChange={e => setForm(f => ({ ...f, maxDurationValue: e.target.value }))}
                        />
                        <VlSelect size="sm" className="ar-ghost-select ar-unit-select" ariaLabel="总时长单位" value={form.maxDurationUnit} onChange={handleDurationUnitChange} options={DURATION_UNIT_OPTIONS} />
                      </span>
                      {!form.targeted && (
                        <span className="ar-budget-field">
                          <span>连续卡数</span>
                          <input type="number" min={1} max={100} className="ar-inline-input is-num vlm-mono" aria-label="最大连续卡数" value={form.maxCards} onChange={e => setForm(f => ({ ...f, maxCards: e.target.value }))} />
                        </span>
                      )}
                    </div>
                    {!form.targeted && (
                      <span className="ar-budget-hint">0 表示不限；步数、Token（含缓存）与时长均为累计总上限（时长含挂起等待）。</span>
                    )}
                    <div className="ar-policy-checks">
                      {!form.targeted && (
                        <VlCheckbox checked={form.waitWhenIdle} onChange={v => setForm(f => ({ ...f, waitWhenIdle: v }))} label="无卡可领时挂起等待，有新任务卡时自动领取恢复" />
                      )}
                      <VlCheckbox checked={form.autoGiveUpOnFailure} onChange={v => setForm(f => ({ ...f, autoGiveUpOnFailure: v }))} label="异常终止或超预算时自动放弃未验收会话并释放卡片锁（已提交验收的会话不受影响）" />
                      {canAutoMaintenance && (
                        <VlCheckbox
                          checked={form.autoMaintenance}
                          onChange={v => setForm(f => ({ ...f, autoMaintenance: v }))}
                          title={`勾选后将自动追加提示词：${AUTO_MAINTENANCE_PROMPT}`}
                          label="允许遇阻时自行发布维护卡并放弃当前卡片（自动附加引导提示词）"
                        />
                      )}
                    </div>
                  </div>
                )}
              </div>

              <div className="ar-kv is-top">
                <span className="ar-kv-k">附加引导</span>
                <div className="ar-kv-v" style={{ width: "100%" }}>
                  <textarea className="ar-note-input" rows={1} value={form.extraInstruction} onChange={e => setForm(f => ({ ...f, extraInstruction: e.target.value }))} placeholder="可选，如：优先参考 docs/shared/ 中的论文引理 3.2…" aria-label="附加引导提示词（可选）" />
                </div>
              </div>
            </div>
            {error && <p className="vl-error ar-form-error" role="alert">{error}</p>}
          </>
        )}
      </form>
    </Modal>
  );
}

type ToolChatItem = {
  kind: "tool"; key: string; toolName: string; ts: number;
  toolArgs?: string | null; toolResult?: string | null; imageBase64?: string | null; imageMime?: string | null;
  isError: boolean; pending: boolean;
};
type ChatItem = { kind: "event"; ev: AgentRunEventDto } | ToolChatItem;

function extractToolPreview(toolName: string, rawArgs?: string | null): string {
  if (!rawArgs) return "";
  const clean = (s: string) =>
    s
      .replace(/&lt;/g, "<")
      .replace(/&gt;/g, ">")
      .replace(/&amp;/g, "&")
      .replace(/&quot;/g, '"')
      .replace(/&#39;/g, "'")
      .replace(/\s+/g, " ")
      .trim();
  const cap = (s: string) => (s.length > 240 ? `${s.slice(0, 239)}…` : s);
  try {
    const p = JSON.parse(rawArgs) as Record<string, unknown>;
    const key = toolName === "bash" ? "command" : (toolName === "loogle_search" || toolName === "web_search") ? "query" : toolName === "web_fetch" ? "url" : "path";
    if (typeof p[key] === "string" && p[key]) return cap(clean(p[key] as string));
  } catch { /* fallback */ }
  return cap(clean(rawArgs));
}

export function mergeEventsBySeq(prev: AgentRunEventDto[], incoming: AgentRunEventDto[]): AgentRunEventDto[] {
  if (!incoming.length) return prev;
  if (incoming.length === 1 && prev.length > 0 && incoming[0].seq > prev[prev.length - 1].seq) return [...prev, incoming[0]];
  if (!prev.length && incoming.every((e, i) => i === 0 || e.seq > incoming[i - 1].seq)) return incoming;
  const bySeq = new Map<number, AgentRunEventDto>();
  for (const e of prev) bySeq.set(e.seq, e);
  for (const e of incoming) bySeq.set(e.seq, e);
  return [...bySeq.values()].sort((a, b) => a.seq - b.seq);
}

function buildChatItems(events: AgentRunEventDto[]): ChatItem[] {
  const items: ChatItem[] = [];
  const pending = new Map<string, ToolChatItem[]>();
  for (const ev of events) {
    if (ev.type === "assistant" && !ev.text?.trim()) continue;
    if (ev.type === "tool_start") {
      const name = ev.toolName || "tool";
      const item: ToolChatItem = { kind: "tool", key: `tool-${ev.seq}`, toolName: name, ts: ev.ts, toolArgs: ev.toolArgs, isError: false, pending: true };
      items.push(item);
      pending.set(name, [...(pending.get(name) || []), item]);
    } else if (ev.type === "tool_end") {
      const name = ev.toolName || "tool";
      const target = pending.get(name)?.shift();
      const patch = { toolResult: ev.toolResult ?? null, imageBase64: ev.imageBase64 ?? null, imageMime: ev.imageMime ?? null, isError: Boolean(ev.isError), pending: false };
      if (target) Object.assign(target, patch);
      else items.push({ kind: "tool", key: `tool-${ev.seq}`, toolName: name, ts: ev.ts, toolArgs: ev.toolArgs, ...patch });
    } else {
      items.push({ kind: "event", ev });
    }
  }
  return items;
}

export function AgentRunDrawer({
  runId, authVersion, currentUserId = null, onClose, onOpenCardDossier,
}: {
  runId: string | null; authVersion: number; currentUserId?: number | null; onClose: () => void;
  onOpenCardDossier: (cardCode: string, projectId?: string) => void;
}) {
  const [run, setRun] = useState<AgentRunSummary | null>(null);
  const [events, setEvents] = useState<AgentRunEventDto[]>([]);
  const [eventsLoaded, setEventsLoaded] = useState(false);
  const [selectedRound, setSelectedRound] = useState<number | null>(null);
  const [hasMoreEarlier, setHasMoreEarlier] = useState(false);
  const [loadingEarlier, setLoadingEarlier] = useState(false);
  const [pinnedPopover, setPinnedPopover] = useState<"kpi" | "ctx" | null>(null);
  const [steerText, setSteerText] = useState("");
  const [stopConfirmOpen, setStopConfirmOpen] = useState(false);
  const [giveUpOnStop, setGiveUpOnStop] = useState(true);
  const [resumeConfirmOpen, setResumeConfirmOpen] = useState(false);
  const [resumeSandboxes, setResumeSandboxes] = useState<AgentSandboxNodeView[]>([]);
  const [resumeNodeId, setResumeNodeId] = useState("");
  const { busyKey, run: runKeyedAction } = useKeyedAction();
  const busy = busyKey !== null;
  const [error, setError] = useState("");
  const nextOffsetRef = useRef(0), earliestOffsetRef = useRef(0), initializedRef = useRef(false), loadGenRef = useRef(0);
  const resetAbortRef = useRef<AbortController | null>(null);
  const selectedRoundRef = useRef<number | null>(null), effectiveRoundRef = useRef<number | null>(null);
  const scrollRef = useRef<HTMLDivElement | null>(null), stickToBottomRef = useRef(true), textareaRef = useRef<HTMLTextAreaElement | null>(null);

  const loadRunAndEvents = useCallback(async (signal?: AbortSignal, reset = false, roundOverride?: number | null) => {
    if (!runId || (!reset && !initializedRef.current)) return;
    const gen = reset ? ++loadGenRef.current : loadGenRef.current;
    try {
      const summary = await apiFetch<AgentRunSummary>(`/api/agent/runs/${encodeURIComponent(runId)}`, { signal });
      if (signal?.aborted || gen !== loadGenRef.current) return;
      setRun(summary);
      const latestRound = summary.rounds?.length ? summary.rounds[summary.rounds.length - 1].round : null;
      const targetRound = summary.rounds && summary.rounds.length > 1 ? ((roundOverride !== undefined ? roundOverride : selectedRoundRef.current) ?? latestRound) : null;
      effectiveRoundRef.current = targetRound;
      const roundQ = targetRound != null ? `&round=${targetRound}` : "";
      const base = `/api/agent/runs/${encodeURIComponent(runId)}/events`;
      const slice = await apiFetch<AgentRunEventsSlice>(reset ? `${base}?limit=${PAGE_EVENTS_LIMIT}${roundQ}` : `${base}?offset=${nextOffsetRef.current}&limit=200${roundQ}`, { signal });
      if (signal?.aborted || gen !== loadGenRef.current) return;
      if (reset) {
        initializedRef.current = true;
        nextOffsetRef.current = slice.nextOffset; earliestOffsetRef.current = slice.earliestOffset;
        setHasMoreEarlier(slice.hasMoreEarlier); setEvents(mergeEventsBySeq([], slice.events));
      } else if (slice.events.length >= 200) {
        const tail = await apiFetch<AgentRunEventsSlice>(`${base}?limit=${PAGE_EVENTS_LIMIT}${roundQ}`, { signal });
        if (signal?.aborted || gen !== loadGenRef.current) return;
        nextOffsetRef.current = Math.max(nextOffsetRef.current, tail.nextOffset); earliestOffsetRef.current = tail.earliestOffset;
        setHasMoreEarlier(tail.hasMoreEarlier); setEvents(mergeEventsBySeq([], tail.events));
      } else {
        nextOffsetRef.current = Math.max(nextOffsetRef.current, slice.nextOffset);
        if (slice.events.length > 0) setEvents(prev => mergeEventsBySeq(prev, slice.events));
      }
    } catch (err) {
      if (!isAbortError(err, signal) && gen === loadGenRef.current) setError(errorMessage(err));
    } finally {
      if (!signal?.aborted && gen === loadGenRef.current && reset) setEventsLoaded(true);
    }
  }, [runId]);

  const resetAndLoad = useCallback((nextSel: number | null, targetRound: number | null) => {
    resetAbortRef.current?.abort();
    initializedRef.current = false; nextOffsetRef.current = 0; earliestOffsetRef.current = 0;
    selectedRoundRef.current = nextSel; effectiveRoundRef.current = targetRound;
    setSelectedRound(nextSel); setEvents([]); setEventsLoaded(false); setHasMoreEarlier(false); stickToBottomRef.current = true;
    const ac = new AbortController();
    resetAbortRef.current = ac;
    void loadRunAndEvents(ac.signal, true, targetRound);
    return ac;
  }, [loadRunAndEvents]);

  useEffect(() => {
    setLoadingEarlier(false); setPinnedPopover(null); setRun(null); setError(""); setStopConfirmOpen(false); setResumeConfirmOpen(false);
    if (!runId) {
      resetAbortRef.current?.abort();
      resetAbortRef.current = null;
      initializedRef.current = false;
      nextOffsetRef.current = 0;
      earliestOffsetRef.current = 0;
      setEvents([]);
      setEventsLoaded(false);
      setHasMoreEarlier(false);
      setSelectedRound(null);
      setResumeSandboxes([]);
      return;
    }
    const ac = resetAndLoad(null, null);
    return () => { ac.abort(); if (resetAbortRef.current === ac) resetAbortRef.current = null; };
  }, [runId, resetAndLoad]);

  const openResumeModal = () => {
    setResumeNodeId("");
    setResumeConfirmOpen(true);
    void apiFetch<AgentSandboxNodeView[]>("/api/agent/sandboxes")
      .then(list => setResumeSandboxes((list || []).filter(isSandboxSelectable)))
      .catch(() => setResumeSandboxes([]));
  };

  useDismissibleLayer(Boolean(pinnedPopover), () => setPinnedPopover(null));

  const loadEarlierEvents = useCallback(async () => {
    if (!runId || loadingEarlier || !hasMoreEarlier) return;
    const gen = loadGenRef.current;
    setLoadingEarlier(true); setError("");
    const el = scrollRef.current;
    const prevHeight = el?.scrollHeight ?? 0;
    stickToBottomRef.current = false;
    const roundQ = effectiveRoundRef.current != null ? `&round=${effectiveRoundRef.current}` : "";
    try {
      const slice = await apiFetch<AgentRunEventsSlice>(`/api/agent/runs/${encodeURIComponent(runId)}/events?before=${earliestOffsetRef.current}&limit=${PAGE_EVENTS_LIMIT}${roundQ}`);
      if (gen !== loadGenRef.current) return;
      earliestOffsetRef.current = slice.earliestOffset; setHasMoreEarlier(slice.hasMoreEarlier);
      if (slice.events.length > 0) {
        setEvents(prev => mergeEventsBySeq(prev, slice.events));
        window.requestAnimationFrame(() => { if (el) el.scrollTop += Math.max(0, el.scrollHeight - prevHeight); });
      }
    } catch (err) { if (gen === loadGenRef.current) setError(errorMessage(err)); } finally { setLoadingEarlier(false); }
  }, [runId, loadingEarlier, hasMoreEarlier]);

  const handleStep = useCallback((ev: AgentRunStepSseEvent) => {
    if (!runId || ev.runId !== runId) return;
    let switchedNewRound: number | null = null;
    setRun(prev => {
      if (!prev) return prev;
      const next = applyAgentRunStep(prev, ev);
      const prevLatest = prev.rounds?.length ? prev.rounds[prev.rounds.length - 1].round : null;
      const nextLatest = next.rounds?.length ? next.rounds[next.rounds.length - 1].round : null;
      if (nextLatest != null && prevLatest != null && nextLatest > prevLatest && selectedRoundRef.current === null) {
        switchedNewRound = nextLatest;
        effectiveRoundRef.current = nextLatest;
        earliestOffsetRef.current = next.rounds[next.rounds.length - 1]?.startOffset ?? 0;
      }
      return next;
    });
    if (switchedNewRound !== null) {
      setHasMoreEarlier(false); stickToBottomRef.current = true;
      setEvents(ev.event && (ev.event.round == null || ev.event.round === switchedNewRound) ? [ev.event] : []);
      return;
    }
    const activeRound = effectiveRoundRef.current;
    if (ev.event && (ev.event.round == null || activeRound == null || ev.event.round === activeRound)) {
      setEvents(prev => mergeEventsBySeq(prev, [ev.event!]));
    }
  }, [runId]);

  const isActive = run ? isAgentRunActive(run.status) : false;
  useSseEvents({
    enabled: Boolean(runId),
    events: !isActive && run?.resumable ? RESUME_WATCH_EVENTS : RUN_EVENTS,
    authVersion,
    onRefresh: async s => { await loadRunAndEvents(s, false); },
    onAgentRunStep: handleStep,
  });

  const chatItems = useMemo(() => buildChatItems(events), [events]);

  useEffect(() => { if (scrollRef.current && stickToBottomRef.current) scrollRef.current.scrollTop = scrollRef.current.scrollHeight; }, [chatItems.length, run?.status]);
  useEffect(() => { const ta = textareaRef.current; if (ta) { ta.style.height = "auto"; ta.style.height = `${Math.min(144, Math.max(24, ta.scrollHeight))}px`; } }, [steerText]);

  const nowSec = useNowSec(Boolean(runId && isActive));
  if (!runId) return null;

  const isOwner = Boolean(run && currentUserId != null && run.userId === currentUserId);
  const isWaiting = run?.status === "WAITING";
  const elapsedSec = run ? agentRunElapsedSec(run, nowSec) : null;
  const badge = run ? agentStatusBadge(run.status) : { label: "加载中", cls: "vl-badge" };
  const totalTok = totalRunTokens(run);
  const rounds = run?.rounds || [];
  const latestRoundNum = rounds.length ? rounds[rounds.length - 1].round : null;
  const activeRoundTab = selectedRound ?? latestRoundNum;
  const activeRoundMeta = rounds.find(r => r.round === activeRoundTab) ?? null;
  const activeCardProjectId = activeRoundMeta?.projectId || run?.projectId || undefined;
  const isViewingLatest = rounds.length === 0 || activeRoundTab === latestRoundNum;
  const isViewingRunningRound = isActive && !isWaiting && (rounds.length === 0 || activeRoundMeta?.status === "RUNNING");
  const ctxWin = run?.contextWindow && run.contextWindow > 0 ? run.contextWindow : null;
  const ctxRatio = ctxWin ? Math.min(1, Math.max(0, (run?.contextTokens || 0) / ctxWin)) : null;
  const ctxTone = ctxRatio == null ? "" : ctxRatio >= 0.85 ? "tone-danger" : ctxRatio >= 0.65 ? "tone-warn" : "";

  const runAction = (work: () => Promise<void>) =>
    runKeyedAction("run", async () => { setError(""); await work(); }, { onError: setError });

  const submitSteer = () => {
    const msg = steerText.trim();
    if (msg) void runAction(async () => {
      await apiFetch(`/api/agent/runs/${encodeURIComponent(runId)}/steer`, { method: "POST", body: JSON.stringify({ message: msg }) });
      setSteerText(""); stickToBottomRef.current = true;
    });
  };

  const statusTone = run ? AGENT_STATUS_TONE[run.status] : "is-muted";

  return (
    <>
      <SlideOverDrawer
        open ariaLabel={`托管 Agent 运行 ${runId}`} onClose={onClose}
        panelClassName="ar-drawer"
        headerLeft={(
          <div className="ar-eyebrow">
            {rounds.length === 0 && (
              <>
                <span className="ar-project-id vlm-mono">{run?.projectId || "全部项目"}</span>
                <span className="ar-sep">·</span>
              </>
            )}
            <span className={`vlm-dot ${statusTone}${isActive ? " is-pulse" : ""}`} />
            <span className={`ar-state-text ${statusTone}`}>{badge.label}</span>
            {elapsedSec != null && (
              <>
                <span className="ar-sep">·</span>
                <span className="ar-elapsed vlm-mono">{liveDuration(elapsedSec)}</span>
              </>
            )}
            {run?.model && (
              <>
                <span className="ar-sep">·</span>
                <span className="ar-meta-seg vlm-mono" title={run.reasoningEffort ? `${run.model}·${run.reasoningEffort}` : run.model}>
                  {run.reasoningEffort ? `${run.model}·${run.reasoningEffort}` : run.model}
                </span>
              </>
            )}
            {run?.username && (
              <>
                <span className="ar-sep">·</span>
                <span className="ar-meta-seg vlm-mono">@{run.username}</span>
              </>
            )}
          </div>
        )}
        headerActions={isOwner ? (
          isActive ? (
            <button type="button" className="vlm-btn is-danger vlm-btn-sm" disabled={busy} onClick={() => { setGiveUpOnStop(true); setStopConfirmOpen(true); }}><Square size={11} /> 停止</button>
          ) : run?.resumable ? (
            <button type="button" className="vlm-btn vlm-btn-cta vlm-btn-sm" disabled={busy} onClick={openResumeModal}><Play size={11} /> 继续运行</button>
          ) : undefined
        ) : undefined}
        headerExtra={run ? (
          <>
            {rounds.length > 0 && (
              <div className="ar-round-bar" aria-label="托管 Agent 轮次切换">
                <div className="ar-round-select-wrap">
                  <VlSelect
                    size="sm"
                    className="vl-select-wide ar-round-select vlm-mono"
                    searchable={rounds.length > 5}
                    ariaLabel="切换托管 Agent 轮次"
                    value={String(activeRoundTab ?? latestRoundNum ?? "")}
                    options={rounds.map(r => {
                      const meta = roundOutcomeMeta(r.status);
                      const label = !run.projectId && r.projectId ? `${r.projectId}/${r.cardCode}` : r.cardCode;
                      return {
                        value: String(r.round),
                        label: `#${r.round} ${label}`,
                        dotColor: meta.dotColor,
                        meta: <span className={`ar-round-opt-meta vlm-mono ${ROUND_TONE_TO_MINERAL[meta.tone] || "vlm-tone-muted"}`}>{meta.label} · {r.stepCount} 步</span>,
                      };
                    })}
                    onChange={v => {
                      const num = Number(v);
                      if (Number.isFinite(num)) resetAndLoad(num === latestRoundNum ? null : num, num);
                    }}
                  />
                </div>
                {activeRoundMeta?.cardCode && (
                  <button
                    type="button"
                    className="vlm-btn vlm-btn-sm"
                    title={`打开卡片 ${activeRoundMeta.cardCode} 的完整档案`}
                    onClick={() => onOpenCardDossier(activeRoundMeta.cardCode, activeCardProjectId)}
                  >
                    档案
                  </button>
                )}
                {rounds.length > 1 && <span className="ar-round-count vlm-mono">共 {rounds.length} 轮</span>}
              </div>
            )}
            <div className="ar-ledger vlm-mono">
              <div className="ar-ledger-cell">
                <span className="ar-ledger-k">步数</span>
                <span className="ar-ledger-v">{run.stepCount} / {run.maxSteps <= 0 ? "∞" : run.maxSteps}</span>
              </div>
              <div
                className={`ar-ledger-cell agent-popover-anchor${pinnedPopover === "kpi" ? " is-open" : ""}`}
                role="button"
                tabIndex={0}
                aria-expanded={pinnedPopover === "kpi"}
                onClick={e => { e.stopPropagation(); setPinnedPopover(p => (p === "kpi" ? null : "kpi")); }}
                onKeyDown={e => {
                  if (e.key === "Enter" || e.key === " ") {
                    e.preventDefault();
                    e.stopPropagation();
                    setPinnedPopover(p => (p === "kpi" ? null : "kpi"));
                  }
                }}
                aria-label="查看 Token 明细与缓存命中率"
              >
                <span className="ar-ledger-k">Token</span>
                <span className="ar-ledger-v">{formatTokens(totalTok)} / {run.maxTotalTokens <= 0 ? "∞" : `${(run.maxTotalTokens / 1e6).toFixed(0)}M`}</span>
                <div className="agent-popover" onClick={e => e.stopPropagation()}><TokenBreakdownBody run={run} includeContext={false} /></div>
              </div>
              <div className="ar-ledger-cell">
                <span className="ar-ledger-k">节点</span>
                <span className="ar-ledger-v" title={run.workerNodeName || "未分配"}>{run.workerNodeName || "—"}</span>
              </div>
              <div className="ar-ledger-cell">
                <span className="ar-ledger-k">目标完成</span>
                <span className="ar-ledger-v">{run.cardsCompleted} / {run.maxCards}</span>
              </div>
            </div>
          </>
        ) : undefined}
      >
        <div ref={scrollRef} className="dossier-body ar-stream" onScroll={e => { stickToBottomRef.current = e.currentTarget.scrollHeight - e.currentTarget.scrollTop - e.currentTarget.clientHeight < 64; }}>
          {error && <p className="vl-error" role="alert" style={{ margin: "0 0 8px" }}>{error}</p>}
          {hasMoreEarlier && (
            <div className="ar-load-more">
              <button type="button" className="vlm-btn vlm-btn-sm" disabled={loadingEarlier} onClick={() => void loadEarlierEvents()}>{loadingEarlier ? "正在加载更早记录…" : "加载更早记录"}</button>
            </div>
          )}
          {chatItems.length === 0 ? (
            !eventsLoaded ? (
              <div className="vl-loading" style={{ minHeight: 96 }}>正在加载 Agent 轨迹记录…</div>
            ) : isWaiting && isViewingLatest ? (
              <div className="ar-sys-note">当前处于挂起等待状态，尚未领取到新任务卡，暂无执行轨迹。</div>
            ) : isViewingRunningRound ? (
              <div className="ar-sys-note">沙箱已就绪，等待 Agent 首条轨迹事件…</div>
            ) : (
              <div className="ar-sys-note">本次运行无历史对话轨迹记录（可能已结束于启动阶段或该轮尚无记录）。</div>
            )
          ) : chatItems.map(item => {
            if (item.kind === "tool") {
              const preview = extractToolPreview(item.toolName, item.toolArgs);
              return (
                <details key={item.key} className="ar-trace">
                  <summary className="ar-trace-summary">
                    <span className="ar-trace-mark">
                      {item.pending ? <span className="vlm-dot is-celadon is-pulse" /> : item.isError ? <XCircle size={13} className="ar-ic-err" /> : <Check size={13} className="ar-ic-ok" />}
                    </span>
                    <span className="ar-tool-name vlm-mono">{item.toolName}</span>
                    {preview && <span className="ar-trace-preview vlm-mono">{preview}</span>}
                    <span className="ar-trace-ts vlm-mono">{item.pending ? "执行中…" : fmtEventTs(item.ts)}</span>
                    <ChevronRight size={12} className="ar-trace-chev" />
                  </summary>
                  <div className="ar-tool-body">
                    {item.toolArgs && <div className="ar-tool-section"><span className="ar-tool-section-label">调用参数</span><pre className="ar-tool-pre">{item.toolArgs}</pre></div>}
                    {item.toolResult && <div className="ar-tool-section"><span className="ar-tool-section-label">执行输出 ({item.toolResult.length} 字符)</span><pre className="ar-tool-pre">{item.toolResult}</pre></div>}
                    {item.imageBase64 && item.imageMime && <img src={`data:${item.imageMime};base64,${item.imageBase64}`} alt="sandbox visual" className="ar-tool-img" />}
                  </div>
                </details>
              );
            }
            const { ev } = item;
            const timePart = fmtEventTs(ev.ts);
            const tsText = [ev.step != null ? `#${ev.step}` : "", timePart].filter(Boolean).join(" · ");
            if (ev.type === "steer") return <div key={ev.seq} className="ar-msg-user"><div className="ar-msg-user-bubble">{ev.text}</div><span className="ar-msg-meta vlm-mono">{["人工引导", timePart].filter(Boolean).join(" · ")}</span></div>;
            if (ev.type === "thinking") return (
              <details key={ev.seq} className="ar-trace">
                <summary className="ar-trace-summary">
                  <span className="ar-trace-mark"><span className="ar-thought-bar" /></span>
                  <span className="ar-thought-label">思考</span>
                  <span className="ar-trace-preview">
                    {(() => {
                      const s = (ev.text || "").replace(/\s+/g, " ").trim();
                      return s.length > 220 ? `${s.slice(0, 219)}…` : s;
                    })()}
                  </span>
                  <span className="ar-trace-ts vlm-mono">{tsText}</span>
                  <ChevronRight size={12} className="ar-trace-chev" />
                </summary>
                <pre className="ar-thought-body">{ev.text}</pre>
              </details>
            );
            if (ev.type === "assistant") return (
              <div key={ev.seq} className="ar-msg-assistant">
                <div className="ar-msg-assistant-head"><Bot size={13} /><span>{run?.model || "Agent"}</span><span className="ar-msg-meta vlm-mono">{tsText}</span></div>
                <AgentMarkdownBody text={ev.text || ""} />
              </div>
            );
            if (ev.type === "error" || (ev.type === "complete" && ev.isError)) return (
              <div key={ev.seq} className="ar-failure-note">
                <div className="ar-failure-head"><strong>{ev.type === "complete" ? "运行失败" : "错误"}</strong><span className="vlm-mono" style={{ fontSize: 11 }}>{tsText}</span></div>
                <div className="ar-failure-text vlm-mono">{ev.text}</div>
              </div>
            );
            return <div key={ev.seq} className="ar-sys-note"><span>{ev.text}</span>{timePart && <span className="ar-msg-meta vlm-mono">{timePart}</span>}</div>;
          })}

          {(isViewingRunningRound || (isWaiting && isViewingLatest)) && (
            <div className="ar-working-row">
              <span className={`vlm-dot ${isWaiting ? "is-ochre" : "is-celadon"} is-pulse`} />
              <span>{isWaiting ? "当前暂无可领取卡片，等待新任务卡出现后自动恢复…" : "Agent 正在思考与执行…"}</span>
            </div>
          )}

          {run?.stopReason && !isActive && (run.status === "FAILED" ? (
            <div className="ar-failure-note"><strong>终止原因</strong><div className="ar-failure-text vlm-mono">{run.stopReason}</div></div>
          ) : <div className="ar-sys-note"><span>终止原因：<code className="vlm-mono">{run.stopReason}</code></span></div>)}

          {!isActive && isOwner && run?.resumable && (
            <div className="ar-resume-banner">
              <span className="ar-resume-banner-text">
                当前运行尚未完成目标（已完成 {run.cardsCompleted}/{run.maxCards}），可原地接续、延续步数与 Token 累计
                {run.currentSessionId ? <>（将自动接管活跃会话 <code className="vlm-mono">{run.currentSessionId.slice(0, 8)}</code>）</> : null}
              </span>
              <button type="button" className="vlm-btn vlm-btn-cta vlm-btn-sm" disabled={busy} onClick={openResumeModal}><Play size={11} /> 继续运行</button>
            </div>
          )}
        </div>

        {isViewingRunningRound && isOwner && (
          <div className="ar-composer-wrap">
            <form className="ar-composer" onSubmit={e => { e.preventDefault(); submitSteer(); }}>
              <textarea
                ref={textareaRef} className="ar-composer-input" rows={1} value={steerText}
                onChange={e => setSteerText(e.target.value)}
                onKeyDown={(e: KeyboardEvent<HTMLTextAreaElement>) => { if (e.key === "Enter" && !e.shiftKey && !e.nativeEvent.isComposing) { e.preventDefault(); submitSteer(); } }}
                placeholder="给运行中的 Agent 发送实时引导消息…" aria-label="发送实时引导消息"
              />
              <div className="ar-composer-bar">
                <div className="ar-composer-actions">
                  {run && (
                    <div className={`agent-popover-anchor${pinnedPopover === "ctx" ? " is-open" : ""}`} onClick={e => e.stopPropagation()}>
                      <button type="button" className={`ar-ctx-ring-btn${ctxTone ? ` ${ctxTone}` : ""}`} aria-label="查看上下文占用与 Token 明细" onClick={() => setPinnedPopover(p => (p === "ctx" ? null : "ctx"))}>
                        {ctxRatio != null ? (
                          <svg width="20" height="20" viewBox="0 0 20 20" aria-hidden="true">
                            <circle cx="10" cy="10" r={CTX_RING_R} fill="none" stroke="currentColor" strokeOpacity="0.2" strokeWidth="2.2" />
                            <circle cx="10" cy="10" r={CTX_RING_R} fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeDasharray={CTX_RING_CIRC.toFixed(2)} strokeDashoffset={(CTX_RING_CIRC * (1 - ctxRatio)).toFixed(2)} transform="rotate(-90 10 10)" />
                          </svg>
                        ) : <span className="vlm-mono" style={{ fontSize: 11 }}>{formatTokens(run.contextTokens || 0)}</span>}
                      </button>
                      <div className="agent-popover agent-popover-up"><TokenBreakdownBody run={run} includeContext /></div>
                    </div>
                  )}
                  <button type="submit" className="ar-composer-send" disabled={busy || !steerText.trim()} title="发送引导消息 (Enter)" aria-label="发送引导消息"><ArrowUp size={15} /></button>
                </div>
              </div>
            </form>
          </div>
        )}
      </SlideOverDrawer>

      <Modal open={stopConfirmOpen} title="确认停止托管 Agent" captureEscape backdropClassName="vl-dialog-backdrop" modalClassName="vl-dialog-modal" closeLabel="关闭停止确认对话框" noScrollWrapper onClose={() => { if (!busy) setStopConfirmOpen(false); }}>
        <div className="vl-modal-body" style={{ display: "flex", flexDirection: "column", gap: 14 }}>
          <p className="vl-dialog-message">确定要立即停止当前运行中的托管 Agent 吗？停止后将中断当前模型调用并回收云电脑沙箱容器。</p>
          <VlCheckbox checked={giveUpOnStop} onChange={setGiveUpOnStop} label="同时放弃当前活跃会话并释放卡片锁（已提交验收的会话不受影响）" />
          <div className="vl-dialog-actions">
            <button type="button" className="vlm-btn" disabled={busy} onClick={() => setStopConfirmOpen(false)}>取消</button>
            <button type="button" className="vlm-btn is-danger" disabled={busy} onClick={() => void runAction(async () => {
              setRun(await apiFetch<AgentRunSummary>(`/api/agent/runs/${encodeURIComponent(runId)}/stop`, { method: "POST", body: JSON.stringify({ giveUpSession: giveUpOnStop }) }));
              setStopConfirmOpen(false);
            })}>{busy ? "停止中…" : "确认停止"}</button>
          </div>
        </div>
      </Modal>
      <Modal open={resumeConfirmOpen} title="继续运行当前托管 Agent" captureEscape backdropClassName="vl-dialog-backdrop" modalClassName="vl-dialog-modal" closeLabel="关闭恢复确认对话框" noScrollWrapper onClose={() => { if (!busy) setResumeConfirmOpen(false); }}>
        <div className="vl-modal-body" style={{ display: "flex", flexDirection: "column", gap: 14 }}>
          <p className="vl-dialog-message">
            将沿用当前运行记录继续执行（已完成 {run?.cardsCompleted ?? 0}/{run?.maxCards ?? 1} 张卡，步数、Token 与累计时长将继续累加；若存在未结束的活跃会话将自动接续当前轮次）。
          </p>
          <label className="vl-form" style={{ gap: 6 }}>
            <span style={{ fontSize: 12.5, color: "var(--text-2)" }}>云电脑沙箱节点</span>
            <VlSelect
              ariaLabel="选择恢复使用的云电脑沙箱节点"
              value={resumeNodeId}
              onChange={setResumeNodeId}
              options={[
                { value: "", label: run?.workerNodeName ? `自动选择（优先原节点 ${run.workerNodeName}）` : "自动选择可用节点" },
                ...resumeSandboxes.map(s => ({ value: s.id, label: `${s.nodeName}（空闲 ${s.freeSlots}/${s.configuredSlots}）` })),
              ]}
            />
          </label>
          <div className="vl-dialog-actions">
            <button type="button" className="vlm-btn" disabled={busy} onClick={() => setResumeConfirmOpen(false)}>取消</button>
            <button type="button" className="vlm-btn vlm-btn-cta" disabled={busy} onClick={() => void runAction(async () => {
              const updated = await apiFetch<AgentRunSummary>(`/api/agent/runs/${encodeURIComponent(runId)}/resume`, {
                method: "POST",
                body: JSON.stringify({ workerNodeId: resumeNodeId || null }),
              });
              setRun(updated);
              setResumeConfirmOpen(false);
              stickToBottomRef.current = true;
            })}>{busy ? "恢复中…" : "确认继续运行"}</button>
          </div>
        </div>
      </Modal>
    </>
  );
}
