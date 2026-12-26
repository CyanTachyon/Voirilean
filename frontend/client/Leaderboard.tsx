import { useEffect, useMemo, useRef, useState } from "react";
import { ChevronRight } from "lucide-react";
import { ApiError, apiFetch } from "./api";
import { CARD_KIND_LABELS } from "./domain";
import { clockTime, durationMs, errorMessage, formatDateTime, middleTruncate } from "./format";
import { PaginationBar, TableSkeletonRows, VlSelect } from "./FormControls";
import { Modal } from "./Modal";
import type { LeaderboardEntry, LeaderboardResponse, LeaderboardTaskItem, ProjectSummary, Slice } from "./schema";
import { useSseResource } from "./useSseEvents";

const PAGE_SIZE = 20;
const LEADERBOARD_EVENTS = ["project_changed"] as const;
const rankTierClass = (rank: number) => (rank >= 1 && rank <= 3 ? ` rank-${rank}` : "");

export function Leaderboard({ projects, refreshKey, authVersion = 0, onSelect }: {
  projects: ProjectSummary[];
  refreshKey: number;
  authVersion?: number;
  onSelect: (cardCode: string, projectId?: string) => void;
}) {
  const [selectedProject, setSelectedProject] = useState<string>("");
  const [selectedUser, setSelectedUser] = useState<LeaderboardEntry | null>(null);
  const [taskPage, setTaskPage] = useState(1);
  const [taskData, setTaskData] = useState<Slice<LeaderboardTaskItem> | null>(null);
  const [taskLoading, setTaskLoading] = useState(false);
  const [taskError, setTaskError] = useState("");

  const effectiveScope: "project" | "all" = selectedProject ? "project" : "all";

  const selectUserTasks = (entry: LeaderboardEntry | null) => {
    setSelectedUser(entry);
    setTaskPage(1);
    setTaskData(null);
    setTaskError("");
  };

  useEffect(() => { selectUserTasks(null); }, [selectedProject]);

  const leaderboardUrl = useMemo(() => {
    const qs = new URLSearchParams({ scope: effectiveScope });
    if (effectiveScope === "project" && selectedProject) qs.set("projectId", selectedProject);
    return `/api/leaderboard?${qs}`;
  }, [effectiveScope, selectedProject]);

  const { data: rawData, dataUrl, error, busy: loading, refresh } = useSseResource<LeaderboardResponse>({
    url: leaderboardUrl,
    events: LEADERBOARD_EVENTS,
    authVersion,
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
    let active = true;
    setTaskLoading(true);
    setTaskError("");
    async function loadTasks() {
      try {
        const qs = new URLSearchParams({
          scope: effectiveScope,
          begin: String((taskPage - 1) * PAGE_SIZE),
          count: String(PAGE_SIZE),
        });
        if (effectiveScope === "project" && selectedProject) qs.set("projectId", selectedProject);
        const resp = await apiFetch<Slice<LeaderboardTaskItem>>(
          `/api/leaderboard/${targetUser.userId}/tasks?${qs}`,
          { cache: "no-store" },
        );
        if (!active) return;
        setTaskData(resp);
      } catch (cause) {
        if (!active) return;
        if (cause instanceof ApiError && cause.status === 401) setTaskData(null);
        setTaskError(errorMessage(cause) || "加载用户任务明细失败");
      } finally {
        if (active) setTaskLoading(false);
      }
    }
    void loadTasks();
    return () => { active = false; };
  }, [selectedUser, taskPage, effectiveScope, selectedProject, refreshKey, authVersion]);

  const openUserTasks = (entry: LeaderboardEntry) => selectUserTasks(entry);

  const scopeLabel = effectiveScope === "all"
    ? "全部项目"
    : (data?.projectTitle ? `${data.projectId} · ${data.projectTitle}` : selectedProject);

  return (
    <section className="leaderboard" aria-label="协作者榜单">
      <div className="leaderboard-heading">
        <div style={{ minWidth: 0, maxWidth: "100%" }}>
          <div
            className="eyebrow"
            style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap", maxWidth: "100%" }}
          >
            协作者贡献统计 · {scopeLabel}
          </div>
          <h1>荣誉榜</h1>
          <p>实时统计各项目已完成卡片排名，点击任意协作者查看分页任务明细。</p>
        </div>
        <div className="leaderboard-controls">
          <VlSelect
            size="sm"
            ariaLabel="选择统计项目范围"
            value={selectedProject}
            options={[
              { value: "", label: "全部项目" },
              ...projects.map(p => ({ value: p.id, label: `${p.id} · ${p.title}` })),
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
        <summary style={{ cursor: "pointer", userSelect: "none", display: "inline-flex", alignItems: "center", gap: 6, listStyle: "none" }}>
          <ChevronRight size={13} className="vl-disclosure-chevron" />
          <span>统计口径说明（实时汇总已完成卡片与领取耗时）</span>
        </summary>
        <p className="leaderboard-note" style={{ margin: "6px 0 0", lineHeight: 1.6 }}>
          统计口径：实时汇总所有已验收完成的任务卡，归属于完成验收会话的协作者；耗时自领取会话创建起算至卡片验收完成。仅在点击具体协作者后才分页加载对应任务清单。
        </p>
      </details>

      {error && (
        <div
          className="notice tone-danger"
          role="alert"
          style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 10 }}
        >
          <span>{error}。{data ? "当前保留上次查询结果。" : "榜单暂不可用。"}</span>
          <button type="button" className="vl-btn sm" onClick={() => void refresh(true)}>重试</button>
        </div>
      )}

      {!data ? (!error && (
        <div className="leaderboard-table-wrap" role="status" aria-label="正在加载荣誉榜">
          <table className="leaderboard-table">
            <thead>
              <tr>
                <th>排名</th>
                <th>协作者</th>
                <th>完成卡片</th>
                <th>平均耗时</th>
                <th>累计耗时</th>
                <th>最近完成</th>
                <th>明细</th>
              </tr>
            </thead>
            <tbody>
              <TableSkeletonRows rows={5} widths={[24, 120, 52, 64, 64, 96, 48]} />
            </tbody>
          </table>
        </div>
      )) : (
        <>
          <div className="leaderboard-meta">
            已完成卡片 <strong>{data.totalCompleted.toLocaleString()}</strong> 项
            {" · "}上榜协作者 <strong>{data.entries.length.toLocaleString()}</strong> 人
            {" · "}实时查询于 <time dateTime={data.generatedAt}>{formatDateTime(data.generatedAt)}</time>
          </div>

          {data.entries.length ? (
            <div className="leaderboard-table-wrap vl-resp-table-wrap">
              <table className="leaderboard-table vl-resp-table">
                <thead>
                  <tr>
                    <th>排名</th>
                    <th>协作者</th>
                    <th>完成卡片</th>
                    <th>平均耗时</th>
                    <th>累计耗时</th>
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
                      <tr key={row.userId}>
                        <td data-label="排名">
                          <span className={`leaderboard-rank${rankTierClass(row.rank)}`}>
                            {String(row.rank).padStart(2, "0")}
                          </span>
                        </td>
                        <td className="vl-resp-primary" data-label="协作者">
                          <div>
                            <button type="button" className="vl-card-title-btn" onClick={() => openUserTasks(row)}>
                              <strong style={{ fontWeight: 600 }}>{row.displayName || row.username}</strong>
                            </button>
                            <div><small className="mono">@{row.username}</small></div>
                          </div>
                        </td>
                        <td data-label="完成卡片">
                          <div>
                            <div><strong>{row.completedCount.toLocaleString()}</strong> 项</div>
                            {kinds.length > 0 && (
                              <div className="leaderboard-kind-badges">
                                {kinds.map(([kind, count]) => (
                                  <span key={kind} className="leaderboard-kind-tag">
                                    {CARD_KIND_LABELS[kind] || kind} {count.toLocaleString()}
                                  </span>
                                ))}
                              </div>
                            )}
                          </div>
                        </td>
                        <td data-label="平均耗时">{row.avgDurationMs != null ? durationMs(row.avgDurationMs) : "—"}</td>
                        <td data-label="累计耗时">
                          <div>
                            <div>{row.timedCount > 0 ? durationMs(row.totalDurationMs) : "—"}</div>
                            {row.timedCount < row.completedCount && (
                              <small>{row.timedCount.toLocaleString()} / {row.completedCount.toLocaleString()} 项计时</small>
                            )}
                          </div>
                        </td>
                        <td data-label="最近完成"><small className="leaderboard-time">{formatDateTime(row.lastCompletedAt)}</small></td>
                        <td className="vl-resp-actions" data-label="">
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
        footer={selectedUser && taskData && taskData.totalSize > PAGE_SIZE ? (
          <PaginationBar
            page={taskPage}
            totalPages={Math.max(1, Math.ceil(taskData.totalSize / PAGE_SIZE))}
            total={taskData.totalSize}
            unit="项"
            disabled={taskLoading}
            onPageChange={setTaskPage}
            style={{ width: "100%", marginTop: 0 }}
          />
        ) : undefined}
      >
        {selectedUser && (
          <div className="vl-modal-body">
            <p className="leaderboard-modal-sub">
              {effectiveScope === "all" ? "全平台范围" : `项目 ${data?.projectId || selectedProject}`}
              {" · "}共 {(taskData?.totalSize ?? selectedUser.completedCount).toLocaleString()} 项已完成卡片
            </p>
            {taskError && <p className="vl-error" role="alert">{taskError}</p>}
            {taskLoading ? (
              <p className="muted">正在分页加载第 {taskPage} 页任务明细…</p>
            ) : taskData && taskData.list.length > 0 ? (
              <div className="leaderboard-table-wrap vl-resp-table-wrap">
                <table className="leaderboard-table leaderboard-modal-table vl-resp-table">
                  <thead>
                    <tr>
                      {effectiveScope === "all" && <th style={{ width: 148 }}>项目</th>}
                      <th style={{ width: "26%" }}>卡片</th>
                      <th>标题</th>
                      <th style={{ width: 64 }}>类型</th>
                      <th style={{ width: 118 }}>耗时</th>
                      <th style={{ width: 124 }}>完成时间</th>
                    </tr>
                  </thead>
                  <tbody>
                    {taskData.list.map(item => {
                      const completedMs = item.completedAt ? Date.parse(item.completedAt) : NaN;
                      const completedCompact = Number.isFinite(completedMs)
                        ? clockTime(Math.floor(completedMs / 1000), true)
                        : formatDateTime(item.completedAt);
                      return (
                      <tr key={`${item.projectId}:${item.cardCode}`}>
                        {effectiveScope === "all" && (
                          <td data-label="项目">
                            <span className="leaderboard-proj-pill" title={item.projectId}>{item.projectId}</span>
                          </td>
                        )}
                        <td className="vl-resp-primary" data-label="卡片" title={item.cardCode}>
                          <button
                            type="button"
                            className="leaderboard-card-link"
                            title={item.cardCode}
                            onClick={() => {
                              setSelectedUser(null);
                              onSelect(item.cardCode, item.projectId);
                            }}
                          ><code>{middleTruncate(item.cardCode, 28)}</code></button>
                        </td>
                        <td data-label="标题" title={item.title}><span className="leaderboard-title-clamp">{item.title}</span></td>
                        <td data-label="类型"><span className="leaderboard-kind-tag">{CARD_KIND_LABELS[item.kind] || item.kind}</span></td>
                        <td data-label="耗时" style={{ whiteSpace: "nowrap" }}>{item.durationMs != null ? durationMs(item.durationMs) : "—"}</td>
                        <td data-label="完成时间">
                          <small className="leaderboard-time" title={formatDateTime(item.completedAt)}>{completedCompact}</small>
                        </td>
                      </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            ) : (
              !taskError && <p className="muted">该范围下暂无可展示的已完成卡片。</p>
            )}
          </div>
        )}
      </Modal>
    </section>
  );
}
