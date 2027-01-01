import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import { ExternalLink, KeyRound, Pencil, PlugZap, Plus, Save, Trash2, X } from "lucide-react";
import { apiFetch } from "./api";
import { CopyButton } from "./CodeViewer";
import { confirmDialog } from "./DialogHost";
import { errorMessage } from "./format";
import { SlidingTabs, VlSelect } from "./FormControls";
import type { CatalogProviderView, OAuthFlowStatusView, TestLlmProfileResponse, UserLlmProfileView } from "./schema";
import { toast } from "./ToastHost";

interface ProfileDraft {
  id: string | null; name: string; provider: string; authMode: "API_KEY" | "OAUTH";
  baseUrl: string; userAgent: string; apiKey: string; testModel: string;
}

const USER_AGENT_PRESETS: readonly { label: string; value: string }[] = [
  { label: "默认 (pi)", value: "" },
  { label: "OpenCode", value: "opencode/2.7.0" },
  { label: "Claude Code", value: "claude-cli/2.1.358 (external, cli)" },
  { label: "Codex CLI", value: "codex_cli_rs/0.180.0" },
  { label: "ZCode", value: "ZCode/3.0.0" },
];

const draftPayload = (d: ProfileDraft) => ({
  name: d.name.trim(), provider: d.provider, baseUrl: d.baseUrl.trim() || null, userAgent: d.userAgent.trim(), apiKey: d.apiKey.trim() || null,
});

export function AgentProfilesTab() {
  const [providers, setProviders] = useState<CatalogProviderView[]>([]);
  const [catalogError, setCatalogError] = useState("");
  const [profiles, setProfiles] = useState<UserLlmProfileView[]>([]);
  const [loading, setLoading] = useState(true);
  const [draft, setDraft] = useState<ProfileDraft | null>(null);
  const [oauthFlow, setOauthFlow] = useState<OAuthFlowStatusView | null>(null);
  const [oauthInput, setOauthInput] = useState("");
  const [saving, setSaving] = useState(false);
  const [testingId, setTestingId] = useState<string | null>(null);
  const [error, setError] = useState("");

  const loadSeqRef = useRef(0);
  const load = useCallback(async () => {
    const seq = ++loadSeqRef.current;
    setLoading(true); setCatalogError("");
    try {
      const [pRes, catRes] = await Promise.allSettled([
        apiFetch<UserLlmProfileView[]>("/api/agent/profiles"),
        apiFetch<CatalogProviderView[]>("/api/agent/providers"),
      ]);
      if (seq !== loadSeqRef.current) return;
      if (pRes.status === "fulfilled") setProfiles(pRes.value || []);
      else setError(errorMessage(pRes.reason));
      if (catRes.status === "fulfilled") setProviders(catRes.value || []);
      else {
        setProviders([]);
        setCatalogError(errorMessage(catRes.reason) || "无法加载托管 Agent 厂商目录（请确认后端已升级并在 central.yaml 启用 agent.enabled: true）");
      }
    } finally { if (seq === loadSeqRef.current) setLoading(false); }
  }, []);

  useEffect(() => { void load(); return () => { loadSeqRef.current += 1; }; }, [load]);

  useEffect(() => {
    if (!oauthFlow || !["STARTING", "PENDING_DEVICE", "AWAITING_INPUT"].includes(oauthFlow.status)) return;
    const flowId = oauthFlow.flowId;
    const timer = window.setInterval(() => {
      void apiFetch<OAuthFlowStatusView>(`/api/agent/oauth/${encodeURIComponent(flowId)}`).then(snap => {
        setOauthFlow(snap);
        if (snap.status === "COMPLETED") { toast.ok(`OAuth 登录成功，已保存「${snap.profile?.name || snap.provider}」！`); setOauthFlow(null); setDraft(null); void load(); }
        else if (snap.status === "FAILED") { toast.error(`OAuth 登录失败：${snap.error || "未知错误"}`); setOauthFlow(null); }
        else if (snap.status === "CANCELLED") setOauthFlow(null);
      }).catch(() => {});
    }, 2000);
    return () => window.clearInterval(timer);
  }, [oauthFlow?.flowId, oauthFlow?.status, load]);

  const selectedProvider = useMemo(() => providers.find(p => p.id === draft?.provider) || null, [providers, draft?.provider]);
  const providerOptions = useMemo(() => providers.map(p => ({ value: p.id, label: `${p.name}${p.supportsOAuth ? (p.isSubscription ? " · OAuth 订阅" : " · OAuth") : ""}` })), [providers]);

  const runBusy = async (work: () => Promise<void>) => {
    if (saving) return;
    setSaving(true); setError("");
    try { await work(); } catch (err) { setError(errorMessage(err)); } finally { setSaving(false); }
  };

  const handleSave = (e: FormEvent) => {
    e.preventDefault();
    if (!draft) return;
    void runBusy(async () => {
      const body = draftPayload(draft);
      await apiFetch(draft.id ? `/api/agent/profiles/${encodeURIComponent(draft.id)}` : "/api/agent/profiles", { method: draft.id ? "PUT" : "POST", body: JSON.stringify(body) });
      toast.ok(`${draft.id ? "已更新" : "已新增"}厂商账号「${body.name}」`); setDraft(null); await load();
    });
  };

  const handleStartOAuth = () => {
    if (!draft) return;
    setOauthInput("");
    void runBusy(async () => {
      const snap = await apiFetch<OAuthFlowStatusView>("/api/agent/oauth/start", {
        method: "POST", body: JSON.stringify({ provider: draft.provider, profileId: draft.id, name: draft.name.trim() || null, baseUrl: draft.baseUrl.trim() || null, userAgent: draft.userAgent.trim() || null }),
      });
      if (snap.status === "FAILED") { setError(snap.error || "OAuth 登录失败"); return; }
      setOauthFlow(snap);
    });
  };

  const handleCancelOAuth = () => {
    const id = oauthFlow?.flowId;
    setOauthFlow(null);
    if (id) void apiFetch(`/api/agent/oauth/${encodeURIComponent(id)}/cancel`, { method: "POST" }).catch(() => {});
  };

  const handleTest = async (profileId: string | null) => {
    setTestingId(profileId || "__draft__"); setError("");
    try {
      const body = profileId ? { profileId } : { profileId: draft?.id || null, ...(draft ? draftPayload(draft) : {}), model: draft?.testModel.trim() || null };
      const res = await apiFetch<TestLlmProfileResponse>("/api/agent/profiles/test", { method: "POST", body: JSON.stringify(body) });
      if (res.ok) toast.ok(`连通性测试成功（${res.latencyMs} ms）：${res.replyPreview || "OK"}`);
      else toast.error(`连通性测试失败：${res.error || "未知错误"}`);
    } catch (err) { toast.error(errorMessage(err)); } finally { setTestingId(null); }
  };

  const handleDelete = async (p: UserLlmProfileView) => {
    if (!(await confirmDialog({ title: `删除厂商账号「${p.name}」？`, message: "删除后将永久移除加密存储的凭据，不影响历史 Agent 运行记录。", confirmLabel: "删除", danger: true }))) return;
    try { await apiFetch(`/api/agent/profiles/${encodeURIComponent(p.id)}`, { method: "DELETE" }); toast.ok(`已删除厂商账号「${p.name}」`); await load(); }
    catch (err) { toast.error(errorMessage(err)); }
  };

  return (
    <div className="vl-form">
      <div className="vl-dep-box">
        <div className="vl-dep-head">
          <div>
            <strong>托管云电脑 Agent 厂商账号{providers.length > 0 ? `（${providers.length} 厂商 · 支持 OAuth 订阅）` : ""}</strong>
            <p className="vl-dep-hint">仅配置厂商与鉴权凭据（AES-256-GCM 加密存于中央，永不下发至 Worker）；具体模型与思考强度在启动 Agent 时按需选择。</p>
          </div>
          {!draft && (
            <button type="button" className="vlm-btn vlm-btn-cta vlm-btn-sm" disabled={providers.length === 0} onClick={() => {
              const first = providers[0]; if (!first) return;
              setError("");
              setDraft({ id: null, name: "", provider: first.id, authMode: !first.supportsApiKey && first.supportsOAuth ? "OAUTH" : "API_KEY", baseUrl: "", userAgent: "", apiKey: "", testModel: "" });
            }}><Plus size={13} /> {loading && providers.length === 0 ? "加载目录…" : "新增厂商账号"}</button>
          )}
        </div>
        {catalogError && <p className="vl-error" role="alert" style={{ margin: 0 }}>托管 Agent 厂商目录未就绪：{catalogError}（请确认中央服务端已升级并在 central.yaml 设置 agent.enabled: true）</p>}
        {error && <p className="vl-error" role="alert" style={{ margin: 0 }}>{error}</p>}

        {oauthFlow && (
          <div className="vl-dep-box" style={{ background: "var(--surface-2)" }}>
            <div className="vl-dep-head">
              <strong><KeyRound size={14} /> OAuth 授权登录 · {oauthFlow.provider}</strong>
              <button type="button" className="vlm-btn vlm-btn-sm" onClick={handleCancelOAuth}><X size={12} /> 取消</button>
            </div>
            {oauthFlow.deviceCode && oauthFlow.verificationUri && (
              <>
                <p className="vl-dep-hint" style={{ margin: 0 }}>请打开下方授权页并输入设备码完成登录，授权通过后本页面将自动保存账号：</p>
                <div className="vl-uuid-box">
                  <span>设备码</span>
                  <div className="vl-uuid-controls">
                    <code style={{ fontSize: 15, fontWeight: 700, letterSpacing: "0.08em" }}>{oauthFlow.deviceCode}</code>
                    <CopyButton text={oauthFlow.deviceCode} label="复制设备码" />
                    <a className="vlm-btn vlm-btn-cta vlm-btn-sm" href={oauthFlow.verificationUri} target="_blank" rel="noreferrer"><ExternalLink size={12} /> 打开授权页</a>
                  </div>
                </div>
              </>
            )}
            {oauthFlow.authUrl && (
              <div className="vl-form-actions" style={{ justifyContent: "flex-start" }}>
                <a className="vlm-btn vlm-btn-cta vlm-btn-sm" href={oauthFlow.authUrl} target="_blank" rel="noreferrer"><ExternalLink size={12} /> 前往厂商授权页</a>
                {oauthFlow.instructions && <span className="vl-dep-hint">{oauthFlow.instructions}</span>}
              </div>
            )}
            {oauthFlow.status === "AWAITING_INPUT" && (
              <form className="vl-form" style={{ gap: 8 }} onSubmit={e => {
                e.preventDefault();
                if (!oauthInput.trim()) return;
                setError("");
                void apiFetch(`/api/agent/oauth/${encodeURIComponent(oauthFlow.flowId)}/input`, { method: "POST", body: JSON.stringify({ value: oauthInput.trim() }) })
                  .then(() => { setOauthInput(""); setOauthFlow(prev => (prev ? { ...prev, status: "STARTING" } : null)); })
                  .catch(err => setError(errorMessage(err)));
              }}>
                <label>
                  <span>{oauthFlow.promptMessage || "请粘贴授权码或回调 URL"}</span>
                  <div style={{ display: "flex", gap: 8 }}>
                    <input style={{ flex: 1 }} required value={oauthInput} onChange={e => setOauthInput(e.target.value)} placeholder={oauthFlow.promptPlaceholder || "粘贴 code 或回调 URL"} />
                    <button type="submit" className="vlm-btn vlm-btn-cta vlm-btn-sm">提交授权码</button>
                  </div>
                </label>
              </form>
            )}
            {oauthFlow.status === "STARTING" && <p className="muted" style={{ margin: 0 }}>正在等待授权完成…</p>}
          </div>
        )}

        {draft && selectedProvider ? (
          <form className="vl-form" onSubmit={handleSave}>
            <div className="vl-stat-row">
              <label>
                <span>模型厂商</span>
                <VlSelect searchable searchPlaceholder="搜索厂商（如 openai / codex / claude / deepseek / opencode）…" value={draft.provider} onChange={v => {
                  const next = providers.find(p => p.id === v); if (!next) return;
                  setDraft({ ...draft, provider: v, authMode: !next.supportsApiKey && next.supportsOAuth ? "OAUTH" : (!next.supportsOAuth ? "API_KEY" : draft.authMode) });
                }} options={providerOptions} />
              </label>
              <label><span>账号名称</span><input required value={draft.name} onChange={e => setDraft({ ...draft, name: e.target.value })} placeholder={`如 ${selectedProvider.name}`} /></label>
              <label><span>自定义 Base URL（可选，仅 https://）</span><input value={draft.baseUrl} onChange={e => setDraft({ ...draft, baseUrl: e.target.value })} placeholder={selectedProvider.baseUrl || "留空使用官方默认端点"} /></label>
            </div>
            <label>
              <span>自定义 User-Agent（可选，留空沿用 pi 默认）</span>
              <input value={draft.userAgent} maxLength={256} onChange={e => setDraft({ ...draft, userAgent: e.target.value })} placeholder="如 opencode/2.7.0（同时关闭 pi 归属头）" />
              <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 6, marginTop: 6 }}>
                <span className="vl-dep-hint" style={{ margin: 0 }}>快捷预设：</span>
                {USER_AGENT_PRESETS.map(preset => (
                  <button
                    key={preset.label}
                    type="button"
                    className={`vlm-btn vlm-btn-sm${draft.userAgent.trim() === preset.value ? " is-active" : ""}`}
                    onClick={() => setDraft({ ...draft, userAgent: preset.value })}
                  >
                    {preset.label}
                  </button>
                ))}
              </div>
            </label>
            {selectedProvider.supportsApiKey && selectedProvider.supportsOAuth && (
              <SlidingTabs<"API_KEY" | "OAUTH"> ariaLabel="认证方式" value={draft.authMode} onChange={v => setDraft({ ...draft, authMode: v })} items={[
                { value: "API_KEY", label: "API Key 认证" },
                { value: "OAUTH", label: <><KeyRound size={12} /> {selectedProvider.oauthLabel || "OAuth 订阅登录"}</> },
              ]} />
            )}
            {draft.authMode === "OAUTH" && selectedProvider.supportsOAuth ? (
              <div className="vl-dep-box" style={{ background: "var(--surface-2)" }}>
                <div className="vl-dep-head">
                  <div>
                    <strong>{selectedProvider.oauthLabel || "OAuth 订阅登录"}</strong>
                    <p className="vl-dep-hint" style={{ margin: 0 }}>无需 API Key，点击右侧按钮获取设备码或授权链接登录官方订阅账号，令牌自动加密托管并续期。</p>
                  </div>
                  <button type="button" className="vlm-btn vlm-btn-cta vlm-btn-sm" disabled={saving || Boolean(oauthFlow)} onClick={handleStartOAuth}><KeyRound size={13} /> {oauthFlow ? "授权进行中…" : "开始 OAuth 登录"}</button>
                </div>
              </div>
            ) : (
              <div className="vl-stat-row">
                <label><span>API Key</span><input type="password" required={!draft.id} value={draft.apiKey} onChange={e => setDraft({ ...draft, apiKey: e.target.value })} placeholder={draft.id ? "留空保持原凭据不变" : "输入厂商 API Key"} /></label>
                {selectedProvider.models.length === 0 && (
                  <label><span>测试用模型 ID（仅测试连通性时使用）</span><input value={draft.testModel} onChange={e => setDraft({ ...draft, testModel: e.target.value })} placeholder="如 gpt-5 / deepseek-reasoner" /></label>
                )}
              </div>
            )}
            <div className="vl-form-actions">
              <button type="button" className="vlm-btn vlm-btn-sm" disabled={Boolean(testingId)} onClick={() => void handleTest(null)}><PlugZap size={13} /> {testingId === "__draft__" ? "测试中…" : "测试连通性"}</button>
              <button type="button" className="vlm-btn vlm-btn-sm" disabled={saving} onClick={() => { setDraft(null); handleCancelOAuth(); }}><X size={13} /> 取消</button>
              {(draft.authMode === "API_KEY" || draft.id) && <button type="submit" className="vlm-btn vlm-btn-cta vlm-btn-sm" disabled={saving}><Save size={13} /> {saving ? "保存中…" : "保存账号"}</button>}
            </div>
          </form>
        ) : loading ? (
          <p className="muted" style={{ margin: 0 }}>正在加载厂商账号与目录…</p>
        ) : profiles.length === 0 ? (
          <p className="vl-dep-hint" style={{ margin: 0 }}>尚未配置任何厂商账号。点击右上角「新增厂商账号」即可接入 {providers.length || "40+"} 个厂商的 API Key 或 OAuth 订阅。</p>
        ) : (
          <div className="vl-ext-dep-list">
            {profiles.map(p => (
              <div key={p.id} className="vl-ext-dep-list" style={{ padding: "10px 12px", borderRadius: 10, border: "1px solid var(--border)", background: "var(--surface-2)" }}>
                <div className="vl-dep-head">
                  <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
                    <strong>{p.name}</strong>
                    <span className="vl-badge">{p.provider}</span>
                    {p.authType === "OAUTH" && <span className="vl-badge tone-ok">OAuth 订阅</span>}
                  </div>
                  <div className="vl-drive-actions">
                    <button type="button" className="vlm-btn vlm-btn-sm" disabled={Boolean(testingId)} onClick={() => void handleTest(p.id)}><PlugZap size={12} /> {testingId === p.id ? "测试中…" : "测试"}</button>
                    <button type="button" className="vlm-btn vlm-btn-sm" disabled={providers.length === 0} onClick={() => setDraft({ id: p.id, name: p.name, provider: p.provider, authMode: p.authType, baseUrl: p.baseUrl || "", userAgent: p.userAgent || "", apiKey: "", testModel: "" })}><Pencil size={12} /> 编辑</button>
                    <button type="button" className="vlm-btn is-danger vlm-btn-sm" onClick={() => void handleDelete(p)}><Trash2 size={12} /> 删除</button>
                  </div>
                </div>
                <div className="vl-project-meta"><span>凭据：<code>{p.keyHint}</code></span><span>Endpoint：<code>{p.baseUrl || "官方默认"}</code></span>{p.userAgent && <span>UA：<code>{p.userAgent}</code></span>}</div>
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
}
