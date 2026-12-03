import { useCallback, useEffect, useState } from "react";
import { Cpu, RefreshCw, Server, Trash2 } from "lucide-react";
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

export function WorkerManager({ user }: { user: UserProfile | null }) {
  const [workers, setWorkers] = useState<WorkerNodeView[]>([]);
  const [scopeAll, setScopeAll] = useState(true);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [busyId, setBusyId] = useState<string | null>(null);

  const load = useCallback(async () => {
    if (!user) return;
    setLoading(true);
    setError("");
    try {
      const data = await apiFetch<WorkerNodeView[]>(`/api/workers${scopeAll ? "?scope=all" : ""}`);
      setWorkers(data);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setLoading(false);
    }
  }, [user, scopeAll]);

  useEffect(() => {
    void load();
  }, [load]);

  if (!user) {
    return (
      <section className="vl-panel">
        <h2>计算节点管理</h2>
        <p className="muted">请先登录后查看或修改属于自己的从属服务器槽位数。</p>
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
    patch: { allowDiagnostic?: boolean; allowAcceptance?: boolean; enabled?: boolean }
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
          <div className="eyebrow">WORKER FLEET · WEBSOCKET</div>
          <h1>从属计算节点</h1>
          <p>用户可修改自己名下节点的并发槽位数；管理员可调整全部节点的槽位数与诊断/中央验收角色。</p>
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

      {workers.length === 0 ? (
        <p className="muted">{loading ? "正在加载节点列表…" : "暂无已注册从属节点。使用 worker 模式启动后通过 WebSocket 自动接入。"}</p>
      ) : (
        <div className="vl-worker-grid">
          {workers.map(w => (
            <article className={`vl-worker-card ${w.online ? "online" : "offline"}`} key={w.id}>
              <div className="vl-worker-top">
                <div>
                  <div className="vl-worker-title">
                    <Server size={16} />
                    <strong>{w.label}</strong>
                    <code>{w.nodeName}</code>
                  </div>
                  <small className="muted">
                    所有者：{w.ownerUsername} · {w.online ? "在线" : "离线"} · {w.enabled ? "已启用" : "已停用"}
                    {!w.runtimeMatched && " · 工具链不一致"}
                  </small>
                </div>
                {!w.online && w.canEditSlots && (
                  <button type="button" className="icon-button" title="删除离线节点" disabled={busyId === w.id} onClick={() => void removeWorker(w)}>
                    <Trash2 size={14} />
                  </button>
                )}
              </div>

              <div className="vl-worker-specs">
                <span><Cpu size={13} /> {w.cpuCores ?? "—"} 核</span>
                <span>内存 {formatBytes(w.memoryTotalBytes)}</span>
                <span>磁盘 {formatBytes(w.diskTotalBytes)}</span>
                <span>{w.sandboxed ? "cgroup 隔离" : "子进程模式"}</span>
              </div>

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
                    <input
                      type="checkbox"
                      checked={w.allowDiagnostic}
                      disabled={!w.canEditRoles || busyId === w.id}
                      onChange={e => void updateRoles(w, { allowDiagnostic: e.target.checked })}
                    />
                    <span>负责诊断</span>
                  </label>
                  <label className="vl-checkbox">
                    <input
                      type="checkbox"
                      checked={w.allowAcceptance}
                      disabled={!w.canEditRoles || busyId === w.id}
                      onChange={e => void updateRoles(w, { allowAcceptance: e.target.checked })}
                    />
                    <span>负责中央验收</span>
                  </label>
                  <label className="vl-checkbox">
                    <input
                      type="checkbox"
                      checked={w.enabled}
                      disabled={!w.canEditRoles || busyId === w.id}
                      onChange={e => void updateRoles(w, { enabled: e.target.checked })}
                    />
                    <span>启用调度</span>
                  </label>
                </div>
              </div>
            </article>
          ))}
        </div>
      )}
    </section>
  );
}
