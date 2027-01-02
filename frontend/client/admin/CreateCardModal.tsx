import { useEffect, useMemo, useState, type FormEvent } from "react";
import { apiFetch } from "../api";
import { CARD_STATUS_NAMES } from "../domain";
import { splitDelimitedList } from "../format";
import { VlSelect } from "../FormControls";
import { useAsyncStatus } from "../hooks";
import { Modal } from "../Modal";
import type { ProjectCardItem, ProjectSummary } from "../schema";

type CreateCardKind = "PROOF" | "SPEC" | "MAINTENANCE";

function suggestRepairCode(targetCode: string, existingCodes: Set<string>): string {
  const base = `FIX_${targetCode}`;
  if (!existingCodes.has(base)) return base;
  let i = 2;
  while (existingCodes.has(`${base}_${i}`)) i++;
  return `${base}_${i}`;
}

export function CreateCardModal({
  open,
  project,
  existingCards = [],
  prefillTargetCard = null,
  onClose,
  onCreated,
}: {
  open: boolean;
  project: ProjectSummary | null;
  existingCards?: ProjectCardItem[];
  prefillTargetCard?: ProjectCardItem | null;
  onClose: () => void;
  onCreated: (cardCode: string) => Promise<void>;
}) {
  const modRoot = project?.moduleRoot || "Project";
  const defaultImplPath = `src/${modRoot}/Impl/CustomLemma.lean`;
  const defaultSpecPath = `src/${modRoot}/Specs/CustomDefs.lean`;

  const [cardCode, setCardCode] = useState("");
  const [cardTitle, setCardTitle] = useState("");
  const [cardKind, setCardKind] = useState<CreateCardKind>("PROOF");
  const [cardPriority, setCardPriority] = useState("100");
  const [cardDeps, setCardDeps] = useState("");
  const [cardPaths, setCardPaths] = useState(defaultImplPath);
  const [cardTargetCode, setCardTargetCode] = useState("");
  const [cardDesc, setCardDesc] = useState("");
  const createSt = useAsyncStatus();
  const creating = createSt.busy;
  const error = createSt.error;

  const existingCodeSet = useMemo(() => new Set(existingCards.map(c => c.code)), [existingCards]);
  const repairableTargets = useMemo(() => {
    const list = existingCards.filter(c => !["error", "canceled"].includes(c.status) && Boolean(c.targetPath));
    if (prefillTargetCard?.targetPath && !list.some(c => c.code === prefillTargetCard.code)) {
      return [prefillTargetCard, ...list];
    }
    return list;
  }, [existingCards, prefillTargetCard]);

  useEffect(() => {
    if (!open) return;
    createSt.clear();
    const repair = prefillTargetCard?.targetPath ? prefillTargetCard : null;
    setCardKind(repair ? "MAINTENANCE" : "PROOF");
    setCardCode(repair ? suggestRepairCode(repair.code, existingCodeSet) : "");
    setCardTitle(repair ? `修复 ${repair.code} 目标契约` : "");
    setCardPriority(repair ? "200" : "100");
    setCardDeps("");
    setCardPaths(repair ? repair.targetPath! : defaultImplPath);
    setCardTargetCode("");
    setCardDesc(repair ? `修复卡片 ${repair.code} (${repair.title}) 的锁定目标文件 ${repair.targetPath}。` : "");
  }, [open, prefillTargetCard, existingCodeSet, defaultImplPath, createSt.clear]);

  if (!project) return null;

  const selectedPaths = splitDelimitedList(cardPaths);
  const selectedPathSet = new Set(selectedPaths);

  const toggleTargetPath = (targetCard: ProjectCardItem) => {
    if (!targetCard.targetPath) return;
    const exists = selectedPathSet.has(targetCard.targetPath);
    const next = exists
      ? selectedPaths.filter(p => p !== targetCard.targetPath)
      : [...selectedPaths, targetCard.targetPath];
    setCardPaths(next.join("\n"));
    if (!exists) {
      if (!cardCode.trim()) setCardCode(suggestRepairCode(targetCard.code, existingCodeSet));
      if (!cardTitle.trim()) setCardTitle(`修复 ${targetCard.code} 目标契约`);
    }
  };

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (creating) return;
    const code = cardCode.trim();
    const prio = Number.parseInt(cardPriority.trim(), 10);
    const ok = await createSt.run(async () => {
      await apiFetch("/api/admin/cards", {
        method: "POST",
        body: JSON.stringify({
          projectId: project.id,
          code,
          title: cardTitle.trim(),
          kind: cardKind,
          priority: Number.isFinite(prio) ? prio : 0,
          dependsOn: cardDeps.split(",").map(s => s.trim()).filter(Boolean),
          ownedPaths: selectedPaths,
          targetCode: cardTargetCode.trim() || null,
          description: cardDesc,
        }),
      });
      setCardCode(""); setCardTitle(""); setCardDeps("");
      setCardTargetCode(""); setCardDesc("");
      await onCreated(code);
      return true;
    });
    void ok;
  };

  return (
    <Modal
      open={open}
      wide
      modalClassName="gov-modal-lg"
      title={prefillTargetCard ? `为 ${project.id}:${prefillTargetCard.code} 创建修复维护卡` : `在项目 ${project.id} 创建独立任务卡`}
      ariaLabel={prefillTargetCard ? `修复 ${prefillTargetCard.code} 目标契约` : "创建任务卡"}
      onClose={onClose}
      footer={(
        <>
          <button type="button" className="vlm-btn" onClick={onClose} disabled={creating}>取消</button>
          <button type="submit" form="vl-create-card-form" className="vlm-btn vlm-btn-cta" disabled={creating}>
            {creating ? "创建中…" : "创建任务卡"}
          </button>
        </>
      )}
    >
      <form id="vl-create-card-form" className="vl-form" onSubmit={handleSubmit}>
        <div className="vl-stat-row">
          <label><span>卡片代号 Code</span><input required value={cardCode} onChange={e => setCardCode(e.target.value)} placeholder={cardKind === "MAINTENANCE" ? "如 FIX_C03" : "如 L01"} /></label>
          <label><span>标题</span><input required value={cardTitle} onChange={e => setCardTitle(e.target.value)} /></label>
          <label>
            <span>类型</span>
            <VlSelect
              ariaLabel="任务卡类型"
              value={cardKind}
              options={[
                { value: "PROOF", label: "PROOF (证明卡)" },
                { value: "SPEC", label: "SPEC (公共定义)" },
                { value: "MAINTENANCE", label: "MAINTENANCE (维护/修复卡)" },
              ]}
              onChange={v => {
                const nextKind = v as CreateCardKind;
                setCardKind(nextKind);
                if (nextKind === "SPEC" && (cardPaths === defaultImplPath || !cardPaths.trim())) {
                  setCardPaths(defaultSpecPath);
                } else if (nextKind === "PROOF" && (cardPaths === defaultSpecPath || !cardPaths.trim())) {
                  setCardPaths(defaultImplPath);
                } else if (nextKind === "MAINTENANCE") {
                  setCardPriority("200");
                  if (cardPaths === defaultImplPath || cardPaths === defaultSpecPath) {
                    setCardPaths("");
                  }
                }
              }}
            />
          </label>
        </div>

        <div className="vl-stat-row">
          <label><span>前置依赖（逗号分隔代号）</span><input value={cardDeps} onChange={e => setCardDeps(e.target.value)} placeholder="如 C01, C02" /></label>
          <label><span>优先级 Priority</span><input type="number" value={cardPriority} onChange={e => setCardPriority(e.target.value)} /></label>
        </div>

        {cardKind === "MAINTENANCE" && (
          <div className="gov-form-sec">
            <span style={{ fontSize: 12, fontWeight: 500, color: "var(--vl-m-muted)" }}>快捷选择待修复的目标卡片</span>
            {repairableTargets.length > 0 ? (
              <div className="gov-chip-strip">
                {repairableTargets.map(c => {
                  const active = Boolean(c.targetPath && selectedPathSet.has(c.targetPath));
                  return (
                    <button
                      key={c.code}
                      type="button"
                      className={`gov-chip${active ? " is-active" : ""}`}
                      onClick={() => toggleTargetPath(c)}
                      title={`${c.title} (${CARD_STATUS_NAMES[c.status] || c.status})`}
                    >
                      <span className={`vl-dot dot-${c.status}`} />
                      <code>{c.code}</code>
                      <small>{CARD_STATUS_NAMES[c.status] || c.status}</small>
                    </button>
                  );
                })}
              </div>
            ) : (
              <p className="gov-sec-sub">当前项目暂无带锁定目标文件的已有卡片，可直接填写 <code>src/{modRoot}/Specs/</code>、<code>src/{modRoot}/Impl/</code> 或 <code>OVERVIEW.md</code>。</p>
            )}
          </div>
        )}

        <label>
          <span>
            {cardKind === "MAINTENANCE"
              ? `自有代码路径（可自由组合已有卡 src/Targets/<Code>.lean、src/${modRoot}/Specs/、src/${modRoot}/Impl/、OVERVIEW.md，每行或逗号分隔）`
              : cardKind === "SPEC"
                ? `自有代码路径（SPEC 卡须含至少一个 src/${modRoot}/Specs/*.lean，可选辅助 src/${modRoot}/Impl/ 文件或目录）`
                : `自有代码路径（位于 src/${modRoot}/Impl/ 下，支持单文件、多文件或目录前缀）`}
          </span>
          <textarea
            required
            rows={3}
            value={cardPaths}
            onChange={e => setCardPaths(e.target.value)}
            placeholder={cardKind === "MAINTENANCE" ? `src/Targets/C03.lean\nsrc/${modRoot}/Specs/Shared.lean` : defaultImplPath}
          />
        </label>

        <label>
          <span>
            {cardKind === "MAINTENANCE"
              ? "本卡自身锁定目标 Lean 代码（可选，留空则仅验证并写回所编辑的自有代码路径）"
              : "锁定目标 Lean 代码 (src/Targets/<Code>.lean)"}
          </span>
          <textarea
            required={cardKind !== "MAINTENANCE"}
            rows={cardKind === "MAINTENANCE" ? 3 : 4}
            value={cardTargetCode}
            onChange={e => setCardTargetCode(e.target.value)}
            placeholder={
              cardKind === "MAINTENANCE"
                ? "可留空。修复未完成卡的 src/Targets/<Code>.lean 时，Agent 可在 check/finish 附带 --stubs-file 进行类型预检，通过后自动写回目标卡 targetCode。"
                : `import ${modRoot}.Impl.CustomLemma\n\ntheorem verify_l01 : ...`
            }
          />
        </label>

        <label><span>目标与范围描述</span><textarea rows={3} value={cardDesc} onChange={e => setCardDesc(e.target.value)} /></label>
        {error && <p className="vl-error" role="alert">{error}</p>}
      </form>
    </Modal>
  );
}
