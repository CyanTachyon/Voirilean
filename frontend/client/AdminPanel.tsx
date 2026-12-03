import { useCallback, useEffect, useState, type FormEvent } from "react";
import { Shield } from "lucide-react";
import { apiFetch, type AdminCampaignView, type AdminUserView, type Slice, type UserProfile } from "./api";

export function AdminPanel({ user, onRefreshSnapshot }: { user: UserProfile | null; onRefreshSnapshot: () => void }) {
  const [usersSlice, setUsersSlice] = useState<Slice<AdminUserView> | null>(null);
  const [campaigns, setCampaigns] = useState<AdminCampaignView[]>([]);

  // Card creation form
  const [cardId, setCardId] = useState("");
  const [cardTitle, setCardTitle] = useState("");
  const [cardKind, setCardKind] = useState<"PROOF" | "MATH" | "DESIGN" | "MAINTENANCE">("PROOF");
  const [cardCampaignId, setCardCampaignId] = useState("");
  const [cardDeps, setCardDeps] = useState("");
  const [cardPaths, setCardPaths] = useState("");
  const [cardScope, setCardScope] = useState("");
  const [cardDesc, setCardDesc] = useState("");

  // Campaign management form
  const [editingCampaignId, setEditingCampaignId] = useState<string | null>(null);
  const [campId, setCampId] = useState("");
  const [campTitle, setCampTitle] = useState("");
  const [campGoal, setCampGoal] = useState("");
  const [campDocPath, setCampDocPath] = useState("");
  const [campRootCards, setCampRootCards] = useState("");
  const [campIsCurrent, setCampIsCurrent] = useState(true);

  const [message, setMessage] = useState("");
  const [error, setError] = useState("");

  const loadUsers = useCallback(async () => {
    if (!user || user.permission !== "ADMIN") return;
    try {
      const slice = await apiFetch<Slice<AdminUserView>>("/api/admin/users?begin=0&count=50");
      setUsersSlice(slice);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  }, [user]);

  const loadCampaigns = useCallback(async () => {
    if (!user || user.permission !== "ADMIN") return;
    try {
      const list = await apiFetch<AdminCampaignView[]>("/api/admin/campaigns");
      setCampaigns(list);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  }, [user]);

  useEffect(() => {
    void loadUsers();
    void loadCampaigns();
  }, [loadUsers, loadCampaigns]);

  if (!user || user.permission !== "ADMIN") {
    return (
      <section className="vl-panel">
        <h2>系统管理</h2>
        <p className="muted">仅管理员可以访问任务卡发布、攻坚目标与用户权限管理。</p>
      </section>
    );
  }

  const resetCampaignForm = () => {
    setEditingCampaignId(null);
    setCampId("");
    setCampTitle("");
    setCampGoal("");
    setCampDocPath("");
    setCampRootCards("");
    setCampIsCurrent(true);
  };

  const saveCampaign = async (e: FormEvent) => {
    e.preventDefault();
    setError("");
    setMessage("");
    const id = (editingCampaignId || campId).trim();
    const rootCardIds = campRootCards.split(/[\n,]/).map(s => s.trim()).filter(Boolean);
    const existing = campaigns.find(c => c.id === id);
    try {
      const saved = await apiFetch<AdminCampaignView>(
        editingCampaignId ? `/api/admin/campaigns/${encodeURIComponent(editingCampaignId)}` : "/api/admin/campaigns",
        {
          method: editingCampaignId ? "PUT" : "POST",
          body: JSON.stringify({
            id,
            title: campTitle.trim(),
            goal: campGoal.trim(),
            documentPath: campDocPath.trim() || null,
            rootCardIds,
            gates: existing?.gates ?? [],
            isCurrent: campIsCurrent,
          }),
        }
      );
      setMessage(`已${editingCampaignId ? "更新" : "保存"}攻坚目标 ${saved.id}${saved.isCurrent ? "（当前主目标）" : ""}`);
      resetCampaignForm();
      await loadCampaigns();
      onRefreshSnapshot();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const toggleCurrentCampaign = async (c: AdminCampaignView) => {
    setError("");
    setMessage("");
    try {
      await apiFetch<AdminCampaignView>(`/api/admin/campaigns/${encodeURIComponent(c.id)}`, {
        method: "PUT",
        body: JSON.stringify({
          id: c.id,
          title: c.title,
          goal: c.goal,
          documentPath: c.documentPath || null,
          rootCardIds: c.rootCardIds,
          gates: c.gates,
          isCurrent: !c.isCurrent,
        }),
      });
      setMessage(!c.isCurrent ? `已将 ${c.id} 设为当前攻坚目标` : `已取消 ${c.id} 的当前攻坚状态`);
      await loadCampaigns();
      onRefreshSnapshot();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const startEditCampaign = (c: AdminCampaignView) => {
    setEditingCampaignId(c.id);
    setCampId(c.id);
    setCampTitle(c.title);
    setCampGoal(c.goal);
    setCampDocPath(c.documentPath || "");
    setCampRootCards(c.rootCardIds.join(", "));
    setCampIsCurrent(c.isCurrent);
    setError("");
  };

  const removeCampaign = async (c: AdminCampaignView) => {
    setError("");
    setMessage("");
    try {
      await apiFetch(`/api/admin/campaigns/${encodeURIComponent(c.id)}`, { method: "DELETE" });
      if (editingCampaignId === c.id) resetCampaignForm();
      setMessage(`已删除攻坚目标 ${c.id}`);
      await loadCampaigns();
      onRefreshSnapshot();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const createCard = async (e: FormEvent) => {
    e.preventDefault();
    setError("");
    setMessage("");
    try {
      const dependsOn = cardDeps.split(",").map(s => s.trim()).filter(Boolean);
      const ownedPaths = cardPaths.split(/[\n,]/).map(s => s.trim()).filter(Boolean);
      await apiFetch("/api/admin/cards", {
        method: "POST",
        body: JSON.stringify({
          id: cardId.trim(),
          title: cardTitle.trim(),
          kind: cardKind,
          groupCode: cardId.trim().slice(0, 1).toUpperCase() || "G",
          campaignId: cardCampaignId || undefined,
          dependsOn,
          ownedPaths,
          scope: cardScope,
          description: cardDesc,
        }),
      });
      setMessage(`已创建任务卡 ${cardId.trim()}`);
      setCardId("");
      setCardTitle("");
      setCardCampaignId("");
      setCardPaths("");
      setCardDeps("");
      setCardScope("");
      setCardDesc("");
      onRefreshSnapshot();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const toggleAdmin = async (u: AdminUserView) => {
    setError("");
    try {
      const next = u.permission === "ADMIN" ? "USER" : "ADMIN";
      await apiFetch(`/api/admin/users/${u.id}`, {
        method: "PATCH",
        body: JSON.stringify({ permission: next }),
      });
      await loadUsers();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const toggleDisabled = async (u: AdminUserView) => {
    setError("");
    try {
      await apiFetch(`/api/admin/users/${u.id}`, {
        method: "PATCH",
        body: JSON.stringify({ disabled: !u.disabled }),
      });
      await loadUsers();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  return (
    <section className="vl-panel" aria-label="管理员控制台">
      <div className="vl-panel-head">
        <div>
          <div className="eyebrow">ADMINISTRATION</div>
          <h1><Shield size={20} /> 系统管理</h1>
        </div>
      </div>

      {error && <p className="vl-error" role="alert">{error}</p>}
      {message && <p className="vl-success" role="status">{message}</p>}

      <div className="vl-admin-grid">
        <div className="vl-card-box">
          <h3>攻坚目标管理 ({campaigns.length})</h3>
          {campaigns.length === 0 ? (
            <p className="muted">暂无已配置的攻坚目标。设置“设为当前攻坚”后，“项目情况”顶部会显示对应的攻坚范围切换。</p>
          ) : (
            <div className="vl-campaign-list">
              {campaigns.map(c => (
                <article className={`vl-campaign-item ${c.isCurrent ? "current" : ""}`} key={c.id}>
                  <div className="vl-campaign-item-head">
                    <div>
                      <strong>{c.id}</strong>
                      <span> · {c.title}</span>
                    </div>
                    {c.isCurrent && <span className="vl-badge">当前攻坚</span>}
                  </div>
                  {c.goal && <p>{c.goal}</p>}
                  <div className="vl-campaign-meta">
                    <span>根任务：{c.rootCardIds.length ? c.rootCardIds.join(", ") : "无"}</span>
                    {c.documentPath && <span>计划文档：{c.documentPath}</span>}
                  </div>
                  <div className="vl-campaign-item-actions">
                    <button type="button" onClick={() => void toggleCurrentCampaign(c)}>
                      {c.isCurrent ? "取消当前" : "设为当前"}
                    </button>
                    <button type="button" onClick={() => startEditCampaign(c)}>编辑</button>
                    <button type="button" className="danger" onClick={() => void removeCampaign(c)}>删除</button>
                  </div>
                </article>
              ))}
            </div>
          )}

          <form className="vl-form" onSubmit={saveCampaign}>
            <h4>{editingCampaignId ? `编辑攻坚目标 · ${editingCampaignId}` : "创建 / 更新攻坚目标"}</h4>
            <label>
              <span>攻坚编号 (ID)</span>
              <input
                required
                disabled={!!editingCampaignId}
                value={campId}
                onChange={e => setCampId(e.target.value)}
                placeholder="例如 Q03 或 MAIN"
              />
            </label>
            <label>
              <span>攻坚标题</span>
              <input required value={campTitle} onChange={e => setCampTitle(e.target.value)} placeholder="阶段核心目标标题" />
            </label>
            <label>
              <span>目标说明</span>
              <textarea rows={2} value={campGoal} onChange={e => setCampGoal(e.target.value)} placeholder="简述本次攻坚的数学与工程范围" />
            </label>
            <label>
              <span>根任务列表 rootCardIds（逗号或换行分隔，自动包含其依赖闭包）</span>
              <input value={campRootCards} onChange={e => setCampRootCards(e.target.value)} placeholder="例如 C01, C02, C03" />
            </label>
            <label>
              <span>攻坚计划文档路径（可选）</span>
              <input value={campDocPath} onChange={e => setCampDocPath(e.target.value)} placeholder="docs/README.md" />
            </label>
            <label className="vl-checkbox">
              <input type="checkbox" checked={campIsCurrent} onChange={e => setCampIsCurrent(e.target.checked)} />
              <span>设为当前攻坚目标（将自动取消其他攻坚的“当前”状态）</span>
            </label>
            <div className="vl-form-actions">
              {editingCampaignId && <button type="button" onClick={resetCampaignForm}>取消编辑</button>}
              <button type="submit" className="primary">{editingCampaignId ? "保存修改" : "保存攻坚目标"}</button>
            </div>
          </form>
        </div>

        <form className="vl-form vl-card-box" onSubmit={createCard}>
          <h3>创建新任务卡</h3>
          <label>
            <span>任务编号 (ID)</span>
            <input required value={cardId} onChange={e => setCardId(e.target.value)} placeholder="例如 C02a" />
          </label>
          <label>
            <span>标题</span>
            <input required value={cardTitle} onChange={e => setCardTitle(e.target.value)} placeholder="任务标题" />
          </label>
          <label>
            <span>类型</span>
            <select value={cardKind} onChange={e => setCardKind(e.target.value as typeof cardKind)}>
              <option value="PROOF">PROOF</option>
              <option value="MATH">MATH</option>
              <option value="DESIGN">DESIGN</option>
              <option value="MAINTENANCE">MAINTENANCE</option>
            </select>
          </label>
          <label>
            <span>所属攻坚（可选）</span>
            <select value={cardCampaignId} onChange={e => setCardCampaignId(e.target.value)}>
              <option value="">不归属特定攻坚</option>
              {campaigns.map(c => (
                <option key={c.id} value={c.id}>{c.id} · {c.title}</option>
              ))}
            </select>
          </label>
          <label>
            <span>前置依赖（逗号分隔）</span>
            <input value={cardDeps} onChange={e => setCardDeps(e.target.value)} placeholder="例如 P01, P02" />
          </label>
          <label>
            <span>允许修改路径 ownedPaths（每行或逗号分隔）</span>
            <textarea required rows={3} value={cardPaths} onChange={e => setCardPaths(e.target.value)} placeholder="DeformationQuantization/Example.lean" />
          </label>
          <label>
            <span>范围与假设摘要</span>
            <input value={cardScope} onChange={e => setCardScope(e.target.value)} />
          </label>
          <label>
            <span>详细描述 (Markdown)</span>
            <textarea rows={4} value={cardDesc} onChange={e => setCardDesc(e.target.value)} />
          </label>
          <button type="submit" className="primary">创建任务卡</button>
        </form>

        <div className="vl-card-box">
          <h3>用户列表 ({usersSlice?.totalSize ?? 0})</h3>
          <div className="vl-user-table-wrap">
            <table className="vl-user-table">
              <thead>
                <tr>
                  <th>用户</th>
                  <th>权限</th>
                  <th>状态</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {(usersSlice?.list || []).map(u => (
                  <tr key={u.id}>
                    <td><strong>{u.username}</strong><br /><small className="muted">{u.displayName}</small></td>
                    <td>{u.permission}</td>
                    <td>{u.disabled ? "已禁用" : "正常"}</td>
                    <td>
                      <button type="button" onClick={() => void toggleAdmin(u)}>
                        {u.permission === "ADMIN" ? "降为 USER" : "设为 ADMIN"}
                      </button>{" "}
                      <button type="button" onClick={() => void toggleDisabled(u)}>
                        {u.disabled ? "启用" : "禁用"}
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </section>
  );
}
