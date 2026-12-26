import { lookup } from "node:dns/promises";
import { isIP } from "node:net";
import type { AgentTool } from "@earendil-works/pi-agent-core";
import { arr, bool, int, obj, oneOf, opt, str } from "@earendil-works/pi-schema";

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

const SEARCH_OUTPUT_LIMIT = 24_000;

function formatHit(title: unknown, url: unknown, desc: unknown, meta = "", content = "", descLimit = 1000): string {
  const d = String(desc || "").trim().slice(0, descLimit);
  const c = content.trim() ? `\n  [content]\n  ${content.trim().slice(0, 4000)}` : "";
  return `- ${title || "(untitled)"}${meta ? ` [${meta}]` : ""}\n  ${url || ""}${d ? `\n  ${d}` : ""}${c}`;
}

function makeSearchTool(
  provider: string, label: string, description: string, parameters: any,
  missing: string | null,
  run: (p: any, signal?: AbortSignal) => Promise<string[]>,
): AgentTool<any> {
  return {
    name: "web_search", label, description, parameters,
    execute: async (_id, p, signal) => {
      if (missing) return errTool("web_search", missing);
      try {
        const items = await run(p, signal);
        return okText((items.join("\n\n").trim() || "No results.").slice(0, SEARCH_OUTPUT_LIMIT), { provider, count: items.length });
      } catch (e) { return errTool("web_search failed", e); }
    },
  };
}

function createWebSearchTool(provider: string, cfg: WebSearchConfigDto): AgentTool<any> | null {
  const cleanBase = (fallback: string) => (cfg.baseUrl?.trim() || fallback).replace(/\/+$/, "");

  if (provider === "DEEPSEEK") {
    return makeSearchTool(
      provider, "Web search (DeepSeek)",
      "Search the web via DeepSeek Search API. Supports native search operators inside `query`: `site:domain` (combine with `OR`, e.g. `site:arxiv.org OR site:leanprover-community.github.io`), `-site:domain`, `-keyword`, `\"exact phrase\"`, `-\"excluded phrase\"`, `lang:zh,en`, `after:YYYY[-MM-DD]`, `before:YYYY[-MM-DD]`. Results include model-oriented `summary` (600-800 chars), `rerank_score` (0-3, >=1.5 good), `authority` (0-4, >=3 authoritative), `site_name`, and `date`. Leave `need_content` false unless full page content is needed.",
      obj({
        query: str({ description: "Search query (1-10000 chars); supports site:, -site:, \"phrase\", -keyword, lang:, after:, before:" }),
        count: opt(int({ description: "Number of results (1-50, default 10)", minimum: 1, maximum: 50 })),
        ori_question: opt(str({ description: "Optional original question to improve intent understanding and reranking" })),
        need_content: opt(bool({ description: "Return full page text in `content` (default false)" })),
        type: opt(oneOf(["text", "text_to_image"], { description: "Search type: 'text' (default) or 'text_to_image'" })),
        localization: opt(str({ description: "Optional IP address for localized results" })),
      }),
      cfg.apiKey ? null : "provider DEEPSEEK is missing apiKey",
      async (p, signal) => {
        const body: Record<string, unknown> = { type: p.type ?? "text", query: p.query, count: p.count ?? 10, need_content: Boolean(p.need_content) };
        if (p.ori_question) body.ori_question = p.ori_question;
        if (p.localization) body.localization = p.localization;
        const data = await fetchJson<{ results?: Array<Record<string, any>> }>(`${cleanBase("https://api.deepseek.com")}/v1/tools/search`, {
          method: "POST", headers: { "Content-Type": "application/json", Authorization: `Bearer ${cfg.apiKey}` }, body: JSON.stringify(body), signal,
        }, "DeepSeek Search");
        return (data.results || []).map((r) => {
          const meta = [r.site_name, typeof r.date === "string" ? r.date.slice(0, 10) : "", typeof r.rerank_score === "number" ? `score=${r.rerank_score}` : "", typeof r.authority === "number" && r.authority >= 0 ? `auth=${r.authority}` : ""].filter(Boolean).join(" | ");
          return formatHit(r.title, r.url, r.summary || r.snippet, meta, p.need_content && typeof r.content === "string" ? r.content : "");
        });
      },
    );
  }

  if (provider === "TAVILY") {
    return makeSearchTool(
      provider, "Web search (Tavily)",
      "Search the web via Tavily Search API. Supports `search_depth` ('basic'|'advanced'), `topic` ('general'|'news'), `include_domains`/`exclude_domains`, and `include_raw_content`.",
      obj({
        query: str({ description: "Search query" }),
        max_results: opt(int({ description: "Max results (1-20, default 6)", minimum: 1, maximum: 20 })),
        search_depth: opt(oneOf(["basic", "advanced"], { description: "Search depth (default 'basic')" })),
        topic: opt(oneOf(["general", "news"], { description: "Search topic (default 'general')" })),
        include_domains: opt(arr(str(), { description: "Only include results from these domains" })),
        exclude_domains: opt(arr(str(), { description: "Exclude results from these domains" })),
        include_raw_content: opt(bool({ description: "Include cleaned page content (default false)" })),
      }),
      cfg.apiKey ? null : "provider TAVILY is missing apiKey",
      async (p, signal) => {
        const body: Record<string, unknown> = { api_key: cfg.apiKey, query: p.query, max_results: p.max_results ?? 6, search_depth: p.search_depth ?? "basic", topic: p.topic ?? "general", include_raw_content: Boolean(p.include_raw_content) };
        if (p.include_domains?.length) body.include_domains = p.include_domains;
        if (p.exclude_domains?.length) body.exclude_domains = p.exclude_domains;
        const data = await fetchJson<{ results?: Array<Record<string, any>> }>(`${cleanBase("https://api.tavily.com")}/search`, {
          method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body), signal,
        }, "Tavily");
        return (data.results || []).map((r) => formatHit(r.title, r.url, r.content || r.snippet, "", p.include_raw_content && typeof r.raw_content === "string" ? r.raw_content : ""));
      },
    );
  }

  if (provider === "BRAVE") {
    return makeSearchTool(
      provider, "Web search (Brave)",
      "Search the web via Brave Search API. Supports `count` (1-20) and `freshness` ('pd' day, 'pw' week, 'pm' month, 'py' year).",
      obj({
        query: str({ description: "Search query" }),
        count: opt(int({ description: "Max results (1-20, default 6)", minimum: 1, maximum: 20 })),
        freshness: opt(oneOf(["pd", "pw", "pm", "py"], { description: "Time filter: pd, pw, pm, py" })),
      }),
      cfg.apiKey ? null : "provider BRAVE is missing apiKey",
      async (p, signal) => {
        const qs = new URLSearchParams({ q: p.query, count: String(p.count ?? 6), ...(p.freshness ? { freshness: p.freshness } : {}) });
        const data = await fetchJson<any>(`${cleanBase("https://api.search.brave.com")}/res/v1/web/search?${qs}`, {
          headers: { "X-Subscription-Token": cfg.apiKey!, Accept: "application/json" }, signal,
        }, "Brave");
        return (data.web?.results || []).map((r: any) => formatHit(r.title, r.url, r.description || r.snippet, "", "", 600));
      },
    );
  }

  if (provider === "SEARXNG") {
    return makeSearchTool(
      provider, "Web search (SearXNG)",
      "Search the web via self-hosted SearXNG. Supports `limit`, `categories` (e.g. 'science,it'), `time_range` ('day'|'month'|'year'), and `language`.",
      obj({
        query: str({ description: "Search query" }),
        limit: opt(int({ description: "Max results (1-20, default 6)", minimum: 1, maximum: 20 })),
        categories: opt(str({ description: "Comma-separated SearXNG categories" })),
        time_range: opt(oneOf(["day", "month", "year"], { description: "Time range filter" })),
        language: opt(str({ description: "Language code (e.g. 'en', 'zh')" })),
      }),
      cfg.baseUrl?.trim() ? null : "provider SEARXNG is missing baseUrl",
      async (p, signal) => {
        const qs = new URLSearchParams({ format: "json", q: p.query, ...(p.categories ? { categories: p.categories } : {}), ...(p.time_range ? { time_range: p.time_range } : {}), ...(p.language ? { language: p.language } : {}) });
        const data = await fetchJson<any>(`${cleanBase("")}/search?${qs}`, { signal }, "SearXNG");
        return (data.results || []).slice(0, p.limit ?? 6).map((r: any) => formatHit(r.title, r.url, r.content || r.snippet, "", "", 600));
      },
    );
  }

  return null;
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
  const searchTool = provider !== "NONE" && webSearch ? createWebSearchTool(provider, webSearch) : null;
  if (searchTool) tools.push(searchTool);
  return tools;
}
