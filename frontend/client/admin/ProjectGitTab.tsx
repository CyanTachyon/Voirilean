import { useEffect, useState, type FormEvent } from "react";
import { Eye, EyeOff, Pencil, RefreshCw, Save, X } from "lucide-react";
import { apiFetch } from "../api";
import { errorMessage, formatDateTime, maskEmail } from "../format";
import { VlCheckbox } from "../FormControls";
import { useAbortableLoader } from "../hooks";
import type { GitRemoteConfig, ProjectGitConfig, ProjectGitView, ProjectSummary } from "../schema";

export const DEFAULT_GIT_CONFIG: ProjectGitConfig = {
  enabled: false, branch: "main", systemUserName: "Voirilean", systemUserEmail: "voirilean@localhost", remotes: [],
};

export const cleanGitConfig = (c: ProjectGitConfig): ProjectGitConfig => ({
  enabled: c.enabled,
  branch: c.branch.trim() || "main",
  systemUserName: c.systemUserName.trim() || "Voirilean",
  systemUserEmail: c.systemUserEmail.trim() || "voirilean@localhost",
  remotes: c.remotes.filter(r => r.name.trim() || r.url.trim()).map(r => ({
    name: r.name.trim(), url: r.url.trim(), branch: r.branch?.trim() || null, username: r.username.trim() || "git",
    token: r.token?.trim() || null, clearToken: Boolean(r.clearToken), forcePush: r.forcePush, enabled: r.enabled,
  })),
});

const hydrateConfig = (c: ProjectGitConfig): ProjectGitConfig => ({
  ...c,
  remotes: (c.remotes || []).map(r => ({ ...r, branch: r.branch ?? "", token: "", clearToken: false })),
});

export function GitConfigFields({ config, onChange }: {
  config: ProjectGitConfig;
  onChange: (next: ProjectGitConfig) => void;
}) {
  const patchRemote = (idx: number, patch: Partial<GitRemoteConfig>) =>
    onChange({ ...config, remotes: config.remotes.map((r, i) => (i === idx ? { ...r, ...patch } : r)) });

  return (
    <div className="vl-dep-box">
      <div className="vl-dep-head">
        <div>
          <strong>Git 单向同步仓库</strong>
          <p className="vl-dep-hint">主线每次变更立即本地 commit，后台异步推送至多个 HTTPS Remote（保留 <code>lakefile.toml</code>，排除 <code>.voirilean-deps/</code> 目录）。</p>
        </div>
        <VlCheckbox checked={config.enabled} onChange={enabled => onChange({ ...config, enabled })} label="启用 Git 同步" />
      </div>

      {config.enabled && (
        <>
          <div className="vl-stat-row">
            <label><span>默认分支</span><input required value={config.branch} onChange={e => onChange({ ...config, branch: e.target.value })} placeholder="main" /></label>
            <label><span>系统提交用户名</span><input required value={config.systemUserName} onChange={e => onChange({ ...config, systemUserName: e.target.value })} placeholder="Voirilean" /></label>
            <label><span>系统提交邮箱</span><input required value={config.systemUserEmail} onChange={e => onChange({ ...config, systemUserEmail: e.target.value })} placeholder="voirilean@localhost" /></label>
          </div>

          <div className="vl-dep-head">
            <span className="muted" style={{ fontSize: 12.5 }}>远端仓库（Remote，可选配置多个，仅允许 <code>https://</code>）</span>
            <button type="button" className="vl-btn sm" onClick={() => onChange({
              ...config,
              remotes: [...config.remotes, { name: config.remotes.length === 0 ? "origin" : `mirror-${config.remotes.length + 1}`, url: "", branch: "", username: "git", token: "", hasToken: false, clearToken: false, forcePush: false, enabled: true }],
            })}>+ 添加 Remote</button>
          </div>

          {config.remotes.length > 0 && (
            <div className="vl-ext-dep-list">
              {config.remotes.map((r, idx) => (
                <div key={idx} className="vl-ext-dep-list" style={{ padding: "10px 12px", borderRadius: 12, border: "1px solid var(--border)", background: "var(--surface-2)" }}>
                  <div className="vl-ext-dep-row" style={{ padding: 0, border: "none", background: "transparent" }}>
                    <label><span>名称</span><input required value={r.name} onChange={e => patchRemote(idx, { name: e.target.value })} placeholder="origin" /></label>
                    <label><span>HTTPS URL</span><input required value={r.url} onChange={e => patchRemote(idx, { url: e.target.value })} placeholder="https://github.com/owner/repo.git" /></label>
                    <label><span>目标分支</span><input value={r.branch ?? ""} onChange={e => patchRemote(idx, { branch: e.target.value })} placeholder={`默认 ${config.branch || "main"}`} /></label>
                    <label><span>用户名</span><input value={r.username} onChange={e => patchRemote(idx, { username: e.target.value })} placeholder="git" /></label>
                    <button type="button" className="vl-btn sm danger" onClick={() => onChange({ ...config, remotes: config.remotes.filter((_, i) => i !== idx) })}>移除</button>
                  </div>
                  <div className="vl-dep-head">
                    <label style={{ flex: "1 1 220px" }}>
                      <span>访问令牌 (PAT / Token)</span>
                      <input type="password" value={r.token ?? ""} onChange={e => patchRemote(idx, { token: e.target.value, clearToken: false })}
                        placeholder={r.hasToken && !r.clearToken ? "已配置（留空保持不变）" : "留空表示无认证或输入新 Token"} />
                    </label>
                    {r.hasToken && !r.clearToken && (
                      <button type="button" className="vl-btn sm" onClick={() => patchRemote(idx, { token: "", clearToken: true })}>清除密钥</button>
                    )}
                    <VlCheckbox checked={r.forcePush} onChange={forcePush => patchRemote(idx, { forcePush })} label="强制推送 (--force)" />
                    <VlCheckbox checked={r.enabled} onChange={enabled => patchRemote(idx, { enabled })} label="启用" />
                  </div>
                </div>
              ))}
            </div>
          )}
        </>
      )}
    </div>
  );
}

export function ProjectGitTab({ project, readOnly, onMessage, onError }: {
  project: ProjectSummary; readOnly: boolean; onMessage: (msg: string) => void; onError: (msg: string) => void;
}) {
  const [view, setView] = useState<ProjectGitView | null>(null);
  const [config, setConfig] = useState<ProjectGitConfig>(DEFAULT_GIT_CONFIG);
  const [editing, setEditing] = useState(false);
  const [showEmail, setShowEmail] = useState(false);
  const [busyAction, setBusyAction] = useState<"save" | "sync" | null>(null);

  const { loading, load: loadGit } = useAbortableLoader(
    signal => apiFetch<ProjectGitView>(`/api/admin/projects/${encodeURIComponent(project.id)}/git`, { signal }),
    res => {
      setView(res);
      setConfig(hydrateConfig(res.config));
    },
    onError,
  );

  useEffect(() => {
    setEditing(false);
    if (!readOnly) void loadGit();
  }, [project.id, readOnly, loadGit]);

  if (readOnly) return <p className="muted">仅项目管理员或全局管理员可查看与配置项目 Git 同步仓库。</p>;
  if (loading && !view) return <p className="muted">正在加载 Git 同步配置…</p>;

  const setEditMode = (next: boolean) => {
    setConfig(hydrateConfig(view?.config ?? DEFAULT_GIT_CONFIG));
    onError("");
    setEditing(next);
  };

  const runGitAction = async (kind: "save" | "sync", work: () => Promise<string>) => {
    if (busyAction) return;
    setBusyAction(kind);
    onError("");
    try {
      onMessage(await work());
    } catch (err) {
      onError(errorMessage(err));
    } finally {
      setBusyAction(null);
    }
  };

  const handleSave = (e: FormEvent) => {
    e.preventDefault();
    void runGitAction("save", async () => {
      const updated = await apiFetch<ProjectGitView>(`/api/admin/projects/${encodeURIComponent(project.id)}/git`, {
        method: "PUT", body: JSON.stringify(cleanGitConfig(config)),
      });
      setView(updated);
      setConfig(hydrateConfig(updated.config));
      setEditing(false);
      return `已保存 ${project.id} 的 Git 同步配置`;
    });
  };

  const handleSync = () =>
    runGitAction("sync", async () => {
      const updated = await apiFetch<ProjectGitView>(`/api/admin/projects/${encodeURIComponent(project.id)}/git/sync`, { method: "POST" });
      setView(updated);
      return `已触发 ${project.id} 本地补提交与远端异步推送`;
    });

  const saving = busyAction === "save";
  const syncing = busyAction === "sync";

  const liveCfg = view?.config ?? DEFAULT_GIT_CONFIG;
  const st = view?.state;
  const enabled = liveCfg.enabled;

  return (
    <div className="vl-form">
      <div className="vl-dep-box">
        <div className="vl-dep-head">
          <div>
            <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
              <strong>同步状态</strong>
              <span className={`vl-badge ${enabled ? "tone-ok" : "tone-muted"}`}>{enabled ? "已启用" : "未启用"}</span>
              {editing && <span className="vl-badge tone-warn">编辑模式</span>}
            </div>
            <p className="vl-dep-hint">
              {enabled ? (
                <>主线 Rev #{project.headRevisionSeq} · 已提交 Rev #{st?.lastCommittedRevisionSeq ?? 0}
                  {st?.lastCommitSha && <> · HEAD <code>{st.lastCommitSha.slice(0, 8)}</code></>}
                  {st?.lastCommittedAt && <> · {formatDateTime(st.lastCommittedAt)}</>}</>
              ) : "当前未启用 Git 同步"}
            </p>
          </div>
          <div className="vl-drive-actions">
            {editing ? (
              <button type="button" className="vl-btn sm" onClick={() => setEditMode(false)} disabled={saving}><X size={13} /> 取消编辑</button>
            ) : (
              <>
                <button type="button" className="vl-btn sm" onClick={() => { void loadGit(); }} disabled={loading}><RefreshCw size={13} /> 刷新状态</button>
                <button type="button" className="vl-btn sm" onClick={() => { void handleSync(); }} disabled={syncing || !enabled}>{syncing ? "触发中…" : "立即同步推送"}</button>
                <button type="button" className="vl-btn sm primary" onClick={() => setEditMode(true)}><Pencil size={13} /> 编辑配置</button>
              </>
            )}
          </div>
        </div>
        {st?.lastCommitError && <p className="vl-error" role="alert">最近本地提交错误：{st.lastCommitError}</p>}
      </div>

      {editing ? (
        <form className="vl-form" onSubmit={handleSave}>
          <GitConfigFields config={config} onChange={setConfig} />
          <div className="vl-form-actions">
            <button type="button" className="vl-btn" onClick={() => setEditMode(false)} disabled={saving}><X size={14} /> 取消编辑</button>
            <button type="submit" className="vl-btn primary" disabled={saving}><Save size={14} /> {saving ? "保存中…" : "保存 Git 配置"}</button>
          </div>
        </form>
      ) : (
        <div className="vl-dep-box">
          <strong>Git 单向同步配置</strong>
          {!enabled ? (
            <p className="vl-dep-hint">当前未启用单向 Git 镜像同步。点击上方「编辑配置」可开启并设置默认分支与多 HTTPS Remote。</p>
          ) : (
            <>
              <div className="vl-project-meta">
                <span>默认分支：<code>{liveCfg.branch}</code></span>
                <span style={{ display: "inline-flex", alignItems: "center", gap: 5 }}>
                  系统提交者：<code>{liveCfg.systemUserName} &lt;{showEmail ? liveCfg.systemUserEmail : maskEmail(liveCfg.systemUserEmail)}&gt;</code>
                  {maskEmail(liveCfg.systemUserEmail) !== liveCfg.systemUserEmail && (
                    <button
                      type="button"
                      className="vl-link-btn"
                      style={{ display: "inline-flex", alignItems: "center" }}
                      title={showEmail ? "隐藏提交者邮箱" : "显示提交者邮箱"}
                      aria-label={showEmail ? "隐藏提交者邮箱" : "显示提交者邮箱"}
                      onClick={() => setShowEmail(v => !v)}
                    >
                      {showEmail ? <EyeOff size={12} /> : <Eye size={12} />}
                    </button>
                  )}
                </span>
                <span>同步范围：保留 <code>lakefile.toml</code>，排除 <code>.voirilean-deps/</code></span>
              </div>
              {liveCfg.remotes.length === 0 ? (
                <p className="vl-dep-hint">尚未配置远端仓库（仅维护本地 Git 镜像提交）。</p>
              ) : (
                <div className="vl-ext-dep-list">
                  {liveCfg.remotes.map((r, idx) => {
                    const rst = st?.remoteStates?.[r.name];
                    return (
                      <div key={idx} className="vl-ext-dep-list" style={{ padding: "10px 12px", borderRadius: 12, border: "1px solid var(--border)", background: "var(--surface-2)" }}>
                        <div className="vl-dep-head">
                          <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
                            <strong>{r.name}</strong>
                            <span className={`vl-badge ${r.enabled ? "tone-ok" : "tone-muted"}`}>{r.enabled ? "启用" : "已停用"}</span>
                            <span className={`vl-badge ${r.hasToken ? "tone-info" : "tone-muted"}`}>{r.hasToken ? "已配置密钥" : "无认证"}</span>
                            {r.forcePush && <span className="vl-badge tone-warn">强制推送 (--force)</span>}
                          </div>
                        </div>
                        <div className="vl-project-meta">
                          <span style={{ minWidth: 0, maxWidth: "100%" }}>
                            <code style={{ overflowWrap: "anywhere", wordBreak: "break-all" }}>{r.url}</code>
                          </span>
                          <span>目标分支：<code>{r.branch || liveCfg.branch}</code></span>
                          <span>用户名：<code>{r.username}</code></span>
                        </div>
                        <div className="vl-dep-hint">
                          {rst?.lastPushedCommitSha ? (
                            <span>最近推送：<code>{rst.lastPushedCommitSha.slice(0, 8)}</code>{rst.lastPushedAt ? ` · ${formatDateTime(rst.lastPushedAt)}` : ""}</span>
                          ) : (
                            <span>尚未成功推送</span>
                          )}
                          {rst?.lastError && (
                            <div className="vl-error" style={{ marginTop: 6 }}>
                              <div>
                                {/timed out/i.test(rst.lastError)
                                  ? "远端推送超时，请稍后点击上方「立即同步推送」重试。"
                                  : "远端推送失败，请检查网络连通性、远端地址或访问令牌权限后重试。"}
                              </div>
                              <details className="vl-git-err-details">
                                <summary>查看原始错误详情</summary>
                                <code style={{ display: "block", marginTop: 4, overflowWrap: "anywhere", wordBreak: "break-word" }}>
                                  {rst.lastError}
                                </code>
                              </details>
                            </div>
                          )}
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}
            </>
          )}
        </div>
      )}
    </div>
  );
}
