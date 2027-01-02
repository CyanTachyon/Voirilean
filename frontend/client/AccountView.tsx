import { useCallback, useEffect, useRef, useState, type FormEvent, type ReactNode } from "react";
import {
  ArrowLeft,
  CheckCircle2,
  Compass,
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
import "./admin/settingsAdmin.css";
import { AgentProfilesTab } from "./AgentProfilesTab";
import { apiFetch, downloadWorkerBundleZip, downloadWorkspaceZip, isAbortError, setToken, type DownloadProgress } from "./api";
import { CopyButton } from "./CodeViewer";
import { confirmDialog } from "./DialogHost";
import { duration, errorMessage, formatBytes, maskEmail } from "./format";
import { EmailCodeField, SlidingTabs } from "./FormControls";
import { useAsyncStatus, useCooldown, useKeyedAction } from "./hooks";
import type { AccountTab, DomainId } from "./navigation";
import type { EmailCodeSentResponse, UserProfile, WorkerBundlePlatformView, WorkerBundleStatusResponse } from "./schema";
import { toast } from "./ToastHost";
import { useSseResource } from "./useSseEvents";

type OnboardingPane = "workspace" | "mcp" | "worker";

const WORKER_BUNDLE_EVENTS = ["workers_changed"] as const;
const NODE_NAME_RE = /^[A-Za-z0-9_.-]{1,64}$/;

const ACCOUNT_NAV_ITEMS: readonly { id: AccountTab; label: string; icon: typeof UserIcon }[] = [
  { id: "onboarding", label: "接入配置", icon: Compass },
  { id: "llm", label: "大模型凭证", icon: KeyRound },
  { id: "security", label: "账号与安全", icon: ShieldCheck },
];

const ONBOARDING_PANES: readonly { value: OnboardingPane; label: ReactNode }[] = [
  { value: "workspace", label: <><FolderArchive size={13} /> 个人工作区</> },
  { value: "mcp", label: <><Link2 size={13} /> MCP 接入</> },
  { value: "worker", label: <><Cpu size={13} /> 算力节点</> },
];

interface AccountViewProps {
  user: UserProfile | null;
  authVersion?: number;
  tab: AccountTab;
  initialOnboardingPane?: OnboardingPane | null;
  onConsumeOnboardingPane?: () => void;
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
    return "含 voirilean.jar、自动填好的 worker.yaml 与全平台启动脚本（需本机 OpenJDK 17）。";
  }
  const osScripts = platform.osFamily === "windows" ? "start.ps1 / start.cmd" : "start.sh";
  return `含 voirilean.jar、内置 OpenJDK 17 JRE、worker.yaml 与 ${osScripts}。`;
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

function platformStatusDot(status: string): string {
  if (status === "READY") return "vlm-tone-jade";
  if (status === "DOWNLOADING" || status === "PENDING") return "vlm-tone-ochre";
  if (status === "FAILED") return "vlm-tone-cinnabar";
  return "vlm-tone-muted";
}

interface ActiveDownloadState {
  kind: "workspace" | "worker";
  filename: string;
  progress: DownloadProgress;
  done: boolean;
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
      toast.ok(res.message || "验证码已发送至新邮箱，10 分钟内有效。");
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
    <div className="vlm-card sa-surface">
      <div className="vlm-stack vlm-gap-lg sa-section">
        <div className="vlm-row-wrap vlm-row-between sa-section-head">
          <h3><UserIcon size={15} /> 基本信息</h3>
        </div>
        <div className="vl-account-meta-row" style={{ marginTop: 0 }}>
          <span>用户名：<strong className="mono">@{user.username}</strong></span>
          <span className="vlm-pill vlm-num sa-pill">{user.permission}</span>
          {user.canCreateProject && <span className="vlm-pill vlm-num sa-pill">允许新建项目</span>}
          {user.permission !== "ADMIN" && user.adminProjectIds.map(pid => (
            <span key={pid} className="vlm-pill vlm-num sa-pill">项目管理员: {pid}</span>
          ))}
        </div>
        <form className="vl-form" onSubmit={handleSaveProfile}>
          <label>
            <span>显示名称</span>
            <input type="text" required maxLength={64} value={displayName} onChange={e => setDisplayName(e.target.value)} placeholder="贡献榜与协作记录展示名称" />
          </label>
          {profileSt.error && <p className="vl-error" role="alert">{profileSt.error}</p>}
          <div className="vl-form-actions">
            <button type="submit" className="vlm-btn vlm-btn-cta" disabled={profileSt.busy || displayName.trim() === user.displayName}>
              {profileSt.busy ? "保存中…" : "保存资料"}
            </button>
          </div>
        </form>
      </div>

      <div className="vlm-stack vlm-gap-lg sa-section">
        <div className="vlm-row-wrap vlm-row-between sa-section-head">
          <h3><Mail size={15} /> 绑定邮箱</h3>
          <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => { setEmailOpen(v => !v); emailSt.clear(); }}>
            {emailOpen ? "收起" : "换绑邮箱"}
          </button>
        </div>
        <div className="vl-account-email-row muted" style={{ marginTop: 0 }}>
          <span>当前已验证邮箱：</span>
          <span className="vl-account-email-val">
            <strong className="mono">{showEmail ? user.email : maskEmail(user.email)}</strong>
            <button
              type="button"
              className="vlm-btn vlm-btn-ghost vlm-btn-sm"
              style={{ height: 24, minHeight: 24, padding: "0 7px", fontSize: 11.5 }}
              onClick={() => setShowEmail(v => !v)}
            >
              {showEmail ? <EyeOff size={12} /> : <Eye size={12} />} {showEmail ? "隐藏" : "显示"}
            </button>
          </span>
        </div>
        {emailOpen && (
          <form className="vl-form" onSubmit={handleChangeEmail}>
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
            <div className="vl-form-actions">
              <button type="submit" className="vlm-btn vlm-btn-cta" disabled={emailSt.busy}>{emailSt.busy ? "提交中…" : "确认换绑"}</button>
            </div>
          </form>
        )}
      </div>

      <div className="vlm-stack vlm-gap-lg sa-section">
        <div className="vlm-row-wrap vlm-row-between sa-section-head">
          <h3><KeyRound size={15} /> 修改密码</h3>
        </div>
        <form className="vl-form" onSubmit={handleChangePassword}>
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
          <div className="vl-form-actions">
            <button
              type="submit"
              className="vlm-btn vlm-btn-cta"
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
  initialOnboardingPane = null,
  onConsumeOnboardingPane,
  onChangeTab,
  onUserUpdated,
  onNavigateDomain,
  onRequestLogin,
  onLogout,
}: AccountViewProps) {
  const { busyKey, run: runAccountAction } = useKeyedAction();
  const busy = busyKey !== null;
  const [pane, setPane] = useState<OnboardingPane>(initialOnboardingPane ?? "workspace");
  const [sectionError, setSectionError] = useState<{ section: "uuid" | OnboardingPane; message: string } | null>(null);
  const setErrorFor = useCallback((section: "uuid" | OnboardingPane, message: string) => {
    setSectionError(message ? { section, message } : null);
  }, []);
  const clearError = useCallback(() => setSectionError(null), []);
  const [nodeName, setNodeName] = useState("");
  const [selectedPlatform, setSelectedPlatform] = useState("");
  const [downloadState, setDownloadState] = useState<ActiveDownloadState | null>(null);
  const [showWorkUuid, setShowWorkUuid] = useState(false);
  const [showSecretUrl, setShowSecretUrl] = useState(false);
  const userEditedNodeName = useRef(false);
  const abortControllerRef = useRef<AbortController | null>(null);

  useEffect(() => {
    if (!initialOnboardingPane) return;
    setPane(initialOnboardingPane);
    onConsumeOnboardingPane?.();
  }, [initialOnboardingPane, onConsumeOnboardingPane]);

  const cancelActiveDownload = useCallback(() => {
    const ctrl = abortControllerRef.current;
    if (ctrl) {
      abortControllerRef.current = null;
      ctrl.abort();
    }
    setDownloadState(null);
  }, []);

  const {
    data: bundleStatus,
    setData: setBundleStatus,
    busy: bundleLoading,
    error: bundleError,
    refresh: refreshBundleStatus,
  } = useSseResource<WorkerBundleStatusResponse>({
    url: "/api/user/worker-bundle/status",
    events: WORKER_BUNDLE_EVENTS,
    enabled: Boolean(user && tab === "onboarding" && pane === "worker"),
    authVersion,
    onLoaded: res => {
      setNodeName(prev => (userEditedNodeName.current && prev ? prev : res.suggestedNodeName));
      setSelectedPlatform(prev => (prev && res.platforms.some(p => p.id === prev) ? prev : detectPreferredPlatformId(res.platforms)));
    },
  });

  useEffect(() => () => { cancelActiveDownload(); }, [cancelActiveDownload]);
  useEffect(() => { clearError(); }, [tab, pane, clearError]);
  useEffect(() => { if (bundleError) setErrorFor("worker", bundleError); }, [bundleError, setErrorFor]);

  if (!user) {
    return (
      <div className="vl-main-workspace">
        <section className="vl-panel vl-account-panel" aria-label="设置">
          <div className="vlm-card sa-surface" style={{ maxWidth: 440, margin: "48px auto", textAlign: "center" }}>
            <div className="vlm-stack vlm-gap-lg sa-section">
              <h2 style={{ margin: 0 }}>请先登录账号</h2>
              <p className="sa-section-desc">登录后可管理接入配置、大模型凭证与账号安全。</p>
              <div style={{ display: "flex", justifyContent: "center" }}>
                <button type="button" className="vlm-btn vlm-btn-cta" onClick={onRequestLogin}>
                  <LogIn size={14} /> 登录 / 注册
                </button>
              </div>
            </div>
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

  const withBusy = (section: "uuid" | OnboardingPane, work: () => Promise<void>) =>
    runAccountAction("action", async () => { clearError(); await work(); }, { onError: msg => setErrorFor(section, msg) });

  const resetUuid = async () => {
    if (!(await confirmDialog({
      title: "重置工作区 UUID",
      message: "确定重置工作区 UUID 吗？重置后所有正在使用的 CLI 工作区与 Worker 节点都需要更换新 UUID。",
      confirmLabel: "确认重置",
      danger: true,
    }))) return;
    await withBusy("uuid", async () => {
      await apiFetch("/api/user/uuid/reset", { method: "POST" });
      toast.ok("已重置工作区 UUID。");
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
    await withBusy("mcp", async () => {
      await apiFetch("/api/user/mcp-token/reset", { method: "POST" });
      toast.ok("已重置 MCP 私密链接密钥。");
      onUserUpdated();
    });
  };

  const runDownload = (
    kind: "workspace" | "worker",
    filename: string,
    executor: (signal: AbortSignal, onProgress: (progress: DownloadProgress) => void) => Promise<number>,
  ) => {
    const controller = new AbortController();
    abortControllerRef.current = controller;
    return runAccountAction(
      `download:${kind}`,
      async () => {
        clearError();
        try {
          const totalBytes = await executor(controller.signal, progress => {
            if (abortControllerRef.current === controller) setDownloadState({ kind, filename, progress, done: false });
          });
          if (abortControllerRef.current === controller) {
            setDownloadState({
              kind, filename, done: true,
              progress: { phase: "saving", loadedBytes: totalBytes, totalBytes, totalIsExact: true, percent: 100, bytesPerSecond: null, etaSeconds: 0 },
            });
          }
        } catch (err) {
          if (abortControllerRef.current === controller) setDownloadState(null);
          if (!isAbortError(err, controller.signal)) throw err;
        } finally {
          if (abortControllerRef.current === controller) abortControllerRef.current = null;
        }
      },
      { onError: msg => setErrorFor(kind, msg) },
    );
  };

  const downloadWorkspace = () =>
    runDownload("workspace", `voirilean-workspace-${user.username}.zip`, (signal, onProgress) =>
      downloadWorkspaceZip(user.username, user.workUuid, { signal, onProgress }),
    );

  const triggerPrepare = (platformId?: string) =>
    withBusy("worker", async () => {
      const qs = platformId ? `?platform=${encodeURIComponent(platformId)}` : "";
      const res = await apiFetch<WorkerBundleStatusResponse>(`/api/user/worker-bundle/prepare${qs}`, { method: "POST" });
      setBundleStatus(res);
    });

  const downloadWorker = async () => {
    if (!activePlatform) return;
    if (!nodeNameValid) {
      setErrorFor("worker", "节点名称仅支持 1~64 位字母、数字、下划线、点或连字符。");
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

  return (
    <div className="vl-main-workspace">
      <section className="vl-panel vl-account-panel" aria-label="设置">
        <div className="vl-panel-head">
          <div>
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
              className="vlm-btn vlm-btn-sm"
              title="返回上一页"
              onClick={() => (window.history.length > 1 ? window.history.back() : onNavigateDomain?.("cosmos"))}
            >
              <ArrowLeft size={13} /> 返回
            </button>
            <button
              type="button"
              className="vlm-pill vlm-num sa-pill vl-badge-btn"
              title="前往调度中心查看我的活跃会话"
              onClick={() => onNavigateDomain?.("mission", { q: user.username })}
            >
              我的活跃会话 {user.activeSessionsCount ?? 0} ↗
            </button>
            <button
              type="button"
              className="vlm-pill vlm-num sa-pill vl-badge-btn"
              title="前往算力网查看我接入的计算节点"
              onClick={() => onNavigateDomain?.("grid", { mine: "1" })}
            >
              我的节点 {user.workerNodesCount ?? 0} ↗
            </button>
          </div>
        </div>

        <div className="vl-account-layout">
          <nav className="vl-account-nav" role="tablist" aria-label="设置分区">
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
            {tab === "onboarding" && (
              <>
                <div className="vlm-row-wrap vlm-row-between sa-subnav-row">
                  <SlidingTabs<OnboardingPane>
                    variant="tabs"
                    ariaLabel="接入方式"
                    value={pane}
                    onChange={setPane}
                    items={[...ONBOARDING_PANES]}
                  />
                </div>

                <div className="vlm-card sa-surface">
                  <div className="vlm-row-wrap vlm-row-between sa-uuid-strip">
                    <div className="vlm-stack sa-uuid-info">
                      <span className="sa-uuid-label">个人 Work UUID · 用于 CLI 工作区、MCP 请求头与算力节点接入</span>
                      <code className="vlm-mono sa-uuid-code">{showWorkUuid ? user.workUuid : maskedWorkUuid}</code>
                    </div>
                    <div className="vlm-row-wrap vlm-gap-sm vlm-shrink-0">
                      <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => setShowWorkUuid(v => !v)}>
                        {showWorkUuid ? <EyeOff size={13} /> : <Eye size={13} />} {showWorkUuid ? "隐藏" : "显示"}
                      </button>
                      <CopyButton text={user.workUuid} className="vlm-btn vlm-btn-sm" iconSize={13} onError={msg => setErrorFor("uuid", msg)} />
                      <span className="vl-topbar-sep" aria-hidden="true" />
                      <button type="button" className="vlm-btn is-danger vlm-btn-sm" disabled={busy} onClick={() => void resetUuid()} title="重置 UUID">
                        <RefreshCw size={13} /> 重置
                      </button>
                    </div>
                  </div>
                  {sectionError?.section === "uuid" && (
                    <div style={{ padding: "10px 22px 0" }}>
                      <p className="vl-error" role="alert" style={{ margin: 0 }}>{sectionError.message}</p>
                    </div>
                  )}

                  {pane === "workspace" && (
                    <div className="vlm-stack vlm-gap-lg sa-section">
                      <div className="vlm-row-wrap vlm-row-between sa-section-head">
                        <h3><FolderArchive size={15} /> 个人工作区</h3>
                      </div>
                      <p className="sa-section-desc">
                        下载并解压工作区压缩包即可接入平台开展探索与证明；已有工作区可通过 <code>vl.sh update</code> 原地更新。
                      </p>
                      {downloadState?.kind === "workspace" && (
                        <DownloadProgressCard state={downloadState} onCancel={cancelActiveDownload} />
                      )}
                      {sectionError?.section === "workspace" && <p className="vl-error" role="alert">{sectionError.message}</p>}
                      <div className="vl-form-actions vlm-row-wrap sa-actions-row">
                        <button type="button" className="vlm-btn vlm-btn-cta" disabled={busy} onClick={() => void downloadWorkspace()}>
                          <Download size={14} />{" "}
                          {busy && downloadState?.kind === "workspace" && !downloadState.done
                            ? (downloadState.progress.percent != null ? `下载中 ${downloadState.progress.percent}%` : "打包下载中…")
                            : "下载工作区 ZIP"}
                        </button>
                      </div>
                    </div>
                  )}

                  {pane === "mcp" && (
                    <div className="vlm-stack vlm-gap-lg sa-section">
                      <div className="vlm-row-wrap vlm-row-between sa-section-head">
                        <h3><Link2 size={15} /> Streamable HTTP MCP</h3>
                      </div>
                      {user.mcp && (
                        <div>
                          <div className="vlm-stack vlm-gap-sm sa-endpoint">
                            <span className="sa-uuid-label">免鉴权私密链接（妥善保管，重置仅使旧链接失效，不影响 Work UUID）</span>
                            <div className="vlm-row-wrap vlm-row-between">
                              <code className="vlm-mono vlm-flex-1 sa-uuid-code">
                                {showSecretUrl
                                  ? user.mcp.secretUrl
                                  : `${user.mcp.secretUrl.slice(0, Math.max(0, user.mcp.secretUrl.lastIndexOf("/") + 1))}••••••••••••`}
                              </code>
                              <div className="vlm-row-wrap vlm-gap-sm vlm-shrink-0">
                                <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => setShowSecretUrl(v => !v)}>
                                  {showSecretUrl ? <EyeOff size={13} /> : <Eye size={13} />} {showSecretUrl ? "隐藏" : "显示"}
                                </button>
                                <CopyButton text={user.mcp.secretUrl} className="vlm-btn vlm-btn-sm" iconSize={13} onError={msg => setErrorFor("mcp", msg)} />
                                <span className="vl-topbar-sep" aria-hidden="true" />
                                <button type="button" className="vlm-btn is-danger vlm-btn-sm" disabled={busy} onClick={() => void resetMcpToken()} title="重置 MCP 私密链接密钥">
                                  <RefreshCw size={13} /> 重置密钥
                                </button>
                              </div>
                            </div>
                          </div>

                          <div className="vlm-stack vlm-gap-sm sa-endpoint">
                            <span className="sa-uuid-label">请求头鉴权接入（X-User-UUID）</span>
                            <div className="vlm-row-wrap vlm-row-between">
                              <code className="vlm-mono vlm-flex-1 sa-uuid-code">{user.mcp.mcpUrl}</code>
                              <div className="vlm-row-wrap vlm-gap-sm vlm-shrink-0">
                                <CopyButton text={user.mcp.mcpUrl} label="复制地址" className="vlm-btn vlm-btn-sm" iconSize={13} onError={msg => setErrorFor("mcp", msg)} />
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
                                  label="复制 JSON"
                                  className="vlm-btn vlm-btn-sm"
                                  iconSize={13}
                                  onError={msg => setErrorFor("mcp", msg)}
                                />
                              </div>
                            </div>
                          </div>
                        </div>
                      )}
                      {sectionError?.section === "mcp" && <p className="vl-error" role="alert">{sectionError.message}</p>}
                    </div>
                  )}

                  {pane === "worker" && (
                    <div className="vlm-stack vlm-gap-lg sa-section">
                      <div className="vlm-row-wrap vlm-row-between sa-section-head">
                        <h3><Cpu size={15} /> 算力节点安装包</h3>
                      </div>
                      {bundleLoading && !bundleStatus ? (
                        <p className="sa-section-desc">正在查询打包状态…</p>
                      ) : bundleStatus && !bundleStatus.enabled ? (
                        <p className="vl-error" style={{ margin: 0 }}>中央服务器未开启算力节点打包下载功能。</p>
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
                                    <span className="vl-platform-status" style={{ display: "inline-flex", alignItems: "center", gap: 6 }}>
                                      <span className={`vlm-dot ${platformStatusDot(p.status)}`} aria-hidden="true" />
                                      <span>{platformStatusLabel(p)}</span>
                                    </span>
                                  </button>
                                  {(p.status === "FAILED" || p.status === "PENDING") && p.includesJre && (
                                    <button
                                      type="button"
                                      className="vlm-btn vlm-btn-sm"
                                      disabled={busy}
                                      onClick={() => void triggerPrepare(p.id)}
                                    >
                                      <RefreshCw size={12} /> {p.status === "FAILED" ? "重试" : "准备"}
                                    </button>
                                  )}
                                </div>
                              );
                            })}
                          </div>

                          {activePlatform?.includesJre && (
                            <div className="vlm-stack vlm-gap-sm sa-jre-strip" role="status" aria-live="polite">
                              <div className="vlm-row-between vlm-num sa-jre-head">
                                <span className="vlm-row vlm-gap-sm">
                                  <span className={`vlm-dot ${platformStatusDot(activePlatform.status)}`} aria-hidden="true" />
                                  <span>OpenJDK 17 JRE 预准备 · {activePlatform.label}</span>
                                </span>
                                <span>
                                  {activePlatform.status === "READY"
                                    ? "已就绪"
                                    : activePlatform.status === "DOWNLOADING"
                                      ? "下载中…"
                                      : activePlatform.status === "FAILED"
                                        ? "准备失败"
                                        : "等待准备"}
                                </span>
                              </div>
                              <div className="sa-jre-track">
                                <div
                                  className={`sa-jre-fill${
                                    activePlatform.status === "READY"
                                      ? " is-ready"
                                      : activePlatform.status === "FAILED"
                                        ? " is-failed"
                                        : activePlatform.status === "DOWNLOADING"
                                          ? " is-indeterminate"
                                          : ""
                                  }`}
                                  style={
                                    activePlatform.status === "READY" || activePlatform.status === "FAILED"
                                      ? { width: "100%" }
                                      : activePlatform.status === "PENDING"
                                        ? { width: "12%" }
                                        : undefined
                                  }
                                />
                              </div>
                            </div>
                          )}

                          {activePlatform && <p className="sa-section-desc">{bundleContentsHint(activePlatform)}</p>}
                          {!bundleStatus.jarAvailable && (
                            <p className="vl-error" role="alert" style={{ margin: 0 }}>服务端暂未就绪算力节点安装包，请联系管理员处理。</p>
                          )}
                        </>
                      ) : null}

                      {downloadState?.kind === "worker" && (
                        <DownloadProgressCard state={downloadState} onCancel={cancelActiveDownload} />
                      )}
                      {sectionError?.section === "worker" && <p className="vl-error" role="alert">{sectionError.message}</p>}
                      <div className="vl-form-actions vlm-row-wrap sa-actions-row">
                        <button type="button" className="vlm-btn" disabled={busy || bundleLoading} onClick={() => void refreshBundleStatus(true)}>
                          <RefreshCw size={14} /> 刷新状态
                        </button>
                        <button type="button" className="vlm-btn vlm-btn-cta" disabled={!canDownloadWorker} onClick={() => void downloadWorker()}>
                          <Download size={14} />{" "}
                          {busy && downloadState?.kind === "worker" && !downloadState.done
                            ? (downloadState.progress.percent != null ? `下载中 ${downloadState.progress.percent}%` : "打包下载中…")
                            : "下载算力节点 ZIP"}
                        </button>
                      </div>
                    </div>
                  )}
                </div>
              </>
            )}

            {tab === "llm" && (
              <div className="vlm-card sa-surface">
                <div className="vlm-stack vlm-gap-lg sa-section">
                  <AgentProfilesTab />
                </div>
              </div>
            )}

            {tab === "security" && (
              <ProfileSecuritySection user={user} onUserUpdated={onUserUpdated} />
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
              className="vlm-btn is-danger vlm-btn-sm"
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
