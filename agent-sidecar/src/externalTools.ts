import { lookup } from "node:dns/promises";
import { isIP } from "node:net";
import type { AgentTool } from "@earendil-works/pi-agent-core";
import { int, obj, opt, str } from "@earendil-works/pi-schema";

export interface WebSearchConfigDto {
  provider: string;
  apiKey?: string;
  baseUrl?: string;
}

export function isRestrictedIp(ip: string): boolean {
  const clean = ip.trim().toLowerCase();
  const ver = isIP(clean);
  if (ver === 4) {
    const [a, b] = clean.split(".").map(Number);
    return a === 0 || a === 10 || a === 127 || (a === 100 && b >= 64 && b <= 127) || (a === 169 && b === 254) ||
      (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168) || (a === 198 && (b === 18 || b === 19)) || a >= 224;
  }
  if (ver === 6) {
    if (clean === "::" || clean === "::1" || /^(fc|fd|fe[89ab]|ff)/.test(clean)) return true;
    return clean.startsWith("::ffff:") ? isRestrictedIp(clean.slice(7)) : false;
  }
  return true;
}

export async function assertSafePublicUrl(rawUrl: string): Promise<URL> {
  const url = new URL(rawUrl.trim());
  if (url.protocol !== "https:" && url.protocol !== "http:") throw new Error(`Unsupported scheme: ${url.protocol}`);
  if (url.username || url.password) throw new Error("URL must not embed credentials");
  const host = url.hostname.toLowerCase();
  if (!host || host === "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) throw new Error(`Blocked local hostname: ${host}`);
  if (isIP(host)) {
    if (isRestrictedIp(host)) throw new Error(`SSRF blocked restricted IP: ${host}`);
    return url;
  }
  const addrs = await lookup(host, { all: true });
  if (!addrs.length) throw new Error(`No DNS results for ${host}`);
  for (const a of addrs) if (isRestrictedIp(a.address)) throw new Error(`SSRF blocked ${host} -> ${a.address}`);
  return url;
}

export async function safeWebFetch(rawUrl: string, signal?: AbortSignal): Promise<string> {
  let current = await assertSafePublicUrl(rawUrl);
  for (let hop = 0; hop < 5; hop++) {
    const resp = await fetch(current.toString(), { method: "GET", redirect: "manual", headers: { "User-Agent": "VoirileanAgent/1.0" }, signal });
    if (resp.status >= 300 && resp.status < 400) {
      const loc = resp.headers.get("location");
      if (!loc) throw new Error(`Redirect ${resp.status} missing Location header`);
      current = await assertSafePublicUrl(new URL(loc, current).toString());
      continue;
    }
    if (!resp.ok) throw new Error(`HTTP ${resp.status} fetching ${current}`);
    const raw = (await resp.text()).slice(0, 120_000);
    const text = (resp.headers.get("content-type") || "").toLowerCase().includes("html")
      ? raw.replace(/<(script|style)[\s\S]*?<\/\1>/gi, " ").replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim()
      : raw;
    return text.slice(0, 32_000);
  }
  throw new Error("Too many redirects");
}

const okText = (text: string, details: Record<string, unknown> = {}) => ({ content: [{ type: "text" as const, text }], details });
const errTool = (prefix: string, err: unknown) => ({ ...okText(`${prefix}: ${err instanceof Error ? err.message : String(err)}`), isError: true });

async function fetchJson<T>(url: string, init: RequestInit, label: string): Promise<T> {
  const resp = await fetch(url, init);
  if (!resp.ok) throw new Error(`${label} HTTP ${resp.status}`);
  return (await resp.json()) as T;
}

async function runWebSearch(provider: string, cfg: WebSearchConfigDto, query: string, max: number, signal?: AbortSignal) {
  let raw: Array<{ title?: string; url?: string; snippet?: string; content?: string; description?: string }>;
  if (provider === "TAVILY" && cfg.apiKey) {
    raw = (await fetchJson<any>("https://api.tavily.com/search", {
      method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ api_key: cfg.apiKey, query, max_results: max }), signal,
    }, "Tavily")).results || [];
  } else if (provider === "BRAVE" && cfg.apiKey) {
    raw = (await fetchJson<any>(`https://api.search.brave.com/res/v1/web/search?q=${encodeURIComponent(query)}&count=${max}`, {
      headers: { "X-Subscription-Token": cfg.apiKey, Accept: "application/json" }, signal,
    }, "Brave")).web?.results || [];
  } else if (provider === "SEARXNG" && cfg.baseUrl) {
    raw = ((await fetchJson<any>(`${cfg.baseUrl.replace(/\/+$/, "")}/search?format=json&q=${encodeURIComponent(query)}`, { signal }, "SearXNG")).results || []).slice(0, max);
  } else {
    return errTool("web_search", `provider ${provider} is not configured`);
  }
  const text = raw.map((r) => `- ${r.title || ""}\n  ${r.url || ""}\n  ${(r.snippet || r.content || r.description || "").slice(0, 300)}`).join("\n\n") || "No results.";
  return okText(text, { provider });
}

export function createExternalTools(webSearch?: WebSearchConfigDto): AgentTool<any>[] {
  const tools: AgentTool<any>[] = [
    {
      name: "web_fetch", label: "Fetch public web page",
      description: "Fetch text from a public HTTP/HTTPS URL (SSRF-protected, outside the offline sandbox).",
      parameters: obj({ url: str({ description: "Public https:// URL to fetch" }) }),
      execute: async (_id, p, s) => { try { return okText(await safeWebFetch(p.url, s), { url: p.url }); } catch (e) { return errTool("web_fetch failed", e); } },
    },
    {
      name: "loogle_search", label: "Search Mathlib4 via Loogle",
      description: "Query Loogle (https://loogle.lean-lang.org) for Mathlib4 lemmas by type signature or constant name.",
      parameters: obj({ query: str({ description: "Loogle search query" }), limit: opt(int({ description: "Max hits (default 12, max 30)", minimum: 1, maximum: 30 })) }),
      execute: async (_id, p, s) => {
        try {
          const data = await fetchJson<{ hits?: Array<{ name: string; type: string; module: string }>; error?: string }>(
            `https://loogle.lean-lang.org/json?q=${encodeURIComponent(p.query)}`, { signal: s }, "Loogle",
          );
          if (data.error) return okText(`Loogle query feedback (no match): ${data.error}`, { count: 0 });
          const hits = (data.hits || []).slice(0, p.limit ?? 12);
          return okText(hits.length ? hits.map((h) => `- ${h.name} (${h.module})\n  ${h.type}`).join("\n") : "No Loogle hits found.", { count: hits.length });
        } catch (e) { return errTool("loogle_search failed", e); }
      },
    },
  ];
  const provider = (webSearch?.provider || "NONE").toUpperCase();
  if (provider !== "NONE" && webSearch) {
    tools.push({
      name: "web_search", label: "Web search",
      description: "Search the web for mathematical papers, arXiv preprints, or Lean 4 documentation.",
      parameters: obj({ query: str({ description: "Search query" }), limit: opt(int({ description: "Max results (default 6, max 10)", minimum: 1, maximum: 10 })) }),
      execute: async (_id, p, s) => { try { return await runWebSearch(provider, webSearch, p.query, p.limit ?? 6, s); } catch (e) { return errTool("web_search failed", e); } },
    });
  }
  return tools;
}
