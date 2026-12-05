import { useCallback, useEffect, useRef, useState } from "react";
import { Cpu, DownloadCloud, RefreshCw, Server, Trash2 } from "lucide-react";
import { apiFetch } from "./api";
import { formatBytes } from "./format";
import { VlCheckbox, VlSelect } from "./FormControls";
import type { ProjectSummary, UserProfile, WorkerNodeView } from "./schema";
import { useSseEvents } from "./useSseEvents";

const WORKER_EVENTS = ["workers_changed"] as const;

export function WorkerManager({
  user,
  projects = [],
  authVersion = 0,
}: {
  user: UserProfile | null;
  projects?: ProjectSummary[];
  authVersion?: number;
}) {
  const [workers, setWorkers] = useState<WorkerNodeView[]>([]);
  const [selectedProjectId, setSelectedProjectId] = useState<string>("");
  const [scopeAll, setScopeAll] = useState(true);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [busyId, setBusyId] = useState<string | null>(null);
  const [slotDrafts, setSlotDrafts] = useState<Record<string, string>>({});
  const focusedSlotWorkerId = useRef<string | null>(null);

  const load = useCallback(async (signal: AbortSignal) => {
    if (!user) return;
    setLoading(true);
    setError("");
    try {
      const qs = new URLSearchParams();
      qs.set("scope", scopeAll ? "all" : "mine");
      if (selectedProjectId) qs.set("projectId", selectedProjectId);
      const data = await apiFetch<WorkerNodeView[]>(`/api/workers?${qs}`, { signal });
      if (signal.aborted) return;
      setWorkers(data);
      // Preserve in-progress user draft for whichever slot input is currently focused.
      setSlotDrafts(prev => {
        const next: Record<string, string> = {};
        for (const w of data) {
          next[w.id] = focusedSlotWorkerId.current === w.id && prev[w.id] !== undefined
            ? prev[w.id]
            : String(w.configuredSlots);
        }
        return next;
      });
    } catch (err) {
      if (signal.aborted || (err instanceof DOMException && err.name === "AbortError")) return;
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      if (!signal.aborted) setLoading(false);
    }
  }, [user, scopeAll, selectedProjectId]);

  const { refresh } = useSseEvents({
    enabled: !!user,
    events: WORKER_EVENTS,
    authVersion,
    pollMs: 0,
    onRefresh: load,
  });

  const filterKey = `${scopeAll}:${selectedProjectId}`;
  const prevFilterKeyRef = useRef(filterKey);
  useEffect(() => {
    if (prevFilterKeyRef.current !== filterKey) {
      prevFilterKeyRef.current = filterKey;
      if (user) void refresh(true);
    }
  }, [user, filterKey, refresh]);

  if (!user) {
    return (
      <section className="vl-panel">
        <h2>计算节点管理</h2>
        <p className="muted">请先登录后查看或修改属于自己的从属服务器槽位数与工具链状态。</p>
      </section>
    );
  }

  const updateSlots = async (worker: WorkerNodeView, nextSlots: number) => {
    setBusyId(worker.id);
    setError("");
    try {
      const qs = selectedProjectId ? `?projectId=${encodeURIComponent(selectedProjectId)}` : "";
      const updated = await apiFetch<WorkerNodeView>(`/api/workers/${encodeURIComponent(worker.id)}/slots${qs}`, {
        method: "PATCH",
        body: JSON.stringify({ configuredSlots: nextSlots }),
      });
      setWorkers(prev => prev.map(w => (w.id === updated.id ? updated : w)));
      setSlotDrafts(prev => ({ ...prev, [updated.id]: String(updated.configuredSlots) }));
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
      setSlotDrafts(prev => ({ ...prev, [worker.id]: String(worker.configuredSlots) }));
    } finally {
      setBusyId(null);
    }
  };

  const commitSlotDraft = (worker: WorkerNodeView) => {
    focusedSlotWorkerId.current = null;
    const raw = (slotDrafts[worker.id] ?? String(worker.configuredSlots)).trim();
    const val = Number(raw);
    if (!raw || !Number.isInteger(val) || val < 1 || val > worker.hardwareMaxSlots) {
      setSlotDrafts(prev => ({ ...prev, [worker.id]: String(worker.configuredSlots) }));
      return;
    }
    if (val !== worker.configuredSlots) {
      void updateSlots(worker, val);
    }
  };

  const updateRoles = async (
    worker: WorkerNodeView,
    patch: { allowDiagnostic?: boolean; allowAcceptance?: boolean; preferRemoteForDiagnostic?: boolean; enabled?: boolean }
  ) => {
    setBusyId(worker.id);
    setError("");
    try {
      const qs = selectedProjectId ? `?projectId=${encodeURIComponent(selectedProjectId)}` : "";
      const updated = await apiFetch<WorkerNodeView>(`/api/workers/${encodeURIComponent(worker.id)}/roles${qs}`, {
        method: "PATCH",
        body: JSON.stringify(patch),
      });
      setWorkers(prev => prev.map(w => (w.id === updated.id ? updated : w)));
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyId(null);
    }
  };

  const provisionWorker = async (worker: WorkerNodeView) => {
    setBusyId(worker.id);
    setError("");
    setNotice("");
    try {
      await apiFetch(`/api/workers/${encodeURIComponent(worker.id)}/provision`, {
        method: "POST",
        body: JSON.stringify({ projectId: selectedProjectId || null }),
      });
      setNotice(`已向节点 ${worker.nodeName} 下发工具链预热指令`);
      await refresh(true);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyId(null);
    }
  };

  const removeWorker = async (worker: WorkerNodeView) => {
    setBusyId(worker.id);
    setError("");
    try {
      await apiFetch(`/api/workers/${encodeURIComponent(worker.id)}`, { method: "DELETE" });
      setWorkers(prev => prev.filter(w => w.id !== worker.id));
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section className="vl-panel" aria-label="从属计算节点管理">
      <div className="vl-panel-head">
        <div>
          <div className="eyebrow">WORKER FLEET · WEBSOCKET · MULTI-TOOLCHAIN</div>
          <h1>从属计算节点</h1>
          <p>支持按项目自动预热与隔离多版本 Lean 工具链及依赖环境。</p>
        </div>
        <div className="vl-panel-actions">
          {projects.length > 0 && (
            <VlSelect
              size="sm"
              ariaLabel="选择检查目标项目"
              value={selectedProjectId}
              options={[
                { value: "", label: "全部项目" },
                ...projects.map(p => ({ value: p.id, label: `${p.slug} · ${p.title}` })),
              ]}
              onChange={setSelectedProjectId}
            />
          )}
          <VlCheckbox checked={scopeAll} onChange={setScopeAll} label="显示全部节点" />
          <button type="button" onClick={() => void refresh(true)} disabled={loading}>
            <RefreshCw size={14} /> 刷新
          </button>
        </div>
      </div>

      {error && <p className="vl-error" role="alert">{error}</p>}
      {notice && <p className="vl-success" role="status">{notice}</p>}

      {workers.length === 0 ? (
        <p className="muted">{loading ? "正在加载节点列表…" : "暂无已注册从属节点。"}</p>
      ) : (
        <div className="vl-worker-grid">
          {workers.map(w => {
            const groupedMap = new Map<string, string[]>();
            for (const envHash of w.readyEnvs || []) {
              const ver = w.envVersions?.[envHash] || envHash.slice(0, 10);
              const arr = groupedMap.get(ver) || [];
              arr.push(envHash);
              groupedMap.set(ver, arr);
            }
            const readyToolchains = Array.from(groupedMap.entries()).map(([version, envs]) => ({ version, envs }));
            return (
              <article className={`vl-worker-card ${w.online ? "online" : "offline"}`} key={w.id}>
                <div className="vl-worker-top">
                  <div>
                    <div className="vl-worker-title">
                      <Server size={16} />
                      <strong>{w.label}</strong>
                      <code>{w.nodeName}</code>
                      {w.isBuiltinCentral && <span className="vl-badge">系统内置</span>}
                    </div>
                    <small className="muted">
                      所有者：{w.ownerUsername} · {w.online ? "在线" : "离线"} · {w.enabled ? "已启用" : "已停用"}
                      {selectedProjectId ? (w.runtimeMatched ? " · 所选项目就绪" : " · 缺少所选项目工具链") : ""}
                    </small>
                  </div>
                  {!w.online && !w.isBuiltinCentral && w.canEditSlots && (
                    <button type="button" className="icon-button" title="删除离线节点" disabled={busyId === w.id} onClick={() => void removeWorker(w)}>
                      <Trash2 size={14} />
                    </button>
                  )}
                </div>

                <div className="vl-worker-specs">
                  <span><Cpu size={13} /> {w.cpuCores ?? "—"} 核</span>
                  <span>内存 {formatBytes(w.memoryTotalBytes)}</span>
                  <span>磁盘 {formatBytes(w.diskTotalBytes)}</span>
                  <span>就绪环境: {readyToolchains.length}</span>
                  {(w.preparingEnvs?.length ?? 0) > 0 && <span>预热中: {w.preparingEnvs?.length}</span>}
                </div>

                {(readyToolchains.length || (w.failedEnvs && Object.keys(w.failedEnvs).length)) ? (
                  <div className="vl-project-meta">
                    {readyToolchains.map(({ version, envs }) => (
                      <span
                        className="vl-badge"
                        key={version}
                        title={`已就绪环境数: ${envs.length}`}
                      >
                        ✓ {version}{envs.length > 1 ? ` · ${envs.length} 套环境` : ""}
                      </span>
                    ))}
                    {w.failedEnvs && Object.entries(w.failedEnvs).map(([envHash, reason]) => (
                      <span className="vl-error" key={envHash} title={reason}>
                        ✗ {w.envVersions?.[envHash] || envHash.slice(0, 8)}: {reason.slice(0, 48)}
                      </span>
                    ))}
                  </div>
                ) : null}

                <div className="vl-worker-controls">
                  <label className="vl-slot-control">
                    <span>槽位数（当前占用 {w.busySlots} / 上限 {w.hardwareMaxSlots}）</span>
                    <input
                      type="number"
                      min={1}
                      max={w.hardwareMaxSlots}
                      value={slotDrafts[w.id] ?? String(w.configuredSlots)}
                      disabled={!w.canEditSlots || busyId === w.id}
                      onFocus={() => { focusedSlotWorkerId.current = w.id; }}
                      onChange={e => setSlotDrafts(prev => ({ ...prev, [w.id]: e.target.value }))}
                      onBlur={() => commitSlotDraft(w)}
                      onKeyDown={e => {
                        if (e.key === "Enter") {
                          e.currentTarget.blur();
                        }
                      }}
                    />
                  </label>

                  <div className="vl-role-toggles">
                    <VlCheckbox
                      checked={w.allowDiagnostic}
                      disabled={!w.canEditRoles || busyId === w.id}
                      onChange={v => void updateRoles(w, { allowDiagnostic: v })}
                      label="负责诊断"
                    />
                    <VlCheckbox
                      checked={w.allowAcceptance}
                      disabled={!w.canEditRoles || busyId === w.id}
                      onChange={v => void updateRoles(w, { allowAcceptance: v })}
                      label="负责正式验收"
                    />
                    <VlCheckbox
                      checked={w.enabled}
                      disabled={!w.canEditRoles || busyId === w.id}
                      onChange={v => void updateRoles(w, { enabled: v })}
                      label="启用调度"
                    />
                    {w.isBuiltinCentral && (
                      <VlCheckbox
                        checked={w.preferRemoteForDiagnostic ?? true}
                        disabled={!w.canEditRoles || busyId === w.id}
                        onChange={v => void updateRoles(w, { preferRemoteForDiagnostic: v })}
                        title="当存在空闲远程诊断节点时优先把普通诊断派给远程节点，保留中央算力用于正式验收或兜底"
                        label="普通诊断优先远程"
                      />
                    )}
                  </div>

                  {w.online && w.canEditSlots && (
                    <div className="vl-worker-actions">
                      <button type="button" className="vl-btn" disabled={busyId === w.id} onClick={() => void provisionWorker(w)}>
                        <DownloadCloud size={13} />
                        <span>{busyId === w.id ? "下发中…" : "下发工具链"}</span>
                      </button>
                    </div>
                  )}
                </div>
              </article>
            );
          })}
        </div>
      )}
    </section>
  );
}
