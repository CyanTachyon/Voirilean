import { useEffect, useState, type FormEvent } from "react";
import { Eye, EyeOff, KeyRound } from "lucide-react";
import { apiFetch } from "../api";
import { confirmDialog } from "../DialogHost";
import { errorMessage, maskEmail } from "../format";
import { PaginationBar, VlCheckbox } from "../FormControls";
import { useAbortableLoader, useAsyncStatus } from "../hooks";
import { Modal } from "../Modal";
import type { AdminUserView, Slice } from "../schema";

const PAGE_SIZE = 50;

export function UsersTab({ currentUserId = null, onError }: { currentUserId?: number | null; onError: (error: string) => void }) {
  const [begin, setBegin] = useState(0);
  const [slice, setSlice] = useState<Slice<AdminUserView> | null>(null);
  const [busyUserIds, setBusyUserIds] = useState<Set<number>>(() => new Set());
  const [showEmails, setShowEmails] = useState(false);
  const [fallback, setFallback] = useState<{ user: AdminUserView; email: string; password: string } | null>(null);
  const fbSt = useAsyncStatus();

  const { loading, load: loadUsers } = useAbortableLoader(
    signal => apiFetch<Slice<AdminUserView>>(`/api/admin/users?begin=${begin}&count=${PAGE_SIZE}`, { signal }),
    setSlice,
    onError,
  );

  useEffect(() => { void loadUsers(); }, [begin, loadUsers]);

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

  const total = slice?.totalSize ?? 0;
  const currentPage = Math.floor(begin / PAGE_SIZE) + 1;
  const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));

  return (
    <div className="vl-card-box">
      <div className="vl-drive-toolbar" style={{ marginBottom: 12 }}>
        <h3 style={{ margin: 0 }}>用户列表与权限管理 ({total.toLocaleString()})</h3>
        <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => setShowEmails(v => !v)}>
          {showEmails ? <EyeOff size={13} /> : <Eye size={13} />} {showEmails ? "隐藏邮箱" : "显示邮箱"}
        </button>
      </div>
      <div className="vl-user-table-wrap vl-resp-table-wrap">
        <table className="vl-user-table vl-resp-table">
          <thead>
            <tr><th>用户</th><th>角色与能力开关</th><th>账号操作</th></tr>
          </thead>
          <tbody>
            {(slice?.list || []).map(u => {
              const rowBusy = busyUserIds.has(u.id);
              const isSelf = currentUserId != null && u.id === currentUserId;
              const displayedEmail = showEmails ? u.email : maskEmail(u.email);
              const showDisplayName = Boolean(u.displayName && u.displayName !== u.username);
              return (
                <tr key={u.id}>
                  <td className="vl-resp-primary" data-label="用户">
                    <div>
                      <strong>{u.username}</strong>{isSelf && <span className="vl-badge tone-info" style={{ marginLeft: 6 }}>当前账号</span>}
                      <div>
                        <small className="muted">
                          {showDisplayName ? `${u.displayName} · ` : ""}
                          <span className="mono">{displayedEmail}</span> · {u.disabled ? "已禁用" : "正常"}
                        </small>
                      </div>
                    </div>
                  </td>
                  <td data-label="角色与能力">
                    <div style={{ display: "flex", flexWrap: "wrap", gap: "8px 14px", alignItems: "center", justifyContent: "flex-start" }}>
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
                        label="允许新建项目"
                      />
                    </div>
                  </td>
                  <td className="vl-resp-actions" data-label="">
                    <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
                      <button type="button" className="vlm-btn vlm-btn-sm" disabled={rowBusy} onClick={() => { fbSt.clear(); setFallback({ user: u, email: u.email, password: "" }); }} title="管理员修改：直接修改邮箱或重置密码">
                        <KeyRound size={12} /> 管理员修改
                      </button>
                      <button
                        type="button"
                        className="vlm-btn vlm-btn-sm"
                        disabled={rowBusy || isSelf}
                        title={isSelf ? "不能降级当前登录的管理员账号" : undefined}
                        onClick={async () => {
                          if (u.permission === "ADMIN" && !(await confirmDialog({ title: "确认降级管理员", message: `确定将 @${u.username} 降级为普通用户吗？`, confirmLabel: "确认降级", danger: true }))) return;
                          void patchUser(u, { permission: u.permission === "ADMIN" ? "USER" : "ADMIN" });
                        }}
                      >
                        {u.permission === "ADMIN" ? "降为 USER" : "设为 ADMIN"}
                      </button>
                      <button
                        type="button"
                        className={u.disabled ? "vlm-btn vlm-btn-sm vlm-btn-cta" : "vlm-btn vlm-btn-sm is-danger"}
                        disabled={rowBusy || isSelf}
                        title={isSelf ? "不能禁用当前登录的管理员账号" : undefined}
                        onClick={async () => {
                          if (!u.disabled && !(await confirmDialog({ title: "确认禁用账号", message: `确定禁用 @${u.username} 吗？禁用后该账号将无法登录或访问接口。`, confirmLabel: "确认禁用", danger: true }))) return;
                          void patchUser(u, { disabled: !u.disabled });
                        }}
                      >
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

      <Modal open={Boolean(fallback)} title={fallback ? `管理员修改 · ${fallback.user.username}` : "管理员修改"} ariaLabel="管理员修改账号" onClose={() => { if (!fbSt.busy) setFallback(null); }}>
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
            <button type="button" className="vlm-btn" disabled={fbSt.busy} onClick={() => setFallback(null)}>取消</button>
            <button type="submit" className="vlm-btn vlm-btn-cta" disabled={fbSt.busy}>{fbSt.busy ? "保存中…" : "保存修改"}</button>
          </div>
        </form>
      </Modal>
    </div>
  );
}
