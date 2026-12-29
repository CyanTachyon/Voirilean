import {
  createProvider,
  type Api,
  type AuthContext,
  type Credential,
  type CredentialStore,
  type Model,
  type MutableModels,
  type OAuthCredential,
  type Provider,
} from "@earendil-works/pi-ai";
import { stream as streamAnthropic, streamSimple as streamSimpleAnthropic } from "@earendil-works/pi-ai/api/anthropic-messages";
import { stream as streamGoogle, streamSimple as streamSimpleGoogle } from "@earendil-works/pi-ai/api/google-generative-ai";
import { stream as streamOaiComp, streamSimple as streamSimpleOaiComp } from "@earendil-works/pi-ai/api/openai-completions";
import { stream as streamOaiResp, streamSimple as streamSimpleOaiResp } from "@earendil-works/pi-ai/api/openai-responses";
import { registerBunOAuthFlows } from "@earendil-works/pi-ai/bun-oauth";
import { builtinModels } from "@earendil-works/pi-ai/providers/all";

registerBunOAuthFlows();

export type AuthTypeKey = "API_KEY" | "OAUTH";

export interface ProfilePayload {
  profileId?: string | null;
  provider: string;
  authType?: AuthTypeKey;
  baseUrl?: string | null;
  userAgent?: string | null;
  model: string;
  credential: string;
  reasoningEffort?: string | null;
}

export interface CatalogModelInfo {
  id: string;
  name: string;
  reasoning: boolean;
  vision: boolean;
  contextWindow: number;
  thinkingLevels: string[];
}

export interface CatalogProviderView {
  id: string;
  name: string;
  baseUrl?: string | null;
  supportsApiKey: boolean;
  supportsOAuth: boolean;
  oauthLabel?: string | null;
  isSubscription: boolean;
  defaultModelId?: string | null;
  models: CatalogModelInfo[];
}

const ORDERED_THINKING_LEVELS = ["off", "minimal", "low", "medium", "high", "xhigh", "max"] as const;
const ZERO_COST = { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 };
const PRIORITY_PROVIDERS = [
  "openai", "openai-codex", "anthropic", "google", "deepseek", "openrouter",
  "kimi-coding", "github-copilot", "xai", "moonshotai", "moonshotai-cn",
  "qwen-token-plan-cn", "minimax-cn", "zai-coding-cn",
];

// Strict multi-tenant isolation: NEVER read host env vars or host credential files (~/.pi, ~/.aws, etc.)
export const BLANK_AUTH_CONTEXT: AuthContext = {
  env: async () => undefined,
  fileExists: async () => false,
};

const CUSTOM_RELAYS: ReadonlyArray<[string, string, Api, string, { stream: any; streamSimple: any }]> = [
  ["custom-openai-responses", "Custom OpenAI Responses (自定义中转)", "openai-responses", "https://api.openai.com/v1", { stream: streamOaiResp, streamSimple: streamSimpleOaiResp }],
  ["custom-openai-completions", "Custom OpenAI Completions (自定义兼容接口)", "openai-completions", "https://api.openai.com/v1", { stream: streamOaiComp, streamSimple: streamSimpleOaiComp }],
  ["custom-anthropic", "Custom Anthropic Messages (自定义中转)", "anthropic-messages", "https://api.anthropic.com", { stream: streamAnthropic, streamSimple: streamSimpleAnthropic }],
  ["custom-google", "Custom Google Gemini (自定义中转)", "google-generative-ai", "https://generativelanguage.googleapis.com/v1beta", { stream: streamGoogle, streamSimple: streamSimpleGoogle }],
];

function makeRelayProvider(id: string, name: string, api: Api, baseUrl: string, streams: { stream: any; streamSimple: any }): Provider {
  return createProvider({
    id, name, baseUrl,
    auth: {
      apiKey: {
        name: `${name} API Key`,
        resolve: async ({ credential }) => (credential?.key ? { auth: { apiKey: credential.key }, source: "profile" } : undefined),
      },
    },
    models: [{ id: "custom-model", name: "Custom Model", api, provider: id, baseUrl, reasoning: true, input: ["text", "image"], cost: ZERO_COST, contextWindow: 200_000, maxTokens: 16_384 }],
    api: streams,
  });
}

function extractThinkingLevels(m: Model<Api>): string[] {
  if (!m.reasoning) return [];
  const map = (m as { thinkingLevelMap?: Record<string, unknown> }).thinkingLevelMap;
  return map && typeof map === "object" ? ORDERED_THINKING_LEVELS.filter((lvl) => map[lvl] != null) : ["off", "low", "medium", "high"];
}

export function createMemoryCredentialStore(
  initial?: [string, Credential],
  onOAuthRefresh?: (updated: OAuthCredential) => Promise<void> | void,
): CredentialStore {
  const store = new Map<string, Credential>(initial ? [initial] : []);
  return {
    read: async (id) => store.get(id),
    list: async () => [...store.entries()].map(([providerId, c]) => ({ providerId, type: c.type })),
    modify: async (id, fn) => {
      const next = await fn(store.get(id));
      if (next !== undefined) {
        store.set(id, next);
        if (next.type === "oauth" && onOAuthRefresh) await onOAuthRefresh(next);
      }
      return store.get(id);
    },
    delete: async (id) => { store.delete(id); },
  };
}

let cachedBaseModels: MutableModels | null = null;
let cachedCatalog: CatalogProviderView[] | null = null;

export function createBaseModels(credentials?: CredentialStore): MutableModels {
  const models = builtinModels({ credentials, authContext: BLANK_AUTH_CONTEXT });
  for (const [id, name, api, baseUrl, streams] of CUSTOM_RELAYS) models.setProvider(makeRelayProvider(id, name, api, baseUrl, streams));
  return models;
}

export function getSharedBaseModels(): MutableModels {
  return (cachedBaseModels ??= createBaseModels());
}

export function listCatalogProviders(): CatalogProviderView[] {
  if (cachedCatalog) return cachedCatalog;
  const prio = (id: string) => (id.startsWith("custom-") ? 1000 : (PRIORITY_PROVIDERS.indexOf(id) + 1 || 501) - 1);
  cachedCatalog = getSharedBaseModels().getProviders().map((p) => {
    const chatModels = p.getModels();
    const mapped: CatalogModelInfo[] = chatModels
      .filter((m) => !(p.id.startsWith("custom-") && m.id === "custom-model"))
      .map((m) => ({
        id: m.id, name: m.name || m.id, reasoning: Boolean(m.reasoning),
        vision: Array.isArray(m.input) && m.input.includes("image"),
        contextWindow: m.contextWindow || 128_000, thinkingLevels: extractThinkingLevels(m),
      }));
    return {
      id: p.id, name: p.name || p.id, baseUrl: p.baseUrl || chatModels[0]?.baseUrl || null,
      supportsApiKey: Boolean(p.auth.apiKey), supportsOAuth: Boolean(p.auth.oauth),
      oauthLabel: p.auth.oauth?.loginLabel || p.auth.oauth?.name || null,
      isSubscription: Boolean(p.auth.oauth?.isSubscription),
      defaultModelId: p.getDefaultModelId?.() || mapped[0]?.id || null,
      models: mapped,
    };
  }).sort((a, b) => prio(a.id) - prio(b.id) || a.id.localeCompare(b.id));
  return cachedCatalog;
}

export function parseProfileCredential(profile: ProfilePayload): Credential {
  if ((profile.authType || "API_KEY") !== "OAUTH") return { type: "api_key", key: profile.credential };
  const parsed = JSON.parse(profile.credential) as Partial<OAuthCredential>;
  if (!parsed.access || !parsed.refresh) throw new Error("Invalid stored OAuth credential (missing access/refresh)");
  return { ...parsed, type: "oauth", access: parsed.access, refresh: parsed.refresh, expires: Number(parsed.expires || 0) };
}

export function createScopedModels(
  profile: ProfilePayload,
  onOAuthRefresh?: (updated: OAuthCredential) => Promise<void> | void,
): MutableModels {
  return createBaseModels(createMemoryCredentialStore([profile.provider, parseProfileCredential(profile)], onOAuthRefresh));
}

export function resolveProfileModel(models: MutableModels, profile: ProfilePayload): Model<Api> {
  const provider = models.getProvider(profile.provider);
  if (!provider) throw new Error(`Unknown LLM provider: ${profile.provider}`);
  const customBase = (profile.baseUrl || "").trim().replace(/\/+$/, "");
  const exact = models.getModel(profile.provider, profile.model);
  if (exact) return customBase ? { ...exact, baseUrl: customBase } : exact;
  const tpl = provider.getModels()[0];
  if (!tpl) throw new Error(`Provider '${profile.provider}' has no base model template for custom model '${profile.model}'`);
  return { ...tpl, id: profile.model, name: profile.model, ...(customBase ? { baseUrl: customBase } : {}) };
}
