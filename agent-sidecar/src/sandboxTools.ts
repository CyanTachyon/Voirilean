import type { AgentTool, AgentToolResult } from "@earendil-works/pi-agent-core";
import type { ImageContent, TextContent } from "@earendil-works/pi-ai";
import { int, obj, opt, str } from "@earendil-works/pi-schema";

export interface SandboxCallbackConfig {
  centralCallbackUrl: string;
  secret: string;
  runId: string;
}

interface SandboxToolResp {
  ok: boolean;
  contentText?: string | null;
  imageBase64?: string | null;
  imageMime?: string | null;
  exitCode?: number | null;
  error?: string | null;
}

export async function callSandboxTool(
  cfg: SandboxCallbackConfig,
  payload: Record<string, unknown>,
  signal?: AbortSignal,
): Promise<AgentToolResult<{ exitCode?: number | null; imageBase64?: string | null; imageMime?: string | null }>> {
  const resp = await fetch(`${cfg.centralCallbackUrl}/internal/agent-callback/${encodeURIComponent(cfg.runId)}/sandbox-tool`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Sidecar-Secret": cfg.secret },
    body: JSON.stringify(payload),
    signal,
  });
  if (!resp.ok) {
    return { content: [{ type: "text", text: `Sandbox bridge HTTP ${resp.status}: ${await resp.text().catch(() => "")}` }], details: { exitCode: -1 }, isError: true };
  }
  const d = (await resp.json()) as SandboxToolResp;
  const content: (TextContent | ImageContent)[] = [];
  if (d.contentText) content.push({ type: "text", text: d.contentText });
  if (d.imageBase64 && d.imageMime) content.push({ type: "image", data: d.imageBase64, mimeType: d.imageMime });
  if (d.error) content.push({ type: "text", text: `Error: ${d.error}` });
  if (!content.length) content.push({ type: "text", text: d.ok ? "(ok)" : "(failed)" });
  return { content, details: { exitCode: d.exitCode, imageBase64: d.imageBase64, imageMime: d.imageMime }, isError: !d.ok };
}

export function createSandboxTools(cfg: SandboxCallbackConfig): AgentTool<any>[] {
  const pathDesc = "File path (relative to /workspace, or absolute under /workspace/... or /tmp/...)";
  return [
    {
      name: "bash", label: "Run bash in cloud sandbox", executionMode: "sequential",
      description: "Run bash in the isolated Linux sandbox (/workspace, /tmp writable). Network access is available (e.g. curl/git for public papers and references). Use `bash scripts/vl.sh ...` for all Voirilean APIs and pdftoppm/python3 for PDFs.",
      parameters: obj({ command: str({ description: "Bash command to execute in /workspace" }), timeout_sec: opt(int({ description: "Timeout seconds (default 180, max 900)", minimum: 1, maximum: 900 })) }),
      execute: (_id, p, s) => callSandboxTool(cfg, { op: "EXEC", command: p.command, timeoutSec: p.timeout_sec }, s),
    },
    {
      name: "read", label: "Read file or image in sandbox",
      description: "Read a UTF-8 text file or image (.png/.jpg/.webp) in the sandbox (/workspace or /tmp) for text or multimodal inspection.",
      parameters: obj({ path: str({ description: pathDesc }), start_line: opt(int({ description: "1-based start line", minimum: 1 })), end_line: opt(int({ description: "1-based inclusive end line", minimum: 1 })) }),
      execute: (_id, p, s) => callSandboxTool(cfg, { op: "READ", path: p.path, startLine: p.start_line, endLine: p.end_line }, s),
    },
    {
      name: "write", label: "Write file in sandbox",
      description: "Create or overwrite a UTF-8 file in the sandbox (/workspace or /tmp).",
      parameters: obj({ path: str({ description: pathDesc }), content: str({ description: "UTF-8 content" }) }),
      execute: (_id, p, s) => callSandboxTool(cfg, { op: "WRITE", path: p.path, content: p.content }, s),
    },
    {
      name: "edit", label: "Edit file in sandbox",
      description: "Replace an exact unique substring in a file in the sandbox (/workspace or /tmp).",
      parameters: obj({ path: str({ description: pathDesc }), old_text: str({ description: "Exact old text" }), new_text: str({ description: "New text" }) }),
      execute: (_id, p, s) => callSandboxTool(cfg, { op: "EDIT", path: p.path, oldText: p.old_text, newText: p.new_text }, s),
    },
  ];
}
