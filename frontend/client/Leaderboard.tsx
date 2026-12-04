import { useEffect, useState } from "react";
import { apiFetch, type ProjectSummary } from "./api";
import { VlSelect } from "./FormControls";

export type LeaderboardEntry = {
  rank: number;
  userId: number;
  username: string;
  displayName: string;
  email?: string | null;
  completedCount: number;
  timedCount: number;
  totalDurationMs: number;
  avgDurationMs?: number | null;
  lastCompletedAt?: string | null;
  kindCounts: Record<string, number>;
};

export type LeaderboardResponse = {
  scope: "project" | "all" | string;
  projectId?: string | null;
  projectTitle?: string | null;
  generatedAt: string;
  totalCompleted: number;
  unattributedCount: number;
  entries: LeaderboardEntry[];
};

export type LeaderboardTaskItem = {
  projectId: string;
  projectTitle: string;
  cardCode: string;
  title: string;
  kind: string;
  status: string;
  durationMs?: number | null;
  completedAt?: string | null;
};

export type LeaderboardUserTasksResponse = {
  userId: number;
  username: string;
  displayName: string;
  email?: string | null;
  scope: string;
  projectId?: string | null;
  page: number;
  pageSize: number;
  total: number;
  totalPages: number;
  items: LeaderboardTaskItem[];
};

const KIND_LABELS: Record<string, string> = {
  PROOF: "证明",
  SPEC: "规格",
  TERMINAL: "终极",
  GENESIS: "创始",
  MATH: "数学",
  DESIGN: "设计",
  MAINTENANCE: "维护",
};

const PAGE_SIZE = 20;

export function formatDuration(ms: number): string {
  if (ms < 60000) {
    const secs = Math.max(1, Math.round(ms / 1000));
    return `${secs} 秒`;
  }
  const minutes = Math.round(ms / 60000);
  if (minutes < 60) return `${minutes} 分钟`;
  const hours = Math.floor(minutes / 60);
  const rest = minutes % 60;
  if (hours < 24) return `${hours} 小时 ${rest} 分钟`;
  return `${Math.floor(hours / 24)} 天 ${hours % 24} 小时`;
}

function formatDateTime(value?: string | null): string {
  if (!value) return "—";
  const ts = Date.parse(value);
  if (!Number.isFinite(ts)) return "—";
  return new Date(ts).toLocaleString("zh-CN", { hour12: false });
}

export function Leaderboard({ projects, refreshKey, onSelect }: {
  projects: ProjectSummary[];
  refreshKey: number;
  onSelect: (cardCode: string, projectId?: string) => void;
}) {
  const [selectedProject, setSelectedProject] = useState<string>("");
  const [manualReload, setManualReload] = useState(0);
  const [data, setData] = useState<LeaderboardResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");

  const [selectedUser, setSelectedUser] = useState<LeaderboardEntry | null>(null);
  const [taskPage, setTaskPage] = useState(1);
  const [taskData, setTaskData] = useState<LeaderboardUserTasksResponse | null>(null);
  const [taskLoading, setTaskLoading] = useState(false);
  const [taskError, setTaskError] = useState("");

  const effectiveScope: "project" | "all" = selectedProject ? "project" : "all";

  useEffect(() => {
    setSelectedUser(null);
    setTaskData(null);
    setTaskPage(1);
    setTaskError("");
  }, [selectedProject]);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    async function load() {
      try {
        const qs = new URLSearchParams({ scope: effectiveScope });
        if (effectiveScope === "project" && selectedProject) qs.set("projectId", selectedProject);
        const resp = await apiFetch<LeaderboardResponse>(`/api/leaderboard?${qs}`, {
          cache: "no-store",
          signal: controller.signal,
        });
        if (controller.signal.aborted) return;
        setData(resp);
        setError("");
      } catch (cause) {
        if (controller.signal.aborted) return;
        setError(cause instanceof Error ? cause.message : "查询协作者排行榜失败");
      } finally {
        if (!controller.signal.aborted) setLoading(false);
      }
    }
    void load();
    return () => controller.abort();
  }, [effectiveScope, selectedProject, refreshKey, manualReload]);

  useEffect(() => {
    if (!selectedUser) return;
    const targetUser = selectedUser;
    const controller = new AbortController();
    setTaskLoading(true);
    setTaskError("");
    async function loadTasks() {
      try {
        const qs = new URLSearchParams({
          scope: effectiveScope,
          page: String(taskPage),
          pageSize: String(PAGE_SIZE),
        });
        if (effectiveScope === "project" && selectedProject) qs.set("projectId", selectedProject);
        const resp = await apiFetch<LeaderboardUserTasksResponse>(
          `/api/leaderboard/${targetUser.userId}/tasks?${qs}`,
          { cache: "no-store", signal: controller.signal },
        );
        if (controller.signal.aborted) return;
        setTaskData(resp);
      } catch (cause) {
        if (controller.signal.aborted) return;
        setTaskError(cause instanceof Error ? cause.message : "加载用户任务明细失败");
      } finally {
        if (!controller.signal.aborted) setTaskLoading(false);
      }
    }
    void loadTasks();
    return () => controller.abort();
  }, [selectedUser, taskPage, effectiveScope, selectedProject, refreshKey]);

  useEffect(() => {
    if (!selectedUser) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") setSelectedUser(null);
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [selectedUser]);

  const openUserTasks = (entry: LeaderboardEntry) => {
    setSelectedUser(entry);
    setTaskPage(1);
    setTaskData(null);
    setTaskError("");
  };

  const scopeLabel = effectiveScope === "all"
    ? "ALL PROJECTS"
    : (data?.projectTitle ? `${data.projectId} · ${data.projectTitle}` : selectedProject);

  return (
    <section className="leaderboard" aria-label="协作者榜单">
      <div className="leaderboard-heading">
        <div>
          <div className="eyebrow">CONTRIBUTORS · {scopeLabel}</div>
          <h1>协作者榜单</h1>
          <p>实时查询数据库已完成卡片（COMPLETED / DESIGN）统计排名，点击任意行查看分页任务明细。</p>
        </div>
        <div className="leaderboard-controls">
          <VlSelect
            size="sm"
            ariaLabel="选择统计项目范围"
            value={selectedProject}
            options={[
              { value: "", label: "全部项目" },
              ...projects.map(p => ({ value: p.id, label: `${p.slug} · ${p.title}` })),
            ]}
            onChange={setSelectedProject}
          />
          <button
            type="button"
            className="leaderboard-refresh-btn"
            onClick={() => setManualReload(n => n + 1)}
            disabled={loading}
          >{loading ? "查询中…" : "刷新榜单"}</button>
        </div>
      </div>

      <div className="leaderboard-note">
        统计口径：每次访问实时向 PostgreSQL 汇总处于已完成状态（COMPLETED / DESIGN）的卡片，优先归属于完成会话的用户，并参考结果版本作者；历时自领取会话创建起算至会话完成时间。仅在点击具体协作者后才分页加载对应任务清单。
      </div>

      {error && (
        <p className="notice error-notice" role="alert">
          {error}。{data ? "当前保留上次查询结果。" : "榜单暂不可用。"}
          <button type="button" onClick={() => setManualReload(n => n + 1)}>重试</button>
        </p>
      )}

      {!data ? (!error && <p className="leaderboard-empty" role="status">正在从数据库实时统计排行榜…</p>) : (
        <>
          <div className="leaderboard-meta">
            已完成卡片 <strong>{data.totalCompleted}</strong> 项
            {data.unattributedCount > 0 ? ` · 未归属用户 ${data.unattributedCount} 项` : ""}
            {" · "}上榜协作者 <strong>{data.entries.length}</strong> 人
            {" · "}实时查询于 <time dateTime={data.generatedAt}>{formatDateTime(data.generatedAt)}</time>
          </div>

          {data.entries.length ? (
            <div className="leaderboard-table-wrap">
              <table className="leaderboard-table">
                <thead>
                  <tr>
                    <th>排名</th>
                    <th>协作者</th>
                    <th>完成卡片</th>
                    <th>平均历时</th>
                    <th>累计历时</th>
                    <th>最近完成</th>
                    <th>明细</th>
                  </tr>
                </thead>
                <tbody>
                  {data.entries.map(row => {
                    const kinds = Object.entries(row.kindCounts || {})
                      .filter(([, count]) => count > 0)
                      .sort((a, b) => b[1] - a[1]);
                    return (
                      <tr
                        key={row.userId}
                        className="leaderboard-row-clickable"
                        onClick={() => openUserTasks(row)}
                      >
                        <td>
                          <span className={`leaderboard-rank ${row.rank <= 3 ? "top" : ""}`}>
                            {String(row.rank).padStart(2, "0")}
                          </span>
                        </td>
                        <td>
                          <strong>{row.displayName || row.username}</strong>
                          <small>@{row.username}{row.email ? ` · ${row.email}` : ""}</small>
                        </td>
                        <td>
                          <div><strong>{row.completedCount}</strong> 项</div>
                          {kinds.length > 0 && (
                            <div className="leaderboard-kind-badges">
                              {kinds.map(([kind, count]) => (
                                <span key={kind} className="leaderboard-kind-tag">
                                  {KIND_LABELS[kind] || kind} {count}
                                </span>
                              ))}
                            </div>
                          )}
                        </td>
                        <td>{row.avgDurationMs != null ? formatDuration(row.avgDurationMs) : "—"}</td>
                        <td>
                          <div>{row.timedCount > 0 ? formatDuration(row.totalDurationMs) : "—"}</div>
                          <small>{row.timedCount} / {row.completedCount} 项计时</small>
                        </td>
                        <td><small className="leaderboard-time">{formatDateTime(row.lastCompletedAt)}</small></td>
                        <td>
                          <button
                            type="button"
                            className="leaderboard-detail-btn"
                            onClick={e => { e.stopPropagation(); openUserTasks(row); }}
                          >查看任务</button>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          ) : (
            <p className="leaderboard-empty">当前范围暂无已归属的完成卡片。</p>
          )}
        </>
      )}

      {selectedUser && (
        <div className="vl-modal-backdrop" role="dialog" aria-modal="true" aria-label="协作者完成任务明细" onClick={() => setSelectedUser(null)}>
          <div className="vl-modal leaderboard-modal" onClick={e => e.stopPropagation()}>
            <div className="vl-modal-head">
              <div>
                <h3>{selectedUser.displayName || selectedUser.username}（@{selectedUser.username}）</h3>
                <p className="leaderboard-modal-sub">
                  {effectiveScope === "all" ? "全平台范围" : `项目 ${data?.projectId || selectedProject}`}
                  {" · "}共 {taskData?.total ?? selectedUser.completedCount} 项已完成卡片
                </p>
              </div>
              <button type="button" className="vl-btn" onClick={() => setSelectedUser(null)}>关闭</button>
            </div>

            <div className="vl-modal-body">
              {taskError && <p className="vl-error" role="alert">{taskError}</p>}
              {taskLoading ? (
                <p className="muted">正在分页加载第 {taskPage} 页任务明细…</p>
              ) : taskData && taskData.items.length > 0 ? (
                <div className="leaderboard-table-wrap">
                  <table className="leaderboard-table leaderboard-modal-table">
                    <thead>
                      <tr>
                        {effectiveScope === "all" && <th>项目</th>}
                        <th>卡片</th>
                        <th>标题</th>
                        <th>类型</th>
                        <th>历时</th>
                        <th>完成时间</th>
                      </tr>
                    </thead>
                    <tbody>
                      {taskData.items.map(item => (
                        <tr key={`${item.projectId}:${item.cardCode}`}>
                          {effectiveScope === "all" && (
                            <td>
                              <span className="leaderboard-proj-pill">{item.projectId}</span>
                            </td>
                          )}
                          <td>
                            <button
                              type="button"
                              className="leaderboard-card-link"
                              onClick={() => {
                                setSelectedUser(null);
                                onSelect(item.cardCode, item.projectId);
                              }}
                            ><code>{item.cardCode}</code></button>
                          </td>
                          <td>{item.title}</td>
                          <td><span className="leaderboard-kind-tag">{KIND_LABELS[item.kind] || item.kind}</span></td>
                          <td>{item.durationMs != null ? formatDuration(item.durationMs) : "—"}</td>
                          <td><small className="leaderboard-time">{formatDateTime(item.completedAt)}</small></td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              ) : (
                !taskError && <p className="muted">该范围下暂无可展示的已完成卡片。</p>
              )}

              {taskData && (
                <div className="leaderboard-pagination">
                  <button
                    type="button"
                    className="vl-btn"
                    disabled={taskLoading || taskData.page <= 1}
                    onClick={() => setTaskPage(p => Math.max(1, p - 1))}
                  >上一页</button>
                  <span className="leaderboard-page-info">
                    第 {taskData.page} / {taskData.totalPages} 页（共 {taskData.total} 项）
                  </span>
                  <button
                    type="button"
                    className="vl-btn"
                    disabled={taskLoading || taskData.page >= taskData.totalPages}
                    onClick={() => setTaskPage(p => Math.min(taskData.totalPages, p + 1))}
                  >下一页</button>
                </div>
              )}
            </div>
          </div>
        </div>
      )}
    </section>
  );
}
