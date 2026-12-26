import type { AgentTool } from "@earendil-works/pi-agent-core";
import {
  McpClient, StreamableHttpTransport, createMcpToolName, isMcpInputSchemaDeclarable,
  limitMcpContent, normalizeMcpInputSchema, toLlmContent, type McpFetch,
} from "@earendil-works/pi-mcp";
import { assertSafePublicUrl } from "./externalTools.ts";

export interface McpServerConfigDto {
  name: string; enabled?: boolean; url: string;
  headers?: Record<string, string>; allowedTools?: string[]; timeoutSeconds?: number;
}
export interface McpTestResult {
  ok: boolean; latencyMs: number; tools: Array<{ name: string; description: string }>; error?: string;
}
export interface ConnectedMcpBundle {
  tools: AgentTool<any>[]; warnings: string[]; connectedServers: number; closeAll: () => Promise<void>;
}

const errText = (err: unknown) => (err instanceof Error ? err.message : String(err));

async function openAndListTools(server: McpServerConfigDto, allowPrivate: boolean, signal?: AbortSignal) {
  const callTimeoutMs = Math.max(5, Math.min(300, server.timeoutSeconds ?? 30)) * 1000;
  const initTimeoutMs = Math.min(callTimeoutMs, 15_000);
  const headers = Object.fromEntries(Object.entries(server.headers || {}).map(([k, v]) => [k.trim(), v]).filter(([k, v]) => k && v));
  const guardedFetch: McpFetch = async (input, init) => {
    if (!allowPrivate) await assertSafePublicUrl(typeof input === "string" ? input : input.toString());
    return fetch(input, init);
  };
  const client = new McpClient({ name: "voirilean-agent", version: "1.0.0", connectTimeoutMs: initTimeoutMs, requestTimeoutMs: callTimeoutMs });
  try {
    await client.connect(new StreamableHttpTransport({ url: server.url.trim(), headers: Object.keys(headers).length ? headers : undefined, fetch: guardedFetch, openGetStream: false }));
    const listed = await client.listTools({ signal, timeoutMs: initTimeoutMs });
    const allow = server.allowedTools?.length ? new Set(server.allowedTools.map((t) => t.trim()).filter(Boolean)) : null;
    return { client, callTimeoutMs, tools: listed.filter((t) => !allow || allow.has(t.name)) };
  } catch (e) {
    await client.close().catch(() => {});
    throw e;
  }
}

export async function connectMcpServers(
  servers: McpServerConfigDto[] | undefined,
  opts: { allowPrivate?: boolean; reservedToolNames?: Iterable<string>; signal?: AbortSignal } = {},
): Promise<ConnectedMcpBundle> {
  const active = (servers || []).filter((s) => s.enabled !== false && s.name?.trim() && s.url?.trim());
  if (!active.length) return { tools: [], warnings: [], connectedServers: 0, closeAll: async () => {} };

  const taken = new Set<string>(opts.reservedToolNames || []);
  const clients: McpClient[] = [];
  const tools: AgentTool<any>[] = [];
  const warnings: string[] = [];

  await Promise.all(active.map(async (server) => {
    const name = server.name.trim();
    try {
      const { client, callTimeoutMs, tools: picked } = await openAndListTools(server, Boolean(opts.allowPrivate), opts.signal);
      clients.push(client);
      for (const tool of picked) {
        const schema = normalizeMcpInputSchema((tool.inputSchema || {}) as Record<string, unknown>);
        if (!isMcpInputSchemaDeclarable(schema)) continue;
        const toolName = createMcpToolName(name, tool.name, (c) => taken.has(c));
        taken.add(toolName);
        tools.push({
          name: toolName,
          label: `${name}: ${tool.title ?? tool.name}`,
          description: `[MCP:${name}] ${tool.description || tool.name}`,
          parameters: schema as any,
          execute: async (_id, params, signal) => {
            try {
              const res = await client.callTool(tool.name, (params || {}) as Record<string, unknown>, { signal, timeoutMs: callTimeoutMs });
              const limited = await limitMcpContent(toLlmContent(res));
              return { content: limited.content as any, details: { mcpServer: name, mcpTool: tool.name }, isError: res.isError === true };
            } catch (e) {
              return { content: [{ type: "text" as const, text: `MCP tool ${name}/${tool.name} failed: ${errText(e)}` }], details: { mcpServer: name, mcpTool: tool.name }, isError: true };
            }
          },
        });
      }
    } catch (e) {
      warnings.push(`外部 MCP「${name}」连接失败，已跳过：${errText(e)}`);
    }
  }));

  return { tools, warnings, connectedServers: clients.length, closeAll: async () => { await Promise.allSettled(clients.map((c) => c.close())); } };
}

export async function testMcpServer(server: McpServerConfigDto, allowPrivate: boolean): Promise<McpTestResult> {
  const start = Date.now();
  try {
    const { client, tools } = await openAndListTools(server, allowPrivate);
    await client.close().catch(() => {});
    return { ok: true, latencyMs: Date.now() - start, tools: tools.map((t) => ({ name: t.name, description: (t.description || "").slice(0, 160) })) };
  } catch (e) {
    return { ok: false, latencyMs: Date.now() - start, tools: [], error: errText(e) };
  }
}
