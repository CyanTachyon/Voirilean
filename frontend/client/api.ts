export interface ApiResponse<T> {
  code: number;
  subStatus: number;
  message: string;
  data: T;
}

export interface Slice<T> {
  totalSize: number;
  begin: number;
  count: number;
  list: T[];
}

export interface UserDto {
  id: number;
  username: string;
  displayName: string;
  email: string | null;
  permission: "USER" | "ADMIN";
  workUuid: string;
  createdAt: string;
}

export interface UserProfile extends UserDto {
  activeSessionsCount: number;
  workerNodesCount: number;
}

export interface AuthSiteConfig {
  projectName: string;
  allowSelfRegister: boolean;
  inviteCodeRequired: boolean;
  publicDashboardRead: boolean;
}

export interface AuthResponse {
  token: string;
  expiresAt: string;
  user: UserDto;
}

export interface WorkerNodeView {
  id: string;
  ownerUserId: number;
  ownerUsername: string;
  nodeName: string;
  label: string;
  online: boolean;
  enabled: boolean;
  configuredSlots: number;
  hardwareMaxSlots: number;
  busySlots: number;
  allowDiagnostic: boolean;
  allowAcceptance: boolean;
  runtimeMatched: boolean;
  leanVersion?: string | null;
  hostname?: string | null;
  remoteAddress?: string | null;
  sandboxed: boolean;
  cpuCores?: number | null;
  memoryTotalBytes?: number | null;
  diskTotalBytes?: number | null;
  canEditSlots: boolean;
  canEditRoles: boolean;
  lastSeenAt?: string | null;
}

export interface AdminUserView {
  id: number;
  username: string;
  displayName: string;
  email: string | null;
  permission: "USER" | "ADMIN";
  workUuid: string;
  disabled: boolean;
  createdAt: string;
  updatedAt: string;
}

export interface CampaignGateDto {
  id: string;
  title: string;
  taskIds: string[];
  description: string;
  status: string;
}

export interface AdminCampaignView {
  id: string;
  title: string;
  goal: string;
  documentPath?: string | null;
  rootCardIds: string[];
  gates: CampaignGateDto[];
  isCurrent: boolean;
  createdAt: string;
  updatedAt: string;
}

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

export async function apiFetch<T>(url: string, init: RequestInit = {}): Promise<T> {
  const token = getToken();
  const headers = new Headers(init.headers);
  if (token && !headers.has("Authorization")) {
    headers.set("Authorization", `Bearer ${token}`);
  }
  if (init.body && !headers.has("Content-Type")) {
    headers.set("Content-Type", "application/json");
  }
  const response = await fetch(url, { ...init, headers });
  if (response.status === 304) {
    throw new ApiError("Not Modified", 304);
  }
  const text = await response.text();
  let parsed: ApiResponse<T> | undefined;
  try {
    parsed = text ? (JSON.parse(text) as ApiResponse<T>) : undefined;
  } catch {
    // plain text fallback
  }
  if (!response.ok) {
    if (response.status === 401) {
      setToken(null);
    }
    throw new ApiError(parsed?.message || `HTTP ${response.status}`, response.status, parsed?.subStatus || 0, parsed?.data);
  }
  if (parsed && typeof parsed === "object" && "data" in parsed && "code" in parsed) {
    return parsed.data;
  }
  return JSON.parse(text) as T;
}

export async function apiFetchWithHeaders<T>(
  url: string,
  init: RequestInit = {}
): Promise<{ status: number; headers: Headers; data?: T }> {
  const token = getToken();
  const headers = new Headers(init.headers);
  if (token && !headers.has("Authorization")) {
    headers.set("Authorization", `Bearer ${token}`);
  }
  const response = await fetch(url, { ...init, headers });
  if (response.status === 304) {
    return { status: 304, headers: response.headers };
  }
  const parsed = (await response.json()) as ApiResponse<T>;
  if (!response.ok) {
    if (response.status === 401) setToken(null);
    throw new ApiError(parsed?.message || `HTTP ${response.status}`, response.status, parsed?.subStatus || 0);
  }
  return { status: response.status, headers: response.headers, data: parsed.data };
}

export function sseEventsUrl(path: string): string {
  const token = getToken();
  if (!token) return path;
  const sep = path.includes("?") ? "&" : "?";
  return `${path}${sep}token=${encodeURIComponent(token)}`;
}

export async function downloadWorkspaceZip(username: string): Promise<void> {
  const token = getToken();
  if (!token) throw new Error("请先登录");
  const response = await fetch("/api/user/workspace.zip", {
    headers: { Authorization: `Bearer ${token}` },
  });
  if (!response.ok) {
    throw new Error(`下载失败 (HTTP ${response.status})`);
  }
  const blob = await response.blob();
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = `voirilean-workspace-${username}.zip`;
  document.body.appendChild(a);
  a.click();
  a.remove();
  URL.revokeObjectURL(url);
}
