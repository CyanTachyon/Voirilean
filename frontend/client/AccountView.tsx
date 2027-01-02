import { useCallback, useEffect, useRef, useState, type FormEvent, type ReactNode } from "react";
import { Braces, Check, CheckCircle2, Compass, Cpu, Download, Eye, EyeOff, FolderArchive, KeyRound, Link2, Loader2, LogIn, LogOut, Pencil, RefreshCw, RotateCcw, ShieldCheck, X } from "lucide-react";
import "./accountView.css";
import { AgentProfilesTab } from "./AgentProfilesTab";
import { apiFetch, downloadWorkerBundleZip, downloadWorkspaceZip, isAbortError, setToken, type DownloadProgress } from "./api";
import { confirmDialog } from "./DialogHost";
import { duration, errorMessage, formatBytes, maskEmail } from "./format";
import { CopyButton, EmailCodeField } from "./FormControls";
import { useAsyncStatus, useCooldown, useEmailCodeSender, useKeyedAction } from "./hooks";
import { Modal } from "./Modal";
import type { AccountTab, DomainId } from "./navigation";
import type { UserProfile, WorkerBundlePlatformView, WorkerBundleStatusResponse } from "./schema";
import { toast } from "./ToastHost";
import { useSseResource } from "./useSseEvents";

type OnboardingPane = "workspace" | "mcp" | "worker";

const WORKER_BUNDLE_EVENTS = ["workers_changed"] as const;
const NODE_NAME_RE = /^[A-Za-z0-9_.-]{1,64}$/;

const ACCOUNT_NAV_ITEMS: readonly { id: AccountTab; label: string; icon: typeof Compass }[] = [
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

interface ActiveDownloadState { kind: "workspace" | "worker"; filename: string; progress: DownloadProgress; done: boolean; }

const JRE_STATUS_LABEL: Record<string, string> = { READY: "已就绪", DOWNLOADING: "下载中…", FAILED: "准备失败" };
const JRE_FILL_CLS: Record<string, string> = { READY: " is-ready", FAILED: " is-failed", DOWNLOADING: " is-indeterminate" };

function AccountKeyBand(p: {
  label: ReactNode; desc?: ReactNode; value: string; inline?: boolean;
  revealed?: boolean; onToggleReveal?: () => void; revealLabel?: string;
  copyText: string; copyLabel: string; onCopyError?: (msg: string) => void;
  onReset?: () => void; resetLabel?: string; resetDisabled?: boolean;
  extraActions?: ReactNode;
}) {
  return (
    <div className={`acc-row${p.inline ? " is-wrap-mobile" : ""}`}>
      <div className="acc-row-meta">
        <span className="acc-row-label">{p.label}</span>
        {p.desc && <span className="acc-row-desc">{p.desc}</span>}
        {!p.inline && <code className="vlm-mono acc-code">{p.value}</code>}
      </div>
      <div className={`acc-row-ctrl${p.inline ? " is-stack-mobile" : ""}`}>
        {p.inline && <code className="vlm-mono acc-code-inline">{p.value}</code>}
        <div className="acc-icon-group">
          {p.onToggleReveal && (
            <button type="button" className="acc-icon-btn" onClick={p.onToggleReveal} title={p.revealLabel} aria-label={p.revealLabel}>
              {p.revealed ? <EyeOff size={14} /> : <Eye size={14} />}
            </button>
          )}
          <CopyButton iconOnly text={p.copyText} label={p.copyLabel} className="acc-icon-btn" iconSize={14} onError={p.onCopyError} />
          {p.onReset && (
            <>
              <span className="acc-icon-sep" aria-hidden="true" />
              <button type="button" className="acc-icon-btn is-danger" disabled={p.resetDisabled} onClick={p.onReset} title={p.resetLabel} aria-label={p.resetLabel}>
                <RotateCcw size={14} />
              </button>
            </>
          )}
          {p.extraActions}
        </div>
      </div>
    </div>
  );
}

const isDownloading = (busy: boolean, state: ActiveDownloadState | null, kind: "workspace" | "worker") =>
  Boolean(busy && state?.kind === kind && !state.done);

const downloadBtnLabel = (busy: boolean, state: ActiveDownloadState | null, kind: "workspace" | "worker", idle: string) =>
  isDownloading(busy, state, kind)
    ? (state!.progress.percent != null ? `下载中 ${state!.progress.percent}%` : "打包下载中…")
    : idle;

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
    <div className={`acc-dl-card${done ? " is-done" : ""}`} role="status" aria-live="polite">
      <div className="acc-dl-head">
        <span className="acc-dl-title" title={filename}>
          {done && <CheckCircle2 size={14} />}
          <span>{titleText}</span>
        </span>
        <div className="acc-dl-right">
          <span className="vlm-mono acc-dl-pct">{pctLabel}</span>
          {!done && (
            <button type="button" className="acc-icon-btn" onClick={onCancel} title="取消下载" aria-label="取消下载">
              <X size={14} />
            </button>
          )}
        </div>
      </div>
      <div className="acc-dl-track" role="progressbar" aria-valuemin={0} aria-valuemax={100} aria-valuenow={pct ?? undefined}>
        <div
          className={`acc-dl-fill${isIndeterminate ? " is-indeterminate" : ""}${done ? " is-done" : ""}`}
          style={isIndeterminate ? undefined : { width: `${Math.max(0, Math.min(100, pct ?? 0))}%` }}
        />
      </div>
      <div className="acc-dl-meta vlm-mono">
        <span>{totalText ? `${loadedText} / ${totalText}` : `已接收 ${loadedText}`}</span>
        <span>{[speedText, etaText].filter(Boolean).join(" · ") || (done ? "已就绪" : "")}</span>
      </div>
    </div>
  );
}

function ProfileSecuritySection({ user, onUserUpdated }: { user: UserProfile; onUserUpdated: () => void }) {
  const [displayName, setDisplayName] = useState(user.displayName);
  const [showEmail, setShowEmail] = useState(false);
  const [emailOpen, setEmailOpen] = useState(false);
  const [pwdOpen, setPwdOpen] = useState(false);
  const [emailForm, setEmailForm] = useState({ newEmail: "", code: "", password: "" });
  const [pwdForm, setPwdForm] = useState({ oldPassword: "", newPassword: "", confirmPassword: "" });
  const profileSt = useAsyncStatus();
  const emailSt = useAsyncStatus();
  const pwdSt = useAsyncStatus();
  const cooldown = useCooldown();
  const { sending: sendingCode, send: sendEmailCode } = useEmailCodeSender(emailSt, cooldown);

  useEffect(() => { setDisplayName(user.displayName); }, [user.displayName]);

  const nameTrimmed = displayName.trim();
  const nameDirty = Boolean(nameTrimmed && nameTrimmed !== user.displayName);

  const handleSaveProfile = async (e: FormEvent) => {
    e.preventDefault();
    if (!nameTrimmed) return;
    const ok = await profileSt.run(async () => {
      await apiFetch("/api/user/profile", { method: "PATCH", body: JSON.stringify({ displayName: nameTrimmed }) });
      return true;
    }, "显示名称已更新。");
    if (ok) onUserUpdated();
  };

  const handleSendChangeEmailCode = async () => {
    emailSt.clear();
    if (!emailForm.password) { emailSt.setError("请先输入当前登录密码。"); return; }
    if (!emailForm.newEmail.trim()) { emailSt.setError("请先输入新邮箱地址。"); return; }
    await sendEmailCode(
      "/api/user/email/send-code",
      { newEmail: emailForm.newEmail.trim(), password: emailForm.password },
      "验证码已发送至新邮箱，10 分钟内有效。",
    );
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

  const closePwdModal = () => {
    setPwdOpen(false);
    setPwdForm({ oldPassword: "", newPassword: "", confirmPassword: "" });
    pwdSt.clear();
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
      closePwdModal();
      onUserUpdated();
    }
  };

  const canSubmitPwd = !pwdSt.busy && Boolean(pwdForm.oldPassword) && pwdForm.newPassword.length >= 6 && Boolean(pwdForm.confirmPassword);

  return (
    <>
      <div className="acc-sec-head">
        <div className="acc-sec-head-text">
          <h2 className="acc-sec-title">账号与安全</h2>
          <p className="acc-sec-sub">资料显示、绑定邮箱与登录密码</p>
        </div>
      </div>

      <div className="acc-group">
        <div className="acc-row is-wrap-mobile">
          <div className="acc-row-meta">
            <span className="acc-row-label">显示名称</span>
            <span className="acc-row-desc">在宇宙、贡献榜与协作记录中对外展示</span>
            {profileSt.error && <p className="acc-error" role="alert">{profileSt.error}</p>}
          </div>
          <form className="acc-row-ctrl is-stack-mobile" onSubmit={handleSaveProfile}>
            <input type="text" className="acc-input acc-input-inline" required maxLength={64} value={displayName} onChange={e => setDisplayName(e.target.value)} placeholder="输入显示名称" aria-label="显示名称" />
            <button type="submit" className={`acc-icon-btn${nameDirty && !profileSt.busy ? " is-primary" : " is-subtle"}`} disabled={profileSt.busy || !nameDirty} title={profileSt.busy ? "保存中…" : "保存显示名称"} aria-label="保存显示名称">
              {profileSt.busy ? <Loader2 size={14} className="vl-spin" /> : <Check size={14} />}
            </button>
          </form>
        </div>

        <div className="acc-row">
          <div className="acc-row-meta">
            <span className="acc-row-label">绑定邮箱</span>
            <span className="acc-email-inline">
              <code className="vlm-mono">{showEmail ? user.email : maskEmail(user.email)}</code>
              <span aria-hidden="true">·</span>
              <span className="vlm-dot vlm-tone-jade" aria-hidden="true" />
              <span className="acc-email-verified">已验证</span>
            </span>
          </div>
          <div className="acc-row-ctrl">
            <div className="acc-icon-group">
              <button type="button" className="acc-icon-btn" onClick={() => setShowEmail(v => !v)} title={showEmail ? "隐藏邮箱" : "显示邮箱"} aria-label={showEmail ? "隐藏邮箱" : "显示邮箱"}>
                {showEmail ? <EyeOff size={14} /> : <Eye size={14} />}
              </button>
              <button type="button" className={`acc-icon-btn${emailOpen ? " is-active" : ""}`} onClick={() => { setEmailOpen(v => !v); emailSt.clear(); }} title={emailOpen ? "收起换绑邮箱" : "换绑邮箱"} aria-label={emailOpen ? "收起换绑邮箱" : "换绑邮箱"} aria-expanded={emailOpen}>
                {emailOpen ? <X size={14} /> : <Pencil size={14} />}
              </button>
            </div>
          </div>
        </div>

        {emailOpen && (
          <form className="vl-form acc-drawer" onSubmit={handleChangeEmail}>
            {([
              ["acc-email-pwd", "当前密码", "password", "current-password", "password", "输入当前登录密码"],
              ["acc-email-new", "新邮箱地址", "email", "email", "newEmail", "new@example.com"],
            ] as const).map(([id, label, type, autoComplete, key, placeholder]) => (
              <div key={id} className="acc-drawer-row">
                <label className="acc-drawer-label" htmlFor={id}>{label}</label>
                <input id={id} className="acc-input" required type={type} autoComplete={autoComplete} value={emailForm[key]} onChange={e => setEmailForm(f => ({ ...f, [key]: e.target.value }))} placeholder={placeholder} />
              </div>
            ))}
            <div className="acc-drawer-field">
              <EmailCodeField label="新邮箱验证码" value={emailForm.code} onChange={code => setEmailForm(f => ({ ...f, code }))} sending={sendingCode} cooldownSeconds={cooldown.seconds} onSend={() => void handleSendChangeEmailCode()} />
            </div>
            {emailSt.error && <p className="acc-error" role="alert">{emailSt.error}</p>}
            <div className="acc-drawer-actions">
              <button type="button" className="acc-icon-btn is-subtle" onClick={() => { setEmailOpen(false); emailSt.clear(); }} title="取消换绑" aria-label="取消换绑"><X size={14} /></button>
              <button type="submit" className="acc-icon-btn is-primary" disabled={emailSt.busy} title={emailSt.busy ? "提交中…" : "确认换绑邮箱"} aria-label="确认换绑邮箱">
                {emailSt.busy ? <Loader2 size={14} className="vl-spin" /> : <Check size={14} />}
              </button>
            </div>
          </form>
        )}

        <div className="acc-row">
          <div className="acc-row-meta">
            <span className="acc-row-label">登录密码</span>
            <span className="acc-row-desc">更新后将立即签发新令牌，其他设备的旧登录态自动失效</span>
          </div>
          <div className="acc-row-ctrl">
            <button type="button" className="acc-icon-btn" onClick={() => { pwdSt.clear(); setPwdOpen(true); }} title="修改密码" aria-label="修改密码"><Pencil size={14} /></button>
          </div>
        </div>
      </div>

      <Modal open={pwdOpen} title="修改密码" modalClassName="acc-pwd-modal" onClose={closePwdModal}>
        <form className="vl-form acc-modal-form" onSubmit={handleChangePassword}>
          <p className="acc-desc is-muted">更新后将立即签发新令牌，其他设备的旧登录态自动失效。</p>
          {([
            ["当前密码", "current-password", "oldPassword", "输入当前密码", undefined],
            ["新密码", "new-password", "newPassword", "至少 6 位", 6],
            ["确认新密码", "new-password", "confirmPassword", "再次输入新密码", 6],
          ] as const).map(([label, autoComplete, key, placeholder, minLength]) => (
            <label key={key}>
              <span>{label}</span>
              <input required minLength={minLength} type="password" autoComplete={autoComplete} value={pwdForm[key]} onChange={e => setPwdForm(f => ({ ...f, [key]: e.target.value }))} placeholder={placeholder} />
            </label>
          ))}
          {pwdSt.error && <p className="acc-error" role="alert">{pwdSt.error}</p>}
          <div className="vl-form-actions">
            <button type="button" className="acc-icon-btn is-subtle" onClick={closePwdModal} title="取消" aria-label="取消"><X size={14} /></button>
            <button type="submit" className="acc-icon-btn is-primary" disabled={!canSubmitPwd} title={pwdSt.busy ? "更新中…" : "更新密码"} aria-label="更新密码">
              {pwdSt.busy ? <Loader2 size={14} className="vl-spin" /> : <Check size={14} />}
            </button>
          </div>
        </form>
      </Modal>
    </>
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
        <section className="vlm-page acc-sheet" aria-label="设置">
          <div className="acc-empty-auth">
            <h1>请先登录账号</h1>
            <p>登录后可管理接入配置、大模型凭证与账号安全。</p>
            <button type="button" className="vlm-btn vlm-btn-cta" onClick={onRequestLogin}>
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

  const withBusy = (section: "uuid" | OnboardingPane, work: () => Promise<void>) =>
    runAccountAction("action", async () => { clearError(); await work(); }, { onError: msg => setErrorFor(section, msg) });

  const resetSecret = async (section: "uuid" | "mcp", title: string, message: string, url: string, okMsg: string) => {
    if (!(await confirmDialog({ title, message, confirmLabel: "确认重置", danger: true }))) return;
    await withBusy(section, async () => {
      await apiFetch(url, { method: "POST" });
      toast.ok(okMsg);
      onUserUpdated();
    });
  };

  const resetUuid = () =>
    resetSecret(
      "uuid",
      "重置工作区 UUID",
      "确定重置工作区 UUID 吗？重置后所有正在使用的 CLI 工作区与 Worker 节点都需要更换新 UUID。",
      "/api/user/uuid/reset",
      "已重置工作区 UUID。",
    );

  const resetMcpToken = () =>
    resetSecret(
      "mcp",
      "重置 MCP 私密链接密钥",
      "确定重置个人 MCP 密钥吗？旧链接将立即失效，已使用该链接接入的客户端需更新地址（不影响 Work UUID 与算力节点）。",
      "/api/user/mcp-token/reset",
      "已重置 MCP 私密链接密钥。",
    );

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
      ? `${user.workUuid.slice(0, 8)}••••••••${user.workUuid.slice(-4)}`
      : "••••••••••••";

  const workspaceDownloading = isDownloading(busy, downloadState, "workspace");
  const workerDownloading = isDownloading(busy, downloadState, "worker");

  return (
    <div className="vl-main-workspace">
      <section className="vlm-page acc-sheet" aria-label="设置">
        <header className="acc-masthead">
          <div className="acc-identity">
            <h1 className="acc-title">{user.displayName}</h1>
            <span className="vlm-mono acc-handle">@{user.username}</span>
            <span className={`vlm-stamp vlm-mono acc-stamp ${user.permission === "ADMIN" ? "vlm-tone-ochre" : "vlm-tone-muted"}`}>
              {user.permission}
            </span>
            {user.canCreateProject && <span className="vlm-stamp vlm-tone-celadon acc-stamp">允许新建项目</span>}
            {user.permission !== "ADMIN" && user.adminProjectIds.map(pid => (
              <span key={pid} className="vlm-stamp vlm-tone-muted vlm-mono acc-stamp">项目管理员: {pid}</span>
            ))}
          </div>

          <div className="acc-head-actions">
            <button type="button" className="acc-head-link" title="前往调度中心查看我的活跃会话" onClick={() => onNavigateDomain?.("mission", { q: user.username })}>
              活跃会话 <b className="vlm-num">{user.activeSessionsCount ?? 0}</b> ↗
            </button>
            <button type="button" className="acc-head-link" title="前往算力网查看我接入的计算节点" onClick={() => onNavigateDomain?.("grid", { mine: "1" })}>
              节点 <b className="vlm-num">{user.workerNodesCount ?? 0}</b> ↗
            </button>
            {onLogout && (
              <>
                <span className="vlm-masthead-sep" aria-hidden="true" />
                <button type="button" className="acc-head-link is-danger" title={`退出当前账号 @${user.username}`} onClick={onLogout}>
                  <LogOut size={13} /> 退出登录
                </button>
              </>
            )}
          </div>
        </header>

        <div className="acc-layout">
          <nav className="acc-nav" role="tablist" aria-label="设置分区">
            {ACCOUNT_NAV_ITEMS.map(({ id, label, icon: Icon }) => (
              <button key={id} type="button" role="tab" aria-selected={tab === id} className={`acc-nav-btn${tab === id ? " is-active" : ""}`} onClick={() => onChangeTab(id)}>
                <Icon size={15} />
                <span>{label}</span>
              </button>
            ))}
          </nav>

          <div className="acc-main">
            {tab === "onboarding" && (
              <>
                <div className="acc-sec-head">
                  <div className="acc-sec-head-text">
                    <h2 className="acc-sec-title">接入配置</h2>
                    <p className="acc-sec-sub">管理个人凭证、工作区、MCP 与算力节点</p>
                  </div>
                </div>

                <div className="acc-group">
                  <AccountKeyBand
                    inline label="Work UUID" desc="CLI 工作区、MCP 请求头与算力节点统一凭据"
                    value={showWorkUuid ? user.workUuid : maskedWorkUuid}
                    revealed={showWorkUuid} onToggleReveal={() => setShowWorkUuid(v => !v)}
                    revealLabel={showWorkUuid ? "隐藏 Work UUID" : "显示 Work UUID"}
                    copyText={user.workUuid} copyLabel="复制 Work UUID" onCopyError={msg => setErrorFor("uuid", msg)}
                    onReset={() => void resetUuid()} resetLabel="重置 Work UUID" resetDisabled={busy}
                  />
                  {sectionError?.section === "uuid" && <div className="acc-group-body"><p className="acc-error" role="alert">{sectionError.message}</p></div>}
                </div>

                <div className="acc-pills" role="tablist" aria-label="接入方式">
                  {ONBOARDING_PANES.map(item => (
                    <button key={item.value} type="button" role="tab" aria-selected={pane === item.value} className={`acc-pill${pane === item.value ? " is-active" : ""}`} onClick={() => setPane(item.value)}>
                      {item.label}
                    </button>
                  ))}
                </div>

                {pane === "workspace" && (
                  <div className="acc-group">
                    <div className="acc-row">
                      <div className="acc-row-meta">
                        <span className="acc-row-label">下载个人工作区</span>
                        <span className="acc-row-desc">
                          下载并解压即可接入平台开展探索与证明；已有工作区可在目录内运行 <code className="vlm-mono">vl.sh update</code> 原地更新。
                        </span>
                      </div>
                      <div className="acc-row-ctrl">
                        <button type="button" className="acc-icon-btn is-primary" disabled={busy} onClick={() => void downloadWorkspace()} title={downloadBtnLabel(busy, downloadState, "workspace", "下载工作区 ZIP")} aria-label="下载工作区 ZIP">
                          {workspaceDownloading ? <Loader2 size={14} className="vl-spin" /> : <Download size={14} />}
                        </button>
                      </div>
                    </div>
                    {(downloadState?.kind === "workspace" || sectionError?.section === "workspace") && (
                      <div className="acc-group-body">
                        {downloadState?.kind === "workspace" && <DownloadProgressCard state={downloadState} onCancel={cancelActiveDownload} />}
                        {sectionError?.section === "workspace" && <p className="acc-error" role="alert">{sectionError.message}</p>}
                      </div>
                    )}
                  </div>
                )}

                {pane === "mcp" && (
                  <div className="acc-group">
                    {user.mcp && (
                      <>
                        <AccountKeyBand
                          label={<><span className="vlm-dot vlm-tone-ochre" aria-hidden="true" />免鉴权私密链接</>}
                          desc="重置仅使旧链接失效，不影响 Work UUID 与算力节点"
                          value={showSecretUrl ? user.mcp.secretUrl : `${user.mcp.secretUrl.slice(0, Math.max(0, user.mcp.secretUrl.lastIndexOf("/") + 1))}••••••••••••`}
                          revealed={showSecretUrl} onToggleReveal={() => setShowSecretUrl(v => !v)}
                          revealLabel={showSecretUrl ? "隐藏私密链接" : "显示私密链接"}
                          copyText={user.mcp.secretUrl} copyLabel="复制私密链接" onCopyError={msg => setErrorFor("mcp", msg)}
                          onReset={() => void resetMcpToken()} resetLabel="重置 MCP 私密链接密钥" resetDisabled={busy}
                        />
                        <AccountKeyBand
                          label="请求头鉴权接入（X-User-UUID）" desc="自动携带上方 Work UUID 统一凭据"
                          value={user.mcp.mcpUrl} copyText={user.mcp.mcpUrl} copyLabel="复制 MCP 地址"
                          onCopyError={msg => setErrorFor("mcp", msg)}
                          extraActions={
                            <CopyButton
                              iconOnly icon={<Braces size={14} />}
                              text={JSON.stringify({ mcpServers: { voirilean: { type: "http", url: user.mcp.mcpUrl, headers: { "X-User-UUID": user.workUuid } } } }, null, 2)}
                              label="复制 MCP JSON 配置" className="acc-icon-btn" iconSize={14}
                              onError={msg => setErrorFor("mcp", msg)}
                            />
                          }
                        />
                      </>
                    )}
                    {sectionError?.section === "mcp" && <div className="acc-group-body"><p className="acc-error" role="alert">{sectionError.message}</p></div>}
                  </div>
                )}

                {pane === "worker" && (
                  <div className="acc-group">
                    <div className="acc-group-body">
                      {bundleLoading && !bundleStatus ? (
                        <p className="acc-desc is-muted">正在查询打包状态…</p>
                      ) : bundleStatus && !bundleStatus.enabled ? (
                        <p className="acc-error">中央服务器未开启算力节点打包下载功能。</p>
                      ) : bundleStatus ? (
                        <>
                          <div className="acc-meta-grid">
                            <label className="acc-field">
                              <span>节点名称（同账号下唯一，写入 worker.yaml）</span>
                              <input type="text" className="acc-input" value={nodeName} placeholder="worker-1" maxLength={64} onChange={e => { userEditedNodeName.current = true; setNodeName(e.target.value); }} />
                              {trimmedNodeName && !nodeNameValid && (
                                <small className="vl-field-warn">仅支持字母、数字、<code>_</code>、<code>.</code>、<code>-</code>（1~64 字符）</small>
                              )}
                            </label>
                            <div className="acc-field">
                              <span>中央接入地址</span>
                              <code className="vlm-mono acc-url-box">{bundleStatus.serverUrl}</code>
                            </div>
                          </div>

                          <div className="acc-platform-grid" role="radiogroup" aria-label="选择目标系统">
                            {bundleStatus.platforms.map(p => {
                              const selected = p.id === selectedPlatform;
                              return (
                                <div key={p.id} className={`acc-platform${selected ? " is-selected" : ""}`}>
                                  <button type="button" role="radio" aria-checked={selected} className="acc-platform-main" onClick={() => setSelectedPlatform(p.id)}>
                                    <strong>{p.label}</strong>
                                    <span className="acc-platform-status">
                                      <span className={`vlm-dot ${platformStatusDot(p.status)}`} aria-hidden="true" />
                                      <span className="vlm-num">{platformStatusLabel(p)}</span>
                                    </span>
                                  </button>
                                  {(p.status === "FAILED" || p.status === "PENDING") && p.includesJre && (
                                    <button type="button" className="acc-icon-btn" disabled={busy} onClick={() => void triggerPrepare(p.id)} title={p.status === "FAILED" ? "重试准备 JRE" : "开始准备 JRE"} aria-label={p.status === "FAILED" ? "重试准备 JRE" : "开始准备 JRE"}>
                                      <RefreshCw size={14} />
                                    </button>
                                  )}
                                </div>
                              );
                            })}
                          </div>

                          {activePlatform?.includesJre && (
                            <div className="acc-jre-strip" role="status" aria-live="polite">
                              <div className="acc-jre-head">
                                <span className="vlm-row vlm-gap-sm">
                                  <span className={`vlm-dot ${platformStatusDot(activePlatform.status)}`} aria-hidden="true" />
                                  <span>OpenJDK 17 JRE 预准备 · {activePlatform.label}</span>
                                </span>
                                <span>{JRE_STATUS_LABEL[activePlatform.status] ?? "等待准备"}</span>
                              </div>
                              <div className="acc-jre-track">
                                <div
                                  className={`acc-jre-fill${JRE_FILL_CLS[activePlatform.status] ?? ""}`}
                                  style={activePlatform.status === "READY" || activePlatform.status === "FAILED" ? { width: "100%" } : activePlatform.status === "PENDING" ? { width: "12%" } : undefined}
                                />
                              </div>
                            </div>
                          )}

                          {activePlatform && <p className="acc-desc is-muted">{bundleContentsHint(activePlatform)}</p>}
                          {!bundleStatus.jarAvailable && <p className="acc-error" role="alert">服务端暂未就绪算力节点安装包，请联系管理员处理。</p>}
                        </>
                      ) : null}

                      {downloadState?.kind === "worker" && <DownloadProgressCard state={downloadState} onCancel={cancelActiveDownload} />}
                      {sectionError?.section === "worker" && <p className="acc-error" role="alert">{sectionError.message}</p>}
                    </div>

                    <div className="acc-group-foot">
                      <button type="button" className="acc-icon-btn is-subtle" disabled={busy || bundleLoading} onClick={() => void refreshBundleStatus(true)} title="刷新打包状态" aria-label="刷新打包状态">
                        <RefreshCw size={14} className={bundleLoading ? "vl-spin" : undefined} />
                      </button>
                      <button type="button" className="acc-icon-btn is-primary" disabled={!canDownloadWorker} onClick={() => void downloadWorker()} title={downloadBtnLabel(busy, downloadState, "worker", "下载算力节点 ZIP")} aria-label="下载算力节点 ZIP">
                        {workerDownloading ? <Loader2 size={14} className="vl-spin" /> : <Download size={14} />}
                      </button>
                    </div>
                  </div>
                )}
              </>
            )}

            {tab === "llm" && <AgentProfilesTab />}

            {tab === "security" && <ProfileSecuritySection user={user} onUserUpdated={onUserUpdated} />}
          </div>
        </div>
      </section>
    </div>
  );
}
