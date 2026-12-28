import { randomUUID } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import type { AuthEvent, AuthInteraction, AuthPrompt, OAuthCredential } from "@earendil-works/pi-ai";
import { createBaseModels, createMemoryCredentialStore } from "./providers.ts";

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export type OAuthFlowStatus = "STARTING" | "PENDING_DEVICE" | "AWAITING_INPUT" | "COMPLETED" | "FAILED" | "CANCELLED";

export interface OAuthFlowSnapshot {
  flowId: string;
  provider: string;
  status: OAuthFlowStatus;
  deviceCode?: string | null;
  verificationUri?: string | null;
  authUrl?: string | null;
  instructions?: string | null;
  promptMessage?: string | null;
  promptPlaceholder?: string | null;
  expiresInSeconds?: number | null;
  error?: string | null;
  credentialJson?: string | null;
}

interface InternalFlow {
  snapshot: OAuthFlowSnapshot;
  abort: AbortController;
  createdAtMs: number;
  pendingInput?: { resolve: (val: string) => void; reject: (err: Error) => void };
}

const FLOW_TTL_MS = 15 * 60_000;

export class OAuthFlowManager {
  private readonly flows = new Map<string, InternalFlow>();
  private readonly deviceIdPath: string;
  private cachedDeviceId: string | null = null;

  constructor(deviceIdPath = join(dirname(fileURLToPath(import.meta.url)), ".device-id")) {
    this.deviceIdPath = deviceIdPath;
  }

  private getStableDeviceId(): string {
    if (this.cachedDeviceId) return this.cachedDeviceId;
    try {
      if (existsSync(this.deviceIdPath)) {
        const stored = readFileSync(this.deviceIdPath, "utf8").trim();
        if (UUID_RE.test(stored)) return (this.cachedDeviceId = stored);
      }
      const created = randomUUID();
      mkdirSync(dirname(this.deviceIdPath), { recursive: true });
      writeFileSync(this.deviceIdPath, `${created}\n`, { mode: 0o600 });
      return (this.cachedDeviceId = created);
    } catch {
      return (this.cachedDeviceId = randomUUID());
    }
  }

  private pruneExpired(): void {
    const now = Date.now();
    for (const [id, f] of this.flows) {
      if (now - f.createdAtMs > FLOW_TTL_MS) { f.abort.abort(); this.flows.delete(id); }
    }
  }

  async startFlow(providerId: string): Promise<OAuthFlowSnapshot> {
    this.pruneExpired();
    const models = createBaseModels(createMemoryCredentialStore());
    if (!models.getProvider(providerId)?.auth.oauth) throw new Error(`Provider '${providerId}' does not support OAuth login`);

    const flowId = randomUUID();
    const abort = new AbortController();
    const flow: InternalFlow = { snapshot: { flowId, provider: providerId, status: "STARTING" }, abort, createdAtMs: Date.now() };
    this.flows.set(flowId, flow);

    let markReady!: () => void;
    const initialReady = new Promise<void>((r) => { markReady = r; });

    const interaction: AuthInteraction = {
      signal: abort.signal,
      notify(ev: AuthEvent) {
        if (ev.type === "device_code") {
          Object.assign(flow.snapshot, { status: "PENDING_DEVICE", deviceCode: ev.userCode, verificationUri: ev.verificationUri, expiresInSeconds: ev.expiresInSeconds ?? null });
          markReady();
        } else if (ev.type === "auth_url") {
          Object.assign(flow.snapshot, { authUrl: ev.url, instructions: ev.instructions ?? null });
          markReady();
        } else if (ev.type === "info" || ev.type === "progress") {
          flow.snapshot.instructions = ev.message;
        }
      },
      prompt(p: AuthPrompt): Promise<string> {
        if (p.type === "select") {
          const preferred = p.options.find((o) => /device|copy|headless/i.test(`${o.id} ${o.label}`));
          return Promise.resolve(preferred?.id || p.default || p.options[0]?.id || "");
        }
        Object.assign(flow.snapshot, { status: "AWAITING_INPUT", promptMessage: p.message, promptPlaceholder: p.placeholder ?? null });
        markReady();
        return new Promise<string>((resolve, reject) => {
          flow.pendingInput = { resolve, reject };
          const onAbort = () => reject(new Error("OAuth flow cancelled"));
          abort.signal.addEventListener("abort", onAbort, { once: true });
          p.signal?.addEventListener("abort", onAbort, { once: true });
        });
      },
    };

    void (async () => {
      try {
        const cred = (await models.login(providerId, "oauth", interaction, {
          agentName: "voirilean",
          getDeviceId: () => this.getStableDeviceId(),
        })) as OAuthCredential;
        Object.assign(flow.snapshot, { status: "COMPLETED", credentialJson: JSON.stringify(cred) });
      } catch (err) {
        if (flow.snapshot.status !== "CANCELLED") {
          Object.assign(flow.snapshot, { status: "FAILED", error: err instanceof Error ? err.message : String(err) });
        }
      } finally {
        flow.pendingInput = undefined;
        markReady();
      }
    })();

    await Promise.race([initialReady, new Promise<void>((r) => setTimeout(r, 4000))]);
    if (flow.snapshot.status === "FAILED") this.flows.delete(flowId);
    return { ...flow.snapshot, credentialJson: null };
  }

  getFlow(flowId: string, consumeCredential = true): OAuthFlowSnapshot | null {
    this.pruneExpired();
    const flow = this.flows.get(flowId);
    if (!flow) return null;
    const out = { ...flow.snapshot };
    if (consumeCredential && (out.status === "COMPLETED" || out.status === "FAILED" || out.status === "CANCELLED")) {
      flow.snapshot.credentialJson = null;
      this.flows.delete(flowId);
    }
    return out;
  }

  submitInput(flowId: string, value: string): boolean {
    const flow = this.flows.get(flowId);
    if (!flow?.pendingInput) return false;
    const { resolve } = flow.pendingInput;
    flow.pendingInput = undefined;
    flow.snapshot.status = "STARTING";
    resolve(value);
    return true;
  }

  cancelFlow(flowId: string): boolean {
    const flow = this.flows.get(flowId);
    if (!flow) return false;
    flow.snapshot.status = "CANCELLED";
    flow.abort.abort();
    flow.pendingInput?.reject(new Error("Cancelled"));
    flow.pendingInput = undefined;
    this.flows.delete(flowId);
    return true;
  }
}
