import { useCallback, useEffect, useState } from "react";
import { apiFetch } from "../api";
import { VlCheckbox } from "../FormControls";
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
    const controller = new AbortController();
    void loadUsers(begin, controller.signal);
    return () => controller.abort();
  }, [begin, loadUsers]);

  const patchUser = async (u: AdminUserView, patch: Record<string, unknown>) => {
    onError("");
    try {
      await apiFetch(`/api/admin/users/${u.id}`, {
        method: "PATCH",
        body: JSON.stringify(patch),
      });
      await loadUsers(begin);
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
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
            {(slice?.list || []).map(u => (
              <tr key={u.id}>
                <td><strong>{u.username}</strong><br /><small className="muted">{u.displayName} · {u.disabled ? "已禁用" : "正常"}</small></td>
                <td>
                  <div style={{ display: "flex", flexWrap: "wrap", gap: "8px 14px", alignItems: "center" }}>
                    <span className="vl-badge">{u.permission}</span>
                    <VlCheckbox checked={u.canCreateCard} onChange={v => void patchUser(u, { canCreateCard: v })} label="允许建卡 (canCreateCard)" />
                    <VlCheckbox checked={u.canSplitCard} onChange={v => void patchUser(u, { canSplitCard: v })} label="允许拆卡 (canSplitCard)" />
                    <VlCheckbox checked={u.canApproveTerminal} onChange={v => void patchUser(u, { canApproveTerminal: v })} label="允许审批 TERMINAL" />
                  </div>
                </td>
                <td>
                  <button type="button" onClick={() => void patchUser(u, { permission: u.permission === "ADMIN" ? "USER" : "ADMIN" })}>
                    {u.permission === "ADMIN" ? "降为 USER" : "设为 ADMIN"}
                  </button>
                  <button type="button" onClick={() => void patchUser(u, { disabled: !u.disabled })}>
                    {u.disabled ? "启用" : "禁用"}
                  </button>
                </td>
              </tr>
            ))}
            {(!slice || slice.list.length === 0) && (
              <tr><td colSpan={3} className="muted">{loading ? "正在加载用户列表…" : "暂无用户。"}</td></tr>
            )}
          </tbody>
        </table>
      </div>
      {total > PAGE_SIZE && (
        <div className="leaderboard-pagination" style={{ marginTop: 12 }}>
          <button
            type="button"
            className="vl-btn"
            disabled={loading || begin <= 0}
            onClick={() => setBegin(Math.max(0, begin - PAGE_SIZE))}
          >上一页</button>
          <span className="leaderboard-page-info">第 {currentPage} / {totalPages} 页（共 {total} 人）</span>
          <button
            type="button"
            className="vl-btn"
            disabled={loading || begin + PAGE_SIZE >= total}
            onClick={() => setBegin(begin + PAGE_SIZE)}
          >下一页</button>
        </div>
      )}
    </div>
  );
}
