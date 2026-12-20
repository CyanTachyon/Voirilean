import { useEffect, useState, type FormEvent } from "react";
import { apiFetch, setToken } from "./api";
import { SlidingTabs } from "./FormControls";
import { Modal } from "./Modal";
import type { AuthResponse, AuthSiteConfig, UserProfile } from "./schema";

interface AuthModalProps {
  open: boolean;
  user: UserProfile | null;
  onClose: () => void;
  onSuccess: () => void;
}

export function AuthModal({ open, user, onClose, onSuccess }: AuthModalProps) {
  const [tab, setTab] = useState<"login" | "register" | "password">("login");
  const [siteConfig, setSiteConfig] = useState<AuthSiteConfig | null>(null);
  const [username, setUsername] = useState("");
  const [displayName, setDisplayName] = useState("");
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [oldPassword, setOldPassword] = useState("");
  const [newPassword, setNewPassword] = useState("");
  const [inviteCode, setInviteCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  const isLoggedIn = Boolean(user);

  useEffect(() => {
    if (!open) {
      setPassword("");
      setOldPassword("");
      setNewPassword("");
      setInviteCode("");
      if (!isLoggedIn) setUsername("");
      return;
    }
    setError("");
    setNotice("");
    setTab(isLoggedIn ? "password" : "login");
    const controller = new AbortController();
    void apiFetch<AuthSiteConfig>("/api/auth/config", { signal: controller.signal })
      .then(cfg => { if (!controller.signal.aborted) setSiteConfig(cfg); })
      .catch(() => { if (!controller.signal.aborted) setSiteConfig(null); });
    return () => controller.abort();
  }, [open, isLoggedIn]);

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError("");
    setNotice("");
    try {
      if (tab === "login") {
        const res = await apiFetch<AuthResponse>("/api/auth/login", {
          method: "POST",
          body: JSON.stringify({ username, password }),
        });
        setToken(res.token);
        setPassword("");
        onSuccess();
        onClose();
      } else if (tab === "register") {
        const res = await apiFetch<AuthResponse>("/api/auth/register", {
          method: "POST",
          body: JSON.stringify({
            username,
            password,
            displayName: displayName || undefined,
            email: email || undefined,
            inviteCode: inviteCode || undefined,
          }),
        });
        setToken(res.token);
        setPassword("");
        setInviteCode("");
        onSuccess();
        onClose();
      } else {
        const res = await apiFetch<{ token: string }>("/api/user/password", {
          method: "POST",
          body: JSON.stringify({ oldPassword, newPassword }),
        });
        setToken(res.token);
        setOldPassword("");
        setNewPassword("");
        setNotice("密码已更新，并已签发新令牌。");
        onSuccess();
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal open={open} title={user ? `账号设置 · ${user.username}` : tab === "login" ? "登录 Voirilean" : "注册新账号"} ariaLabel="账号认证" onClose={onClose}>
        {!user && (
          <SlidingTabs<"login" | "register">
            variant="tabs"
            ariaLabel="登录或注册"
            value={tab === "register" ? "register" : "login"}
            onChange={next => { setTab(next); setError(""); }}
            items={[
              { value: "login", label: "登录" },
              ...(siteConfig?.allowSelfRegister !== false ? [{ value: "register" as const, label: "注册" }] : []),
            ]}
          />
        )}

        <form className="vl-form" onSubmit={handleSubmit}>
          {tab !== "password" ? (
            <>
              <label>
                <span>用户名</span>
                <input
                  required
                  autoFocus
                  autoComplete="username"
                  value={username}
                  onChange={e => setUsername(e.target.value)}
                  placeholder="3-64 位字母数字或 _.-"
                />
              </label>
              {tab === "register" && (
                <>
                  <label>
                    <span>显示名称（可选）</span>
                    <input value={displayName} onChange={e => setDisplayName(e.target.value)} placeholder="协作者榜单展示名称" />
                  </label>
                  <label>
                    <span>邮箱（可选）</span>
                    <input type="email" autoComplete="email" value={email} onChange={e => setEmail(e.target.value)} placeholder="name@example.com" />
                  </label>
                  {siteConfig?.inviteCodeRequired && (
                    <label>
                      <span>邀请码</span>
                      <input required value={inviteCode} onChange={e => setInviteCode(e.target.value)} placeholder="请输入邀请码" />
                    </label>
                  )}
                </>
              )}
              <label>
                <span>密码</span>
                <input
                  required
                  type="password"
                  autoComplete={tab === "login" ? "current-password" : "new-password"}
                  value={password}
                  onChange={e => setPassword(e.target.value)}
                  placeholder="至少 6 位"
                />
              </label>
            </>
          ) : (
            <>
              <label>
                <span>原密码</span>
                <input required autoFocus type="password" autoComplete="current-password" value={oldPassword} onChange={e => setOldPassword(e.target.value)} />
              </label>
              <label>
                <span>新密码</span>
                <input required type="password" autoComplete="new-password" value={newPassword} onChange={e => setNewPassword(e.target.value)} placeholder="至少 6 位" />
              </label>
            </>
          )}

          {error && <p className="vl-error" role="alert">{error}</p>}
          {notice && <p className="vl-success" role="status">{notice}</p>}

          <div className="vl-form-actions">
            <button type="button" className="vl-btn" onClick={onClose}>取消</button>
            <button type="submit" className="vl-btn primary" disabled={busy}>
              {busy ? "提交中…" : tab === "login" ? "登录" : tab === "register" ? "注册" : "修改密码"}
            </button>
          </div>
        </form>
    </Modal>
  );
}
