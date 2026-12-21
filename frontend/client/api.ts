import { triggerBlobDownload } from "./browser";
import type {
  AdminMarkCardStatusResponse,
  ApiResponse,
  JobLogSlice,
  OperationsSnapshot,
  PanelCardDetailResponse,
  PanelJobDetailResponse,
  PanelSessionDetailResponse,
  ProjectAdminCandidateView,
  ProjectAdminListResponse,
  ProjectDocument,
} from "./schema";

const TOKEN_KEY = "voirilean_jwt";

export function getToken(): string | null {
  try {
    return localStorage.getItem(TOKEN_KEY);
  } catch {
    return null;
  }
}

export function setToken(token: string | null) {
  try {
    if (token) localStorage.setItem(TOKEN_KEY, token);
    else localStorage.removeItem(TOKEN_KEY);
  } catch {
    // ignore storage failures
  }
}

function notifyAuthExpired() {
  if (!getToken()) return;
  setToken(null);
  window.dispatchEvent(new CustomEvent("voirilean:auth-expired"));
}

export function isAbortError(err: unknown, signal?: AbortSignal): boolean {
  if (signal?.aborted) return true;
  return (err instanceof DOMException || err instanceof Error) && err.name === "AbortError";
}

export class ApiError extends Error {
  constructor(
    message: string,
    public status: number,
    public subStatus = 0,
    public payload?: unknown,
  ) {
    super(message);
  }
}

interface RawRequestOptions extends RequestInit {
  skipJwtAuth?: boolean;
}

async function rawRequest(url: string, init: RawRequestOptions = {}): Promise<Response> {
  const { skipJwtAuth = false, ...fetchInit } = init;
  const token = skipJwtAuth ? null : getToken();
  const headers = new Headers(fetchInit.headers);
  if (token && !headers.has("Authorization")) {
    headers.set("Authorization", `Bearer ${token}`);
  }
  const isFormData = fetchInit.body instanceof FormData;
  if (fetchInit.body && !isFormData && !headers.has("Content-Type")) {
    headers.set("Content-Type", "application/json");
  }
  return fetch(url, { ...fetchInit, headers });
}

function parseEnvelope<T>(text: string): ApiResponse<T> | undefined {
  if (!text) return undefined;
  try {
    return JSON.parse(text) as ApiResponse<T>;
  } catch {
    return undefined;
  }
}

function handleErrorResponse<T>(
  response: Response,
  parsed?: ApiResponse<T>,
  skipAuthExpiry = false,
): never {
  if (!skipAuthExpiry && response.status === 401 && parsed?.subStatus !== 1002 && parsed?.subStatus !== 1003) {
    notifyAuthExpired();
  }
  throw new ApiError(
    parsed?.message || `HTTP ${response.status}`,
    response.status,
    parsed?.subStatus || 0,
    parsed?.data,
  );
}

export async function apiFetchWithHeaders<T>(
  url: string,
  init: RequestInit = {},
): Promise<{ status: number; headers: Headers; data?: T }> {
  const response = await rawRequest(url, init);
  if (response.status === 304) return { status: 304, headers: response.headers };
  if (response.status === 204) return { status: 204, headers: response.headers, data: undefined };
  const text = await response.text();
  const parsed = parseEnvelope<T>(text);
  if (!response.ok) handleErrorResponse(response, parsed);
  if (!parsed || typeof parsed !== "object" || !("data" in parsed) || !("code" in parsed)) {
    throw new ApiError("Invalid API response envelope", response.status);
  }
  return { status: response.status, headers: response.headers, data: parsed.data };
}

export async function apiFetch<T>(url: string, init: RequestInit = {}): Promise<T> {
  const res = await apiFetchWithHeaders<T>(url, init);
  if (res.status === 304) throw new ApiError("Not Modified", 304);
  return res.data as T;
}

export function sseEventsUrl(path: string): string {
  const token = getToken();
  if (!token) return path;
  const sep = path.includes("?") ? "&" : "?";
  return `${path}${sep}token=${encodeURIComponent(token)}`;
}

export async function apiFetchRaw(url: string, init: RawRequestOptions = {}): Promise<Response> {
  const response = await rawRequest(url, init);
  if (!response.ok) {
    let parsed: ApiResponse<unknown> | undefined;
    try {
      parsed = parseEnvelope<unknown>(await response.text());
    } catch {
      // ignore body read error
    }
    handleErrorResponse(response, parsed, Boolean(init.skipJwtAuth));
  }
  return response;
}

export interface DownloadProgress {
  phase: "connecting" | "downloading" | "saving";
  loadedBytes: number;
  totalBytes: number | null;
  totalIsExact: boolean;
  percent: number | null;
  bytesPerSecond: number | null;
  etaSeconds: number | null;
}

export interface DownloadOptions {
  signal?: AbortSignal;
  estimatedTotalBytes?: number | null;
  onProgress?: (progress: DownloadProgress) => void;
}

function parsePositiveIntHeader(headers: Headers, name: string): number | null {
  const raw = headers.get(name);
  if (!raw) return null;
  const n = Number.parseInt(raw.trim(), 10);
  return Number.isFinite(n) && n > 0 ? n : null;
}

type DownloadAuth = { type: "jwt" } | { type: "uuid"; userUuid: string };

async function downloadZipWithProgress(
  url: string,
  filename: string,
  options: DownloadOptions = {},
  auth: DownloadAuth = { type: "jwt" },
): Promise<number> {
  let reqInit: RawRequestOptions;
  if (auth.type === "uuid") {
    const uuid = auth.userUuid.trim();
    if (!uuid) throw new Error("缺少个人 Work UUID，请刷新后重试");
    reqInit = {
      signal: options.signal,
      headers: { "X-User-UUID": uuid },
      skipJwtAuth: true,
    };
  } else {
    if (!getToken()) throw new Error("请先登录");
    reqInit = { signal: options.signal };
  }
  const { estimatedTotalBytes, onProgress } = options;
  const fallbackEst = estimatedTotalBytes && estimatedTotalBytes > 0 ? estimatedTotalBytes : null;

  onProgress?.({
    phase: "connecting",
    loadedBytes: 0,
    totalBytes: fallbackEst,
    totalIsExact: false,
    percent: null,
    bytesPerSecond: null,
    etaSeconds: null,
  });

  const response = await apiFetchRaw(url, reqInit);
  const exactTotal = parsePositiveIntHeader(response.headers, "Content-Length");
  const headerEst = parsePositiveIntHeader(response.headers, "X-Estimated-Content-Length");
  const totalBytes = exactTotal ?? headerEst ?? fallbackEst;
  const totalIsExact = exactTotal != null;

  const reader = response.body!.getReader();
  const chunks: BlobPart[] = [];
  let loadedBytes = 0;
  const startedAt = performance.now();
  let lastEmitAt = 0;
  let lastBps: number | null = null;

  const computePercent = (loaded: number): number | null => {
    if (!totalBytes || totalBytes <= 0) return null;
    const raw = Math.round((loaded / totalBytes) * 100);
    return totalIsExact ? Math.min(100, raw) : Math.min(99, raw);
  };

  const emitProgress = (now: number, force = false) => {
    if (!onProgress) return;
    if (!force && now - lastEmitAt < 80) return;
    lastEmitAt = now;
    const elapsed = (now - startedAt) / 1000;
    const bps = elapsed >= 0.15 && loadedBytes > 0 ? loadedBytes / elapsed : null;
    lastBps = bps;
    const eta = totalBytes != null && totalBytes > loadedBytes && bps != null
      ? (totalBytes - loadedBytes) / bps
      : null;

    onProgress({
      phase: "downloading",
      loadedBytes,
      totalBytes,
      totalIsExact,
      percent: computePercent(loadedBytes),
      bytesPerSecond: bps,
      etaSeconds: eta,
    });
  };

  try {
    emitProgress(performance.now(), true);
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value && value.byteLength > 0) {
        chunks.push(value as unknown as BlobPart);
        loadedBytes += value.byteLength;
        emitProgress(performance.now(), false);
      }
    }
  } catch (err) {
    try {
      await reader.cancel();
    } catch {
      // ignore reader cancel errors
    }
    throw err;
  }

  onProgress?.({
    phase: "saving",
    loadedBytes,
    totalBytes: loadedBytes,
    totalIsExact: true,
    percent: 100,
    bytesPerSecond: lastBps,
    etaSeconds: 0,
  });

  const blob = new Blob(chunks, { type: "application/zip" });
  triggerBlobDownload(blob, filename);
  return loadedBytes;
}

export async function downloadWorkspaceZip(
  username: string,
  userUuid: string,
  options?: DownloadOptions,
): Promise<number> {
  return downloadZipWithProgress(
    "/work/workspace.zip",
    `voirilean-workspace-${username}.zip`,
    options,
    { type: "uuid", userUuid },
  );
}

export async function downloadWorkerBundleZip(
  platform: string,
  nodeName: string,
  options?: DownloadOptions,
): Promise<number> {
  const qs = new URLSearchParams({ platform, nodeName });
  return downloadZipWithProgress(
    `/api/user/worker-bundle.zip?${qs.toString()}`,
    `voirilean-worker-${nodeName}-${platform}.zip`,
    options,
  );
}

export async function approveTerminalCard(
  projectId: string,
  cardCode: string,
  approved: boolean,
  reason?: string,
): Promise<void> {
  await apiFetch(`/api/cards/${encodeURIComponent(cardCode)}/approve?projectId=${encodeURIComponent(projectId)}`, {
    method: "POST",
    body: JSON.stringify({ approved, reason: reason?.trim() || undefined }),
  });
}

export async function fetchPanelCardDetail(
  projectId: string,
  cardCode: string,
  signal?: AbortSignal,
): Promise<PanelCardDetailResponse> {
  return apiFetch<PanelCardDetailResponse>(
    `/api/cards/${encodeURIComponent(cardCode)}/detail?projectId=${encodeURIComponent(projectId)}`,
    { signal },
  );
}

export async function fetchPanelSessionDetail(
  sessionId: string,
  signal?: AbortSignal,
): Promise<PanelSessionDetailResponse> {
  return apiFetch<PanelSessionDetailResponse>(
    `/api/sessions/${encodeURIComponent(sessionId)}`,
    { signal },
  );
}

export async function fetchPanelJobDetail(
  jobId: string,
  signal?: AbortSignal,
): Promise<PanelJobDetailResponse> {
  return apiFetch<PanelJobDetailResponse>(
    `/api/jobs/${encodeURIComponent(jobId)}/detail`,
    { cache: "no-store", signal },
  );
}

export async function fetchPanelJobLog(
  jobId: string,
  offset = 0,
  limit = 65536,
  signal?: AbortSignal,
): Promise<JobLogSlice> {
  const qs = new URLSearchParams({ offset: String(Math.max(0, offset)), limit: String(limit) });
  return apiFetch<JobLogSlice>(
    `/api/jobs/${encodeURIComponent(jobId)}/log?${qs}`,
    { cache: "no-store", signal },
  );
}

export async function markAdminCardStatus(
  projectId: string,
  cardCode: string,
  status: "ERROR" | "CANCELED",
  reason?: string,
): Promise<AdminMarkCardStatusResponse> {
  return apiFetch<AdminMarkCardStatusResponse>(
    `/api/admin/cards/${encodeURIComponent(cardCode)}/status?projectId=${encodeURIComponent(projectId)}`,
    {
      method: "POST",
      body: JSON.stringify({ status, reason: reason?.trim() || undefined }),
    },
  );
}

export async function adminCardRollbackAction(
  projectId: string,
  cardCode: string,
  action: "reopen" | "rollback_to_genesis" | "rollback_split",
  reason?: string,
): Promise<{ id: string; status: string }> {
  return apiFetch<{ id: string; status: string }>(
    `/api/admin/cards/${encodeURIComponent(cardCode)}/rollback?projectId=${encodeURIComponent(projectId)}`,
    {
      method: "POST",
      body: JSON.stringify({ action, reason: reason?.trim() || undefined }),
    },
  );
}

export async function fetchProjectAdmins(
  projectId: string,
  signal?: AbortSignal,
): Promise<ProjectAdminListResponse> {
  return apiFetch<ProjectAdminListResponse>(
    `/api/projects/${encodeURIComponent(projectId)}/admins`,
    { signal },
  );
}

export async function searchProjectAdminCandidates(
  projectId: string,
  q: string,
  signal?: AbortSignal,
): Promise<ProjectAdminCandidateView[]> {
  const qs = new URLSearchParams();
  if (q.trim()) qs.set("q", q.trim());
  const suffix = qs.toString() ? `?${qs}` : "";
  return apiFetch<ProjectAdminCandidateView[]>(
    `/api/admin/projects/${encodeURIComponent(projectId)}/admin-candidates${suffix}`,
    { signal },
  );
}

export async function addProjectAdmin(
  projectId: string,
  payload: { userId?: number; username?: string },
): Promise<ProjectAdminListResponse> {
  return apiFetch<ProjectAdminListResponse>(
    `/api/admin/projects/${encodeURIComponent(projectId)}/admins`,
    {
      method: "POST",
      body: JSON.stringify(payload),
    },
  );
}

export async function removeProjectAdmin(
  projectId: string,
  userId: number,
): Promise<ProjectAdminListResponse> {
  return apiFetch<ProjectAdminListResponse>(
    `/api/admin/projects/${encodeURIComponent(projectId)}/admins/${encodeURIComponent(String(userId))}`,
    { method: "DELETE" },
  );
}

export async function fetchOperationsPage(
  opts: { begin?: number; count?: number; projectId?: string } = {},
  signal?: AbortSignal,
): Promise<OperationsSnapshot> {
  const qs = new URLSearchParams();
  if (opts.begin != null && opts.begin > 0) qs.set("begin", String(opts.begin));
  if (opts.count != null && opts.count > 0) qs.set("count", String(opts.count));
  if (opts.projectId) qs.set("projectId", opts.projectId);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return apiFetch<OperationsSnapshot>(`/api/operations${suffix}`, { cache: "no-store", signal });
}

export async function fetchDocument(
  projectId: string,
  path: string,
  signal?: AbortSignal,
): Promise<ProjectDocument> {
  return apiFetch<ProjectDocument>(
    `/api/document?projectId=${encodeURIComponent(projectId)}&path=${encodeURIComponent(path)}`,
    { signal },
  );
}

export async function cancelJob(jobId: string, reason?: string): Promise<void> {
  await apiFetch(`/api/jobs/${encodeURIComponent(jobId)}/cancel`, {
    method: "POST",
    body: JSON.stringify({ reason: reason?.trim() || undefined }),
  });
}

export async function forceCloseSession(sessionId: string, reason?: string): Promise<void> {
  await apiFetch(`/api/admin/sessions/${encodeURIComponent(sessionId)}/force_close`, {
    method: "POST",
    body: JSON.stringify({ reason: reason?.trim() || undefined }),
  });
}
