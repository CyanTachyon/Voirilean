import { useCallback, useEffect, useState } from "react";
import { Cpu, DownloadCloud, RefreshCw, Server, Trash2 } from "lucide-react";
import { apiFetch, type UserProfile, type WorkerNodeView } from "./api";

function formatBytes(v?: number | null) {
  if (!v || v <= 0) return "—";
  const units = ["B", "KiB", "MiB", "GiB", "TiB"];
  let n = v;
  let i = 0;
  while (n >= 1024 && i < units.length - 1) {
    n /= 1024;
    i++;
  }
  return `${n.toFixed(i ? 1 : 0)} ${units[i]}`;
}

export function WorkerManager({ user, projectId }: { user: UserProfile | null; projectId?: string }) {
  const [workers, setWorkers] = useState<WorkerNodeView[]>([]);
  const [scopeAll, setScopeAll] = useState(true);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [busyId, setBusyId] = useState<string | null>(null);

  const load = useCallback(async () => {
    if (!user) return;
    setLoading(true);
    setError("");
    try {
      const qs = new URLSearchParams();
      if (scopeAll) qs.set("scope", "all");
      if (projectId) qs.set("projectId", projectId);
      const data = await apiFetch<WorkerNodeView[]>(`/api/workers?${qs}`);
      setWorkers(data);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setLoading(false);
    }
  }, [user, scopeAll, projectId]);

  useEffect(() => {
    void load();
  }, [load]);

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
      const updated = await apiFetch<WorkerNodeView>(`/api/workers/${encodeURIComponent(worker.id)}/slots`, {
        method: "PATCH",
        body: JSON.stringify({ configuredSlots: nextSlots }),
      });
      setWorkers(prev => prev.map(w => (w.id === updated.id ? updated : w)));
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyId(null);
    }
  };

  const updateRoles = async (
    worker: WorkerNodeView,
    patch: { allowDiagnostic?: boolean; allowAcceptance?: boolean; preferRemoteForDiagnostic?: boolean; enabled?: boolean }
  ) => {
    setBusyId(worker.id);
    setError("");
    try {
      const updated = await apiFetch<WorkerNodeView>(`/api/workers/${encodeURIComponent(worker.id)}/roles`, {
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
        body: JSON.stringify({ projectId: projectId || null }),
      });
      setNotice(`已向节点 ${worker.nodeName} 下发工具链预热指令`);
      await load();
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
          <p>支持中央自动按需下发与隔离多版本 Lean 工具链（readyLocks / preparingLocks / failedLocks）。</p>
        </div>
        <div className="vl-panel-actions">
          <label className="vl-checkbox">
            <input type="checkbox" checked={scopeAll} onChange={e => setScopeAll(e.target.checked)} />
            <span>显示全部节点</span>
          </label>
          <button type="button" onClick={() => void load()} disabled={loading}>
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
            for (const sha of w.readyLocks || []) {
              const ver = w.lockVersions?.[sha] || sha.slice(0, 10);
              const arr = groupedMap.get(ver) || [];
              arr.push(sha);
              groupedMap.set(ver, arr);
            }
            const readyToolchains = Array.from(groupedMap.entries()).map(([version, locks]) => ({ version, locks }));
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
                    {projectId ? (w.runtimeMatched ? " · 当前项目就绪" : " · 缺少当前项目工具链") : ""}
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
                <span>就绪工具链: {readyToolchains.length}</span>
                {(w.preparingLocks?.length ?? 0) > 0 && <span>预热中: {w.preparingLocks?.length}</span>}
              </div>

              {(readyToolchains.length || (w.failedLocks && Object.keys(w.failedLocks).length)) ? (
                <div className="vl-campaign-meta">
                  {readyToolchains.map(({ version, locks }) => (
                    <span
                      className="vl-badge"
                      key={version}
                      title={`依赖锁: ${locks.map(s => s.slice(0, 12)).join(", ")}`}
                    >
                      ✓ {version}{locks.length > 1 ? ` · ${locks.length} 锁` : ""}
                    </span>
                  ))}
                  {w.failedLocks && Object.entries(w.failedLocks).map(([sha, reason]) => (
                    <span className="vl-error" key={sha} title={reason}>
                      ✗ {sha.slice(0, 8)}: {reason.slice(0, 48)}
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
                    value={w.configuredSlots}
                    disabled={!w.canEditSlots || busyId === w.id}
                    onChange={e => {
                      const val = Number(e.target.value);
                      if (Number.isInteger(val) && val >= 1 && val <= w.hardwareMaxSlots) {
                        void updateSlots(w, val);
                      }
                    }}
                  />
                </label>

                <div className="vl-role-toggles">
                  <label className="vl-checkbox">
                    <input type="checkbox" checked={w.allowDiagnostic} disabled={!w.canEditRoles || busyId === w.id} onChange={e => void updateRoles(w, { allowDiagnostic: e.target.checked })} />
                    <span>负责诊断</span>
                  </label>
                  <label className="vl-checkbox">
                    <input type="checkbox" checked={w.allowAcceptance} disabled={!w.canEditRoles || busyId === w.id} onChange={e => void updateRoles(w, { allowAcceptance: e.target.checked })} />
                    <span>负责中央验收</span>
                  </label>
                  <label className="vl-checkbox">
                    <input type="checkbox" checked={w.enabled} disabled={!w.canEditRoles || busyId === w.id} onChange={e => void updateRoles(w, { enabled: e.target.checked })} />
                    <span>启用调度</span>
                  </label>
                  {w.isBuiltinCentral && (
                    <label className="vl-checkbox" title="当存在空闲远程诊断节点时优先把普通诊断派给远程节点，保留中央算力用于正式验收或兜底">
                      <input
                        type="checkbox"
                        checked={w.preferRemoteForDiagnostic ?? true}
                        disabled={!w.canEditRoles || busyId === w.id}
                        onChange={e => void updateRoles(w, { preferRemoteForDiagnostic: e.target.checked })}
                      />
                      <span>普通诊断优先远程</span>
                    </label>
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
