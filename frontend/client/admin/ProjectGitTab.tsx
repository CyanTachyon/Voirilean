import { useEffect, useState, type FormEvent } from "react";
import { Eye, EyeOff, Pencil, RefreshCw, Save, X } from "lucide-react";
import { apiFetch } from "../api";
import { formatDateTime, maskEmail } from "../format";
import { VlCheckbox } from "../FormControls";
import { useAbortableLoader, useKeyedAction } from "../hooks";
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
    <div className="gov-form-sec">
      <div className="gov-form-head">
        <div>
          <strong>Git 单向同步仓库</strong>
          <p className="gov-sec-sub">主线每次变更立即本地 commit，后台异步推送至多个 HTTPS Remote（保留 <code>lakefile.toml</code>，排除 <code>.voirilean-deps/</code> 目录）。</p>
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

          <div className="gov-form-head">
            <span className="muted" style={{ fontSize: 12 }}>远端仓库（Remote，可选配置多个，仅允许 <code>https://</code>）</span>
            <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => onChange({
              ...config,
              remotes: [...config.remotes, { name: config.remotes.length === 0 ? "origin" : `mirror-${config.remotes.length + 1}`, url: "", branch: "", username: "git", token: "", hasToken: false, clearToken: false, forcePush: false, enabled: true }],
            })}>+ 添加 Remote</button>
          </div>

          {config.remotes.length > 0 && (
            <div className="gov-ext-list">
              {config.remotes.map((r, idx) => (
                <div key={idx} className="gov-ext-item">
                  <div className="gov-ext-row">
                    <label><span>名称</span><input required value={r.name} onChange={e => patchRemote(idx, { name: e.target.value })} placeholder="origin" /></label>
                    <label><span>HTTPS URL</span><input required value={r.url} onChange={e => patchRemote(idx, { url: e.target.value })} placeholder="https://github.com/owner/repo.git" /></label>
                    <label><span>目标分支</span><input value={r.branch ?? ""} onChange={e => patchRemote(idx, { branch: e.target.value })} placeholder={`默认 ${config.branch || "main"}`} /></label>
                    <label><span>用户名</span><input value={r.username} onChange={e => patchRemote(idx, { username: e.target.value })} placeholder="git" /></label>
                    <button type="button" className="vlm-btn is-danger vlm-btn-sm" onClick={() => onChange({ ...config, remotes: config.remotes.filter((_, i) => i !== idx) })}>移除</button>
                  </div>
                  <div className="gov-form-head">
                    <label style={{ flex: "1 1 220px" }}>
                      <span>访问令牌 (PAT / Token)</span>
                      <input type="password" value={r.token ?? ""} onChange={e => patchRemote(idx, { token: e.target.value, clearToken: false })}
                        placeholder={r.hasToken && !r.clearToken ? "已配置（留空保持不变）" : "留空表示无认证或输入新 Token"} />
                    </label>
                    {r.hasToken && !r.clearToken && (
                      <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => patchRemote(idx, { token: "", clearToken: true })}>清除密钥</button>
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
  const { busyKey: busyAction, run: runGit } = useKeyedAction();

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

  const handleSave = (e: FormEvent) => {
    e.preventDefault();
    void runGit("save", async () => {
      const updated = await apiFetch<ProjectGitView>(`/api/admin/projects/${encodeURIComponent(project.id)}/git`, {
        method: "PUT", body: JSON.stringify(cleanGitConfig(config)),
      });
      setView(updated);
      setConfig(hydrateConfig(updated.config));
      setEditing(false);
      return `已保存 ${project.id} 的 Git 同步配置`;
    }, { onSuccess: onMessage, onError });
  };

  const handleSync = () =>
    runGit("sync", async () => {
      const updated = await apiFetch<ProjectGitView>(`/api/admin/projects/${encodeURIComponent(project.id)}/git/sync`, { method: "POST" });
      setView(updated);
      return `已触发 ${project.id} 本地补提交与远端异步推送`;
    }, { onSuccess: onMessage, onError });

  const saving = busyAction === "save";
  const syncing = busyAction === "sync";

  const liveCfg = view?.config ?? DEFAULT_GIT_CONFIG;
  const st = view?.state;
  const enabled = liveCfg.enabled;

  return (
    <div className="vlm-stack" style={{ gap: 0 }}>
      <div className="gov-sec">
        <div className="gov-sec-head">
          <div>
            <div className="vlm-row-wrap vlm-gap-sm">
              <strong style={{ color: "var(--vl-m-ink)" }}>同步状态</strong>
              <span className={`vlm-stamp ${enabled ? "vlm-tone-jade" : "vlm-tone-muted"}`}>{enabled ? "已启用" : "未启用"}</span>
              {editing && <span className="vlm-stamp vlm-tone-ochre">编辑模式</span>}
            </div>
            <p className="gov-sec-sub">
              {enabled ? (
                <>主线 Rev #{project.headRevisionSeq} · 已提交 Rev #{st?.lastCommittedRevisionSeq ?? 0}
                  {st?.lastCommitSha && <> · HEAD <code>{st.lastCommitSha.slice(0, 8)}</code></>}
                  {st?.lastCommittedAt && <> · {formatDateTime(st.lastCommittedAt)}</>}</>
              ) : "当前未启用 Git 同步"}
            </p>
          </div>
          <div className="gov-actions">
            {editing ? (
              <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => setEditMode(false)} disabled={saving}><X size={13} /> 取消编辑</button>
            ) : (
              <>
                <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => { void loadGit(); }} disabled={loading}><RefreshCw size={13} /> 刷新状态</button>
                <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => { void handleSync(); }} disabled={syncing || !enabled}>{syncing ? "触发中…" : "立即同步推送"}</button>
                <button type="button" className="vlm-btn vlm-btn-cta vlm-btn-sm" onClick={() => setEditMode(true)}><Pencil size={13} /> 编辑配置</button>
              </>
            )}
          </div>
        </div>
        {st?.lastCommitError && <p className="vl-error" role="alert">最近本地提交错误：{st.lastCommitError}</p>}
      </div>

      {editing ? (
        <form className="vl-form" style={{ paddingTop: 12 }} onSubmit={handleSave}>
          <GitConfigFields config={config} onChange={setConfig} />
          <div className="vl-form-actions">
            <button type="button" className="vlm-btn" onClick={() => setEditMode(false)} disabled={saving}><X size={14} /> 取消编辑</button>
            <button type="submit" className="vlm-btn vlm-btn-cta" disabled={saving}><Save size={14} /> {saving ? "保存中…" : "保存 Git 配置"}</button>
          </div>
        </form>
      ) : (
        <div className="gov-sec">
          <h3 className="gov-sec-title">Git 单向同步配置</h3>
          {!enabled ? (
            <p className="gov-sec-sub" style={{ margin: 0 }}>当前未启用单向 Git 镜像同步。点击上方「编辑配置」可开启并设置默认分支与多 HTTPS Remote。</p>
          ) : (
            <>
              <div className="gov-meta-row">
                <span>默认分支：<code>{liveCfg.branch}</code></span>
                <span className="vlm-row vlm-gap-xs">
                  系统提交者：<code>{liveCfg.systemUserName} &lt;{showEmail ? liveCfg.systemUserEmail : maskEmail(liveCfg.systemUserEmail)}&gt;</code>
                  {maskEmail(liveCfg.systemUserEmail) !== liveCfg.systemUserEmail && (
                    <button
                      type="button"
                      className="vl-link-btn"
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
                <p className="gov-sec-sub" style={{ margin: 0 }}>尚未配置远端仓库（仅维护本地 Git 镜像提交）。</p>
              ) : (
                <div className="gov-list">
                  {liveCfg.remotes.map((r, idx) => {
                    const rst = st?.remoteStates?.[r.name];
                    return (
                      <div key={idx} className="gov-list-row" style={{ flexDirection: "column", alignItems: "stretch" }}>
                        <div className="vlm-row-wrap vlm-gap-sm">
                          <strong>{r.name}</strong>
                          <span className={`vlm-stamp ${r.enabled ? "vlm-tone-jade" : "vlm-tone-muted"}`}>{r.enabled ? "启用" : "已停用"}</span>
                          <span className={`vlm-stamp ${r.hasToken ? "vlm-tone-celadon" : "vlm-tone-muted"}`}>{r.hasToken ? "已配置密钥" : "无认证"}</span>
                          {r.forcePush && <span className="vlm-stamp vlm-tone-ochre">强制推送 (--force)</span>}
                        </div>
                        <div className="gov-meta-row">
                          <span style={{ minWidth: 0, maxWidth: "100%" }}>
                            <code style={{ overflowWrap: "anywhere", wordBreak: "break-all" }}>{r.url}</code>
                          </span>
                          <span>目标分支：<code>{r.branch || liveCfg.branch}</code></span>
                          <span>用户名：<code>{r.username}</code></span>
                        </div>
                        <div className="gov-sec-sub" style={{ margin: 0 }}>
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
