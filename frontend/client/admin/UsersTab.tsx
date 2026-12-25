import { useEffect, useState, type FormEvent } from "react";
import { KeyRound, Mail } from "lucide-react";
import { apiFetch } from "../api";
import { errorMessage } from "../format";
import { PaginationBar, VlCheckbox } from "../FormControls";
import { useAbortableLoader, useAsyncStatus } from "../hooks";
import { Modal } from "../Modal";
import type { AdminUserView, Slice, UserProfile } from "../schema";

const PAGE_SIZE = 50;

export function UsersTab({ currentUser, onError }: { currentUser: UserProfile | null; onError: (error: string) => void }) {
  const [begin, setBegin] = useState(0);
  const [slice, setSlice] = useState<Slice<AdminUserView> | null>(null);
  const [busyUserIds, setBusyUserIds] = useState<Set<number>>(() => new Set());
  const [fallback, setFallback] = useState<{ user: AdminUserView; email: string; password: string } | null>(null);
  const [testMailTo, setTestMailTo] = useState(currentUser?.email || "");
  const fbSt = useAsyncStatus();
  const mailSt = useAsyncStatus();

  const { loading, load: loadUsers } = useAbortableLoader(
    signal => apiFetch<Slice<AdminUserView>>(`/api/admin/users?begin=${begin}&count=${PAGE_SIZE}`, { signal }),
    setSlice,
    onError,
  );

  useEffect(() => { void loadUsers(); }, [begin, loadUsers]);
  useEffect(() => { if (!testMailTo && currentUser?.email) setTestMailTo(currentUser.email); }, [currentUser?.email, testMailTo]);

  const setBusy = (id: number, on: boolean) =>
    setBusyUserIds(prev => { const next = new Set(prev); if (on) next.add(id); else next.delete(id); return next; });

  const patchUser = async (u: AdminUserView, patch: Record<string, unknown>) => {
    if (busyUserIds.has(u.id)) return;
    setBusy(u.id, true); onError("");
    try {
      await apiFetch(`/api/admin/users/${u.id}`, { method: "PATCH", body: JSON.stringify(patch) });
      await loadUsers();
    } catch (err) { onError(errorMessage(err)); } finally { setBusy(u.id, false); }
  };

  const handleFallbackSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (!fallback) return;
    const patch: Record<string, unknown> = {};
    const nextEmail = fallback.email.trim().toLowerCase();
    if (nextEmail !== fallback.user.email.toLowerCase()) patch.email = nextEmail;
    if (fallback.password) patch.newPassword = fallback.password;
    if (!Object.keys(patch).length) { fbSt.setError("请修改邮箱或输入新密码后再保存。"); return; }
    const ok = await fbSt.run(async () => {
      await apiFetch(`/api/admin/users/${fallback.user.id}`, { method: "PATCH", body: JSON.stringify(patch) });
      return true;
    });
    if (ok) { setFallback(null); await loadUsers(); }
  };

  const handleSendTestMail = async (e: FormEvent) => {
    e.preventDefault();
    const to = testMailTo.trim();
    if (!to) return;
    await mailSt.run(() => apiFetch("/api/admin/mail/test", { method: "POST", body: JSON.stringify({ to }) }), `测试邮件已成功发送至 ${to}。`);
  };

  const total = slice?.totalSize ?? 0;
  const currentPage = Math.floor(begin / PAGE_SIZE) + 1;
  const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));

  return (
    <div className="vl-account-stack">
      <div className="vl-card-box">
        <h3>用户列表与权限管理 ({total})</h3>
        <div className="vl-user-table-wrap vl-resp-table-wrap">
          <table className="vl-user-table vl-resp-table">
            <thead>
              <tr><th>用户</th><th>角色与能力开关</th><th>账号操作</th></tr>
            </thead>
            <tbody>
              {(slice?.list || []).map(u => {
                const rowBusy = busyUserIds.has(u.id);
                return (
                  <tr key={u.id}>
                    <td className="vl-resp-primary" data-label="用户">
                      <div>
                        <strong>{u.username}</strong>
                        <div><small className="muted">{u.displayName} · <span className="mono">{u.email}</span> · {u.disabled ? "已禁用" : "正常"}</small></div>
                      </div>
                    </td>
                    <td data-label="角色与能力">
                      <div style={{ display: "flex", flexWrap: "wrap", gap: "8px 14px", alignItems: "center", justifyContent: "flex-end" }}>
                        <span className="vl-badge">{u.permission}</span>
                        {u.permission !== "ADMIN" && u.adminProjectIds.length > 0 && (
                          <div className="vl-admin-proj-badges" title={`项目管理员：${u.adminProjectIds.join(", ")}`}>
                            {u.adminProjectIds.map(pid => <span key={pid} className="vl-badge tone-info">项目管理员: {pid}</span>)}
                          </div>
                        )}
                        <VlCheckbox
                          checked={u.permission === "ADMIN" || u.canCreateProject}
                          disabled={rowBusy || u.permission === "ADMIN"}
                          onChange={v => void patchUser(u, { canCreateProject: v })}
                          title={u.permission === "ADMIN" ? "全局管理员默认允许新建项目" : "允许该用户新建项目并自动成为新建项目的项目管理员"}
                          label="允许新建项目 (canCreateProject)"
                        />
                      </div>
                    </td>
                    <td className="vl-resp-actions" data-label="">
                      <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
                        <button type="button" className="vl-btn sm" disabled={rowBusy} onClick={() => { fbSt.clear(); setFallback({ user: u, email: u.email, password: "" }); }} title="管理员兜底：直接修改邮箱或重置密码">
                          <KeyRound size={12} /> 兜底修改
                        </button>
                        <button type="button" className="vl-btn sm" disabled={rowBusy} onClick={() => void patchUser(u, { permission: u.permission === "ADMIN" ? "USER" : "ADMIN" })}>
                          {u.permission === "ADMIN" ? "降为 USER" : "设为 ADMIN"}
                        </button>
                        <button type="button" className={u.disabled ? "vl-btn sm primary" : "vl-btn sm danger"} disabled={rowBusy} onClick={() => void patchUser(u, { disabled: !u.disabled })}>
                          {u.disabled ? "启用" : "禁用"}
                        </button>
                      </div>
                    </td>
                  </tr>
                );
              })}
              {(!slice || slice.list.length === 0) && (
                <tr className="vl-resp-empty-row"><td colSpan={3} className="muted">{loading ? "正在加载用户列表…" : "暂无用户。"}</td></tr>
              )}
            </tbody>
          </table>
        </div>
        {total > PAGE_SIZE && (
          <PaginationBar page={currentPage} totalPages={totalPages} total={total} unit="人" disabled={loading} onPageChange={p => setBegin((p - 1) * PAGE_SIZE)} style={{ marginTop: 12 }} />
        )}
      </div>

      <div className="vl-card-box">
        <h3><Mail size={15} /> 系统邮箱（SMTP）连通性测试</h3>
        <p className="muted" style={{ margin: "6px 0 12px" }}>用于校验 <code>central.yaml</code> 中 <code>mail</code> 节的 SMTP 发信配置是否正常。</p>
        <form className="vl-code-row" onSubmit={handleSendTestMail} style={{ maxWidth: 460 }}>
          <input required type="email" className="vl-input" value={testMailTo} onChange={e => setTestMailTo(e.target.value)} placeholder="输入接收测试邮件的邮箱地址" />
          <button type="submit" className="vl-btn primary" disabled={mailSt.busy}>{mailSt.busy ? "发送中…" : "发送测试邮件"}</button>
        </form>
        {mailSt.error && <p className="vl-error" role="alert" style={{ marginTop: 10 }}>{mailSt.error}</p>}
        {mailSt.notice && <p className="vl-success" role="status" style={{ marginTop: 10 }}>{mailSt.notice}</p>}
      </div>

      <Modal open={Boolean(fallback)} title={fallback ? `管理员兜底 · ${fallback.user.username}` : "管理员兜底"} ariaLabel="管理员兜底修改账号" onClose={() => { if (!fbSt.busy) setFallback(null); }}>
        <form className="vl-form" onSubmit={handleFallbackSubmit}>
          <p className="muted" style={{ margin: 0 }}>当用户无法收取旧邮箱验证码或忘记密码时，可在此直接覆盖其绑定邮箱或重置登录密码。</p>
          <label>
            <span>绑定邮箱</span>
            <input required type="email" value={fallback?.email || ""} onChange={e => setFallback(f => f && { ...f, email: e.target.value })} placeholder="user@example.com" />
          </label>
          <label>
            <span>重置登录密码（可选，留空表示不修改）</span>
            <input type="password" minLength={6} autoComplete="new-password" value={fallback?.password || ""} onChange={e => setFallback(f => f && { ...f, password: e.target.value })} placeholder="输入至少 6 位新密码（重置后旧登录态立即失效）" />
          </label>
          {fbSt.error && <p className="vl-error" role="alert">{fbSt.error}</p>}
          <div className="vl-form-actions">
            <button type="button" className="vl-btn" disabled={fbSt.busy} onClick={() => setFallback(null)}>取消</button>
            <button type="submit" className="vl-btn primary" disabled={fbSt.busy}>{fbSt.busy ? "保存中…" : "保存修改"}</button>
          </div>
        </form>
      </Modal>
    </div>
  );
}
