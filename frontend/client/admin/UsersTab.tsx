import { useCallback, useEffect, useRef, useState } from "react";
import { apiFetch, isAbortError } from "../api";
import { PaginationBar, VlCheckbox } from "../FormControls";
import type { AdminUserView, Slice } from "../schema";

const PAGE_SIZE = 50;

export function UsersTab({
  onError,
}: {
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
    } catch (err) {
      if (isAbortError(err, signal)) return;
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      if (!signal?.aborted) setLoading(false);
    }
  }, [onError]);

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
      <h3>用户列表与权限管理 ({total})</h3>
      <div className="vl-user-table-wrap vl-resp-table-wrap">
        <table className="vl-user-table vl-resp-table">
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
                  <td className="vl-resp-primary" data-label="用户">
                    <div>
                      <strong>{u.username}</strong>
                      <div><small className="muted">{u.displayName} · {u.disabled ? "已禁用" : "正常"}</small></div>
                    </div>
                  </td>
                  <td data-label="角色与能力">
                    <div style={{ display: "flex", flexWrap: "wrap", gap: "8px 14px", alignItems: "center", justifyContent: "flex-end" }}>
                      <span className="vl-badge">{u.permission}</span>
                      {u.permission !== "ADMIN" && u.adminProjectIds.length > 0 && (
                        <div className="vl-admin-proj-badges" title={`项目管理员：${u.adminProjectIds.join(", ")}`}>
                          {u.adminProjectIds.map(pid => (
                            <span key={pid} className="vl-badge tone-info">
                              项目管理员: {pid}
                            </span>
                          ))}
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
