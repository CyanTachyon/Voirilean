import { useEffect, useState, type FormEvent } from "react";
import { Bot, Cpu, Eye, EyeOff, KeyRound, Mail, Pencil, Plug, Plus, RefreshCw, Save, Sliders, Trash2, X } from "lucide-react";
import { apiFetch } from "../api";
import { errorMessage } from "../format";
import { SkeletonLines, SlidingTabs, VlCheckbox, VlSelect } from "../FormControls";
import { useAbortableLoader, useAsyncStatus } from "../hooks";
import type { AdminSystemSettings, McpServerConfig, TestMcpServerResponse, UserProfile } from "../schema";
import { ProjectPolicyFields } from "./ProjectPolicyFields";

type SettingsGroup = "auth" | "mail" | "system" | "runtime" | "agent";
type SectionKey = "auth" | "mail" | "system" | "sessions" | "jobs" | "files" | "agent" | "logger";

const MIB = 1024 * 1024;
const GIB = 1024 * MIB;
const ALL_PLATFORMS = ["linux-x64", "linux-arm64", "macos-arm64", "macos-x64", "windows-x64"] as const;
const LOG_LEVELS = ["OFF", "SEVERE", "WARNING", "INFO", "CONFIG", "FINE", "FINER", "FINEST", "ALL"] as const;
const SEARCH_PROVIDERS = ["NONE", "DEEPSEEK", "TAVILY", "BRAVE", "SEARXNG"] as const;
const splitLines = (s: string) => s.split(/[\n,]/).map(x => x.trim()).filter(Boolean);
const numOr = (raw: string, fallback: number) => { const n = Number(raw); return Number.isFinite(n) ? n : fallback; };

function durationToDays(iso: string): number {
  const md = /^P(\d+)D$/i.exec(iso.trim());
  if (md) return Math.max(1, Number(md[1]));
  const mh = /^PT(\d+)H$/i.exec(iso.trim());
  return mh ? Math.max(1, Math.round(Number(mh[1]) / 24)) : 7;
}

const hydrate = (s: AdminSystemSettings): AdminSystemSettings => ({
  ...s,
  mail: { ...s.mail, password: "" },
  agent: {
    ...s.agent,
    webSearch: { ...s.agent.webSearch, apiKey: "" },
    mcpServers: (s.agent.mcpServers || []).map(m => ({ ...m, headers: { ...(m.headers || {}) }, allowedTools: [...(m.allowedTools || [])] })),
  },
  clearMailPassword: false,
  clearWebSearchApiKey: false,
});

export function SystemSettingsTab({
  currentUser,
  group: controlledGroup,
  onChangeGroup,
  onMessage,
  onError,
}: {
  currentUser: UserProfile | null;
  group?: SettingsGroup;
  onChangeGroup?: (next: SettingsGroup) => void;
  onMessage: (msg: string) => void;
  onError: (err: string) => void;
}) {
  const [localGroup, setLocalGroup] = useState<SettingsGroup>("auth");
  const group = controlledGroup ?? localGroup;
  const setGroup = (next: SettingsGroup) => {
    setLocalGroup(next);
    onChangeGroup?.(next);
  };
  const [showInviteCode, setShowInviteCode] = useState(false);
  const [live, setLive] = useState<AdminSystemSettings | null>(null);
  const [draft, setDraft] = useState<AdminSystemSettings | null>(null);
  const [editing, setEditing] = useState(false);
  const [saving, setSaving] = useState(false);
  const [testMailTo, setTestMailTo] = useState(currentUser?.email || "");
  const mailSt = useAsyncStatus();
  const [mcpNewHeaders, setMcpNewHeaders] = useState<Record<number, { key: string; value: string }>>({});
  const [mcpTests, setMcpTests] = useState<Record<number, { busy?: boolean; res?: TestMcpServerResponse; error?: string }>>({});

  const { loading, load } = useAbortableLoader(
    signal => apiFetch<AdminSystemSettings>("/api/admin/settings", { signal }),
    res => { setLive(res); setDraft(hydrate(res)); },
    onError,
  );

  useEffect(() => { void load(); }, [load]);
  useEffect(() => { if (!testMailTo && currentUser?.email) setTestMailTo(currentUser.email); }, [currentUser?.email, testMailTo]);
  if (loading && !live) {
    return (
      <div className="vl-account-stack" role="status" aria-label="正在加载系统配置">
        <SkeletonLines className="vl-card-box" gap={10} widths={[[180, 16], "74%"]} />
        <SkeletonLines className="vl-card-box" gap={12} widths={[[140, 15], "90%", "68%"]} />
      </div>
    );
  }
  if (!live || !draft) return null;

  const setEditMode = (next: boolean) => { setDraft(hydrate(live)); setMcpNewHeaders({}); setMcpTests({}); onError(""); if (!next) setShowInviteCode(false); setEditing(next); };
  const setSec = <K extends SectionKey>(k: K, p: Partial<AdminSystemSettings[K]>) =>
    setDraft(c => (c ? { ...c, [k]: { ...c[k], ...p } } : c));
  const updateMcp = (idx: number, patch: Partial<McpServerConfig>) =>
    setDraft(c => (c ? { ...c, agent: { ...c.agent, mcpServers: c.agent.mcpServers.map((m, i) => (i === idx ? { ...m, ...patch } : m)) } } : c));
  const removeMcp = (idx: number) => {
    setDraft(c => (c ? { ...c, agent: { ...c.agent, mcpServers: c.agent.mcpServers.filter((_, i) => i !== idx) } } : c));
    setMcpNewHeaders({}); setMcpTests({});
  };
  const testMcpAt = async (idx: number, server: McpServerConfig) => {
    setMcpTests(p => ({ ...p, [idx]: { busy: true } }));
    try {
      const res = await apiFetch<TestMcpServerResponse>("/api/admin/mcp/test", { method: "POST", body: JSON.stringify(server) });
      setMcpTests(p => ({ ...p, [idx]: { res } }));
    } catch (e) {
      setMcpTests(p => ({ ...p, [idx]: { error: errorMessage(e) } }));
    }
  };
  const numInput = (label: string, val: number, onChange: (n: number) => void, min = 0, max?: number, step?: number | "any") => (
    <label>
      <span>{label}</span>
      <input type="number" min={min} max={max} step={step} value={val} onChange={e => onChange(numOr(e.target.value, val))} />
    </label>
  );

  const handleSave = async (e: FormEvent) => {
    e.preventDefault();
    if (saving) return;
    setSaving(true); onError("");
    try {
      const updated = await apiFetch<AdminSystemSettings>("/api/admin/settings", { method: "PUT", body: JSON.stringify(draft) });
      setLive(updated); setDraft(hydrate(updated)); setShowInviteCode(false); setEditing(false);
      onMessage("系统配置已写入 central.yaml 并完成热重载。");
    } catch (err) { onError(errorMessage(err)); } finally { setSaving(false); }
  };

  const handleSendTestMail = async (e: FormEvent) => {
    e.preventDefault();
    const to = testMailTo.trim();
    if (to) await mailSt.run(() => apiFetch("/api/admin/mail/test", { method: "POST", body: JSON.stringify({ to }) }), `测试邮件已成功发送至 ${to}。`);
  };

  const d = editing ? draft : hydrate(live);
  const dis = !editing;
  const logDays = durationToDays(d.logger.logFileSaveTime);

  return (
    <div className="vl-account-stack">
      <div className="vl-dep-box">
        <div className="vl-dep-head">
          <div>
            <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
              <strong>中央系统配置（central.yaml）</strong>
              <span className={`vl-badge ${editing ? "tone-warn" : "tone-muted"}`}>{editing ? "编辑模式" : "只读锁定"}</span>
            </div>
            <p className="vl-dep-hint">仅开放支持热重载的运维配置项；数据库、JWT、宿主机路径与主加密密钥不在此暴露，保存后立即写盘并热生效。</p>
          </div>
          <div className="vl-drive-actions">
            {editing ? (
              <button type="button" className="vl-btn sm" onClick={() => setEditMode(false)} disabled={saving}><X size={13} /> 取消编辑</button>
            ) : (
              <>
                <button type="button" className="vl-btn sm" onClick={() => void load()} disabled={loading}><RefreshCw size={13} /> 刷新</button>
                <button type="button" className="vl-btn sm primary" onClick={() => setEditMode(true)}><Pencil size={13} /> 编辑设置</button>
              </>
            )}
          </div>
        </div>
      </div>

      <SlidingTabs<SettingsGroup>
        variant="tabs" className="vl-settings-tabs" ariaLabel="系统设置分组" value={group} onChange={setGroup}
        items={[
          { value: "auth", label: <><KeyRound size={13} /> 认证与注册</> },
          { value: "mail", label: <><Mail size={13} /> 系统邮箱</> },
          { value: "system", label: <><Sliders size={13} /> 平台与工作区</> },
          { value: "runtime", label: <><Cpu size={13} /> 会话 / 作业 / 文件</> },
          { value: "agent", label: <><Bot size={13} /> 托管 Agent 与日志</> },
        ]}
      />

      <form className="vl-account-stack" onSubmit={handleSave}>
        <fieldset className="vl-fieldset vl-account-stack" disabled={dis}>
          {group === "auth" && (
            <div className="vl-card-box vl-form">
              <h3>认证与注册策略</h3>
              <div className="vl-policy-checks">
                <VlCheckbox disabled={dis} checked={d.auth.allowSelfRegister} onChange={allowSelfRegister => setSec("auth", { allowSelfRegister })} label="允许自主注册" />
                <VlCheckbox disabled={dis} checked={d.auth.publicDashboardRead} onChange={publicDashboardRead => setSec("auth", { publicDashboardRead })} label="允许未登录只读浏览" />
                <VlCheckbox disabled={dis} checked={d.auth.inviteCodeEnabled} onChange={inviteCodeEnabled => setSec("auth", { inviteCodeEnabled })} label="启用注册邀请码限制" />
              </div>
              <div className="vl-stat-row">
                <label>
                  <span>主邀请码</span>
                  <div className="vl-code-row">
                    {dis ? (
                      <input type="text" value={d.auth.inviteCode ? "已配置（点击「编辑设置」后可查看）" : "未配置"} readOnly />
                    ) : (
                      <>
                        <input type={showInviteCode ? "text" : "password"} value={d.auth.inviteCode} onChange={e => setSec("auth", { inviteCode: e.target.value })} />
                        <button type="button" className="vl-btn sm" onClick={() => setShowInviteCode(v => !v)} title={showInviteCode ? "隐藏主邀请码" : "显示主邀请码"}>
                          {showInviteCode ? <EyeOff size={13} /> : <Eye size={13} />} {showInviteCode ? "隐藏" : "显示"}
                        </button>
                      </>
                    )}
                  </div>
                </label>
                <label><span>JWT 有效期 (天)</span><input type="number" min={1} value={d.auth.tokenValidityDays} onChange={e => setSec("auth", { tokenValidityDays: numOr(e.target.value, 1) })} /></label>
              </div>
              <label>
                <span>额外可用邀请码（每行或逗号分隔）</span>
                <textarea rows={2} value={d.auth.inviteCodes.join("\n")} onChange={e => setSec("auth", { inviteCodes: splitLines(e.target.value) })} />
              </label>
            </div>
          )}

          {group === "mail" && (
            <div className="vl-card-box vl-form">
              <h3>系统发信邮箱（SMTP）</h3>
              <div className="vl-stat-row">
                <label><span>SMTP 主机</span><input value={d.mail.host} onChange={e => setSec("mail", { host: e.target.value })} placeholder="smtp.example.com" /></label>
                {numInput("端口", d.mail.port, port => setSec("mail", { port }), 1, 65535)}
                <label>
                  <span>加密方式</span>
                  <VlSelect disabled={dis} value={d.mail.security} onChange={s => setSec("mail", { security: s as "SSL" | "STARTTLS" | "NONE" })}
                    options={[{ value: "SSL", label: "SSL (465)" }, { value: "STARTTLS", label: "STARTTLS (587)" }, { value: "NONE", label: "NONE (明文)" }]} />
                </label>
                {numInput("超时 (秒)", d.mail.timeoutSeconds, timeoutSeconds => setSec("mail", { timeoutSeconds }), 1)}
              </div>
              <div className="vl-stat-row">
                <label><span>SMTP 用户名</span><input value={d.mail.username} onChange={e => setSec("mail", { username: e.target.value })} /></label>
                <label>
                  <span>SMTP 密码 / 授权码</span>
                  <div className="vl-code-row">
                    <input type="password" value={d.mail.password} onChange={e => setDraft(c => c && { ...c, clearMailPassword: false, mail: { ...c.mail, password: e.target.value } })}
                      placeholder={d.hasMailPassword && !d.clearMailPassword ? "已配置（留空保持不变）" : "未配置"} />
                    {editing && d.hasMailPassword && !d.clearMailPassword && (
                      <button type="button" className="vl-btn sm" onClick={() => setDraft(c => c && { ...c, clearMailPassword: true, mail: { ...c.mail, password: "" } })}>清除密钥</button>
                    )}
                  </div>
                </label>
              </div>
              <div className="vl-stat-row">
                <label><span>发件人地址（留空回退用户名）</span><input value={d.mail.fromAddress} onChange={e => setSec("mail", { fromAddress: e.target.value })} /></label>
                <label><span>发件人显示名</span><input value={d.mail.fromName} onChange={e => setSec("mail", { fromName: e.target.value })} /></label>
              </div>
            </div>
          )}

          {group === "system" && (
            <>
              <div className="vl-card-box vl-form">
                <h3>平台与工作区</h3>
                <div className="vl-stat-row">
                  <label style={{ flex: "2 1 260px" }}>
                    <span>对外公开访问地址</span>
                    <input required value={d.system.publicBaseUrl} onChange={e => setSec("system", { publicBaseUrl: e.target.value })} placeholder="https://example.com" />
                  </label>
                  <label>
                    <span>工作区版本号</span>
                    <div className="vl-code-row">
                      <input type="number" min={1} value={d.system.workspaceVersion} onChange={e => setSec("system", { workspaceVersion: Math.max(1, numOr(e.target.value, 1)) })} />
                      {editing && <button type="button" className="vl-btn sm" onClick={() => setSec("system", { workspaceVersion: d.system.workspaceVersion + 1 })}>+1</button>}
                    </div>
                  </label>
                  {numInput("JRE 下载超时 (秒)", d.system.workerBundle.downloadTimeoutSeconds, downloadTimeoutSeconds => setSec("system", { workerBundle: { ...d.system.workerBundle, downloadTimeoutSeconds } }), 1)}
                </div>
                <VlCheckbox disabled={dis} checked={d.system.workerBundle.enabled} onChange={enabled => setSec("system", { workerBundle: { ...d.system.workerBundle, enabled } })} label="启用算力节点一键打包下载" />
                <div className="vl-policy-checks">
                  {ALL_PLATFORMS.map(pid => (
                    <VlCheckbox key={pid} disabled={dis} checked={d.system.workerBundle.platforms.includes(pid)} label={pid}
                      onChange={on => setSec("system", { workerBundle: { ...d.system.workerBundle, platforms: on ? [...d.system.workerBundle.platforms, pid] : d.system.workerBundle.platforms.filter(x => x !== pid) } })} />
                  ))}
                </div>
              </div>
              <div className="vl-card-box vl-form">
                <h3>新项目默认治理策略</h3>
                <ProjectPolicyFields disabled={dis} policy={d.system.defaultProjectPolicy} onChange={p => setSec("system", { defaultProjectPolicy: { ...d.system.defaultProjectPolicy, ...p } })} />
              </div>
            </>
          )}

          {group === "runtime" && (
            <>
              <div className="vl-card-box vl-form">
                <h3>会话策略</h3>
                <div className="vl-stat-row">
                  {numInput("无活动超时 (秒)", d.sessions.inactivityTimeoutSeconds, inactivityTimeoutSeconds => setSec("sessions", { inactivityTimeoutSeconds }), 1)}
                  {numInput("巡检周期 (秒)", d.sessions.sweepIntervalSeconds, sweepIntervalSeconds => setSec("sessions", { sweepIntervalSeconds }), 1)}
                  {numInput("全局活跃上限", d.sessions.maxActiveSessionsGlobal, maxActiveSessionsGlobal => setSec("sessions", { maxActiveSessionsGlobal }), 1)}
                  {numInput("单用户活跃上限", d.sessions.maxActiveSessionsPerUser, maxActiveSessionsPerUser => setSec("sessions", { maxActiveSessionsPerUser }), 1)}
                </div>
                <VlCheckbox disabled={dis} checked={d.sessions.allowConcurrentJobsPerSession} onChange={allowConcurrentJobsPerSession => setSec("sessions", { allowConcurrentJobsPerSession })} label="允许同一会话同时存在多个在途作业" />
              </div>

              <div className="vl-card-box vl-form">
                <h3>作业与审计策略</h3>
                <div className="vl-stat-row">
                  {numInput("诊断超时 (秒)", d.jobs.diagnosticTimeoutSeconds, diagnosticTimeoutSeconds => setSec("jobs", { diagnosticTimeoutSeconds }), 1)}
                  {numInput("拆卡预检超时 (秒)", d.jobs.splitTypecheckTimeoutSeconds, splitTypecheckTimeoutSeconds => setSec("jobs", { splitTypecheckTimeoutSeconds }), 1)}
                  {numInput("正式验收超时 (秒)", d.jobs.acceptanceTimeoutSeconds, acceptanceTimeoutSeconds => setSec("jobs", { acceptanceTimeoutSeconds }), 1)}
                  {numInput("中央产物缓存 (GiB, 0 关)", Number((d.jobs.artifactCacheMaxBytes / GIB).toFixed(2)), v => setSec("jobs", { artifactCacheMaxBytes: Math.max(0, Math.round(v * GIB)) }), 0, undefined, "any")}
                </div>
                <div className="vl-stat-row">
                  {numInput("最大自动重验", d.jobs.maxRebaseAttempts, maxRebaseAttempts => setSec("jobs", { maxRebaseAttempts }), 0)}
                  {numInput("资源失败重试", d.jobs.maxDiagnosticRetries, maxDiagnosticRetries => setSec("jobs", { maxDiagnosticRetries }), 0)}
                  {numInput("心跳超时 (秒)", d.jobs.workerHeartbeatTimeoutSeconds, workerHeartbeatTimeoutSeconds => setSec("jobs", { workerHeartbeatTimeoutSeconds }), 1)}
                </div>
                <div className="vl-form-grid-2">
                  <label><span>允许标准公理（每行/逗号分隔）</span><textarea rows={3} value={d.jobs.allowedAxioms.join("\n")} onChange={e => setSec("jobs", { allowedAxioms: splitLines(e.target.value) })} /></label>
                  <label><span>源码禁用关键字（每行/逗号分隔）</span><textarea rows={3} value={d.jobs.forbiddenTokens.join("\n")} onChange={e => setSec("jobs", { forbiddenTokens: splitLines(e.target.value) })} /></label>
                </div>
              </div>

              <div className="vl-card-box vl-form">
                <h3>文件读写与保护策略</h3>
                <div className="vl-stat-row">
                  {numInput("单次写入上限 (MiB)", Number((d.files.maxWriteBytes / MIB).toFixed(2)), v => setSec("files", { maxWriteBytes: Math.round(v * MIB) }), 0.01, undefined, "any")}
                  {numInput("文档上传上限 (MiB)", Math.round(d.files.maxDocUploadBytes / MIB), v => setSec("files", { maxDocUploadBytes: Math.round(v * MIB) }), 1)}
                  {numInput("单次读取上限 (MiB)", Number((d.files.maxReadBytes / MIB).toFixed(2)), v => setSec("files", { maxReadBytes: Math.round(v * MIB) }), 0.01, undefined, "any")}
                  {numInput("最大读行 / 列表条目", d.files.maxReadLines, v => setSec("files", { maxReadLines: v, maxListEntries: v }), 1)}
                </div>
                <div className="vl-form-grid-2">
                  <label><span>实验目录前缀</span><input value={d.files.scratchPrefix} onChange={e => setSec("files", { scratchPrefix: e.target.value })} /></label>
                  <label><span>受保护路径（每行/逗号分隔）</span><textarea rows={3} value={d.files.protectedPaths.join("\n")} onChange={e => setSec("files", { protectedPaths: splitLines(e.target.value) })} /></label>
                </div>
              </div>
            </>
          )}

          {group === "agent" && (
            <>
              <div className="vl-card-box vl-form">
                <div className="vl-account-card-head">
                  <h3>内置托管 Agent</h3>
                  <span className={`vl-badge ${d.hasAgentEncryptionKey ? "tone-ok" : "tone-warn"}`}>
                    凭据主加密密钥：{d.hasAgentEncryptionKey ? "已配置" : "未配置"}
                  </span>
                </div>
                <div className="vl-policy-checks">
                  <VlCheckbox disabled={dis} checked={d.agent.enabled} onChange={enabled => setSec("agent", { enabled })} label="启用内置托管 Agent" />
                  <VlCheckbox disabled={dis} checked={d.agent.allowPrivateBaseUrl} onChange={allowPrivateBaseUrl => setSec("agent", { allowPrivateBaseUrl })} label="允许内网或本地模型接口地址（关闭内网访问限制）" />
                  <VlCheckbox disabled={dis} checked={d.agent.autoResumeOnRestart} onChange={autoResumeOnRestart => setSec("agent", { autoResumeOnRestart })} label="服务端重启后自动接续运行中的托管 Agent" />
                </div>
                <div className="vl-stat-row">
                  {numInput("单用户并发上限", d.agent.maxConcurrentRunsPerUser, maxConcurrentRunsPerUser => setSec("agent", { maxConcurrentRunsPerUser }), 1)}
                  {numInput("全平台并发上限", d.agent.maxGlobalRuns, maxGlobalRuns => setSec("agent", { maxGlobalRuns }), 1)}
                  {numInput("最大时间上限 (分钟)", d.agent.maxDurationMinutes, maxDurationMinutes => setSec("agent", { maxDurationMinutes }), 1)}
                </div>
                <div className="vl-stat-row">
                  <label>
                    <span>联网搜索后端</span>
                    <VlSelect disabled={dis} value={d.agent.webSearch.provider} onChange={provider => setSec("agent", { webSearch: { ...d.agent.webSearch, provider } })}
                      options={SEARCH_PROVIDERS.map(p => ({ value: p, label: p }))} />
                  </label>
                  <label>
                    <span>搜索 API Key</span>
                    <div className="vl-code-row">
                      <input type="password" value={d.agent.webSearch.apiKey} onChange={e => setDraft(c => c && { ...c, clearWebSearchApiKey: false, agent: { ...c.agent, webSearch: { ...c.agent.webSearch, apiKey: e.target.value } } })}
                        placeholder={d.hasWebSearchApiKey && !d.clearWebSearchApiKey ? "已配置（留空保持不变）" : "未配置"} />
                      {editing && d.hasWebSearchApiKey && !d.clearWebSearchApiKey && (
                        <button type="button" className="vl-btn sm" onClick={() => setDraft(c => c && { ...c, clearWebSearchApiKey: true, agent: { ...c.agent, webSearch: { ...c.agent.webSearch, apiKey: "" } } })}>清除密钥</button>
                      )}
                    </div>
                  </label>
                  <label><span>搜索接口地址（SearXNG 必填，DeepSeek/中转可选）</span><input value={d.agent.webSearch.baseUrl} onChange={e => setSec("agent", { webSearch: { ...d.agent.webSearch, baseUrl: e.target.value } })} placeholder={d.agent.webSearch.provider === "DEEPSEEK" ? "默认 https://api.deepseek.com" : "https://searx.example.com"} /></label>
                </div>
              </div>

              <div className="vl-card-box vl-form">
                <div className="vl-account-card-head">
                  <h3><Plug size={15} /> 平台外接 MCP 服务器（Streamable HTTP）</h3>
                  {editing && (
                    <button type="button" className="vl-btn sm" onClick={() => setSec("agent", { mcpServers: [...d.agent.mcpServers, { name: "", enabled: true, url: "", headers: {}, allowedTools: [], timeoutSeconds: 30 }] })}>
                      <Plus size={13} /> 添加 MCP
                    </button>
                  )}
                </div>
                <p className="muted" style={{ margin: "0 0 8px", fontSize: 12 }}>
                  配置远程 Streamable HTTP MCP 后，全平台所有内置托管 Agent 启动时自动挂载对应工具（工具名为 <code>mcp__&lt;标识名&gt;__&lt;工具名&gt;</code>）；单个 MCP 连接失败仅跳过，不影响 Agent 运行。
                </p>
                {d.agent.mcpServers.length === 0 ? (
                  <p className="muted" style={{ margin: 0, fontSize: 13 }}>暂未配置外接 MCP 服务器。</p>
                ) : (
                  <div className="vl-account-stack" style={{ gap: 10 }}>
                    {d.agent.mcpServers.map((srv, idx) => {
                      const storedKeys = new Set(Object.keys(live.agent.mcpServers.find(x => x.name === srv.name)?.headers || {}));
                      const nh = mcpNewHeaders[idx] || { key: "", value: "" };
                      const t = mcpTests[idx];
                      return (
                        <div key={idx} className="vl-card-box" style={{ padding: 12, display: "flex", flexDirection: "column", gap: 8 }}>
                          <div className="vl-account-card-head" style={{ gap: 8, flexWrap: "wrap" }}>
                            <VlCheckbox disabled={dis} checked={srv.enabled} onChange={enabled => updateMcp(idx, { enabled })} label="启用" />
                            <div style={{ display: "flex", gap: 6, alignItems: "center" }}>
                              {editing && (
                                <button type="button" className="vl-btn sm" disabled={Boolean(t?.busy) || !srv.url.trim()} onClick={() => void testMcpAt(idx, srv)}>
                                  {t?.busy ? "测试中…" : "测试连接"}
                                </button>
                              )}
                              {editing && (
                                <button type="button" className="vl-btn sm danger" onClick={() => removeMcp(idx)} title="删除该 MCP">
                                  <Trash2 size={13} />
                                </button>
                              )}
                            </div>
                          </div>
                          <div className="vl-stat-row">
                            <label>
                              <span>标识名（字母/数字/下划线/短横线）</span>
                              <input value={srv.name} onChange={e => updateMcp(idx, { name: e.target.value })} placeholder="如 tavily、context7" />
                            </label>
                            <label style={{ flex: 2 }}>
                              <span>MCP 地址（Streamable HTTP URL）</span>
                              <input value={srv.url} onChange={e => updateMcp(idx, { url: e.target.value })} placeholder="https://mcp.tavily.com/mcp/" />
                            </label>
                            {numInput("超时 (秒)", srv.timeoutSeconds, timeoutSeconds => updateMcp(idx, { timeoutSeconds }), 5, 300)}
                          </div>
                          <label>
                            <span>工具白名单（可选，留空全部暴露，每行或逗号分隔）</span>
                            <input value={srv.allowedTools.join(", ")} onChange={e => updateMcp(idx, { allowedTools: splitLines(e.target.value) })} placeholder="如 tavily-search, tavily-extract" />
                          </label>
                          <div>
                            <span style={{ display: "block", fontSize: 12, color: "var(--muted)", marginBottom: 4 }}>自定义 HTTP 请求头（敏感值保存后脱敏）</span>
                            {Object.entries(srv.headers).map(([hk, hv]) => (
                              <div key={hk} className="vl-code-row" style={{ marginBottom: 4 }}>
                                <code style={{ minWidth: 120, fontSize: 12 }}>{hk}</code>
                                <input type="password" value={hv} placeholder={storedKeys.has(hk) ? "已配置（留空保持不变）" : "请求头值"}
                                  onChange={e => updateMcp(idx, { headers: { ...srv.headers, [hk]: e.target.value } })} />
                                {editing && (
                                  <button type="button" className="vl-btn sm" onClick={() => {
                                    const next = { ...srv.headers }; delete next[hk]; updateMcp(idx, { headers: next });
                                  }}><X size={12} /></button>
                                )}
                              </div>
                            ))}
                            {editing && (
                              <div className="vl-code-row">
                                <input value={nh.key} onChange={e => setMcpNewHeaders(p => ({ ...p, [idx]: { ...nh, key: e.target.value } }))} placeholder="Header 名，如 Authorization" />
                                <input type="password" value={nh.value} onChange={e => setMcpNewHeaders(p => ({ ...p, [idx]: { ...nh, value: e.target.value } }))} placeholder="Header 值，如 Bearer xxx" />
                                <button type="button" className="vl-btn sm" disabled={!nh.key.trim() || !nh.value} onClick={() => {
                                  updateMcp(idx, { headers: { ...srv.headers, [nh.key.trim()]: nh.value } });
                                  setMcpNewHeaders(p => ({ ...p, [idx]: { key: "", value: "" } }));
                                }}><Plus size={12} /> 添加</button>
                              </div>
                            )}
                          </div>
                          {t?.error && <p className="vl-error" style={{ margin: 0, fontSize: 12 }}>{t.error}</p>}
                          {t?.res && (
                            t.res.ok ? (
                              <p className="vl-success" style={{ margin: 0, fontSize: 12 }}>
                                连接成功（{t.res.latencyMs}ms）· 发现 {t.res.tools.length} 个工具
                                {t.res.tools.length > 0 ? `：${t.res.tools.slice(0, 8).map(x => x.name).join(", ")}${t.res.tools.length > 8 ? " …" : ""}` : ""}
                              </p>
                            ) : (
                              <p className="vl-error" style={{ margin: 0, fontSize: 12 }}>连接失败（{t.res.latencyMs}ms）：{t.res.error || "未知错误"}</p>
                            )
                          )}
                        </div>
                      );
                    })}
                  </div>
                )}
              </div>

              <div className="vl-card-box vl-form">
                <h3>日志配置</h3>
                <div className="vl-stat-row">
                  <label>
                    <span>日志等级</span>
                    <VlSelect disabled={dis} value={d.logger.level} onChange={level => setSec("logger", { level })} options={LOG_LEVELS.map(l => ({ value: l, label: l }))} />
                  </label>
                  {numInput("日志文件保留天数", logDays, v => setSec("logger", { logFileSaveTime: `P${Math.max(1, Math.round(v))}D` }), 1)}
                </div>
                <div className="vl-policy-checks">
                  <VlCheckbox disabled={dis} checked={d.logger.showLoggerName} onChange={showLoggerName => setSec("logger", { showLoggerName })} label="显示 Logger 名称" />
                  <VlCheckbox disabled={dis} checked={d.logger.whiteList} onChange={whiteList => setSec("logger", { whiteList })} label="过滤规则按白名单生效（取消则按黑名单过滤）" />
                </div>
                <label>
                  <span>日志过滤正则规则（每行一条）</span>
                  <textarea rows={2} value={d.logger.matchers.join("\n")} onChange={e => setSec("logger", { matchers: splitLines(e.target.value) })} />
                </label>
              </div>
            </>
          )}
        </fieldset>

        {editing && (
          <div className="vl-form-actions">
            <button type="button" className="vl-btn" onClick={() => setEditMode(false)} disabled={saving}><X size={14} /> 取消编辑</button>
            <button type="submit" className="vl-btn primary" disabled={saving}><Save size={14} /> {saving ? "保存并重载中…" : "保存并热重载"}</button>
          </div>
        )}
      </form>

      {group === "mail" && (
        <div className="vl-card-box">
          <h3><Mail size={15} /> 系统邮箱（SMTP）连通性测试</h3>
          <p className="muted" style={{ margin: "6px 0 12px" }}>
            {editing
              ? "保存上方邮箱配置后，可立即发送测试邮件验证 SMTP 发信是否畅通。"
              : "当前处于只读锁定状态，点击右上角「编辑设置」解锁后可发送测试邮件。"}
          </p>
          <form className="vl-code-row" onSubmit={handleSendTestMail} style={{ maxWidth: 460 }}>
            <input required type="email" className="vl-input" disabled={dis} value={testMailTo} onChange={e => setTestMailTo(e.target.value)} placeholder="输入接收测试邮件的邮箱地址" />
            <button type="submit" className="vl-btn" disabled={dis || mailSt.busy || !testMailTo.trim()}>{mailSt.busy ? "发送中…" : "发送测试邮件"}</button>
          </form>
          {mailSt.error && <p className="vl-error" role="alert" style={{ marginTop: 10 }}>{mailSt.error}</p>}
          {mailSt.notice && <p className="vl-success" role="status" style={{ marginTop: 10 }}>{mailSt.notice}</p>}
        </div>
      )}
    </div>
  );
}
