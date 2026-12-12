import { useCallback, useEffect, useRef, useState } from "react";
import { apiFetch } from "../api";
import { PaginationBar, VlCheckbox } from "../FormControls";
import type { AdminUserView, Slice } from "../schema";

const PAGE_SIZE = 50;

export function UsersTab({
  onTotalChange,
  onError,
}: {
  onTotalChange?: (total: number) => void;
  onError: (error: string) => void;
}) {
  const [begin, setBegin] = useState(0);
  const [slice, setSlice] = useState<Slice<AdminUserView> | null>(null);
  const [loading, setLoading] = useState(false);
  const [busyUserIds, setBusyUserIds] = useState<Set<number>>(() => new Set());
  const reloadControllerRef = useRef<AbortController | null>(null);

  const loadUsers = useCallback(async (offset: number, signal?: AbortSignal) => {
    setLoading(true);
    try {
      const next = await apiFetch<Slice<AdminUserView>>(
        `/api/admin/users?begin=${offset}&count=${PAGE_SIZE}`,
        { signal },
      );
      if (signal?.aborted) return;
      setSlice(next);
      onTotalChange?.(next.totalSize);
    } catch (err) {
      if (signal?.aborted || (err instanceof DOMException && err.name === "AbortError")) return;
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      if (!signal?.aborted) setLoading(false);
    }
  }, [onError, onTotalChange]);

  useEffect(() => {
    reloadControllerRef.current?.abort();
    const controller = new AbortController();
    reloadControllerRef.current = controller;
    void loadUsers(begin, controller.signal);
    return () => {
      controller.abort();
      if (reloadControllerRef.current === controller) reloadControllerRef.current = null;
    };
  }, [begin, loadUsers]);

  useEffect(() => () => {
    reloadControllerRef.current?.abort();
    reloadControllerRef.current = null;
  }, []);

  const patchUser = async (u: AdminUserView, patch: Record<string, unknown>) => {
    if (busyUserIds.has(u.id)) return;
    setBusyUserIds(prev => {
      const next = new Set(prev);
      next.add(u.id);
      return next;
    });
    onError("");
    try {
      await apiFetch(`/api/admin/users/${u.id}`, {
        method: "PATCH",
        body: JSON.stringify(patch),
      });
      reloadControllerRef.current?.abort();
      const controller = new AbortController();
      reloadControllerRef.current = controller;
      await loadUsers(begin, controller.signal);
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyUserIds(prev => {
        if (!prev.has(u.id)) return prev;
        const next = new Set(prev);
        next.delete(u.id);
        return next;
      });
    }
  };

  const total = slice?.totalSize ?? 0;
  const currentPage = Math.floor(begin / PAGE_SIZE) + 1;
  const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));

  return (
    <div className="vl-card-box">
      <h3>用户列表与 Agent 自主权限 ({total})</h3>
      <div className="vl-user-table-wrap">
        <table className="vl-user-table">
          <thead>
            <tr>
              <th>用户</th>
              <th>角色与能力开关</th>
              <th>账号操作</th>
            </tr>
          </thead>
          <tbody>
            {(slice?.list || []).map(u => {
              const rowBusy = busyUserIds.has(u.id);
              return (
                <tr key={u.id}>
                  <td><strong>{u.username}</strong><br /><small className="muted">{u.displayName} · {u.disabled ? "已禁用" : "正常"}</small></td>
                  <td>
                    <div style={{ display: "flex", flexWrap: "wrap", gap: "8px 14px", alignItems: "center" }}>
                      <span className="vl-badge">{u.permission}</span>
                      {u.permission !== "ADMIN" && u.adminProjectIds && u.adminProjectIds.length > 0 && (
                        <span className="vl-badge vl-badge-project-admin" title={`项目管理员：${u.adminProjectIds.join(", ")}`}>
                          项目管理员: {u.adminProjectIds.join(", ")}
                        </span>
                      )}
                      <VlCheckbox checked={u.canCreateCard} disabled={rowBusy} onChange={v => void patchUser(u, { canCreateCard: v })} label="允许建卡 (canCreateCard)" />
                      <VlCheckbox checked={u.canSplitCard} disabled={rowBusy} onChange={v => void patchUser(u, { canSplitCard: v })} label="允许拆卡 (canSplitCard)" />
                      <VlCheckbox checked={u.canApproveTerminal} disabled={rowBusy} onChange={v => void patchUser(u, { canApproveTerminal: v })} label="允许审批 TERMINAL" />
                    </div>
                  </td>
                  <td>
                    <button type="button" disabled={rowBusy} onClick={() => void patchUser(u, { permission: u.permission === "ADMIN" ? "USER" : "ADMIN" })}>
                      {u.permission === "ADMIN" ? "降为 USER" : "设为 ADMIN"}
                    </button>
                    <button type="button" disabled={rowBusy} onClick={() => void patchUser(u, { disabled: !u.disabled })}>
                      {u.disabled ? "启用" : "禁用"}
                    </button>
                  </td>
                </tr>
              );
            })}
            {(!slice || slice.list.length === 0) && (
              <tr><td colSpan={3} className="muted">{loading ? "正在加载用户列表…" : "暂无用户。"}</td></tr>
            )}
          </tbody>
        </table>
      </div>
      <div className="vl-mobile-card-list">
        {(slice?.list || []).map(u => {
          const rowBusy = busyUserIds.has(u.id);
          return (
            <article key={u.id} className="vl-mobile-item-card">
              <div className="vl-mobile-item-head">
                <div className="vl-mobile-user-ident">
                  <strong>{u.username}</strong>
                  <small className="muted">{u.displayName} · {u.disabled ? "已禁用" : "正常"}</small>
                </div>
                <span className="vl-badge">{u.permission}</span>
              </div>
              {u.permission !== "ADMIN" && u.adminProjectIds && u.adminProjectIds.length > 0 && (
                <div style={{ marginBottom: 6 }}>
                  <span className="vl-badge vl-badge-project-admin">
                    项目管理员: {u.adminProjectIds.join(", ")}
                  </span>
                </div>
              )}
              <div className="vl-mobile-user-toggles">
                <VlCheckbox checked={u.canCreateCard} disabled={rowBusy} onChange={v => void patchUser(u, { canCreateCard: v })} label="允许建卡 (canCreateCard)" />
                <VlCheckbox checked={u.canSplitCard} disabled={rowBusy} onChange={v => void patchUser(u, { canSplitCard: v })} label="允许拆卡 (canSplitCard)" />
                <VlCheckbox checked={u.canApproveTerminal} disabled={rowBusy} onChange={v => void patchUser(u, { canApproveTerminal: v })} label="允许审批 TERMINAL" />
              </div>
              <div className="vl-mobile-item-actions">
                <button type="button" className="vl-btn" disabled={rowBusy} onClick={() => void patchUser(u, { permission: u.permission === "ADMIN" ? "USER" : "ADMIN" })}>
                  {u.permission === "ADMIN" ? "降为 USER" : "设为 ADMIN"}
                </button>
                <button type="button" className={u.disabled ? "vl-btn primary" : "vl-btn danger"} disabled={rowBusy} onClick={() => void patchUser(u, { disabled: !u.disabled })}>
                  {u.disabled ? "启用账号" : "禁用账号"}
                </button>
              </div>
            </article>
          );
        })}
        {(!slice || slice.list.length === 0) && (
          <p className="muted">{loading ? "正在加载用户列表…" : "暂无用户。"}</p>
        )}
      </div>
      {total > PAGE_SIZE && (
        <PaginationBar
          page={currentPage}
          totalPages={totalPages}
          total={total}
          unit="人"
          disabled={loading}
          onPageChange={nextPage => setBegin((nextPage - 1) * PAGE_SIZE)}
          style={{ marginTop: 12 }}
        />
      )}
    </div>
  );
}
