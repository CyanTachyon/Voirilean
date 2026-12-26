import { timingSafeEqual } from "node:crypto";
import { testMcpServer, type McpServerConfigDto } from "./mcpTools.ts";
import { OAuthFlowManager } from "./oauthManager.ts";
import { listCatalogProviders } from "./providers.ts";
import { SidecarRunManager, testLlmProfile, type ProfilePayload, type StartRunPayload } from "./runController.ts";

export function verifyBearerSecret(authHeader: string | null, expectedSecret: string): boolean {
  if (!authHeader || !expectedSecret) return false;
  const a = Buffer.from(authHeader, "utf8");
  const b = Buffer.from(`Bearer ${expectedSecret}`, "utf8");
  return a.length === b.length && timingSafeEqual(a, b);
}

const errMsg = (err: unknown) => (err instanceof Error ? err.message : String(err));

export function createSidecarApp(opts: { centralCallbackUrl: string; sharedSecret: string; retryDelaysMs?: readonly number[] }) {
  const manager = new SidecarRunManager(opts.centralCallbackUrl, opts.sharedSecret, opts.retryDelaysMs);
  const oauth = new OAuthFlowManager();

  return {
    manager,
    oauth,
    async fetch(req: Request): Promise<Response> {
      if (!verifyBearerSecret(req.headers.get("authorization"), opts.sharedSecret)) return Response.json({ error: "Unauthorized" }, { status: 401 });
      const { pathname } = new URL(req.url);
      const param = (method: string, re: RegExp) => (req.method === method ? pathname.match(re)?.[1] : null);

      if (req.method === "GET" && pathname === "/health") return Response.json({ ok: true, activeRuns: manager.activeCount() });
      if (req.method === "GET" && pathname === "/providers") return Response.json(listCatalogProviders());
      if (req.method === "POST" && pathname === "/test-profile") {
        const body = (await req.json()) as ProfilePayload;
        return Response.json(await testLlmProfile(body, (c) => manager.notifyOAuthRefresh(body.profileId, c)));
      }
      if (req.method === "POST" && pathname === "/test-mcp") {
        const body = (await req.json()) as { server?: McpServerConfigDto; allowPrivateBaseUrl?: boolean };
        if (!body.server?.url?.trim()) return Response.json({ ok: false, latencyMs: 0, tools: [], error: "Missing MCP server url" }, { status: 400 });
        return Response.json(await testMcpServer(body.server, Boolean(body.allowPrivateBaseUrl)));
      }
      if (req.method === "POST" && pathname === "/oauth/start") {
        try {
          const { provider } = (await req.json()) as { provider?: string };
          if (!provider?.trim()) return Response.json({ error: "Missing provider" }, { status: 400 });
          return Response.json(await oauth.startFlow(provider.trim()), { status: 201 });
        } catch (err) { return Response.json({ error: errMsg(err) }, { status: 400 }); }
      }
      const oGet = param("GET", /^\/oauth\/flows\/([^/]+)$/);
      if (oGet) {
        const snap = oauth.getFlow(decodeURIComponent(oGet));
        return snap ? Response.json(snap) : Response.json({ error: "Flow not found" }, { status: 404 });
      }
      const oIn = param("POST", /^\/oauth\/flows\/([^/]+)\/input$/);
      if (oIn) {
        const ok = oauth.submitInput(decodeURIComponent(oIn), (((await req.json()) as { value?: string }).value || "").trim());
        return Response.json({ ok }, { status: ok ? 200 : 404 });
      }
      const oCan = param("POST", /^\/oauth\/flows\/([^/]+)\/cancel$/);
      if (oCan) return Response.json({ ok: oauth.cancelFlow(decodeURIComponent(oCan)) });

      if (req.method === "POST" && pathname === "/runs/start") {
        try {
          const body = (await req.json()) as StartRunPayload;
          manager.startRun(body);
          return Response.json({ ok: true, runId: body.runId }, { status: 202 });
        } catch (err) { return Response.json({ ok: false, error: errMsg(err) }, { status: 400 }); }
      }
      const stopId = param("POST", /^\/runs\/([^/]+)\/stop$/);
      if (stopId) return Response.json({ ok: true, stopped: manager.stopRun(decodeURIComponent(stopId)) });
      const steerId = param("POST", /^\/runs\/([^/]+)\/steer$/);
      if (steerId) {
        const msg = (((await req.json()) as { message?: string }).message || "").trim();
        if (!msg) return Response.json({ ok: false, error: "Empty steer message" }, { status: 400 });
        const steered = manager.steerRun(decodeURIComponent(steerId), msg);
        return Response.json({ ok: steered }, { status: steered ? 200 : 404 });
      }
      return Response.json({ error: "Not found" }, { status: 404 });
    },
  };
}

if (import.meta.main) {
  const host = process.env.SIDECAR_HOST || "127.0.0.1";
  const port = Number(process.env.SIDECAR_PORT || "18765");
  const sharedSecret = process.env.SIDECAR_SHARED_SECRET || "";
  const centralCallbackUrl = (process.env.CENTRAL_CALLBACK_URL || "http://127.0.0.1:8080").replace(/\/+$/, "");
  if (!sharedSecret) { console.error("[agent-sidecar] SIDECAR_SHARED_SECRET is required"); process.exit(1); }
  const app = createSidecarApp({ centralCallbackUrl, sharedSecret });
  Bun.serve({ hostname: host, port, fetch: app.fetch, idleTimeout: 120 });
  console.log(`[agent-sidecar] listening on http://${host}:${port}`);
}
