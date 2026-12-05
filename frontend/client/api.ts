import { triggerBlobDownload } from "./browser";
import type { ApiResponse } from "./schema";

export type {
  AdminUserView,
  ApiResponse,
  ApprovalReviewFile,
  ApprovalSpecCardBrief,
  AuthResponse,
  AuthSiteConfig,
  CardApprovalContext,
  DocsFileEntry,
  ProjectListResponse,
  ProjectPolicyConfig,
  ProjectSummary,
  Slice,
  UserDto,
  UserProfile,
  WorkerNodeView,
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
    public payload?: unknown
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

export async function apiFetch<T>(url: string, init: RequestInit = {}): Promise<T> {
  const response = await rawRequest(url, init);
  if (response.status === 304) {
    throw new ApiError("Not Modified", 304);
  }
  if (response.status === 204) {
    return undefined as T;
  }
  const text = await response.text();
  const parsed = parseEnvelope<T>(text);
  if (!response.ok) {
    handleErrorResponse(response, parsed);
  }
  if (parsed && typeof parsed === "object" && "data" in parsed && "code" in parsed) {
    return parsed.data;
  }
  return (text ? JSON.parse(text) : undefined) as T;
}

export async function apiFetchWithHeaders<T>(
  url: string,
  init: RequestInit = {}
): Promise<{ status: number; headers: Headers; data?: T }> {
  const response = await rawRequest(url, init);
  if (response.status === 304) {
    return { status: 304, headers: response.headers };
  }
  if (response.status === 204) {
    return { status: 204, headers: response.headers, data: undefined };
  }
  const text = await response.text();
  const parsed = parseEnvelope<T>(text);
  if (!response.ok) {
    handleErrorResponse(response, parsed);
  }
  if (!parsed) {
    throw new ApiError("服务器返回了无效响应", response.status);
  }
  return { status: response.status, headers: response.headers, data: parsed.data };
}

export function sseEventsUrl(path: string): string {
  const token = getToken();
  if (!token) return path;
  const sep = path.includes("?") ? "&" : "?";
  return `${path}${sep}token=${encodeURIComponent(token)}`;
}

export async function apiUploadMultipart<T>(
  url: string,
  formData: FormData,
  init: RequestInit = {}
): Promise<T> {
  return apiFetch<T>(url, { ...init, method: init.method ?? "POST", body: formData });
}

export async function apiFetchRaw(url: string, init: RequestInit = {}): Promise<Response> {
  const response = await rawRequest(url, init);
  if (!response.ok) {
    let parsed: ApiResponse<unknown> | undefined;
    try {
      const text = await response.text();
      parsed = parseEnvelope<unknown>(text);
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
  const blob = await response.blob();
  triggerBlobDownload(blob, `voirilean-workspace-${username}.zip`);
}
