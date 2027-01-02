import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import { Check, ExternalLink, KeyRound, Loader2, Pencil, PlugZap, Plus, Trash2, X } from "lucide-react";
import { apiFetch } from "./api";
import { confirmDialog } from "./DialogHost";
import { errorMessage } from "./format";
import { CopyButton, SlidingTabs, VlSelect } from "./FormControls";
import { useAsyncStatus } from "./hooks";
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
  const saveSt = useAsyncStatus();
  const [testingId, setTestingId] = useState<string | null>(null);
  const { busy: saving, error, setError } = saveSt;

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

  const runBusy = (work: () => Promise<void>) => {
    if (saveSt.busy) return;
    void saveSt.run(work);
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
    <>
      <div className="acc-sec-head">
        <div className="acc-sec-head-text">
          <h2 className="acc-sec-title">大模型凭证</h2>
          <p className="acc-sec-sub">
            托管云电脑 Agent 厂商账号（AES-256-GCM 加密存储{providers.length > 0 ? ` · ${providers.length} 厂商` : ""}）；模型与思考强度在启动时按需选择。
          </p>
        </div>
        {!draft && (
          <button
            type="button"
            className="acc-icon-btn is-primary"
            disabled={providers.length === 0}
            title={loading && providers.length === 0 ? "正在加载厂商目录…" : "新增厂商账号"}
            aria-label="新增厂商账号"
            onClick={() => {
              const first = providers[0]; if (!first) return;
              setError("");
              setDraft({ id: null, name: "", provider: first.id, authMode: !first.supportsApiKey && first.supportsOAuth ? "OAUTH" : "API_KEY", baseUrl: "", userAgent: "", apiKey: "", testModel: "" });
            }}
          >
            {loading && providers.length === 0 ? <Loader2 size={14} className="vl-spin" /> : <Plus size={15} />}
          </button>
        )}
      </div>

      {(catalogError || error) && (
        <div className="acc-llm-notice vlm-stack vlm-gap-xs">
          {catalogError && (
            <p className="acc-error" role="alert">
              托管 Agent 厂商目录未就绪：{catalogError}（请确认中央服务端已升级并在 central.yaml 设置 agent.enabled: true）
            </p>
          )}
          {error && <p className="acc-error" role="alert">{error}</p>}
        </div>
      )}

      {oauthFlow && (
        <div className="acc-group">
          <div className="acc-group-body">
            <div className="acc-llm-panel-head">
              <strong><KeyRound size={14} /> OAuth 授权登录 · {oauthFlow.provider}</strong>
              <button type="button" className="acc-icon-btn" onClick={handleCancelOAuth} title="取消授权" aria-label="取消授权">
                <X size={14} />
              </button>
            </div>
            {oauthFlow.deviceCode && oauthFlow.verificationUri && (
              <>
                <p className="acc-desc is-muted">请打开下方授权页并输入设备码完成登录，授权通过后本页面将自动保存账号：</p>
                <div className="acc-row" style={{ padding: "8px 0 0" }}>
                  <code className="vlm-mono acc-code is-device">{oauthFlow.deviceCode}</code>
                  <div className="acc-icon-group">
                    <CopyButton iconOnly text={oauthFlow.deviceCode} label="复制设备码" className="acc-icon-btn" iconSize={14} />
                    <a className="vlm-btn vlm-btn-cta vlm-btn-sm" style={{ marginLeft: 4 }} href={oauthFlow.verificationUri} target="_blank" rel="noreferrer">
                      <ExternalLink size={12} /> 打开授权页
                    </a>
                  </div>
                </div>
              </>
            )}
            {oauthFlow.authUrl && (
              <div className="acc-actions">
                <a className="vlm-btn vlm-btn-cta vlm-btn-sm" href={oauthFlow.authUrl} target="_blank" rel="noreferrer">
                  <ExternalLink size={12} /> 前往厂商授权页
                </a>
                {oauthFlow.instructions && <span className="acc-desc is-muted">{oauthFlow.instructions}</span>}
              </div>
            )}
            {oauthFlow.status === "AWAITING_INPUT" && (
              <form
                className="vl-form acc-form"
                onSubmit={e => {
                  e.preventDefault();
                  if (!oauthInput.trim()) return;
                  setError("");
                  void apiFetch(`/api/agent/oauth/${encodeURIComponent(oauthFlow.flowId)}/input`, { method: "POST", body: JSON.stringify({ value: oauthInput.trim() }) })
                    .then(() => { setOauthInput(""); setOauthFlow(prev => (prev ? { ...prev, status: "STARTING" } : null)); })
                    .catch(err => setError(errorMessage(err)));
                }}
              >
                <label>
                  <span>{oauthFlow.promptMessage || "请粘贴授权码或回调 URL"}</span>
                  <div className="vl-code-row">
                    <input required value={oauthInput} onChange={e => setOauthInput(e.target.value)} placeholder={oauthFlow.promptPlaceholder || "粘贴 code 或回调 URL"} />
                    <button type="submit" className="acc-icon-btn is-primary" title="提交授权码" aria-label="提交授权码">
                      <Check size={14} />
                    </button>
                  </div>
                </label>
              </form>
            )}
            {oauthFlow.status === "STARTING" && <p className="acc-desc is-muted">正在等待授权完成…</p>}
          </div>
        </div>
      )}

      {draft && selectedProvider ? (
        <form className="acc-group" onSubmit={handleSave}>
          <div className="vl-form acc-form acc-group-body">
            <div className="acc-llm-grid-3">
              <label>
                <span>模型厂商</span>
                <VlSelect
                  searchable
                  searchPlaceholder="搜索厂商（如 openai / codex / claude / deepseek / opencode）…"
                  value={draft.provider}
                  onChange={v => {
                    const next = providers.find(p => p.id === v); if (!next) return;
                    setDraft({ ...draft, provider: v, authMode: !next.supportsApiKey && next.supportsOAuth ? "OAUTH" : (!next.supportsOAuth ? "API_KEY" : draft.authMode) });
                  }}
                  options={providerOptions}
                />
              </label>
              <label>
                <span>账号名称</span>
                <input required value={draft.name} onChange={e => setDraft({ ...draft, name: e.target.value })} placeholder={`如 ${selectedProvider.name}`} />
              </label>
              <label>
                <span>自定义 Base URL（可选，仅 https://）</span>
                <input value={draft.baseUrl} onChange={e => setDraft({ ...draft, baseUrl: e.target.value })} placeholder={selectedProvider.baseUrl || "留空使用官方默认端点"} />
              </label>
            </div>
            <label>
              <span>自定义 User-Agent（可选，留空沿用 pi 默认）</span>
              <input value={draft.userAgent} maxLength={256} onChange={e => setDraft({ ...draft, userAgent: e.target.value })} placeholder="如 opencode/2.7.0（同时关闭 pi 归属头）" />
              <div className="acc-ua-presets">
                <span className="acc-label">快捷预设：</span>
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
              <SlidingTabs<"API_KEY" | "OAUTH">
                ariaLabel="认证方式"
                value={draft.authMode}
                onChange={v => setDraft({ ...draft, authMode: v })}
                items={[
                  { value: "API_KEY", label: "API Key 认证" },
                  { value: "OAUTH", label: <><KeyRound size={12} /> {selectedProvider.oauthLabel || "OAuth 订阅登录"}</> },
                ]}
              />
            )}
            {draft.authMode === "OAUTH" && selectedProvider.supportsOAuth ? (
              <div className="acc-llm-oauth-box">
                <div className="acc-llm-oauth-copy">
                  <strong>{selectedProvider.oauthLabel || "OAuth 订阅登录"}</strong>
                  <p>无需 API Key，点击右侧按钮获取设备码或授权链接登录官方订阅账号，令牌自动加密托管并续期。</p>
                </div>
                <button type="button" className="vlm-btn vlm-btn-cta" disabled={saving || Boolean(oauthFlow)} onClick={handleStartOAuth}>
                  <KeyRound size={13} /> {oauthFlow ? "授权进行中…" : "开始 OAuth 登录"}
                </button>
              </div>
            ) : (
              <div className="acc-llm-grid-2">
                <label>
                  <span>API Key</span>
                  <input type="password" required={!draft.id} value={draft.apiKey} onChange={e => setDraft({ ...draft, apiKey: e.target.value })} placeholder={draft.id ? "留空保持原凭据不变" : "输入厂商 API Key"} />
                </label>
                {selectedProvider.models.length === 0 && (
                  <label>
                    <span>测试用模型 ID（仅测试连通性时使用）</span>
                    <input value={draft.testModel} onChange={e => setDraft({ ...draft, testModel: e.target.value })} placeholder="如 gpt-5 / deepseek-reasoner" />
                  </label>
                )}
              </div>
            )}
          </div>
          <div className="acc-group-foot">
            <button
              type="button"
              className="acc-icon-btn is-subtle"
              disabled={saving}
              onClick={() => { setDraft(null); handleCancelOAuth(); }}
              title="取消"
              aria-label="取消"
            >
              <X size={14} />
            </button>
            <button
              type="button"
              className="acc-icon-btn is-subtle"
              disabled={Boolean(testingId) || (draft.authMode === "OAUTH" && !draft.id)}
              onClick={() => void handleTest(null)}
              title={draft.authMode === "OAUTH" && !draft.id ? "请先完成 OAuth 授权后再测试连通性" : (testingId === "__draft__" ? "正在测试连通性…" : "测试连通性")}
              aria-label="测试连通性"
            >
              <PlugZap size={14} className={testingId === "__draft__" ? "vl-spin" : undefined} />
            </button>
            {(draft.authMode === "API_KEY" || draft.id) && (
              <button type="submit" className="acc-icon-btn is-primary" disabled={saving} title={saving ? "保存中…" : "保存厂商账号"} aria-label="保存厂商账号">
                {saving ? <Loader2 size={14} className="vl-spin" /> : <Check size={14} />}
              </button>
            )}
          </div>
        </form>
      ) : (
        <div className="acc-group">
          {loading ? (
            <p className="acc-llm-empty">正在加载厂商账号与目录…</p>
          ) : profiles.length === 0 ? (
            <p className="acc-llm-empty">尚未配置任何厂商账号。点击右上角 + 按钮即可接入 {providers.length || "40+"} 个厂商的 API Key 或 OAuth 订阅。</p>
          ) : (
            profiles.map(p => (
              <div key={p.id} className="acc-row">
                <div className="acc-row-meta">
                  <div className="acc-llm-row-title">
                    <strong>{p.name}</strong>
                    <span className="vlm-stamp vlm-tone-celadon vlm-mono acc-stamp">{p.provider}</span>
                    {p.authType === "OAUTH" && <span className="vlm-stamp vlm-tone-jade acc-stamp">OAuth 订阅</span>}
                  </div>
                  <div className="acc-llm-meta">
                    <span>凭据：<code className="vlm-mono">{p.keyHint}</code></span>
                    <span>Endpoint：<code className="vlm-mono">{p.baseUrl || "官方默认"}</code></span>
                    {p.userAgent && <span>UA：<code className="vlm-mono">{p.userAgent}</code></span>}
                  </div>
                </div>
                <div className="acc-row-ctrl">
                  <div className="acc-icon-group">
                    <button
                      type="button"
                      className={`acc-icon-btn${testingId === p.id ? " is-active" : ""}`}
                      disabled={Boolean(testingId)}
                      onClick={() => void handleTest(p.id)}
                      title={testingId === p.id ? "正在测试连通性…" : "测试连通性"}
                      aria-label={`测试 ${p.name} 连通性`}
                    >
                      <PlugZap size={14} className={testingId === p.id ? "vl-spin" : undefined} />
                    </button>
                    <button
                      type="button"
                      className="acc-icon-btn"
                      disabled={providers.length === 0}
                      onClick={() => setDraft({ id: p.id, name: p.name, provider: p.provider, authMode: p.authType, baseUrl: p.baseUrl || "", userAgent: p.userAgent || "", apiKey: "", testModel: "" })}
                      title="编辑厂商账号"
                      aria-label={`编辑 ${p.name}`}
                    >
                      <Pencil size={14} />
                    </button>
                    <span className="acc-icon-sep" aria-hidden="true" />
                    <button
                      type="button"
                      className="acc-icon-btn is-danger"
                      onClick={() => void handleDelete(p)}
                      title="删除厂商账号"
                      aria-label={`删除 ${p.name}`}
                    >
                      <Trash2 size={14} />
                    </button>
                  </div>
                </div>
              </div>
            ))
          )}
        </div>
      )}
    </>
  );
}
