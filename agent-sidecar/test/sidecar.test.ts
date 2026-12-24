import { describe, expect, test } from "bun:test";
import { assertSafePublicUrl, createExternalTools, isRestrictedIp } from "../src/externalTools.ts";
import { createScopedModels, listCatalogProviders, resolveProfileModel } from "../src/providers.ts";
import {
  classifyLlmError, computeRetryDelayMs, DEFAULT_RETRY_DELAYS_MS,
  extractRetryAfterMs, resolveThinkingLevel, testLlmProfile,
} from "../src/runController.ts";
import { callSandboxTool } from "../src/sandboxTools.ts";
import { createSidecarApp, verifyBearerSecret } from "../src/server.ts";

const sseResponse = (id: string, delta: Record<string, unknown>, finish: string, usage: Record<string, unknown>) =>
  new Response([
    `data: ${JSON.stringify({ id, object: "chat.completion.chunk", choices: [{ index: 0, delta, finish_reason: null }] })}`,
    `data: ${JSON.stringify({ id, object: "chat.completion.chunk", choices: [{ index: 0, delta: {}, finish_reason: finish }], usage })}`,
    "data: [DONE]", "",
  ].join("\n\n"), { headers: { "Content-Type": "text/event-stream" } });

const startRunReq = (app: ReturnType<typeof createSidecarApp>, secret: string, llmPort: number | undefined, extra: Record<string, unknown>) =>
  app.fetch(new Request("http://127.0.0.1/runs/start", {
    method: "POST",
    headers: { Authorization: `Bearer ${secret}`, "Content-Type": "application/json" },
    body: JSON.stringify({
      profile: { provider: "custom-openai-completions", baseUrl: `http://127.0.0.1:${llmPort}/v1`, model: "mock", credential: "k" },
      systemPrompt: "sys", maxSteps: 10, maxTotalTokens: 10000, ...extra,
    }),
  }));

const withTimeout = <T>(p: Promise<T>, ms = 8000) =>
  Promise.race([p, new Promise<never>((_, rej) => setTimeout(() => rej(new Error("timeout")), ms))]);

describe("agent-sidecar", () => {
  test("bearer secret constant-time auth", () => {
    expect(verifyBearerSecret("Bearer s3cr3t", "s3cr3t")).toBe(true);
    expect(verifyBearerSecret("Bearer wrong!", "s3cr3t")).toBe(false);
    expect(verifyBearerSecret(null, "s3cr3t")).toBe(false);
  });

  test("SSRF guard blocks restricted IPs and local hosts", async () => {
    for (const ip of ["127.0.0.1", "10.0.0.5", "169.254.169.254", "172.16.1.1", "192.168.1.1", "100.64.0.1", "::1", "fc00::1", "::ffff:127.0.0.1"]) {
      expect(isRestrictedIp(ip)).toBe(true);
    }
    expect(isRestrictedIp("8.8.8.8")).toBe(false);
    for (const bad of ["http://127.0.0.1:5432/", "https://localhost/secret", "https://user:pass@example.com"]) {
      await expect(assertSafePublicUrl(bad)).rejects.toThrow();
    }
  });

  test("pi-ai catalog exposes 40+ builtin providers + custom relays & OAuth metadata", () => {
    const providers = listCatalogProviders();
    expect(providers.length).toBeGreaterThanOrEqual(45);
    const byId = new Map(providers.map((p) => [p.id, p]));
    expect(byId.get("openai")?.supportsApiKey).toBe(true);
    expect(byId.get("openai-codex")?.supportsOAuth).toBe(true);
    expect(byId.get("openai-codex")?.isSubscription).toBe(true);
    expect(byId.get("anthropic")?.supportsOAuth).toBe(true);
    expect(byId.get("github-copilot")?.supportsOAuth).toBe(true);
    expect(byId.get("kimi-coding")?.supportsOAuth).toBe(true);
    expect(byId.get("deepseek")?.supportsApiKey).toBe(true);
    expect(byId.get("custom-openai-responses")?.supportsApiKey).toBe(true);

    const dsModels = createScopedModels({ provider: "deepseek", model: "deepseek-reasoner", credential: "k" });
    const dsModel = resolveProfileModel(dsModels, { provider: "deepseek", model: "deepseek-reasoner", credential: "k" });
    expect(dsModel.api).toBe("openai-completions");
    expect(dsModel.id).toBe("deepseek-reasoner");
    expect(resolveThinkingLevel("HIGH")).toBe("high");
    expect(resolveThinkingLevel("invalid")).toBe("off");

    const mistral = byId.get("mistral");
    const mMed = mistral?.models.find((m) => m.id === "mistral-medium-2604");
    const vox = mistral?.models.find((m) => m.id === "voxtral-small-latest");
    if (mMed) expect(mMed.thinkingLevels).toEqual(["off", "high"]);
    if (vox) expect(vox.thinkingLevels).toEqual([]);
  });

  test("retry schedule defaults to 8 attempts and caps server Retry-After at 60s", () => {
    expect(DEFAULT_RETRY_DELAYS_MS).toHaveLength(8);
    expect(extractRetryAfterMs("HTTP 429 Too Many Requests; retry-after: 12")).toBe(12_000);
    expect(extractRetryAfterMs("Rate limited, please try again in 180 seconds")).toBe(180_000);
    expect(computeRetryDelayMs(2_000, "retry-after: 12")).toBe(12_000);
    expect(computeRetryDelayMs(2_000, "retry after 180s")).toBe(60_000);
    expect(computeRetryDelayMs(30_000, "retry after 5s")).toBe(30_000);
  });

  test("LLM error classification separates quota, auth, retryable, and fatal", () => {
    expect(classifyLlmError("HTTP 402 insufficient_quota: check billing")).toBe("quota");
    expect(classifyLlmError("Error: Your credit balance is too low")).toBe("quota");
    expect(classifyLlmError("HTTP 401 invalid_api_key")).toBe("auth");
    expect(classifyLlmError("invalid_grant token expired")).toBe("auth");
    expect(classifyLlmError("HTTP 429 Too Many Requests: rate limit exceeded")).toBe("retryable");
    expect(classifyLlmError("503 Service Unavailable overloaded")).toBe("retryable");
    expect(classifyLlmError("fetch failed: ECONNRESET")).toBe("retryable");
    expect(classifyLlmError("Invalid JSON schema parameter")).toBe("fatal");
  });

  test("server enforces auth, serves /providers, and forwards sandbox tool callback", async () => {
    const app = createSidecarApp({ centralCallbackUrl: "http://127.0.0.1:1", sharedSecret: "tok-xyz" });
    expect((await app.fetch(new Request("http://127.0.0.1/health"))).status).toBe(401);
    expect((await app.fetch(new Request("http://127.0.0.1/health", { headers: { Authorization: "Bearer tok-xyz" } }))).status).toBe(200);
    const provResp = await app.fetch(new Request("http://127.0.0.1/providers", { headers: { Authorization: "Bearer tok-xyz" } }));
    expect(provResp.status).toBe(200);
    expect(((await provResp.json()) as Array<{ id: string }>).some((p) => p.id === "openai-codex")).toBe(true);

    const mockCentral = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      fetch: (req) => req.headers.get("X-Sidecar-Secret") !== "cb-sec"
        ? new Response("forbidden", { status: 403 })
        : Response.json({ ok: true, contentText: "hello sandbox", imageBase64: "AAAA", imageMime: "image/png", exitCode: 0 }),
    });
    try {
      const res = await callSandboxTool({ centralCallbackUrl: `http://127.0.0.1:${mockCentral.port}`, secret: "cb-sec", runId: "r1" }, { op: "READ", path: "page.png" });
      expect(res.isError).toBe(false);
      expect(res.content).toHaveLength(2);
      expect(res.content[1]).toEqual({ type: "image", data: "AAAA", mimeType: "image/png" });
    } finally { mockCentral.stop(true); }
  });

  test("429 retry, premature-stop nudge, and AUTO_LOOP runId reuse with cumulative counters", async () => {
    let llmCalls = 0, nudgedOnce = false, completions = 0, secondStartStatus = 0;
    const secondCompleteRef: { body: Record<string, unknown> | null } = { body: null };
    let resolveDone!: () => void;
    const donePromise = new Promise<void>((r) => { resolveDone = r; });

    const mockLlm = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      fetch: () => ++llmCalls === 1
        ? Response.json({ error: { message: "Rate limit exceeded (429)" } }, { status: 429 })
        : sseResponse("c1", { role: "assistant", content: "Done." }, "stop", { prompt_tokens: 100, completion_tokens: 20 }),
    });

    let appRef!: ReturnType<typeof createSidecarApp>;
    const mockCentral = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      async fetch(req) {
        const { pathname } = new URL(req.url);
        if (pathname.endsWith("/before-complete")) {
          if (!nudgedOnce) { nudgedOnce = true; return Response.json({ action: "nudge", message: "Session still ACTIVE, please run finish." }); }
          return Response.json({ action: "finish" });
        }
        if (pathname.endsWith("/complete")) {
          const body = (await req.json()) as Record<string, unknown>;
          if (++completions === 1) {
            secondStartStatus = (await startRunReq(appRef, "tok-loop", mockLlm.port, {
              runId: "loop-run-1", userPrompt: "card 2",
              initialStepCount: Number(body.stepCount), initialPromptTokens: Number(body.promptTokens), initialCompletionTokens: Number(body.completionTokens),
            })).status;
          } else { secondCompleteRef.body = body; resolveDone(); }
        }
        return Response.json({ ok: true });
      },
    });

    appRef = createSidecarApp({ centralCallbackUrl: `http://127.0.0.1:${mockCentral.port}`, sharedSecret: "tok-loop", retryDelaysMs: [10, 20, 30] });
    try {
      expect((await startRunReq(appRef, "tok-loop", mockLlm.port, { runId: "loop-run-1", userPrompt: "card 1" })).status).toBe(202);
      await withTimeout(donePromise);
      expect(llmCalls).toBe(4);
      expect(nudgedOnce).toBe(true);
      expect(secondStartStatus).toBe(202);
      expect(completions).toBe(2);
      expect(Number(secondCompleteRef.body?.stepCount)).toBe(3);
      expect(Number(secondCompleteRef.body?.promptTokens)).toBe(300);
      expect(Number(secondCompleteRef.body?.completionTokens)).toBe(60);
      expect(Number(secondCompleteRef.body?.cacheWriteTokens)).toBe(0);
      expect(Number(secondCompleteRef.body?.contextTokens)).toBe(120);
      expect(appRef.manager.activeCount()).toBe(0);
    } finally { mockCentral.stop(true); mockLlm.stop(true); }
  });

  test("Loogle query error is non-fatal feedback and 6 consecutive tool errors do not abort run", async () => {
    const origFetch = globalThis.fetch;
    globalThis.fetch = (async (input: any) =>
      String(input).startsWith("https://loogle.lean-lang.org/json")
        ? Response.json({ error: "unknown identifier 'AnalyticAt.eqOn'" })
        : origFetch(input)) as typeof fetch;
    try {
      const res = await createExternalTools().find((t) => t.name === "loogle_search")!.execute("call-1", { query: "AnalyticAt.eqOn" });
      expect((res as any).isError).toBeFalsy();
      expect((res.content[0] as any).text).toContain("Loogle query feedback (no match)");
    } finally { globalThis.fetch = origFetch; }

    let llmCalls = 0, toolCalls = 0;
    const finalBody: { body: Record<string, unknown> | null } = { body: null };
    let resolveDone!: () => void;
    const donePromise = new Promise<void>((r) => { resolveDone = r; });

    const mockLlm = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      fetch: () => ++llmCalls <= 6
        ? sseResponse(`tc${llmCalls}`, { role: "assistant", tool_calls: [{ index: 0, id: `call_${llmCalls}`, type: "function", function: { name: "bash", arguments: '{"command":"rg missing"}' } }] }, "tool_calls", { prompt_tokens: 10, completion_tokens: 5 })
        : sseResponse("ok", { role: "assistant", content: "Recovered cleanly." }, "stop", { prompt_tokens: 10, completion_tokens: 5 }),
    });
    const mockCentral = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      async fetch(req) {
        const { pathname } = new URL(req.url);
        if (pathname.endsWith("/sandbox-tool")) { toolCalls += 1; return Response.json({ ok: false, contentText: "", exitCode: 1, error: null }); }
        if (pathname.endsWith("/before-complete")) return Response.json({ action: "finish" });
        if (pathname.endsWith("/complete")) { finalBody.body = (await req.json()) as Record<string, unknown>; resolveDone(); }
        return Response.json({ ok: true });
      },
    });
    const app = createSidecarApp({ centralCallbackUrl: `http://127.0.0.1:${mockCentral.port}`, sharedSecret: "tok-err" });
    try {
      expect((await startRunReq(app, "tok-err", mockLlm.port, { runId: "err-tol-1", userPrompt: "search 6 times", maxSteps: 20 })).status).toBe(202);
      await withTimeout(donePromise);
      expect(toolCalls).toBe(6);
      expect(finalBody.body?.status).toBe("COMPLETED");
    } finally { mockCentral.stop(true); mockLlm.stop(true); }
  });

  test("total token budget includes cacheRead + cacheWrite and emits contextTokens", async () => {
    let resolveDone!: () => void;
    const donePromise = new Promise<void>((r) => { resolveDone = r; });
    const completeRef: { body: Record<string, unknown> | null } = { body: null };
    const events: Record<string, unknown>[] = [];
    const mockLlm = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      fetch: () => sseResponse("tok1", { role: "assistant", content: "Done" }, "stop", { prompt_tokens: 1000, completion_tokens: 50, prompt_tokens_details: { cached_tokens: 800, cache_write_tokens: 100 } }),
    });
    const mockCentral = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      async fetch(req) {
        const { pathname } = new URL(req.url);
        if (pathname.endsWith("/event")) events.push((await req.json()) as Record<string, unknown>);
        else if (pathname.endsWith("/before-complete")) return Response.json({ action: "finish" });
        else if (pathname.endsWith("/complete")) { completeRef.body = (await req.json()) as Record<string, unknown>; resolveDone(); }
        return Response.json({ ok: true });
      },
    });
    const app = createSidecarApp({ centralCallbackUrl: `http://127.0.0.1:${mockCentral.port}`, sharedSecret: "tok-budget" });
    try {
      expect((await startRunReq(app, "tok-budget", mockLlm.port, { runId: "budget-run-1", userPrompt: "test", maxTotalTokens: 500 })).status).toBe(202);
      await withTimeout(donePromise);
      const ev = events.find((e) => e.type === "assistant");
      expect(Number(ev?.promptTokens)).toBe(100);
      expect(Number(ev?.cachedTokens)).toBe(800);
      expect(Number(ev?.cacheWriteTokens)).toBe(100);
      expect(Number(ev?.completionTokens)).toBe(50);
      expect(Number(ev?.contextTokens)).toBe(1050);
      expect(completeRef.body?.status).toBe("FAILED");
      expect(String(completeRef.body?.stopReason)).toContain("max_tokens_reached (1050/500)");
    } finally { mockCentral.stop(true); mockLlm.stop(true); }
  });

  test("opencode-go sends x-opencode-session header during profile test", async () => {
    let seenSessionHeader: string | null = null;
    const mockOpenCode = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      fetch(req) {
        seenSessionHeader = req.headers.get("x-opencode-session");
        return Response.json({ error: { message: "mock ok" } }, { status: 400 });
      },
    });
    try {
      await testLlmProfile({ provider: "opencode-go", model: "minimax-m3", baseUrl: `http://127.0.0.1:${mockOpenCode.port}/v1`, credential: "k" });
      expect(seenSessionHeader).toBeTruthy();
      expect(seenSessionHeader!).toMatch(/^vl-test-/);
    } finally { mockOpenCode.stop(true); }
  });
});
