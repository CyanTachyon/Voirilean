import { useEffect, useState, type FormEvent } from "react";
import { apiFetch, setToken } from "./api";
import { errorMessage } from "./format";
import { EmailCodeField, SlidingTabs } from "./FormControls";
import { useAsyncStatus, useCooldown } from "./hooks";
import { Modal } from "./Modal";
import type { AuthResponse, AuthSiteConfig, EmailCodeSentResponse } from "./schema";

type AuthTab = "login" | "register" | "forgot";
const EMPTY_FORM = { username: "", displayName: "", email: "", emailCode: "", password: "", confirmPassword: "", inviteCode: "" };

export function AuthModal({ open, onClose, onSuccess }: { open: boolean; onClose: () => void; onSuccess: () => void }) {
  const [tab, setTab] = useState<AuthTab>("login");
  const [siteConfig, setSiteConfig] = useState<AuthSiteConfig | null>(null);
  const [form, setForm] = useState(EMPTY_FORM);
  const [sendingCode, setSendingCode] = useState(false);
  const status = useAsyncStatus();
  const cooldown = useCooldown();
  const patch = (next: Partial<typeof EMPTY_FORM>) => setForm(f => ({ ...f, ...next }));

  useEffect(() => {
    if (!open) { patch({ password: "", confirmPassword: "", emailCode: "", inviteCode: "" }); return; }
    status.clear();
    setTab("login");
    const ac = new AbortController();
    void apiFetch<AuthSiteConfig>("/api/auth/config", { signal: ac.signal })
      .then(cfg => { if (!ac.signal.aborted) setSiteConfig(cfg); })
      .catch(() => { if (!ac.signal.aborted) setSiteConfig(null); });
    return () => ac.abort();
  }, [open, status.clear]);

  const switchTab = (next: AuthTab) => {
    setTab(next);
    status.clear();
    patch({ emailCode: "", password: "", confirmPassword: "" });
  };

  const handleSendCode = async (purpose: "REGISTER" | "RESET_PASSWORD") => {
    status.clear();
    const email = form.email.trim();
    if (!email) { status.setError("请先填写邮箱地址。"); return; }
    if (purpose === "REGISTER" && siteConfig?.inviteCodeRequired && !form.inviteCode.trim()) {
      status.setError("请先填写邀请码再获取验证码。");
      return;
    }
    setSendingCode(true);
    try {
      const res = await apiFetch<EmailCodeSentResponse>("/api/auth/email/send-code", {
        method: "POST",
        body: JSON.stringify({ email, purpose, inviteCode: purpose === "REGISTER" ? form.inviteCode.trim() || undefined : undefined }),
      });
      cooldown.start(res.cooldownSeconds || 60);
      status.setNotice(res.message || "验证码已发送，10 分钟内有效。");
    } catch (err) {
      status.setError(errorMessage(err));
    } finally {
      setSendingCode(false);
    }
  };

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (tab === "forgot" && form.password !== form.confirmPassword) {
      status.setError("两次输入的新密码不一致。");
      return;
    }
    await status.run(async () => {
      if (tab === "forgot") {
        await apiFetch("/api/auth/password/reset", {
          method: "POST",
          body: JSON.stringify({ email: form.email.trim(), code: form.emailCode.trim(), newPassword: form.password }),
        });
        const loginEmail = form.email.trim();
        switchTab("login");
        patch({ username: loginEmail });
        status.setNotice("密码已重置，请使用新密码登录。");
        return;
      }
      const body = tab === "login"
        ? { username: form.username.trim(), password: form.password }
        : {
            username: form.username.trim(),
            password: form.password,
            displayName: form.displayName.trim() || undefined,
            email: form.email.trim(),
            emailCode: form.emailCode.trim(),
            inviteCode: form.inviteCode.trim() || undefined,
          };
      const res = await apiFetch<AuthResponse>(`/api/auth/${tab}`, { method: "POST", body: JSON.stringify(body) });
      setToken(res.token);
      patch({ password: "", inviteCode: "", emailCode: "" });
      onSuccess();
      onClose();
    });
  };

  const modalTitle = tab === "login" ? "登录 Voirilean" : tab === "register" ? "注册新账号" : "找回密码";

  return (
    <Modal open={open} title={modalTitle} ariaLabel="账号认证" onClose={onClose}>
      {tab !== "forgot" && (
        <SlidingTabs<"login" | "register">
          variant="tabs" ariaLabel="登录或注册" value={tab} onChange={switchTab}
          items={[
            { value: "login", label: "登录" },
            ...(siteConfig?.allowSelfRegister !== false ? [{ value: "register" as const, label: "注册" }] : []),
          ]}
        />
      )}

      <form className="vl-form" onSubmit={handleSubmit}>
        {tab === "login" ? (
          <>
            <label>
              <span>用户名或邮箱</span>
              <input required autoFocus autoComplete="username" value={form.username} onChange={e => patch({ username: e.target.value })} placeholder="输入用户名或已绑定邮箱" />
            </label>
            <label>
              <span className="vl-label-row">
                <span>密码</span>
                <button type="button" className="vl-link-btn" onClick={() => switchTab("forgot")}>忘记密码？</button>
              </span>
              <input required type="password" autoComplete="current-password" value={form.password} onChange={e => patch({ password: e.target.value })} placeholder="请输入密码" />
            </label>
          </>
        ) : (
          <>
            {tab === "register" && (
              <>
                <label>
                  <span>用户名</span>
                  <input required autoFocus autoComplete="username" value={form.username} onChange={e => patch({ username: e.target.value })} placeholder="3-64 位字母数字或 _.-" />
                </label>
                <label>
                  <span>显示名称（可选）</span>
                  <input value={form.displayName} onChange={e => patch({ displayName: e.target.value })} placeholder="协作者榜单展示名称" />
                </label>
                {siteConfig?.inviteCodeRequired && (
                  <label>
                    <span>邀请码</span>
                    <input required value={form.inviteCode} onChange={e => patch({ inviteCode: e.target.value })} placeholder="请输入邀请码" />
                  </label>
                )}
              </>
            )}
            <label>
              <span>{tab === "forgot" ? "注册邮箱" : "邮箱"}</span>
              <input required autoFocus={tab === "forgot"} type="email" autoComplete="email" value={form.email} onChange={e => patch({ email: e.target.value })} placeholder="name@example.com" />
            </label>
            <EmailCodeField
              value={form.emailCode} onChange={emailCode => patch({ emailCode })}
              sending={sendingCode} cooldownSeconds={cooldown.seconds}
              onSend={() => void handleSendCode(tab === "forgot" ? "RESET_PASSWORD" : "REGISTER")}
            />
            <label>
              <span>{tab === "forgot" ? "新密码" : "密码"}</span>
              <input required minLength={6} type="password" autoComplete="new-password" value={form.password} onChange={e => patch({ password: e.target.value })} placeholder="至少 6 位" />
            </label>
            {tab === "forgot" && (
              <label>
                <span>确认新密码</span>
                <input required minLength={6} type="password" autoComplete="new-password" value={form.confirmPassword} onChange={e => patch({ confirmPassword: e.target.value })} placeholder="再次输入新密码" />
              </label>
            )}
          </>
        )}

        {status.error && <p className="vl-error" role="alert">{status.error}</p>}
        {status.notice && <p className="vl-success" role="status">{status.notice}</p>}

        <div className="vl-form-actions">
          <button type="button" className="vl-btn" onClick={tab === "forgot" ? () => switchTab("login") : onClose}>
            {tab === "forgot" ? "返回登录" : "取消"}
          </button>
          <button type="submit" className="vl-btn primary" disabled={status.busy}>
            {status.busy ? "提交中…" : tab === "login" ? "登录" : tab === "register" ? "注册" : "重置密码"}
          </button>
        </div>
      </form>
    </Modal>
  );
}
