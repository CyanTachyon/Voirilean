import { triggerBlobDownload } from "./browser";
import type {
  AdminMarkCardStatusResponse,
  ApiResponse,
  PanelCardDetailResponse,
  ProjectAdminCandidateView,
  ProjectAdminListResponse,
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
  if (typeof window !== "undefined") {
    window.dispatchEvent(new CustomEvent("voirilean:auth-expired"));
  }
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

async function rawRequest(url: string, init: RequestInit = {}): Promise<Response> {
  const token = getToken();
  const headers = new Headers(init.headers);
  if (token && !headers.has("Authorization")) {
    headers.set("Authorization", `Bearer ${token}`);
  }
  const isFormData = typeof FormData !== "undefined" && init.body instanceof FormData;
  if (init.body && !isFormData && !headers.has("Content-Type")) {
    headers.set("Content-Type", "application/json");
  }
  return fetch(url, { ...init, headers });
}

function parseEnvelope<T>(text: string): ApiResponse<T> | undefined {
  if (!text) return undefined;
  try {
    return JSON.parse(text) as ApiResponse<T>;
  } catch {
    return undefined;
  }
}

function handleErrorResponse<T>(response: Response, parsed?: ApiResponse<T>): never {
  if (response.status === 401 && parsed?.subStatus !== 1003) {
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
  if (parsed && typeof parsed === "object" && "data" in parsed && "code" in parsed) {
    return { status: response.status, headers: response.headers, data: parsed.data };
  }
  return { status: response.status, headers: response.headers, data: (text ? JSON.parse(text) : undefined) as T };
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

export async function apiFetchRaw(url: string, init: RequestInit = {}): Promise<Response> {
  const response = await rawRequest(url, init);
  if (!response.ok) {
    let parsed: ApiResponse<unknown> | undefined;
    try {
      parsed = parseEnvelope<unknown>(await response.text());
    } catch {
      // ignore body read error
    }
    handleErrorResponse(response, parsed);
  }
  return response;
}

export async function downloadWorkspaceZip(username: string): Promise<void> {
  if (!getToken()) throw new Error("请先登录");
  const response = await apiFetchRaw("/api/user/workspace.zip");
  triggerBlobDownload(await response.blob(), `voirilean-workspace-${username}.zip`);
}

export async function downloadWorkerBundleZip(platform: string, nodeName: string): Promise<void> {
  if (!getToken()) throw new Error("请先登录");
  const qs = new URLSearchParams({ platform, nodeName });
  const response = await apiFetchRaw(`/api/user/worker-bundle.zip?${qs.toString()}`);
  triggerBlobDownload(await response.blob(), `voirilean-worker-${nodeName}-${platform}.zip`);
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
    `/api/admin/projects/${encodeURIComponent(projectId)}/admins`,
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
