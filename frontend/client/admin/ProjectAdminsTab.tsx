import { useEffect, useState, type FormEvent } from "react";
import { Search, Shield, Trash2, UserPlus } from "lucide-react";
import {
  addProjectAdmin,
  fetchProjectAdmins,
  isAbortError,
  removeProjectAdmin,
  searchProjectAdminCandidates,
} from "../api";
import { confirmDialog } from "../DialogHost";
import { errorMessage, formatDateTime } from "../format";
import { useAbortableLoader } from "../hooks";
import type {
  ProjectAdminListResponse,
  ProjectAdminMemberView,
  ProjectSummary,
  UserProfile,
} from "../schema";

export function ProjectAdminsTab({
  project,
  currentUser,
  readOnly = false,
  onChanged,
  onError,
}: {
  project: ProjectSummary;
  currentUser: UserProfile | null;
  readOnly?: boolean;
  onChanged: (message: string) => void;
  onError: (error: string) => void;
}) {
  const [data, setData] = useState<ProjectAdminListResponse | null>(null);
  const [query, setQuery] = useState("");
  const [candidates, setCandidates] = useState<ProjectAdminMemberView[]>([]);
  const [searching, setSearching] = useState(false);
  const [busyKey, setBusyKey] = useState<string | null>(null);

  const { loading, load: loadAdmins } = useAbortableLoader(
    signal => fetchProjectAdmins(project.id, signal),
    setData,
    onError,
  );

  useEffect(() => { void loadAdmins(); }, [project.id, loadAdmins]);

  useEffect(() => {
    if (readOnly) {
      setCandidates([]);
      setSearching(false);
      return;
    }
    const ac = new AbortController();
    const timer = setTimeout(async () => {
      setSearching(true);
      try {
        const res = await searchProjectAdminCandidates(project.id, query, ac.signal);
        if (!ac.signal.aborted) setCandidates(res);
      } catch (err) {
        if (!isAbortError(err, ac.signal)) setCandidates([]);
      } finally {
        if (!ac.signal.aborted) setSearching(false);
      }
    }, 180);
    return () => {
      clearTimeout(timer);
      ac.abort();
    };
  }, [readOnly, project.id, query, data?.admins.length]);

  const handleGrant = async (payload: { userId?: number; username?: string }, label: string) => {
    if (readOnly) return;
    setBusyKey(`add:${payload.userId ?? payload.username}`);
    onError("");
    try {
      setData(await addProjectAdmin(project.id, payload));
      setQuery("");
      onChanged(`已将 ${label} 设为项目 ${project.id} 的项目管理员`);
    } catch (err) {
      onError(errorMessage(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleDirectSubmit = (e: FormEvent) => {
    e.preventDefault();
    const uname = query.trim();
    if (!readOnly && uname) void handleGrant({ username: uname }, uname);
  };

  const handleRevoke = async (userId: number, username: string) => {
    if (readOnly) return;
    const isSelf = currentUser != null && userId === currentUser.id && currentUser.permission !== "ADMIN";
    if (isSelf && !(await confirmDialog({
      title: "移除项目管理员权限",
      message: `确定移除你自己在项目 ${project.id} 的项目管理员权限吗？移除后你将无法再管理该项目。`,
      confirmLabel: "确认移除",
      danger: true,
    }))) return;
    setBusyKey(`del:${userId}`);
    onError("");
    try {
      setData(await removeProjectAdmin(project.id, userId));
      onChanged(`已移除 ${username} 在项目 ${project.id} 的项目管理员权限`);
    } catch (err) {
      onError(errorMessage(err));
    } finally {
      setBusyKey(null);
    }
  };

  const admins = data?.admins || [];
  const globalAdmins = data?.globalAdmins || [];

  return (
    <div className="vl-card-box vl-project-admins-box">
      <div className="vl-project-admins-header">
        <div>
          <h3>项目管理员 ({admins.length})</h3>
          <p className="muted">
            项目管理员可管理本项目的文件、总纲、配置、任务卡（含新建/维护卡、审批 TERMINAL、标记 ERROR/CANCELED）、取消本项目作业、强制释放本项目会话及委派其他项目管理员；全局设置与计算节点配置仍仅限全局管理员。
          </p>
        </div>
      </div>

      {!readOnly && (
        <>
          <form className="vl-project-admin-add-form" onSubmit={handleDirectSubmit}>
            <div className="vl-project-admin-search">
              <Search size={14} aria-hidden="true" style={{ flexShrink: 0, color: "var(--text-3)" }} />
              <input
                type="text"
                aria-label="搜索用户名或显示名"
                value={query}
                onChange={e => setQuery(e.target.value)}
                placeholder="搜索用户名或显示名，或直接输入完整用户名添加…"
              />
            </div>
            <button
              type="submit"
              className="vl-btn primary"
              disabled={!query.trim() || busyKey !== null}
            >
              <UserPlus size={14} /> 按用户名添加
            </button>
          </form>

          <div className="vl-project-admin-candidates">
            <span className="vl-project-admin-cand-label">
              {searching ? "正在查找可授权用户…" : query.trim() ? `匹配用户 (${candidates.length})` : `可授权用户 (${candidates.length})`}
            </span>
            {candidates.length > 0 ? (
              <div className="vl-project-admin-cand-list">
                {candidates.map(c => (
                  <div className="vl-project-admin-cand-chip" key={c.userId}>
                    <div>
                      <strong>{c.username}</strong>
                      {c.displayName && c.displayName !== c.username && <small className="muted"> ({c.displayName})</small>}
                    </div>
                    <button
                      type="button"
                      className="vl-btn"
                      disabled={busyKey !== null}
                      onClick={() => void handleGrant({ userId: c.userId }, c.username)}
                    >
                      <UserPlus size={12} /> 设为项目管理员
                    </button>
                  </div>
                ))}
              </div>
            ) : (
              !searching && <p className="muted" style={{ margin: 0, fontSize: 12 }}>暂无匹配的可添加普通用户。</p>
            )}
          </div>
        </>
      )}

      <div className="vl-user-table-wrap vl-resp-table-wrap">
        <table className="vl-user-table vl-resp-table">
          <thead>
            <tr>
              <th>项目管理员</th>
              <th>授权人</th>
              <th>授权时间</th>
              {!readOnly && <th>操作</th>}
            </tr>
          </thead>
          <tbody>
            {admins.map(a => (
              <tr key={a.userId}>
                <td className="vl-resp-primary" data-label="项目管理员">
                  <div>
                    <strong>{a.username}</strong>
                    {a.displayName && a.displayName !== a.username && (
                      <span className="muted"> · {a.displayName}</span>
                    )}
                    {currentUser != null && a.userId === currentUser.id && <span className="vl-badge" style={{ marginLeft: 8 }}>当前账号</span>}
                  </div>
                </td>
                <td data-label="授权人">{a.grantedByUsername || "—"}</td>
                <td data-label="授权时间">{formatDateTime(a.createdAt)}</td>
                {!readOnly && (
                  <td className="vl-resp-actions" data-label="">
                    <button
                      type="button"
                      className="vl-btn danger-inline"
                      disabled={busyKey !== null}
                      onClick={() => void handleRevoke(a.userId, a.username)}
                    >
                      <Trash2 size={12} /> 移除权限
                    </button>
                  </td>
                )}
              </tr>
            ))}
            {admins.length === 0 && (
              <tr className="vl-resp-empty-row">
                <td colSpan={readOnly ? 3 : 4} className="muted">
                  {loading ? "正在加载项目管理员列表…" : "当前尚未单独指定项目管理员（仅全局管理员可管理此项目）。"}
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>

      {globalAdmins.length > 0 && (
        <div className="vl-global-admins-note">
          <div className="vl-global-admins-title">
            <Shield size={13} />
            <span>全局管理员（天然拥有所有项目管理权限）：</span>
          </div>
          <div className="vl-global-admins-chips">
            {globalAdmins.map(g => (
              <span className="vl-badge" key={g.userId}>
                {g.username}{g.displayName && g.displayName !== g.username ? ` (${g.displayName})` : ""}
              </span>
            ))}
          </div>
        </div>
      )}
    </div>
  );
}
