import { useCallback, useEffect, useRef, useState, type FormEvent, type ReactNode } from "react";
import {
  ArrowLeft,
  Bot,
  CheckCircle2,
  Cpu,
  Download,
  Eye,
  EyeOff,
  FolderArchive,
  KeyRound,
  Link2,
  LogIn,
  LogOut,
  Mail,
  RefreshCw,
  ShieldCheck,
  User as UserIcon,
  X,
} from "lucide-react";
import { AgentProfilesTab } from "./AgentProfilesTab";
import { apiFetch, downloadWorkerBundleZip, downloadWorkspaceZip, isAbortError, setToken, type DownloadProgress } from "./api";
import { CopyButton } from "./CodeViewer";
import { confirmDialog } from "./DialogHost";
import { duration, errorMessage, formatBytes } from "./format";
import { EmailCodeField } from "./FormControls";
import { useAsyncStatus, useCooldown } from "./hooks";
import type { AccountTab, DomainId } from "./navigation";
import type { EmailCodeSentResponse, UserProfile, WorkerBundlePlatformView, WorkerBundleStatusResponse } from "./schema";
import { useSseEvents } from "./useSseEvents";

const WORKER_BUNDLE_EVENTS = ["workers_changed"] as const;
const NODE_NAME_RE = /^[A-Za-z0-9_.-]{1,64}$/;

const ACCOUNT_NAV_ITEMS: readonly { id: AccountTab; label: string; icon: typeof UserIcon }[] = [
  { id: "profile", label: "账号与安全", icon: ShieldCheck },
  { id: "workspace", label: "工作区", icon: FolderArchive },
  { id: "worker", label: "算力节点", icon: Cpu },
  { id: "mcp", label: "MCP 接入", icon: Link2 },
  { id: "agent", label: "托管 Agent", icon: Bot },
];

interface AccountViewProps {
  user: UserProfile | null;
  authVersion?: number;
  tab: AccountTab;
  onChangeTab: (tab: AccountTab) => void;
  onUserUpdated: () => void;
  onNavigateDomain?: (domain: DomainId, params?: Record<string, string | undefined>) => void;
  onRequestLogin: () => void;
  onLogout?: () => void;
}

function detectPreferredPlatformId(platforms: WorkerBundlePlatformView[]): string {
  const ua = (navigator.userAgent || "").toLowerCase();
  const uaPlatform = ((navigator as Navigator & { userAgentData?: { platform?: string } }).userAgentData?.platform || navigator.platform || "").toLowerCase();
  const isArm = ua.includes("arm64") || ua.includes("aarch64");
  const candidates: string[] = [];
  if (uaPlatform.includes("win") || ua.includes("windows")) candidates.push("windows-x64");
  else if (uaPlatform.includes("mac") || ua.includes("mac os") || ua.includes("macintosh")) candidates.push("macos-arm64", "macos-x64");
  else if (uaPlatform.includes("linux") || ua.includes("linux")) candidates.push(isArm ? "linux-arm64" : "linux-x64", "linux-x64", "linux-arm64");
  return candidates.find(id => platforms.some(p => p.id === id)) || platforms[0]?.id || "jar-only";
}

function bundleContentsHint(platform: WorkerBundlePlatformView | undefined): string {
  if (!platform) return "";
  if (!platform.includesJre) {
    return "包含 voirilean.jar、自动填好的 worker.yaml，以及全平台启动脚本（start.sh / start.ps1 / start.cmd），需本机已安装 OpenJDK 17。";
  }
  const osScripts = platform.osFamily === "windows" ? "Windows 启动脚本（start.ps1 / start.cmd）"
    : platform.osFamily === "macos" ? "macOS 启动脚本（start.sh）"
    : "Linux 启动脚本（start.sh）";
  return `包含当前运行的服务端 voirilean.jar、内置 OpenJDK 17 JRE、自动填好的 worker.yaml，以及 ${osScripts}。`;
}

function platformStatusLabel(p: WorkerBundlePlatformView): string {
  if (p.status === "READY") {
    const size = p.estimatedBundleBytes ? ` · 约 ${formatBytes(p.estimatedBundleBytes)}` : "";
    const ver = p.jreVersion ? ` · OpenJDK ${p.jreVersion}` : "";
    return `已就绪${ver}${size}`;
  }
  if (p.status === "DOWNLOADING") return "正在后台下载 OpenJDK 17 JRE…";
  if (p.status === "PENDING") return "等待准备 OpenJDK 17 JRE";
  return p.error ? `准备失败：${p.error}` : "准备失败";
}

function platformStatusTone(status: string): string {
  if (status === "READY") return "tone-ok";
  if (status === "DOWNLOADING" || status === "PENDING") return "tone-warn";
  if (status === "FAILED") return "tone-danger";
  return "";
}

interface ActiveDownloadState {
  kind: "workspace" | "worker";
  filename: string;
  progress: DownloadProgress;
  done: boolean;
}

function UuidCopyRow({ label, code, actions }: { label: string; code: string; actions: ReactNode }) {
  return (
    <div className="vl-uuid-box">
      <span>{label}</span>
      <div className="vl-uuid-controls">
        <code>{code}</code>
        <div className="vl-uuid-actions">{actions}</div>
      </div>
    </div>
  );
}

function DownloadProgressCard({ state, onCancel }: { state: ActiveDownloadState; onCancel: () => void }) {
  const { progress, done, filename } = state;
  const isIndeterminate = !done && (progress.phase === "connecting" || progress.percent == null);
  const pct = done ? 100 : progress.percent;
  const pctLabel = done ? "100%" : pct != null ? `${progress.totalIsExact ? "" : "约 "}${pct}%` : "计算中…";
  const titleText = done
    ? `下载完成，已开始保存 ${filename}`
    : progress.phase === "connecting"
      ? `正在连接服务端并准备 ${filename}…`
      : progress.phase === "saving"
        ? `正在生成本地文件 ${filename}…`
        : `正在下载 ${filename}`;
  const loadedText = formatBytes(progress.loadedBytes, true);
  const totalText = progress.totalBytes != null ? `${progress.totalIsExact ? "" : "约 "}${formatBytes(progress.totalBytes, true)}` : null;
  const speedText = !done && progress.bytesPerSecond != null && progress.bytesPerSecond > 0 ? `${formatBytes(progress.bytesPerSecond, true)}/s` : null;
  const etaText = !done && progress.etaSeconds != null && progress.etaSeconds > 0.5 ? `剩余约 ${duration(progress.etaSeconds)}` : null;

  return (
    <div className={`vl-download-progress${done ? " is-done" : ""}`} role="status" aria-live="polite">
      <div className="vl-download-head">
        <span className="vl-download-title" title={filename}>
          {done && <CheckCircle2 size={14} />}
          <span>{titleText}</span>
        </span>
        <div className="vl-download-right">
          <span className="vl-download-pct">{pctLabel}</span>
          {!done && (
            <button type="button" className="vl-download-cancel" onClick={onCancel} title="取消下载">
              <X size={12} /> 取消
            </button>
          )}
        </div>
      </div>
      <div className="vl-download-track" role="progressbar" aria-valuemin={0} aria-valuemax={100} aria-valuenow={pct ?? undefined}>
        <div
          className={`vl-download-fill${isIndeterminate ? " indeterminate" : ""}${done ? " is-done" : ""}`}
          style={isIndeterminate ? undefined : { width: `${Math.max(0, Math.min(100, pct ?? 0))}%` }}
        />
      </div>
      <div className="vl-download-meta">
        <span>{totalText ? `${loadedText} / ${totalText}` : `已接收 ${loadedText}`}</span>
        {speedText && <span>{speedText}</span>}
        {etaText && <span>{etaText}</span>}
      </div>
    </div>
  );
}

function maskAccountEmail(email: string): string {
  const at = email.indexOf("@");
  if (at <= 1) return email;
  return `${email.slice(0, 1)}•••${email.slice(at)}`;
}

function ProfileSecuritySection({ user, onUserUpdated }: { user: UserProfile; onUserUpdated: () => void }) {
  const [displayName, setDisplayName] = useState(user.displayName);
  const [showEmail, setShowEmail] = useState(false);
  const [emailOpen, setEmailOpen] = useState(false);
  const [emailForm, setEmailForm] = useState({ newEmail: "", code: "", password: "" });
  const [sendingCode, setSendingCode] = useState(false);
  const [pwdForm, setPwdForm] = useState({ oldPassword: "", newPassword: "", confirmPassword: "" });
  const profileSt = useAsyncStatus();
  const emailSt = useAsyncStatus();
  const pwdSt = useAsyncStatus();
  const cooldown = useCooldown();

  useEffect(() => { setDisplayName(user.displayName); }, [user.displayName]);

  const handleSaveProfile = async (e: FormEvent) => {
    e.preventDefault();
    const trimmed = displayName.trim();
    if (!trimmed) return;
    const ok = await profileSt.run(async () => {
      await apiFetch("/api/user/profile", { method: "PATCH", body: JSON.stringify({ displayName: trimmed }) });
      return true;
    }, "显示名称已更新。");
    if (ok) onUserUpdated();
  };

  const handleSendChangeEmailCode = async () => {
    emailSt.clear();
    if (!emailForm.password) { emailSt.setError("请先输入当前登录密码。"); return; }
    if (!emailForm.newEmail.trim()) { emailSt.setError("请先输入新邮箱地址。"); return; }
    setSendingCode(true);
    try {
      const res = await apiFetch<EmailCodeSentResponse>("/api/user/email/send-code", {
        method: "POST",
        body: JSON.stringify({ newEmail: emailForm.newEmail.trim(), password: emailForm.password }),
      });
      cooldown.start(res.cooldownSeconds || 60);
      emailSt.setNotice(res.message || "验证码已发送至新邮箱，10 分钟内有效。");
    } catch (err) {
      emailSt.setError(errorMessage(err));
    } finally {
      setSendingCode(false);
    }
  };

  const handleChangeEmail = async (e: FormEvent) => {
    e.preventDefault();
    const ok = await emailSt.run(async () => {
      await apiFetch("/api/user/email", {
        method: "POST",
        body: JSON.stringify({ newEmail: emailForm.newEmail.trim(), code: emailForm.code.trim(), password: emailForm.password }),
      });
      return true;
    }, "绑定邮箱已更换。");
    if (ok) {
      setEmailForm({ newEmail: "", code: "", password: "" });
      setEmailOpen(false);
      cooldown.reset();
      onUserUpdated();
    }
  };

  const handleChangePassword = async (e: FormEvent) => {
    e.preventDefault();
    if (pwdForm.newPassword !== pwdForm.confirmPassword) { pwdSt.setError("两次输入的新密码不一致。"); return; }
    const res = await pwdSt.run(
      () => apiFetch<{ token: string }>("/api/user/password", { method: "POST", body: JSON.stringify({ oldPassword: pwdForm.oldPassword, newPassword: pwdForm.newPassword }) }),
      "密码已更新并签发新令牌，其他设备的旧登录态已自动失效。",
    );
    if (res) {
      setToken(res.token);
      setPwdForm({ oldPassword: "", newPassword: "", confirmPassword: "" });
      onUserUpdated();
    }
  };

  return (
    <div className="vl-account-stack">
      <div className="vl-card-box">
        <h3><UserIcon size={15} /> 基本信息</h3>
        <div className="vl-account-meta-row">
          <span>用户名：<strong className="mono">@{user.username}</strong></span>
          <span className="vl-badge">{user.permission}</span>
          {user.canCreateProject && <span className="vl-badge tone-ok">允许新建项目</span>}
          {user.permission !== "ADMIN" && user.adminProjectIds.map(pid => (
            <span key={pid} className="vl-badge tone-info">项目管理员: {pid}</span>
          ))}
        </div>
        <form className="vl-form" onSubmit={handleSaveProfile} style={{ marginTop: 12 }}>
          <label>
            <span>显示名称</span>
            <input required maxLength={64} value={displayName} onChange={e => setDisplayName(e.target.value)} placeholder="荣誉榜与协作记录展示名称" />
          </label>
          {profileSt.error && <p className="vl-error" role="alert">{profileSt.error}</p>}
          {profileSt.notice && <p className="vl-success" role="status">{profileSt.notice}</p>}
          <div className="vl-form-actions">
            <button type="submit" className="vl-btn primary" disabled={profileSt.busy || displayName.trim() === user.displayName}>
              {profileSt.busy ? "保存中…" : "保存资料"}
            </button>
          </div>
        </form>
      </div>

      <div className="vl-card-box">
        <div className="vl-account-card-head">
          <h3><Mail size={15} /> 绑定邮箱</h3>
          <button type="button" className="vl-btn sm" onClick={() => { setEmailOpen(v => !v); emailSt.clear(); }}>
            {emailOpen ? "收起" : "换绑邮箱"}
          </button>
        </div>
        <div className="vl-account-email-row muted">
          <span>当前已验证邮箱：</span>
          <span className="vl-account-email-val">
            <strong className="mono">{showEmail ? user.email : maskAccountEmail(user.email)}</strong>
            <button
              type="button"
              className="vl-btn ghost sm"
              style={{ height: 24, minHeight: 24, padding: "0 7px", fontSize: 11.5 }}
              onClick={() => setShowEmail(v => !v)}
            >
              {showEmail ? <EyeOff size={12} /> : <Eye size={12} />} {showEmail ? "隐藏" : "显示"}
            </button>
          </span>
        </div>
        <p className="muted" style={{ margin: "6px 0 0", fontSize: 12 }}>可用于邮箱登录与忘记密码找回。</p>
        {!emailOpen && emailSt.notice && <p className="vl-success" role="status" style={{ marginTop: 10 }}>{emailSt.notice}</p>}
        {emailOpen && (
          <form className="vl-form" onSubmit={handleChangeEmail} style={{ marginTop: 12 }}>
            <label>
              <span>当前密码</span>
              <input required type="password" autoComplete="current-password" value={emailForm.password} onChange={e => setEmailForm(f => ({ ...f, password: e.target.value }))} placeholder="换绑前需校验当前登录密码" />
            </label>
            <label>
              <span>新邮箱地址</span>
              <input required type="email" autoComplete="email" value={emailForm.newEmail} onChange={e => setEmailForm(f => ({ ...f, newEmail: e.target.value }))} placeholder="new@example.com" />
            </label>
            <EmailCodeField
              label="新邮箱验证码" value={emailForm.code}
              onChange={code => setEmailForm(f => ({ ...f, code }))}
              sending={sendingCode} cooldownSeconds={cooldown.seconds}
              onSend={() => void handleSendChangeEmailCode()}
            />
            {emailSt.error && <p className="vl-error" role="alert">{emailSt.error}</p>}
            {emailSt.notice && <p className="vl-success" role="status">{emailSt.notice}</p>}
            <div className="vl-form-actions">
              <button type="submit" className="vl-btn primary" disabled={emailSt.busy}>{emailSt.busy ? "提交中…" : "确认换绑"}</button>
            </div>
          </form>
        )}
      </div>

      <div className="vl-card-box">
        <h3><KeyRound size={15} /> 修改密码</h3>
        <form className="vl-form" onSubmit={handleChangePassword} style={{ marginTop: 10 }}>
          <label>
            <span>当前密码</span>
            <input required type="password" autoComplete="current-password" value={pwdForm.oldPassword} onChange={e => setPwdForm(f => ({ ...f, oldPassword: e.target.value }))} />
          </label>
          <div className="vl-form-grid-2">
            <label>
              <span>新密码</span>
              <input required minLength={6} type="password" autoComplete="new-password" value={pwdForm.newPassword} onChange={e => setPwdForm(f => ({ ...f, newPassword: e.target.value }))} placeholder="至少 6 位" />
            </label>
            <label>
              <span>确认新密码</span>
              <input required minLength={6} type="password" autoComplete="new-password" value={pwdForm.confirmPassword} onChange={e => setPwdForm(f => ({ ...f, confirmPassword: e.target.value }))} placeholder="再次输入新密码" />
            </label>
          </div>
          {pwdSt.error && <p className="vl-error" role="alert">{pwdSt.error}</p>}
          {pwdSt.notice && <p className="vl-success" role="status">{pwdSt.notice}</p>}
          <div className="vl-form-actions">
            <button
              type="submit"
              className="vl-btn primary"
              disabled={pwdSt.busy || !pwdForm.oldPassword || pwdForm.newPassword.length < 6 || !pwdForm.confirmPassword}
            >
              {pwdSt.busy ? "更新中…" : "更新密码"}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
}

export function AccountView({
  user,
  authVersion = 0,
  tab,
  onChangeTab,
  onUserUpdated,
  onNavigateDomain,
  onRequestLogin,
  onLogout,
}: AccountViewProps) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [bundleStatus, setBundleStatus] = useState<WorkerBundleStatusResponse | null>(null);
  const [bundleLoading, setBundleLoading] = useState(false);
  const [nodeName, setNodeName] = useState("");
  const [selectedPlatform, setSelectedPlatform] = useState("");
  const [downloadState, setDownloadState] = useState<ActiveDownloadState | null>(null);
  const [showWorkUuid, setShowWorkUuid] = useState(false);
  const [showSecretUrl, setShowSecretUrl] = useState(false);
  const [mcpNotice, setMcpNotice] = useState("");
  const userEditedNodeName = useRef(false);
  const abortControllerRef = useRef<AbortController | null>(null);
  const hasLoadedBundleRef = useRef(false);

  const cancelActiveDownload = useCallback(() => {
    const ctrl = abortControllerRef.current;
    if (ctrl) {
      abortControllerRef.current = null;
      ctrl.abort();
    }
    setDownloadState(null);
  }, []);

  const loadBundleStatus = useCallback(async (silent = false) => {
    if (!silent) setBundleLoading(true);
    try {
      const res = await apiFetch<WorkerBundleStatusResponse>("/api/user/worker-bundle/status");
      setBundleStatus(res);
      setNodeName(prev => (userEditedNodeName.current && prev ? prev : res.suggestedNodeName));
      setSelectedPlatform(prev => (prev && res.platforms.some(p => p.id === prev) ? prev : detectPreferredPlatformId(res.platforms)));
    } catch (err) {
      if (!silent) setError(errorMessage(err));
    } finally {
      if (!silent) setBundleLoading(false);
    }
  }, []);

  useEffect(() => () => { cancelActiveDownload(); }, [cancelActiveDownload]);

  useEffect(() => {
    setError("");
    setMcpNotice("");
    if (tab !== "worker") hasLoadedBundleRef.current = false;
  }, [tab]);

  useSseEvents({
    enabled: Boolean(user && tab === "worker"),
    events: WORKER_BUNDLE_EVENTS,
    authVersion,
    onRefresh: async () => {
      await loadBundleStatus(hasLoadedBundleRef.current);
      hasLoadedBundleRef.current = true;
    },
  });

  if (!user) {
    return (
      <div className="vl-main-workspace">
        <section className="vl-panel" aria-label="个人中心">
          <div className="vl-card-box" style={{ maxWidth: 460, margin: "48px auto", textAlign: "center" }}>
            <h2 style={{ marginTop: 0 }}>请先登录账号</h2>
            <p className="muted">登录后可在个人中心管理资料与邮箱安全、下载工作区与算力节点包、获取 MCP 链接及配置托管 Agent。</p>
            <button type="button" className="vl-btn primary" onClick={onRequestLogin}>
              <LogIn size={14} /> 登录 / 注册
            </button>
          </div>
        </section>
      </div>
    );
  }

  const activePlatform = bundleStatus?.platforms.find(p => p.id === selectedPlatform);
  const trimmedNodeName = nodeName.trim();
  const nodeNameValid = NODE_NAME_RE.test(trimmedNodeName);
  const canDownloadWorker = Boolean(
    !busy &&
    bundleStatus?.enabled &&
    bundleStatus?.jarAvailable &&
    activePlatform &&
    activePlatform.status === "READY" &&
    nodeNameValid
  );

  const withBusy = async (work: () => Promise<void>) => {
    setBusy(true);
    setError("");
    try { await work(); } catch (err) { setError(errorMessage(err)); } finally { setBusy(false); }
  };

  const resetUuid = async () => {
    if (!(await confirmDialog({
      title: "重置工作区 UUID",
      message: "确定重置工作区 UUID 吗？重置后所有正在使用的 CLI 工作区与 Worker 节点都需要更换新 UUID。",
      confirmLabel: "确认重置",
      danger: true,
    }))) return;
    await withBusy(async () => {
      await apiFetch("/api/user/uuid/reset", { method: "POST" });
      onUserUpdated();
    });
  };

  const resetMcpToken = async () => {
    if (!(await confirmDialog({
      title: "重置 MCP 私密链接密钥",
      message: "确定重置个人 MCP 密钥吗？旧链接将立即失效，已使用该链接接入的客户端需更新地址（不影响 Work UUID 与算力节点）。",
      confirmLabel: "确认重置",
      danger: true,
    }))) return;
    setMcpNotice("");
    await withBusy(async () => {
      await apiFetch("/api/user/mcp-token/reset", { method: "POST" });
      setMcpNotice("已重置 MCP 私密链接密钥。");
      onUserUpdated();
    });
  };

  const runDownload = async (
    kind: "workspace" | "worker",
    filename: string,
    executor: (signal: AbortSignal, onProgress: (progress: DownloadProgress) => void) => Promise<number>,
  ) => {
    const controller = new AbortController();
    abortControllerRef.current = controller;
    setBusy(true);
    setError("");
    try {
      const totalBytes = await executor(controller.signal, progress => {
        if (abortControllerRef.current === controller) {
          setDownloadState({ kind, filename, progress, done: false });
        }
      });
      if (abortControllerRef.current === controller) {
        setDownloadState({
          kind,
          filename,
          done: true,
          progress: { phase: "saving", loadedBytes: totalBytes, totalBytes, totalIsExact: true, percent: 100, bytesPerSecond: null, etaSeconds: 0 },
        });
      }
    } catch (err) {
      if (isAbortError(err, controller.signal)) {
        if (abortControllerRef.current === controller) setDownloadState(null);
      } else {
        setDownloadState(null);
        setError(errorMessage(err));
      }
    } finally {
      if (abortControllerRef.current === controller) abortControllerRef.current = null;
      setBusy(false);
    }
  };

  const downloadWorkspace = () =>
    runDownload("workspace", `voirilean-workspace-${user.username}.zip`, (signal, onProgress) =>
      downloadWorkspaceZip(user.username, user.workUuid, { signal, onProgress }),
    );

  const triggerPrepare = (platformId?: string) =>
    withBusy(async () => {
      const qs = platformId ? `?platform=${encodeURIComponent(platformId)}` : "";
      const res = await apiFetch<WorkerBundleStatusResponse>(`/api/user/worker-bundle/prepare${qs}`, { method: "POST" });
      setBundleStatus(res);
    });

  const downloadWorker = async () => {
    if (!activePlatform) return;
    if (!nodeNameValid) {
      setError("节点名称仅支持 1~64 位字母、数字、下划线、点或连字符。");
      return;
    }
    await runDownload("worker", `voirilean-worker-${trimmedNodeName}-${activePlatform.id}.zip`, (signal, onProgress) =>
      downloadWorkerBundleZip(activePlatform.id, trimmedNodeName, {
        signal,
        estimatedTotalBytes: activePlatform.estimatedBundleBytes ?? null,
        onProgress,
      }),
    );
  };

  const maskedWorkUuid =
    user.workUuid.length > 12
      ? `${user.workUuid.slice(0, 8)}••••••••••••••••••••${user.workUuid.slice(-4)}`
      : "••••••••••••••••";

  const renderWorkUuidBox = (label: string) => (
    <UuidCopyRow
      label={label}
      code={showWorkUuid ? user.workUuid : maskedWorkUuid}
      actions={(
        <>
          <button type="button" className="vl-btn sm" onClick={() => setShowWorkUuid(v => !v)}>
            {showWorkUuid ? <EyeOff size={13} /> : <Eye size={13} />} {showWorkUuid ? "隐藏" : "显示"}
          </button>
          <CopyButton text={user.workUuid} className="vl-btn sm" iconSize={13} onError={setError} />
          <span className="vl-topbar-sep" aria-hidden="true" />
          <button type="button" className="vl-btn sm danger" disabled={busy} onClick={() => void resetUuid()} title="重置 UUID">
            <RefreshCw size={13} /> 重置
          </button>
        </>
      )}
    />
  );

  return (
    <div className="vl-main-workspace">
      <section className="vl-panel vl-account-panel" aria-label="个人中心">
        <div className="vl-panel-head">
          <div>
            <div className="eyebrow">个人账号与接入</div>
            <h1>
              <UserIcon size={20} />
              <span>{user.displayName}</span>
              {user.displayName !== user.username && (
                <small className="muted mono" style={{ fontSize: 13, fontWeight: 400 }}>@{user.username}</small>
              )}
            </h1>
          </div>
          <div className="vl-panel-actions" style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
            <button
              type="button"
              className="vl-btn sm"
              title="返回上一页"
              onClick={() => (window.history.length > 1 ? window.history.back() : onNavigateDomain?.("cosmos"))}
            >
              <ArrowLeft size={13} /> 返回
            </button>
            <button
              type="button"
              className="vl-badge vl-badge-btn"
              title="前往运行台查看我的活跃会话"
              onClick={() => onNavigateDomain?.("mission", { q: user.username })}
            >
              我的活跃会话 {user.activeSessionsCount ?? 0} ↗
            </button>
            <button
              type="button"
              className="vl-badge vl-badge-btn"
              title="前往算力网查看我接入的计算节点"
              onClick={() => onNavigateDomain?.("grid", { mine: "1" })}
            >
              我的节点 {user.workerNodesCount ?? 0} ↗
            </button>
          </div>
        </div>

        <div className="vl-account-layout">
          <nav className="vl-account-nav" role="tablist" aria-label="个人中心分区">
            {ACCOUNT_NAV_ITEMS.map(item => {
              const Icon = item.icon;
              const active = tab === item.id;
              return (
                <button
                  key={item.id}
                  type="button"
                  role="tab"
                  aria-selected={active}
                  className={`vl-account-nav-btn${active ? " active" : ""}`}
                  onClick={() => onChangeTab(item.id)}
                >
                  <Icon size={15} />
                  <span>{item.label}</span>
                </button>
              );
            })}
          </nav>

          <div className="vl-account-body">
            {tab === "profile" && (
              <ProfileSecuritySection user={user} onUserUpdated={onUserUpdated} />
            )}

            {tab === "workspace" && (
              <div className="vl-card-box vl-account-stack">
                <h3><FolderArchive size={15} /> 个人工作区</h3>
                {renderWorkUuidBox("个人 Work UUID（同时用于 Agent 工作区与名下算力节点接入）")}
                <p className="muted" style={{ margin: 0 }}>
                  下载并解压个人工作区压缩包，即可让 Agent 直接接入平台开展探索与证明；已有工作区可通过 <code>vl.sh update</code> 原地更新。
                </p>
                {downloadState?.kind === "workspace" && (
                  <DownloadProgressCard state={downloadState} onCancel={cancelActiveDownload} />
                )}
                {error && <p className="vl-error" role="alert">{error}</p>}
                <div className="vl-form-actions">
                  <button type="button" className="vl-btn primary" disabled={busy} onClick={() => void downloadWorkspace()}>
                    <Download size={14} />{" "}
                    {busy && downloadState?.kind === "workspace" && !downloadState.done
                      ? (downloadState.progress.percent != null ? `下载中 ${downloadState.progress.percent}%` : "打包下载中…")
                      : "下载工作区 ZIP"}
                  </button>
                </div>
              </div>
            )}

            {tab === "worker" && (
              <div className="vl-card-box vl-worker-bundle-panel">
                <h3><Cpu size={15} /> 接入我的算力节点</h3>
                {renderWorkUuidBox("个人 Work UUID（将自动写入下载包中的 worker.yaml）")}
                {bundleLoading && !bundleStatus ? (
                  <p className="muted">正在查询中央服务器打包状态…</p>
                ) : bundleStatus && !bundleStatus.enabled ? (
                  <p className="vl-error">中央服务器未开启算力节点打包下载功能。</p>
                ) : bundleStatus ? (
                  <>
                    <div className="vl-bundle-meta-grid">
                      <label className="vl-bundle-field">
                        <span>节点名称（同账号下唯一，写入 worker.yaml）</span>
                        <input
                          type="text"
                          className="vl-input"
                          value={nodeName}
                          placeholder="worker-1"
                          maxLength={64}
                          onChange={e => { userEditedNodeName.current = true; setNodeName(e.target.value); }}
                        />
                        {trimmedNodeName && !nodeNameValid && (
                          <small className="vl-field-warn">仅支持字母、数字、<code>_</code>、<code>.</code>、<code>-</code>（1~64 字符）</small>
                        )}
                      </label>
                      <div className="vl-bundle-field">
                        <span>中央接入地址</span>
                        <code className="vl-bundle-url">{bundleStatus.serverUrl}</code>
                      </div>
                    </div>

                    <div className="vl-bundle-platforms" role="radiogroup" aria-label="选择目标系统">
                      {bundleStatus.platforms.map(p => {
                        const selected = p.id === selectedPlatform;
                        const statusTone = platformStatusTone(p.status);
                        return (
                          <div key={p.id} className={`vl-platform-option${selected ? " selected" : ""}`}>
                            <button
                              type="button"
                              role="radio"
                              aria-checked={selected}
                              className="vl-platform-main"
                              style={{ flex: 1, textAlign: "left" }}
                              onClick={() => setSelectedPlatform(p.id)}
                            >
                              <strong>{p.label}</strong>
                              <span className={`vl-platform-status${statusTone ? ` ${statusTone}` : ""}`}>{platformStatusLabel(p)}</span>
                            </button>
                            {(p.status === "FAILED" || p.status === "PENDING") && p.includesJre && (
                              <button
                                type="button"
                                className="vl-btn sm"
                                disabled={busy}
                                onClick={() => void triggerPrepare(p.id)}
                              >
                                <RefreshCw size={12} /> {p.status === "FAILED" ? "重试下载" : "立即准备"}
                              </button>
                            )}
                          </div>
                        );
                      })}
                    </div>

                    {activePlatform && <p className="muted" style={{ margin: 0 }}>{bundleContentsHint(activePlatform)}</p>}
                    {!bundleStatus.jarAvailable && (
                      <p className="vl-error" role="alert">服务端暂未就绪算力节点安装包，请联系管理员处理。</p>
                    )}
                  </>
                ) : null}

                {downloadState?.kind === "worker" && (
                  <DownloadProgressCard state={downloadState} onCancel={cancelActiveDownload} />
                )}
                {error && <p className="vl-error" role="alert">{error}</p>}
                <div className="vl-form-actions">
                  <button type="button" className="vl-btn" disabled={busy || bundleLoading} onClick={() => void loadBundleStatus(false)}>
                    <RefreshCw size={14} /> 刷新状态
                  </button>
                  <button type="button" className="vl-btn primary" disabled={!canDownloadWorker} onClick={() => void downloadWorker()}>
                    <Download size={14} />{" "}
                    {busy && downloadState?.kind === "worker" && !downloadState.done
                      ? (downloadState.progress.percent != null ? `下载中 ${downloadState.progress.percent}%` : "正在流式打包下载…")
                      : "下载算力节点 ZIP"}
                  </button>
                </div>
              </div>
            )}

            {tab === "mcp" && (
              <div className="vl-card-box vl-worker-bundle-panel">
                <h3><Link2 size={15} /> MCP 接入</h3>
                {user.mcp && (
                  <>
                    <p className="muted" style={{ margin: 0 }}>
                      无需下载本地工作区，通过 Streamable HTTP MCP 直接接入平台开展探索与证明。
                    </p>
                    <UuidCopyRow
                      label="免鉴权私密链接（适用于仅支持填写 URL 的 MCP 客户端，请妥善保管）"
                      code={
                        showSecretUrl
                          ? user.mcp.secretUrl
                          : `${user.mcp.secretUrl.slice(0, Math.max(0, user.mcp.secretUrl.lastIndexOf("/") + 1))}••••••••••••`
                      }
                      actions={(
                        <>
                          <button type="button" className="vl-btn sm" onClick={() => setShowSecretUrl(v => !v)}>
                            {showSecretUrl ? <EyeOff size={13} /> : <Eye size={13} />} {showSecretUrl ? "隐藏" : "显示"}
                          </button>
                          <CopyButton text={user.mcp.secretUrl} className="vl-btn sm" iconSize={13} onError={setError} />
                          <span className="vl-topbar-sep" aria-hidden="true" />
                          <button type="button" className="vl-btn sm danger" disabled={busy} onClick={() => void resetMcpToken()} title="重置 MCP 私密链接密钥">
                            <RefreshCw size={13} /> 重置密钥
                          </button>
                        </>
                      )}
                    />
                    <p className="vl-dep-hint" style={{ margin: "-6px 0 0" }}>
                      提示：重置 MCP 私密链接密钥仅使旧链接失效，不影响 Work UUID 与已接入的本地工作区或算力节点。
                    </p>
                    <UuidCopyRow
                      label="请求头鉴权接入（通过 X-User-UUID 请求头认证）"
                      code={user.mcp.mcpUrl}
                      actions={(
                        <>
                          <CopyButton text={user.mcp.mcpUrl} label="复制地址" className="vl-btn sm" iconSize={13} onError={setError} />
                          <CopyButton
                            text={JSON.stringify({
                              mcpServers: {
                                voirilean: {
                                  type: "http",
                                  url: user.mcp.mcpUrl,
                                  headers: { "X-User-UUID": user.workUuid },
                                },
                              },
                            }, null, 2)}
                            label="复制 JSON 配置"
                            className="vl-btn sm"
                            iconSize={13}
                            onError={setError}
                          />
                        </>
                      )}
                    />
                  </>
                )}
                {mcpNotice && <p className="vl-success" role="status">{mcpNotice}</p>}
                {error && <p className="vl-error" role="alert">{error}</p>}
              </div>
            )}

            {tab === "agent" && (
              <div className="vl-card-box">
                <h3 style={{ marginBottom: 14 }}><Bot size={15} /> 托管 Agent 模型厂商配置</h3>
                <AgentProfilesTab />
              </div>
            )}
          </div>
        </div>

        {onLogout && (
          <div className="vl-account-signout-bar">
            <span className="muted" style={{ fontSize: 12.5 }}>
              当前登录账号 <strong className="mono">@{user.username}</strong> · 退出后需重新验证身份
            </span>
            <button
              type="button"
              className="vl-btn sm vl-btn-danger-subtle"
              onClick={onLogout}
            >
              <LogOut size={13} /> 退出登录
            </button>
          </div>
        )}
      </section>
    </div>
  );
}
