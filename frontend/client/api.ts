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
  canCreateCard: boolean;
  canSplitCard: boolean;
  canApproveTerminal: boolean;
  workUuid: string;
  createdAt: string;
}

export interface UserProfile extends UserDto {
  activeSessionsCount: number;
  workerNodesCount: number;
}

export interface ProjectPolicyConfig {
  maxChildrenPerSplit: number;
  maxSplitDepth: number;
  invalidStatementThreshold: number;
  deduplicateInvalidBySameUser: boolean;
  requireTerminalApproval: boolean;
  autoRollbackGenesis: boolean;
  requireCardNotes: boolean;
  autoGenerateImports: boolean;
  allowSorryPaths: string[];
}

export interface ProjectSummary {
  id: string;
  slug: string;
  title: string;
  goal: string;
  overviewPath: string;
  status: "INITIALIZING" | "ACTIVE" | "COMPLETED" | "ARCHIVED";
  leanToolchain: string;
  runtimeLockSha256: string;
  config: ProjectPolicyConfig;
  genesisCardId?: string | null;
  terminalCardId?: string | null;
  headRevisionSeq: number;
  completedCards: number;
  totalCards: number;
  activeSessions: number;
  readyWorkers: number;
  createdAt: string;
  updatedAt: string;
}

export interface ProjectListResponse {
  projects: ProjectSummary[];
}

export interface DocsFileEntry {
  path: string;
  name: string;
  type: "FILE" | "DIRECTORY";
  size: number;
  owned: boolean;
}

export interface ApprovalReviewFile {
  path: string;
  content: string;
  sha256: string;
  size: number;
}

export interface ApprovalSpecCardBrief {
  code: string;
  title: string;
  status: string;
  ownedPaths: string[];
  targetPath?: string | null;
}

export interface CardFeedbackDetail {
  id: string;
  kind: string;
  reason?: string | null;
  message: string;
  byUsername?: string | null;
  resolvedByRollback: boolean;
  createdAt: string;
}

export interface CardApprovalContext {
  card: {
    id: string;
    projectId: string;
    code: string;
    title: string;
    kind: string;
    status: string;
    scope: string;
    description: string;
    ownedPaths: string[];
    targetPath?: string | null;
    targetCode?: string | null;
    targetSha256?: string | null;
    feedbacks: CardFeedbackDetail[];
    reviewSummary?: string | null;
  };
  targetFile?: ApprovalReviewFile | null;
  specFiles: ApprovalReviewFile[];
  specCards: ApprovalSpecCardBrief[];
  genesisReview?: string | null;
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
  ownerUserId: number | null;
  ownerUsername: string;
  nodeName: string;
  label: string;
  isBuiltinCentral?: boolean;
  online: boolean;
  enabled: boolean;
  configuredSlots: number;
  hardwareMaxSlots: number;
  busySlots: number;
  allowDiagnostic: boolean;
  allowAcceptance: boolean;
  preferRemoteForDiagnostic?: boolean;
  runtimeMatched: boolean;
  readyLocks?: string[];
  preparingLocks?: string[];
  failedLocks?: Record<string, string>;
  lockVersions?: Record<string, string>;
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
  canCreateCard: boolean;
  canSplitCard: boolean;
  canApproveTerminal: boolean;
  workUuid: string;
  disabled: boolean;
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
    if (response.status === 401 && parsed?.subStatus !== 1003) {
      setToken(null);
      if (typeof window !== "undefined") {
        window.dispatchEvent(new CustomEvent("voirilean:auth-expired"));
      }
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
  const text = await response.text();
  let parsed: ApiResponse<T> | undefined;
  try {
    parsed = text ? (JSON.parse(text) as ApiResponse<T>) : undefined;
  } catch {
    // plain text / HTML proxy fallback
  }
  if (!response.ok) {
    if (response.status === 401 && parsed?.subStatus !== 1003) {
      setToken(null);
      if (typeof window !== "undefined") {
        window.dispatchEvent(new CustomEvent("voirilean:auth-expired"));
      }
    }
    throw new ApiError(parsed?.message || `HTTP ${response.status}`, response.status, parsed?.subStatus || 0);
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

export async function apiUploadMultipart<T>(url: string, formData: FormData): Promise<T> {
  const token = getToken();
  const headers = new Headers();
  if (token) headers.set("Authorization", `Bearer ${token}`);
  const response = await fetch(url, { method: "POST", body: formData, headers });
  const text = await response.text();
  let parsed: ApiResponse<T> | undefined;
  try {
    parsed = text ? (JSON.parse(text) as ApiResponse<T>) : undefined;
  } catch {
    // ignore non-json
  }
  if (!response.ok) {
    if (response.status === 401 && parsed?.subStatus !== 1003) {
      setToken(null);
      if (typeof window !== "undefined") {
        window.dispatchEvent(new CustomEvent("voirilean:auth-expired"));
      }
    }
    throw new ApiError(parsed?.message || `HTTP ${response.status}`, response.status, parsed?.subStatus || 0, parsed?.data);
  }
  if (parsed && typeof parsed === "object" && "data" in parsed && "code" in parsed) {
    return parsed.data;
  }
  return (parsed as unknown) as T;
}

export async function apiFetchRaw(url: string): Promise<Response> {
  const token = getToken();
  const headers = new Headers();
  if (token) headers.set("Authorization", `Bearer ${token}`);
  const response = await fetch(url, { headers });
  if (!response.ok) {
    if (response.status === 401) {
      setToken(null);
      if (typeof window !== "undefined") {
        window.dispatchEvent(new CustomEvent("voirilean:auth-expired"));
      }
    }
    throw new ApiError(`HTTP ${response.status}`, response.status);
  }
  return response;
}

export async function downloadWorkspaceZip(username: string): Promise<void> {
  const token = getToken();
  if (!token) throw new Error("请先登录");
  const response = await fetch("/api/user/workspace.zip", {
    headers: { Authorization: `Bearer ${token}` },
  });
  if (!response.ok) {
    let msg = `下载失败 (HTTP ${response.status})`;
    try {
      const parsed = (await response.json()) as ApiResponse<unknown>;
      if (parsed?.message) msg = parsed.message;
      if (response.status === 401 && parsed?.subStatus !== 1003) {
        setToken(null);
        if (typeof window !== "undefined") {
          window.dispatchEvent(new CustomEvent("voirilean:auth-expired"));
        }
      }
    } catch {
      if (response.status === 401) {
        setToken(null);
        if (typeof window !== "undefined") {
          window.dispatchEvent(new CustomEvent("voirilean:auth-expired"));
        }
      }
    }
    throw new Error(msg);
  }
  const blob = await response.blob();
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = `voirilean-workspace-${username}.zip`;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
}
