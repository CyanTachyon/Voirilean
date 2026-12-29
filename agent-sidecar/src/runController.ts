import { Agent, type AgentEvent, type ThinkingLevel } from "@earendil-works/pi-agent-core";
import { normalizeContext, type AssistantMessage, type ClientIdentity } from "@earendil-works/pi-ai";
import { createExternalTools, type WebSearchConfigDto } from "./externalTools.ts";
import { connectMcpServers, type ConnectedMcpBundle, type McpServerConfigDto } from "./mcpTools.ts";
import { createScopedModels, resolveProfileModel, type ProfilePayload } from "./providers.ts";
import { createSandboxTools } from "./sandboxTools.ts";

export type { ProfilePayload } from "./providers.ts";

export interface StartRunPayload {
  runId: string;
  attemptId?: string;
  profile: ProfilePayload;
  systemPrompt: string;
  userPrompt: string;
  maxSteps: number;
  maxTotalTokens: number;
  initialStepCount?: number;
  initialPromptTokens?: number;
  initialCompletionTokens?: number;
  initialCachedTokens?: number;
  initialCacheWriteTokens?: number;
  webSearch?: WebSearchConfigDto;
  mcpServers?: McpServerConfigDto[];
  allowPrivateBaseUrl?: boolean;
}

const VALID_THINKING = new Set<ThinkingLevel>(["off", "minimal", "low", "medium", "high", "xhigh", "max"]);
export const MAX_RETRY_DELAY_MS = 60_000;
export const DEFAULT_RETRY_DELAYS_MS: readonly number[] = [2_000, 4_000, 8_000, 16_000, 30_000, 60_000, 60_000, 60_000];

export function resolveThinkingLevel(raw?: string | null): ThinkingLevel {
  const norm = (raw || "").trim().toLowerCase() as ThinkingLevel;
  return VALID_THINKING.has(norm) ? norm : "off";
}

export type LlmErrorKind = "quota" | "auth" | "retryable" | "fatal";

export function classifyLlmError(raw?: string | null): LlmErrorKind {
  const msg = (raw || "").toLowerCase();
  if (!msg) return "fatal";
  if (/(insufficient_quota|quota exceeded|credit balance|billing|out of credits|usage limit|\b402\b)/.test(msg)) return "quota";
  if (/(invalid_api_key|incorrect api key|invalid_grant|unauthorized|authentication|\b401\b|\b403\b)/.test(msg)) return "auth";
  if (/(rate[_\s-]?limit|too many requests|overloaded|timeout|timed out|econnreset|etimedout|fetch failed|socket|network|\b429\b|\b500\b|\b502\b|\b503\b|\b504\b|\b529\b)/.test(msg)) return "retryable";
  return "fatal";
}

export function extractRetryAfterMs(raw?: string | null): number | null {
  const m = raw?.match(/(?:retry[-_\s]?after[:\s=]+|try again in\s+|retry in\s+)(\d+(?:\.\d+)?)\s*(ms|milliseconds?|s|sec|seconds?)?/i);
  const val = m ? Number(m[1]) : NaN;
  if (!Number.isFinite(val) || val <= 0) return null;
  const unit = (m?.[2] || "s").toLowerCase();
  return Math.round(unit.startsWith("ms") || unit.startsWith("milli") ? val : val * 1000);
}

export function computeRetryDelayMs(baseDelayMs: number, errMsg?: string | null): number {
  const hinted = extractRetryAfterMs(errMsg);
  return Math.min(MAX_RETRY_DELAY_MS, hinted != null ? Math.max(baseDelayMs, hinted) : baseDelayMs);
}

function abortableSleep(ms: number, signal?: AbortSignal): Promise<boolean> {
  if (signal?.aborted) return Promise.resolve(false);
  return new Promise((resolve) => {
    const onAbort = () => { clearTimeout(timer); resolve(false); };
    const timer = setTimeout(() => { signal?.removeEventListener("abort", onAbort); resolve(true); }, ms);
    signal?.addEventListener("abort", onAbort, { once: true });
  });
}

export function buildClientIdentity(profile: Pick<ProfilePayload, "userAgent">): ClientIdentity | undefined {
  const ua = (profile.userAgent || "").trim();
  return ua ? { userAgent: { custom: ua }, attribution: null } : undefined;
}

export async function testLlmProfile(
  profile: ProfilePayload,
  onOAuthRefresh?: (credJson: string) => Promise<void> | void,
): Promise<{ ok: boolean; latencyMs: number; replyPreview?: string; error?: string }> {
  const start = Date.now();
  try {
    const models = createScopedModels(profile, onOAuthRefresh ? (c) => onOAuthRefresh(JSON.stringify(c)) : undefined);
    const model = resolveProfileModel(models, profile);
    const ctx = normalizeContext({ systemPrompt: "Reply briefly with OK.", messages: [{ role: "user", content: "Ping. Reply with OK.", timestamp: Date.now() }] });
    const identity = buildClientIdentity(profile);
    const msg = await models.streamSimple(model, ctx, { maxTokens: 32, sessionId: `vl-test-${crypto.randomUUID()}`, ...(identity ? { identity } : {}) }).result();
    if (msg.stopReason === "error" || msg.stopReason === "aborted") {
      return { ok: false, latencyMs: Date.now() - start, error: msg.errorMessage || `Provider stopped: ${msg.stopReason}` };
    }
    const text = msg.content.filter((c): c is { type: "text"; text: string } => c.type === "text").map((c) => c.text).join("").trim().slice(0, 120);
    return { ok: true, latencyMs: Date.now() - start, replyPreview: text || "(empty reply)" };
  } catch (err) {
    return { ok: false, latencyMs: Date.now() - start, error: err instanceof Error ? err.message : String(err) };
  }
}

export class SidecarRunManager {
  private readonly runs = new Map<string, { agent: Agent; abortedBy: string | null; abortCtrl: AbortController }>();

  constructor(
    private readonly centralCallbackUrl: string,
    private readonly sharedSecret: string,
    private readonly retryDelaysMs: readonly number[] = DEFAULT_RETRY_DELAYS_MS,
  ) {}

  private async postCallback(path: string, body: unknown): Promise<Response | null> {
    try {
      return await fetch(`${this.centralCallbackUrl}${path}`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "X-Sidecar-Secret": this.sharedSecret },
        body: JSON.stringify(body),
      });
    } catch { return null; }
  }

  async notifyOAuthRefresh(profileId: string | null | undefined, credJson: string): Promise<void> {
    if (profileId) await this.postCallback(`/internal/agent-callback/oauth-refresh/${encodeURIComponent(profileId)}`, { credentialJson: credJson });
  }

  startRun(payload: StartRunPayload): void {
    if (this.runs.has(payload.runId)) throw new Error(`Run ${payload.runId} is already active in sidecar`);
    const runPath = `/internal/agent-callback/${encodeURIComponent(payload.runId)}`;
    const emit = (ev: Record<string, unknown>) =>
      this.runs.get(payload.runId) === entry ? this.postCallback(`${runPath}/event`, { ts: Date.now(), ...ev }) : Promise.resolve(null);

    const models = createScopedModels(payload.profile, (u) => this.notifyOAuthRefresh(payload.profile.profileId, JSON.stringify(u)));
    const model = resolveProfileModel(models, payload.profile);
    const abortCtrl = new AbortController();
    const baseTools = [
      ...createSandboxTools({ centralCallbackUrl: this.centralCallbackUrl, secret: this.sharedSecret, runId: payload.runId }),
      ...createExternalTools(payload.webSearch),
    ];
    const agent = new Agent({
      initialState: {
        systemPrompt: payload.systemPrompt, model,
        thinkingLevel: resolveThinkingLevel(payload.profile.reasoningEffort),
        tools: baseTools,
      },
      identity: buildClientIdentity(payload.profile),
      streamFn: (m, ctx, opts) => models.streamSimple(m, ctx, { ...opts, sessionId: opts?.sessionId || payload.runId }),
      toolExecution: "sequential",
      steeringMode: "one-at-a-time",
    });
    const entry = { agent, abortedBy: null as string | null, abortCtrl };
    this.runs.set(payload.runId, entry);

    let stepCount = payload.initialStepCount ?? 0;
    let promptTokens = payload.initialPromptTokens ?? 0;
    let completionTokens = payload.initialCompletionTokens ?? 0;
    let cachedTokens = payload.initialCachedTokens ?? 0;
    let cacheWriteTokens = payload.initialCacheWriteTokens ?? 0;
    let contextTokens = 0;
    let consecutiveRetries = 0;
    let consecutiveLengthTruncations = 0;
    let lastStopReason: string | null = null;
    const errState: { text: string | null } = { text: null };
    const metrics = () => ({ stepCount, promptTokens, completionTokens, cachedTokens, cacheWriteTokens, contextTokens });

    agent.subscribe(async (ev: AgentEvent) => {
      if (ev.type === "tool_execution_start") {
        await emit({ type: "tool_start", step: stepCount + 1, toolName: ev.toolName, toolArgs: JSON.stringify(ev.args ?? {}).slice(0, 4000) });
      } else if (ev.type === "tool_execution_end") {
        const blocks = Array.isArray(ev.result?.content) ? ev.result.content : [];
        const textOut = blocks.filter((b: any) => b?.type === "text" && typeof b.text === "string").map((b: any) => b.text).join("\n").slice(0, 8000);
        const img = blocks.find((b: any) => b?.type === "image" && typeof b.data === "string");
        await emit({ type: "tool_end", step: stepCount + 1, toolName: ev.toolName, toolResult: textOut, isError: Boolean(ev.isError), imageBase64: img?.data ?? null, imageMime: img?.mimeType ?? null });
      } else if (ev.type === "message_end" && ev.message.role === "assistant") {
        const am = ev.message as AssistantMessage;
        lastStopReason = am.stopReason ?? null;
        if (am.stopReason === "error") { errState.text = am.errorMessage || "LLM provider returned an error"; return; }
        errState.text = null; consecutiveRetries = 0; stepCount += 1;
        if (am.stopReason !== "length") consecutiveLengthTruncations = 0;
        const stepIn = am.usage?.input || 0, stepOut = am.usage?.output || 0;
        const stepCR = am.usage?.cacheRead || 0, stepCW = am.usage?.cacheWrite || 0;
        promptTokens += stepIn; completionTokens += stepOut; cachedTokens += stepCR; cacheWriteTokens += stepCW;
        contextTokens = Math.max(stepIn + stepOut + stepCR + stepCW, am.usage?.totalTokens || 0);
        const thinking = am.content.filter((c) => c.type === "thinking").map((c) => (c as { thinking: string }).thinking).join("\n").trim().slice(0, 6000);
        const reply = am.content.filter((c) => c.type === "text").map((c) => (c as { text: string }).text).join("\n").trim().slice(0, 8000);
        if (thinking) await emit({ type: "thinking", step: stepCount, text: thinking });
        await emit({ type: "assistant", step: stepCount, text: reply, isError: false, ...metrics() });
        const totalTokens = promptTokens + completionTokens + cachedTokens + cacheWriteTokens;
        if (!entry.abortedBy && payload.maxSteps > 0 && stepCount >= payload.maxSteps) { entry.abortedBy = `max_steps_reached (${payload.maxSteps})`; agent.abort(); }
        else if (!entry.abortedBy && payload.maxTotalTokens > 0 && totalTokens >= payload.maxTotalTokens) { entry.abortedBy = `max_tokens_reached (${totalTokens}/${payload.maxTotalTokens})`; agent.abort(); }
      }
    });

    void (async () => {
      let done: Record<string, unknown>;
      let mcp: ConnectedMcpBundle | null = null;
      try {
        if (payload.mcpServers?.length && !entry.abortedBy) {
          mcp = await connectMcpServers(payload.mcpServers, {
            allowPrivate: payload.allowPrivateBaseUrl,
            reservedToolNames: baseTools.map((t) => t.name),
            signal: abortCtrl.signal,
          });
          for (const warn of mcp.warnings) await emit({ type: "system", step: stepCount, text: warn, isError: true });
          if (mcp.tools.length > 0) {
            agent.state.tools = [...baseTools, ...mcp.tools];
            await emit({ type: "system", step: stepCount, text: `已挂载 ${mcp.tools.length} 个外部 MCP 工具（来自 ${mcp.connectedServers} 个服务器）` });
          }
        }
        let nextPrompt: string | null = payload.userPrompt;
        while (true) {
          errState.text = null;
          lastStopReason = null;
          if (nextPrompt !== null) { const msg = nextPrompt; nextPrompt = null; await agent.prompt(msg); }
          else await agent.continue();
          await agent.waitForIdle();
          if (entry.abortedBy) break;

          const errMsg = errState.text as string | null;
          if (errMsg) {
            if (consecutiveRetries < this.retryDelaysMs.length) {
              const delayMs = computeRetryDelayMs(this.retryDelaysMs[consecutiveRetries++]!, errMsg);
              await emit({ type: "system", step: stepCount, text: `模型调用异常，${Math.round(delayMs / 1000)}s 后第 ${consecutiveRetries}/${this.retryDelaysMs.length} 次退避重试：${errMsg.slice(0, 300)}`, isError: true });
              if (!(await abortableSleep(delayMs, abortCtrl.signal)) || entry.abortedBy) break;
              const msgs = agent.state.messages;
              if (msgs.length > 0 && msgs[msgs.length - 1]?.role === "assistant") agent.state.messages = msgs.slice(0, -1);
              continue;
            }
            const kind = classifyLlmError(errMsg);
            const prefix = kind === "quota" ? "quota_exhausted" : kind === "auth" ? "auth_failed" : "llm_error";
            errState.text = `${prefix}: ${errMsg}`;
            await emit({ type: "error", step: stepCount, text: errState.text, isError: true });
            break;
          }

          if (this.runs.get(payload.runId) !== entry) break;
          if (lastStopReason === "length" && consecutiveLengthTruncations < 4) {
            consecutiveLengthTruncations += 1;
            await emit({
              type: "system",
              step: stepCount,
              text: `单步输出触发模型长度上限被截断（${consecutiveLengthTruncations}/4），已自动引导精简思考并立即调用工具继续…`,
            });
            nextPrompt = "Your previous response hit the single-turn output token limit (stopReason=length) during reasoning before emitting a tool call. Keep reasoning brief and immediately execute the next concrete tool call (write/edit files, or run vl.sh check/finish/split/giveup).";
            continue;
          }
          const checkResp = await this.postCallback(`${runPath}/before-complete`, metrics());
          const decision = checkResp?.ok ? ((await checkResp.json().catch(() => null)) as { action?: string; message?: string } | null) : null;
          if (decision?.action === "nudge" && decision.message && !entry.abortedBy && this.runs.get(payload.runId) === entry) {
            await emit({ type: "system", step: stepCount, text: "检测到会话仍处于 ACTIVE 未提交验收，自动续推引导模型继续完成…" });
            nextPrompt = decision.message;
            continue;
          }
          break;
        }
        const status = entry.abortedBy ? (entry.abortedBy === "user_stopped" ? "STOPPED" : "FAILED") : errState.text ? "FAILED" : "COMPLETED";
        done = { attemptId: payload.attemptId ?? null, status, stopReason: entry.abortedBy || errState.text || "completed", ...metrics() };
      } catch (err) {
        done = { attemptId: payload.attemptId ?? null, status: entry.abortedBy === "user_stopped" ? "STOPPED" : "FAILED", stopReason: entry.abortedBy || (err instanceof Error ? err.message : String(err)), ...metrics() };
      } finally {
        await mcp?.closeAll().catch(() => {});
        if (this.runs.get(payload.runId) === entry) this.runs.delete(payload.runId);
      }
      await this.postCallback(`${runPath}/complete`, done);
    })();
  }

  stopRun(runId: string, reason = "user_stopped"): boolean {
    const entry = this.runs.get(runId);
    if (!entry) return false;
    entry.abortedBy = reason; entry.abortCtrl.abort(); entry.agent.abort();
    this.runs.delete(runId);
    return true;
  }

  steerRun(runId: string, message: string): boolean {
    const entry = this.runs.get(runId);
    if (!entry) return false;
    entry.agent.steer({ role: "user", content: message, timestamp: Date.now() });
    return true;
  }

  activeCount(): number { return this.runs.size; }
}
