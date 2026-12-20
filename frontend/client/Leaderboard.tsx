import { useEffect, useMemo, useRef, useState } from "react";
import { ApiError, apiFetch } from "./api";
import { CARD_KIND_LABELS } from "./domain";
import { durationMs, formatDateTime } from "./format";
import { PaginationBar, VlSelect } from "./FormControls";
import { Modal } from "./Modal";
import type { LeaderboardEntry, LeaderboardResponse, LeaderboardUserTasksResponse, ProjectSummary } from "./schema";
import { useSseResource } from "./useSseEvents";

const PAGE_SIZE = 20;
const LEADERBOARD_EVENTS = ["project_changed"] as const;

function rankTierClass(rank: number): string {
  if (rank === 1) return " rank-1";
  if (rank === 2) return " rank-2";
  if (rank === 3) return " rank-3";
  return "";
}

export function Leaderboard({ projects, refreshKey, authVersion = 0, onSelect }: {
  projects: ProjectSummary[];
  refreshKey: number;
  authVersion?: number;
  onSelect: (cardCode: string, projectId?: string) => void;
}) {
  const [selectedProject, setSelectedProject] = useState<string>("");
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

  const leaderboardUrl = useMemo(() => {
    const qs = new URLSearchParams({ scope: effectiveScope });
    if (effectiveScope === "project" && selectedProject) qs.set("projectId", selectedProject);
    return `/api/leaderboard?${qs}`;
  }, [effectiveScope, selectedProject]);

  const { data: rawData, dataUrl, error, busy: loading, refresh } = useSseResource<LeaderboardResponse>({
    url: leaderboardUrl,
    events: LEADERBOARD_EVENTS,
    authVersion,
    pollMs: 0,
    errorMessage: "查询协作者排行榜失败",
  });
  const data = dataUrl === leaderboardUrl ? rawData : undefined;

  const prevRefreshKeyRef = useRef(refreshKey);
  useEffect(() => {
    if (prevRefreshKeyRef.current !== refreshKey) {
      prevRefreshKeyRef.current = refreshKey;
      void refresh(true);
    }
  }, [refreshKey, refresh]);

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
        if (cause instanceof ApiError && cause.status === 401) setTaskData(null);
        setTaskError(cause instanceof Error ? cause.message : "加载用户任务明细失败");
      } finally {
        if (!controller.signal.aborted) setTaskLoading(false);
      }
    }
    void loadTasks();
    return () => controller.abort();
  }, [selectedUser, taskPage, effectiveScope, selectedProject, refreshKey, authVersion]);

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
        <div style={{ minWidth: 0, maxWidth: "100%" }}>
          <div
            className="eyebrow"
            style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap", maxWidth: "100%" }}
          >
            CONTRIBUTORS · {scopeLabel}
          </div>
          <h1>协作者榜单</h1>
          <p>实时查询数据库已完成卡片（COMPLETED）统计排名，点击任意行查看分页任务明细。</p>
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
            className="vl-btn sm"
            onClick={() => void refresh(true)}
            disabled={loading}
          >{loading ? "查询中…" : "刷新榜单"}</button>
        </div>
      </div>

      <details className="leaderboard-note-disclosure" style={{ fontSize: 12.5, color: "var(--text-2)" }}>
        <summary style={{ cursor: "pointer", userSelect: "none" }}>统计口径说明（实时汇总已完成卡片与领取历时）</summary>
        <p className="leaderboard-note" style={{ margin: "6px 0 0", lineHeight: 1.6 }}>
          统计口径：每次访问实时向 PostgreSQL 汇总处于已完成状态（COMPLETED）的卡片，归属于验收完成会话的用户；历时自领取会话创建起算至卡片完成时间。仅在点击具体协作者后才分页加载对应任务清单。
        </p>
      </details>

      {error && (
        <div
          className="notice error-notice"
          role="alert"
          style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 10 }}
        >
          <span>{error}。{data ? "当前保留上次查询结果。" : "榜单暂不可用。"}</span>
          <button type="button" className="vl-btn sm" onClick={() => void refresh(true)}>重试</button>
        </div>
      )}

      {!data ? (!error && <p className="leaderboard-empty" role="status">正在从数据库实时统计排行榜…</p>) : (
        <>
          <div className="leaderboard-meta">
            已完成卡片 <strong>{data.totalCompleted}</strong> 项
            {" · "}上榜协作者 <strong>{data.entries.length}</strong> 人
            {" · "}实时查询于 <time dateTime={data.generatedAt}>{formatDateTime(data.generatedAt)}</time>
          </div>

          {data.entries.length ? (
            <>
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
                            <span className={`leaderboard-rank${rankTierClass(row.rank)}`}>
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
                                    {CARD_KIND_LABELS[kind] || kind} {count}
                                  </span>
                                ))}
                              </div>
                            )}
                          </td>
                          <td>{row.avgDurationMs != null ? durationMs(row.avgDurationMs) : "—"}</td>
                          <td>
                            <div>{row.timedCount > 0 ? durationMs(row.totalDurationMs) : "—"}</div>
                            <small>{row.timedCount} / {row.completedCount} 项计时</small>
                          </td>
                          <td><small className="leaderboard-time">{formatDateTime(row.lastCompletedAt)}</small></td>
                          <td>
                            <button
                              type="button"
                              className="vl-btn sm"
                              onClick={e => { e.stopPropagation(); openUserTasks(row); }}
                            >查看任务</button>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
              <div className="leaderboard-mobile-list">
                {data.entries.map(row => {
                  const kinds = Object.entries(row.kindCounts || {})
                    .filter(([, count]) => count > 0)
                    .sort((a, b) => b[1] - a[1]);
                  return (
                    <button
                      type="button"
                      key={row.userId}
                      className="leaderboard-mobile-card"
                      onClick={() => openUserTasks(row)}
                    >
                      <div className="leaderboard-mobile-head">
                        <span className={`leaderboard-rank${rankTierClass(row.rank)}`}>
                          #{String(row.rank).padStart(2, "0")}
                        </span>
                        <div className="leaderboard-mobile-user">
                          <strong>{row.displayName || row.username}</strong>
                          <small>@{row.username}{row.email ? ` · ${row.email}` : ""}</small>
                        </div>
                        <span className="leaderboard-mobile-count">
                          <strong>{row.completedCount}</strong> 项
                        </span>
                      </div>
                      {kinds.length > 0 && (
                        <div className="leaderboard-kind-badges">
                          {kinds.map(([kind, count]) => (
                            <span key={kind} className="leaderboard-kind-tag">
                              {CARD_KIND_LABELS[kind] || kind} {count}
                            </span>
                          ))}
                        </div>
                      )}
                      <div className="leaderboard-mobile-stats">
                        <span><small>平均历时</small><strong>{row.avgDurationMs != null ? durationMs(row.avgDurationMs) : "—"}</strong></span>
                        <span><small>累计历时</small><strong>{row.timedCount > 0 ? durationMs(row.totalDurationMs) : "—"}</strong></span>
                        <span><small>最近完成</small><strong>{formatDateTime(row.lastCompletedAt)}</strong></span>
                      </div>
                      <div className="leaderboard-mobile-foot">
                        <small>{row.timedCount} / {row.completedCount} 项计时</small>
                        <span className="leaderboard-mobile-cta">查看任务明细 ›</span>
                      </div>
                    </button>
                  );
                })}
              </div>
            </>
          ) : (
            <p className="leaderboard-empty">当前范围暂无已归属的完成卡片。</p>
          )}
        </>
      )}

      <Modal
        open={Boolean(selectedUser)}
        wide
        title={selectedUser ? `${selectedUser.displayName || selectedUser.username}（@${selectedUser.username}）` : ""}
        ariaLabel="协作者完成任务明细"
        onClose={() => setSelectedUser(null)}
      >
        {selectedUser && (
          <div className="vl-modal-body">
            <p className="leaderboard-modal-sub">
              {effectiveScope === "all" ? "全平台范围" : `项目 ${data?.projectId || selectedProject}`}
              {" · "}共 {taskData?.total ?? selectedUser.completedCount} 项已完成卡片
            </p>
            {taskError && <p className="vl-error" role="alert">{taskError}</p>}
              {taskLoading ? (
                <p className="muted">正在分页加载第 {taskPage} 页任务明细…</p>
              ) : taskData && taskData.items.length > 0 ? (
                <>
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
                            <td><span className="leaderboard-kind-tag">{CARD_KIND_LABELS[item.kind] || item.kind}</span></td>
                            <td>{item.durationMs != null ? durationMs(item.durationMs) : "—"}</td>
                            <td><small className="leaderboard-time">{formatDateTime(item.completedAt)}</small></td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                  <div className="leaderboard-mobile-tasks">
                    {taskData.items.map(item => (
                      <article key={`${item.projectId}:${item.cardCode}`} className="leaderboard-mobile-task-card">
                        <div className="leaderboard-mobile-task-top">
                          {effectiveScope === "all" && <span className="leaderboard-proj-pill">{item.projectId}</span>}
                          <button
                            type="button"
                            className="leaderboard-card-link"
                            onClick={() => {
                              setSelectedUser(null);
                              onSelect(item.cardCode, item.projectId);
                            }}
                          ><code>{item.cardCode}</code></button>
                          <span className="leaderboard-kind-tag">{CARD_KIND_LABELS[item.kind] || item.kind}</span>
                        </div>
                        <p className="leaderboard-mobile-task-title">{item.title}</p>
                        <div className="leaderboard-mobile-task-meta">
                          <span>历时 {item.durationMs != null ? durationMs(item.durationMs) : "—"}</span>
                          <span>{formatDateTime(item.completedAt)}</span>
                        </div>
                      </article>
                    ))}
                  </div>
                </>
              ) : (
                !taskError && <p className="muted">该范围下暂无可展示的已完成卡片。</p>
              )}

              {taskData && (
                <PaginationBar
                  page={taskData.page}
                  totalPages={taskData.totalPages}
                  total={taskData.total}
                  unit="项"
                  disabled={taskLoading}
                  onPageChange={setTaskPage}
                />
              )}
            </div>
        )}
      </Modal>
    </section>
  );
}
