import { useEffect, useState, type FormEvent } from "react";
import { X } from "lucide-react";
import { apiFetch } from "../api";
import { VlSelect } from "../FormControls";
import type { ProjectSummary } from "../schema";

type CreateCardKind = "SPEC" | "PROOF" | "MATH" | "DESIGN" | "MAINTENANCE";

export function CreateCardModal({
  open,
  project,
  onClose,
  onCreated,
}: {
  open: boolean;
  project: ProjectSummary | null;
  onClose: () => void;
  onCreated: (cardCode: string) => Promise<void>;
}) {
  const [cardCode, setCardCode] = useState("");
  const [cardTitle, setCardTitle] = useState("");
  const [cardKind, setCardKind] = useState<CreateCardKind>("PROOF");
  const [cardDeps, setCardDeps] = useState("");
  const [cardPaths, setCardPaths] = useState("src/Impl/CustomLemma.lean");
  const [cardTargetCode, setCardTargetCode] = useState("");
  const [cardScope, setCardScope] = useState("");
  const [cardDesc, setCardDesc] = useState("");
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState("");

  useEffect(() => {
    if (!open) return;
    setError("");
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open, onClose]);

  if (!open || !project) return null;

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (creating) return;
    setCreating(true);
    setError("");
    try {
      const code = cardCode.trim();
      const dependsOn = cardDeps.split(",").map(s => s.trim()).filter(Boolean);
      const ownedPaths = cardPaths.split(/[\n,]/).map(s => s.trim()).filter(Boolean);
      await apiFetch("/api/admin/cards", {
        method: "POST",
        body: JSON.stringify({
          projectId: project.id,
          code,
          title: cardTitle.trim(),
          kind: cardKind,
          groupCode: code.slice(0, 1).toUpperCase() || "G",
          dependsOn,
          ownedPaths,
          targetCode: cardTargetCode.trim() || null,
          scope: cardScope,
          description: cardDesc,
        }),
      });
      setCardCode("");
      setCardTitle("");
      setCardDeps("");
      setCardTargetCode("");
      setCardScope("");
      setCardDesc("");
      await onCreated(code);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setCreating(false);
    }
  };

  return (
    <div className="vl-modal-backdrop" onClick={onClose}>
      <div className="vl-modal vl-modal-wide" role="dialog" aria-modal="true" aria-label="创建任务卡" onClick={e => e.stopPropagation()}>
        <div className="vl-modal-head">
          <h3>在项目 {project.slug} 创建独立任务卡</h3>
          <button type="button" className="icon-button" onClick={onClose} aria-label="关闭"><X size={16} /></button>
        </div>
        <form className="vl-form" onSubmit={handleSubmit}>
          <div className="vl-stat-row">
            <label><span>卡片代号 Code</span><input required value={cardCode} onChange={e => setCardCode(e.target.value)} placeholder="如 L01" /></label>
            <label><span>标题</span><input required value={cardTitle} onChange={e => setCardTitle(e.target.value)} /></label>
            <label>
              <span>类型</span>
              <VlSelect
                ariaLabel="任务卡类型"
                value={cardKind}
                options={[
                  { value: "PROOF", label: "PROOF" },
                  { value: "SPEC", label: "SPEC (公共定义)" },
                  { value: "MATH", label: "MATH" },
                  { value: "DESIGN", label: "DESIGN" },
                  { value: "MAINTENANCE", label: "MAINTENANCE" },
                ]}
                onChange={v => {
                  const nextKind = v as CreateCardKind;
                  setCardKind(nextKind);
                  if (nextKind === "SPEC" && cardPaths === "src/Impl/CustomLemma.lean") {
                    setCardPaths("src/Specs/CustomDefs.lean");
                  } else if (nextKind !== "SPEC" && cardPaths === "src/Specs/CustomDefs.lean") {
                    setCardPaths("src/Impl/CustomLemma.lean");
                  }
                }}
              />
            </label>
          </div>
          <label><span>前置依赖（逗号分隔代号）</span><input value={cardDeps} onChange={e => setCardDeps(e.target.value)} placeholder="如 C01, C02" /></label>
          <label><span>{cardKind === "SPEC" ? "ownedPaths (SPEC 卡须含至少一个 src/Specs/*.lean，可选辅助 src/Impl/)" : "ownedPaths (必须位于 src/Impl/)"}</span><textarea required rows={2} value={cardPaths} onChange={e => setCardPaths(e.target.value)} /></label>
          <label><span>锁定目标 Lean 代码 (src/Targets/&lt;Code&gt;.lean)</span><textarea required rows={4} value={cardTargetCode} onChange={e => setCardTargetCode(e.target.value)} placeholder={"import Impl.CustomLemma\n\ntheorem verify_l01 : ..."} /></label>
          <label><span>范围摘要</span><input value={cardScope} onChange={e => setCardScope(e.target.value)} /></label>
          <label><span>详细描述</span><textarea rows={2} value={cardDesc} onChange={e => setCardDesc(e.target.value)} /></label>
          {error && <p className="vl-error" role="alert">{error}</p>}
          <div className="vl-form-actions">
            <button type="button" onClick={onClose} disabled={creating}>取消</button>
            <button type="submit" className="primary" disabled={creating}>{creating ? "创建中…" : "创建任务卡"}</button>
          </div>
        </form>
      </div>
    </div>
  );
}
