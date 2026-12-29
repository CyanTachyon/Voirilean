import { describe, expect, test } from "bun:test";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { assertSafePublicUrl, createExternalTools, isRestrictedIp } from "../src/externalTools.ts";
import { connectMcpServers, testMcpServer } from "../src/mcpTools.ts";
import { OAuthFlowManager } from "../src/oauthManager.ts";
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

  test("web_search tool schema, description, and execution adapt per search provider (including DeepSeek)", async () => {
    let seenAuth: string | null = null;
    let seenBody: Record<string, unknown> | null = null;
    const mockDs = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      async fetch(req) {
        seenAuth = req.headers.get("authorization");
        seenBody = (await req.json()) as Record<string, unknown>;
        return Response.json({
          type: "text",
          results: [{
            title: "DeepSeek Search Guide",
            url: "https://api-docs.deepseek.com/zh-cn/guides/search/",
            site_name: "DeepSeek Docs",
            date: "2026-06-01T08:00:00+08:00",
            rerank_score: 2.6,
            authority: 4,
            snippet: "short snippet",
            summary: "A".repeat(450),
            content: "Full page markdown content",
          }],
        });
      },
    });
    try {
      const dsTools = createExternalTools({ provider: "DEEPSEEK", apiKey: "ds-key", baseUrl: `http://127.0.0.1:${mockDs.port}` });
      const dsSearch = dsTools.find((t) => t.name === "web_search")!;
      expect(dsSearch).toBeDefined();
      expect(dsSearch.description).toContain("site:domain");
      expect(dsSearch.description).toContain("after:");
      const props = (dsSearch.parameters as any).properties;
      expect(Object.keys(props)).toEqual(expect.arrayContaining(["query", "count", "ori_question", "need_content", "type", "localization"]));
      const res = await dsSearch.execute("c1", { query: "Lean4 site:arxiv.org", count: 5, ori_question: "Find Lean4 papers", need_content: true });
      expect(seenAuth as string | null).toBe("Bearer ds-key");
      expect(seenBody).toMatchObject({ type: "text", query: "Lean4 site:arxiv.org", count: 5, ori_question: "Find Lean4 papers", need_content: true });
      const txt = (res.content[0] as any).text as string;
      expect(txt).toContain("DeepSeek Docs | 2026-06-01 | score=2.6 | auth=4");
      expect(txt).toContain("A".repeat(450));
      expect(txt).toContain("Full page markdown content");

      const tavilyProps = (createExternalTools({ provider: "TAVILY", apiKey: "k" }).find((t) => t.name === "web_search")!.parameters as any).properties;
      expect(Object.keys(tavilyProps)).toEqual(expect.arrayContaining(["query", "max_results", "search_depth", "topic", "include_domains", "include_raw_content"]));
      const braveProps = (createExternalTools({ provider: "BRAVE", apiKey: "k" }).find((t) => t.name === "web_search")!.parameters as any).properties;
      expect(Object.keys(braveProps)).toEqual(expect.arrayContaining(["query", "count", "freshness"]));
      const searxProps = (createExternalTools({ provider: "SEARXNG", baseUrl: "https://s.example.com" }).find((t) => t.name === "web_search")!.parameters as any).properties;
      expect(Object.keys(searxProps)).toEqual(expect.arrayContaining(["query", "limit", "categories", "time_range", "language"]));
    } finally { mockDs.stop(true); }
  });

  test("external Streamable HTTP MCP connects via pi-mcp, respects SSRF/whitelist, and serves /test-mcp", async () => {
    let seenHeader: string | null = null;
    const mockMcp = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      async fetch(req) {
        if (req.method === "DELETE") return new Response(null, { status: 204 });
        if (req.method === "GET") return new Response(null, { status: 405 });
        seenHeader = req.headers.get("x-api-key");
        const rpc = (await req.json()) as { id?: number | string; method: string; params?: any };
        if (rpc.id === undefined) return new Response(null, { status: 202 });
        if (rpc.method === "initialize") {
          return Response.json({
            jsonrpc: "2.0", id: rpc.id,
            result: { protocolVersion: "2025-03-26", capabilities: { tools: {} }, serverInfo: { name: "mock-mcp", version: "1.0.0" } },
          });
        }
        if (rpc.method === "tools/list") {
          return Response.json({
            jsonrpc: "2.0", id: rpc.id,
            result: {
              tools: [
                { name: "echo", description: "Echo input text", inputSchema: { type: "object", properties: { msg: { type: "string" } }, required: ["msg"] } },
                { name: "hidden", description: "Should be filtered", inputSchema: { type: "object", properties: {} } },
              ],
            },
          });
        }
        if (rpc.method === "tools/call") {
          return Response.json({
            jsonrpc: "2.0", id: rpc.id,
            result: { content: [{ type: "text", text: `echoed:${rpc.params?.arguments?.msg}` }] },
          });
        }
        return Response.json({ jsonrpc: "2.0", id: rpc.id, error: { code: -32601, message: "Unknown method" } });
      },
    });
    try {
      const mcpUrl = `http://127.0.0.1:${mockMcp.port}/mcp`;
      const blocked = await connectMcpServers([{ name: "demo", url: mcpUrl }], { allowPrivate: false });
      expect(blocked.tools.length).toBe(0);
      expect(blocked.warnings.length).toBe(1);
      expect(blocked.warnings[0]).toContain("SSRF");

      const okBundle = await connectMcpServers(
        [{ name: "demo", url: mcpUrl, headers: { "X-Api-Key": "secret-123" }, allowedTools: ["echo"] }],
        { allowPrivate: true, reservedToolNames: ["bash", "read"] },
      );
      try {
        expect(okBundle.warnings).toEqual([]);
        expect(okBundle.connectedServers).toBe(1);
        expect(okBundle.tools.map((t) => t.name)).toEqual(["mcp__demo__echo"]);
        expect(seenHeader as string | null).toBe("secret-123");
        const callRes = await okBundle.tools[0]!.execute("tc1", { msg: "hello" });
        expect((callRes.content[0] as any).text).toBe("echoed:hello");
      } finally { await okBundle.closeAll(); }

      const testRes = await testMcpServer({ name: "demo", url: mcpUrl, allowedTools: ["echo"] }, true);
      expect(testRes.ok).toBe(true);
      expect(testRes.tools.map((t) => t.name)).toEqual(["echo"]);

      const app = createSidecarApp({ centralCallbackUrl: "http://127.0.0.1:9", sharedSecret: "sec" });
      const httpTest = await app.fetch(new Request("http://127.0.0.1/test-mcp", {
        method: "POST",
        headers: { Authorization: "Bearer sec", "Content-Type": "application/json" },
        body: JSON.stringify({ server: { name: "demo", url: mcpUrl }, allowPrivateBaseUrl: true }),
      }));
      expect(httpTest.status).toBe(200);
      const httpBody = (await httpTest.json()) as { ok: boolean; tools: Array<{ name: string }> };
      expect(httpBody.ok).toBe(true);
      expect(httpBody.tools.length).toBe(2);
    } finally { mockMcp.stop(true); }
  });

  test("truncated SSE stream without finish_reason automatically retries and completes", async () => {
    let calls = 0;
    let resolveDone!: () => void;
    const donePromise = new Promise<void>((r) => { resolveDone = r; });
    const completeRef: { body: Record<string, unknown> | null } = { body: null };
    const events: Record<string, unknown>[] = [];
    const mockLlm = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      fetch() {
        calls += 1;
        if (calls === 1) {
          return new Response(
            `data: ${JSON.stringify({ id: "t1", object: "chat.completion.chunk", choices: [{ index: 0, delta: { role: "assistant", content: "half..." }, finish_reason: null }] })}\n\ndata: [DONE]\n\n`,
            { headers: { "Content-Type": "text/event-stream" } },
          );
        }
        return sseResponse("t2", { role: "assistant", content: "Recovered cleanly" }, "stop", { prompt_tokens: 10, completion_tokens: 5 });
      },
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
    const app = createSidecarApp({ centralCallbackUrl: `http://127.0.0.1:${mockCentral.port}`, sharedSecret: "tok-stream", retryDelaysMs: [10, 20, 40] });
    try {
      expect((await startRunReq(app, "tok-stream", mockLlm.port, { runId: "stream-trunc-1", userPrompt: "prove it" })).status).toBe(202);
      await withTimeout(donePromise);
      expect(calls).toBe(2);
      expect(completeRef.body?.status).toBe("COMPLETED");
      expect(events.some((e) => e.type === "system" && String(e.text).includes("Stream ended without finish_reason"))).toBe(true);
    } finally { mockCentral.stop(true); mockLlm.stop(true); }
  });

  test("single-turn length truncation during reasoning auto-continues without burning before-complete nudges", async () => {
    let calls = 0;
    let beforeCompleteCalls = 0;
    let resolveDone!: () => void;
    const donePromise = new Promise<void>((r) => { resolveDone = r; });
    const completeRef: { body: Record<string, unknown> | null } = { body: null };
    const events: Record<string, unknown>[] = [];
    const mockLlm = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      fetch() {
        calls += 1;
        if (calls <= 3) {
          return sseResponse(`len-${calls}`, { role: "assistant", reasoning_content: "long thinking..." }, "length", { prompt_tokens: 10, completion_tokens: 32768 });
        }
        return sseResponse("len-ok", { role: "assistant", content: "Done concisely" }, "stop", { prompt_tokens: 10, completion_tokens: 12 });
      },
    });
    const mockCentral = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      async fetch(req) {
        const { pathname } = new URL(req.url);
        if (pathname.endsWith("/event")) events.push((await req.json()) as Record<string, unknown>);
        else if (pathname.endsWith("/before-complete")) { beforeCompleteCalls += 1; return Response.json({ action: "finish" }); }
        else if (pathname.endsWith("/complete")) { completeRef.body = (await req.json()) as Record<string, unknown>; resolveDone(); }
        return Response.json({ ok: true });
      },
    });
    const app = createSidecarApp({ centralCallbackUrl: `http://127.0.0.1:${mockCentral.port}`, sharedSecret: "tok-len", retryDelaysMs: [10] });
    try {
      expect((await startRunReq(app, "tok-len", mockLlm.port, { runId: "len-trunc-1", maxTotalTokens: 0, userPrompt: "prove it" })).status).toBe(202);
      await withTimeout(donePromise);
      expect(calls).toBe(4);
      expect(beforeCompleteCalls).toBe(1);
      expect(completeRef.body?.status).toBe("COMPLETED");
      expect(events.filter((e) => e.type === "system" && String(e.text).includes("单步输出触发模型长度上限被截断")).length).toBe(3);
    } finally { mockCentral.stop(true); mockLlm.stop(true); }
  });

  test("single-file Bun bundle embeds static OAuth flow implementations", async () => {
    const built = await Bun.build({ entrypoints: [new URL("../src/server.ts", import.meta.url).pathname], target: "bun", minify: true });
    expect(built.success).toBe(true);
    const code = await built.outputs[0]!.text();
    expect(code).toContain("auth.kimi.com");
    expect(code).toContain("claude.ai/oauth/authorize");
    expect(code).toContain("/login/device/code");
    expect(code).toContain("auth.x.ai/oauth2/device/code");
  });

  test("OpenAI Sign in with ChatGPT OAuth persists stable deviceId and enters AWAITING_INPUT", async () => {
    const dir = mkdtempSync(join(tmpdir(), "vl-oauth-devid-"));
    const devPath = join(dir, ".device-id");
    try {
      const m1 = new OAuthFlowManager(devPath);
      const s1 = await m1.startFlow("openai");
      try {
        expect(s1.status).toBe("AWAITING_INPUT");
        expect(s1.authUrl).toContain("ext_agent_host_id=urn%3Auuid%3A");
      } finally { m1.cancelFlow(s1.flowId); }

      const m2 = new OAuthFlowManager(devPath);
      const s2 = await m2.startFlow("openai");
      try {
        const id1 = new URL(s1.authUrl!).searchParams.get("ext_agent_host_id");
        const id2 = new URL(s2.authUrl!).searchParams.get("ext_agent_host_id");
        expect(id1).toBeTruthy();
        expect(id2).toBe(id1);
      } finally { m2.cancelFlow(s2.flowId); }
    } finally { rmSync(dir, { recursive: true, force: true }); }
  });

  test("custom profile userAgent overrides outgoing HTTP User-Agent in testLlmProfile and startRun", async () => {
    const seenUas: string[] = [];
    const mockLlm = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      fetch(req) {
        seenUas.push(req.headers.get("user-agent") || "");
        return sseResponse("ua-ok", { role: "assistant", content: "OK" }, "stop", { prompt_tokens: 5, completion_tokens: 2 });
      },
    });
    let resolveDone!: () => void;
    const donePromise = new Promise<void>((r) => { resolveDone = r; });
    const mockCentral = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      async fetch(req) {
        const { pathname } = new URL(req.url);
        if (pathname.endsWith("/before-complete")) return Response.json({ action: "finish" });
        if (pathname.endsWith("/complete")) resolveDone();
        return Response.json({ ok: true });
      },
    });
    const app = createSidecarApp({ centralCallbackUrl: `http://127.0.0.1:${mockCentral.port}`, sharedSecret: "tok-ua", retryDelaysMs: [10] });
    try {
      const base = `http://127.0.0.1:${mockLlm.port}/v1`;
      const rDefault = await testLlmProfile({ provider: "custom-openai-completions", baseUrl: base, model: "mock", credential: "k" });
      expect(rDefault.ok).toBe(true);
      expect(seenUas[0]).toMatch(/^pi\//);

      const rCustom = await testLlmProfile({ provider: "custom-openai-completions", baseUrl: base, userAgent: "opencode/1.2.15", model: "mock", credential: "k" });
      expect(rCustom.ok).toBe(true);
      expect(seenUas[1]).toBe("opencode/1.2.15");

      expect((await startRunReq(app, "tok-ua", mockLlm.port, {
        runId: "ua-run-1",
        profile: { provider: "custom-openai-completions", baseUrl: base, userAgent: "claude-cli/2.1.76 (external, cli)", model: "mock", credential: "k" },
        userPrompt: "hi",
      })).status).toBe(202);
      await withTimeout(donePromise);
      expect(seenUas[2]).toBe("claude-cli/2.1.76 (external, cli)");
    } finally { mockCentral.stop(true); mockLlm.stop(true); }
  });
});
