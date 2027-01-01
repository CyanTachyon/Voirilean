import { useEffect, useState } from "react";
import { ExternalLink, FileCode, Loader2, Lock, RefreshCw } from "lucide-react";
import { adminCardRollbackAction, apiFetch, approveTerminalCard } from "../api";
import { CodeViewer, CopyButton } from "../CodeViewer";
import { CARD_STATUS_NAMES, FEEDBACK_KIND_LABELS, GIVE_UP_REASON_LABELS } from "../domain";
import { errorMessage, middleTruncatePath } from "../format";
import { isLongExpandableText, SearchInput, VlSelect } from "../FormControls";
import type { ApprovalReviewFile, CardApprovalContext, ProjectCardItem } from "../schema";

const SPEC_CHIP_CAP = 36;

export function ApprovalReviewPanel({
  projectId,
  targets,
  readOnly = false,
  hideDescription = false,
  onSelectCard,
  onOpenProjectFile,
  onActionDone,
  onError,
}: {
  projectId: string;
  targets: ProjectCardItem[];
  readOnly?: boolean;
  hideDescription?: boolean;
  onSelectCard?: (cardCode: string) => void;
  onOpenProjectFile: (path: string) => void;
  onActionDone: (message: string) => Promise<void>;
  onError: (error: string) => void;
}) {
  const [contexts, setContexts] = useState<Record<string, CardApprovalContext>>({});
  const [loaded, setLoaded] = useState<Record<string, boolean>>({});
  const [contextErrors, setContextErrors] = useState<Record<string, string>>({});
  const [activeFileByCard, setActiveFileByCard] = useState<Record<string, string>>({});
  const [reasons, setReasons] = useState<Record<string, string>>({});
  const [actionBusy, setActionBusy] = useState<Record<string, boolean>>({});
  const [reloadNonce, setReloadNonce] = useState(0);
  const [expandedMeta, setExpandedMeta] = useState<Record<string, boolean>>({});
  const [specFilterByCard, setSpecFilterByCard] = useState<Record<string, string>>({});
  const [specShowAll, setSpecShowAll] = useState<Record<string, boolean>>({});

  const targetCodesKey = targets.map(t => `${t.code}:${t.status}`).join(",");
  const cacheKey = (code: string) => `${projectId}:${code}`;

  useEffect(() => {
    setContexts({});
    setLoaded({});
    setContextErrors({});
    setActiveFileByCard({});
    setReasons({});
    setActionBusy({});
  }, [projectId]);

  useEffect(() => {
    if (!projectId || targets.length === 0) return;
    const controller = new AbortController();
    void (async () => {
      const next: Record<string, CardApprovalContext> = {};
      const loadedFlags: Record<string, boolean> = {};
      const nextErrs: Record<string, string> = {};
      await Promise.all(
        targets.map(async n => {
          const key = `${projectId}:${n.code}`;
          try {
            const ctx = await apiFetch<CardApprovalContext>(
              `/api/cards/${encodeURIComponent(n.code)}/approval-context?projectId=${encodeURIComponent(projectId)}`,
              { signal: controller.signal }
            );
            next[key] = ctx;
          } catch (err) {
            if (!controller.signal.aborted) {
              nextErrs[key] = errorMessage(err);
            }
          } finally {
            loadedFlags[key] = true;
          }
        })
      );
      if (!controller.signal.aborted) {
        setContexts(prev => ({ ...prev, ...next }));
        setLoaded(prev => ({ ...prev, ...loadedFlags }));
        setContextErrors(prev => {
          const merged = { ...prev, ...nextErrs };
          for (const k of Object.keys(next)) delete merged[k];
          return merged;
        });
      }
    })();
    return () => controller.abort();
  }, [projectId, targetCodesKey, reloadNonce]);

  const runReviewAction = async (
    cardCode: string,
    work: (customReason: string) => Promise<string>,
  ) => {
    const key = cacheKey(cardCode);
    if (readOnly || actionBusy[key]) return;
    setActionBusy(prev => ({ ...prev, [key]: true }));
    onError("");
    try {
      await onActionDone(await work((reasons[key] || "").trim()));
    } catch (err) {
      onError(errorMessage(err));
    } finally {
      setActionBusy(prev => ({ ...prev, [key]: false }));
    }
  };

  const approveTerminal = (cardCode: string, approved: boolean) =>
    runReviewAction(cardCode, async reason => {
      await approveTerminalCard(
        projectId,
        cardCode,
        approved,
        reason || (approved ? "审批通过" : "审批拒绝"),
      );
      return approved ? `已审批通过 TERMINAL (${cardCode})` : "已拒绝并将项目退回 GENESIS";
    });

  const rollbackAction = (cardCode: string, action: "reopen" | "rollback_to_genesis" | "rollback_split") =>
    runReviewAction(cardCode, async reason => {
      await adminCardRollbackAction(projectId, cardCode, action, reason || `Admin action: ${action}`);
      return `已对 ${cardCode} 执行 ${action}`;
    });

  if (targets.length === 0) return null;

  return (
    <div>
      <h4>待人工审批 / 异常干预（含完整 TCB 代码核验）</h4>
      <div className="vl-review-stack">
        {targets.map(c => {
          const key = cacheKey(c.code);
          const isApproval = c.status === "pending_approval";
          const ctx = contexts[key];
          const reviewFiles: { file: ApprovalReviewFile; role: string }[] = [];
          if (ctx?.targetFile) reviewFiles.push({ file: ctx.targetFile, role: "锁定目标契约" });
          if (ctx?.specFiles) {
            for (const sf of ctx.specFiles) {
              reviewFiles.push({ file: sf, role: "TCB 公共定义" });
            }
          }
          const chosenPath = activeFileByCard[key];
          const activeItem = reviewFiles.find(x => x.file.path === chosenPath) || reviewFiles[0] || null;

          return (
            <article className="vl-review-panel" key={key}>
              <div className="vl-project-item-head">
                <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: "6px 10px", minWidth: 0 }}>
                  <strong>{c.code} · {c.title}</strong>
                  {ctx?.card.targetPath && (
                    <code className="vl-badge mono">{ctx.card.targetPath}</code>
                  )}
                </div>
                <span className="vl-badge tone-warn" style={{ flexShrink: 0 }}>{isApproval ? "待人工审批" : "需人工复核"}</span>
              </div>

              {readOnly ? (
                <div className="vl-review-reason-row">
                  <span className="vl-readonly-badge">
                    <Lock size={12} /> 仅全局管理员或本项目管理员可执行审批或干预操作
                  </span>
                </div>
              ) : (
                <div className="vl-review-reason-row">
                  <input
                    type="text"
                    className="vl-input"
                    placeholder={isApproval ? "填写审批意见 / 拒绝退回原因（可选）" : "填写人工处理备注（可选）"}
                    value={reasons[key] || ""}
                    onChange={e => setReasons(prev => ({ ...prev, [key]: e.target.value }))}
                  />
                  <div className="vl-project-item-actions">
                    {isApproval ? (
                      <>
                        <button type="button" className="vlm-btn vlm-btn-cta" disabled={!!actionBusy[key]} onClick={() => void approveTerminal(c.code, true)}>审批通过 TERMINAL</button>
                        <button type="button" className="vlm-btn is-danger" disabled={!!actionBusy[key]} onClick={() => void approveTerminal(c.code, false)}>拒绝并退回 GENESIS</button>
                      </>
                    ) : (
                      <>
                        <button type="button" className="vlm-btn" disabled={!!actionBusy[key]} onClick={() => void rollbackAction(c.code, "reopen")}>清零计数并重新开放</button>
                        {c.cardKind === "TERMINAL" && (
                          <button type="button" className="vlm-btn is-danger" disabled={!!actionBusy[key]} onClick={() => void rollbackAction(c.code, "rollback_to_genesis")}>回退到 GENESIS</button>
                        )}
                      </>
                    )}
                  </div>
                </div>
              )}

              {((!hideDescription && ctx?.card.description) || ctx?.genesisReview) && (() => {
                const desc = !hideDescription ? ctx?.card.description || "" : "";
                const review = ctx?.genesisReview || "";
                const isLong = isLongExpandableText(desc) || isLongExpandableText(review);
                const openMeta = Boolean(expandedMeta[key]);
                return (
                  <div className="vl-review-meta">
                    {desc && (
                      <p className={isLong && !openMeta ? "vl-text-clamp-4" : undefined} style={{ whiteSpace: "pre-wrap" }}>
                        {desc}
                      </p>
                    )}
                    {review && (
                      <p className={`muted${isLong && !openMeta ? " vl-text-clamp-4" : ""}`} style={{ whiteSpace: "pre-wrap" }}>
                        GENESIS 审查摘要：{review}
                      </p>
                    )}
                    {isLong && (
                      <button
                        type="button"
                        className="vl-expand-btn"
                        style={{ alignSelf: "flex-start" }}
                        onClick={() => setExpandedMeta(prev => ({ ...prev, [key]: !prev[key] }))}
                      >
                        {openMeta ? "收起内容" : "展开全部"}
                      </button>
                    )}
                  </div>
                );
              })()}

              {ctx && ctx.specCards.length > 0 && (() => {
                const q = (specFilterByCard[key] || "").trim().toLowerCase();
                const filteredSpecs = q
                  ? ctx.specCards.filter(sc => sc.code.toLowerCase().includes(q) || sc.status.toLowerCase().includes(q))
                  : ctx.specCards;
                const showAll = Boolean(specShowAll[key]) || q.length > 0;
                const visibleSpecs = showAll ? filteredSpecs : filteredSpecs.slice(0, SPEC_CHIP_CAP);
                const hiddenSpecs = filteredSpecs.length - visibleSpecs.length;
                return (
                  <details className="leaderboard-note-disclosure">
                    <summary>
                      前置 SPEC 定义卡（共 {ctx.specCards.length.toLocaleString()} 张）
                    </summary>
                    {ctx.specCards.length > 16 && (
                      <div style={{ marginTop: 8, maxWidth: 280 }}>
                        <SearchInput
                          value={specFilterByCard[key] || ""}
                          onChange={v => setSpecFilterByCard(prev => ({ ...prev, [key]: v }))}
                          clearable
                          iconSize={12}
                          paddingLeft={28}
                          placeholder="筛选 SPEC 卡片代号…"
                        />
                      </div>
                    )}
                    <div className="vl-review-spec-chips">
                      {visibleSpecs.map(sc => {
                        const chipTitle = sc.ownedPaths.filter(p => /^src\/[^/]+\/Specs\//.test(p)).join(", ") || sc.code;
                        const chipText = `${sc.code} (${CARD_STATUS_NAMES[sc.status.toLowerCase()] || sc.status})`;
                        return onSelectCard ? (
                          <button
                            type="button"
                            className="vl-badge vl-badge-btn"
                            key={sc.code}
                            title={chipTitle}
                            onClick={() => onSelectCard(sc.code)}
                          >
                            {chipText}
                          </button>
                        ) : (
                          <span className="vl-badge" key={sc.code} title={chipTitle}>
                            {chipText}
                          </span>
                        );
                      })}
                      {hiddenSpecs > 0 && (
                        <button
                          type="button"
                          className="vlm-btn vlm-btn-sm"
                          onClick={() => setSpecShowAll(prev => ({ ...prev, [key]: true }))}
                        >
                          展开其余 {hiddenSpecs.toLocaleString()} 张 SPEC 卡
                        </button>
                      )}
                      {filteredSpecs.length === 0 && <span className="muted" style={{ fontSize: 12 }}>无匹配 SPEC 卡</span>}
                    </div>
                  </details>
                );
              })()}

              {contextErrors[key] && (
                <div className="vl-error" role="alert" style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8, flexWrap: "wrap" }}>
                  <span>加载审批上下文失败：{contextErrors[key]}</span>
                  <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => setReloadNonce(n => n + 1)}>
                    <RefreshCw size={12} /> 重试
                  </button>
                </div>
              )}

              {reviewFiles.length > 0 ? (
                <div className="vl-review-code-box">
                  <div className="vl-review-tabs">
                    {reviewFiles.length > 6 ? (
                      <>
                        <div style={{ flex: "1 1 360px", minWidth: 0 }}>
                          <VlSelect
                            size="sm"
                            className="vl-select-wide"
                            searchable
                            ariaLabel="选择待审 TCB 文件"
                            value={activeItem?.file.path || ""}
                            options={reviewFiles.map(({ file, role }) => ({
                              value: file.path,
                              label: `${middleTruncatePath(file.path, 42)} · ${role}`,
                            }))}
                            onChange={v => setActiveFileByCard(prev => ({ ...prev, [key]: v }))}
                          />
                        </div>
                        <span className="vl-badge mono" style={{ flexShrink: 0 }}>
                          共 {reviewFiles.length.toLocaleString()} 个文件
                        </span>
                      </>
                    ) : (
                      reviewFiles.map(({ file, role }) => (
                        <button
                          key={file.path}
                          type="button"
                          className={`vl-review-tab ${activeItem?.file.path === file.path ? "active" : ""}`}
                          onClick={() => setActiveFileByCard(prev => ({ ...prev, [key]: file.path }))}
                        >
                          <FileCode size={13} />
                          <span>{file.path}</span>
                          <small>{role}</small>
                        </button>
                      ))
                    )}
                  </div>

                  {activeItem && (
                    <>
                      <div className="vl-drive-preview-head" style={{ padding: "8px 12px" }}>
                        <code style={{ overflowWrap: "anywhere", minWidth: 0 }}>{activeItem.file.path}</code>
                        <div className="vl-drive-actions">
                          <CopyButton text={activeItem.file.content} label="复制代码" iconSize={12} onError={onError} />
                          <button type="button" className="vlm-btn" onClick={() => onOpenProjectFile(activeItem.file.path)}>
                            <ExternalLink size={12} /> 在项目文件中查看
                          </button>
                        </div>
                      </div>
                      <CodeViewer content={activeItem.file.content} path={activeItem.file.path} className="vl-review-viewer" />
                    </>
                  )}
                </div>
              ) : (
                !contextErrors[key] && (
                  <p className="muted" style={{ margin: 0, display: "inline-flex", alignItems: "center", gap: 6 }}>
                    {!loaded[key] && <Loader2 size={13} className="vl-spin" />}
                    <span>{loaded[key] ? "暂无可预览的 Target/Specs 代码" : "正在加载待审 Lean 目标与 Specs 代码…"}</span>
                  </p>
                )
              )}

              {ctx && ctx.card.feedbacks.length > 0 && (
                <div className="vl-review-feedbacks">
                  <strong>历史反馈 / 报错依据：</strong>
                  {ctx.card.feedbacks.map(fb => (
                    <div className="vl-review-fb-item" key={fb.id}>
                      <span className="vl-badge">
                        {FEEDBACK_KIND_LABELS[fb.kind] || fb.kind}
                        {fb.reason && fb.reason !== fb.kind ? ` · ${GIVE_UP_REASON_LABELS[fb.reason] || fb.reason}` : ""}
                      </span>
                      <span>{fb.message}</span>
                    </div>
                  ))}
                </div>
              )}
            </article>
          );
        })}
      </div>
    </div>
  );
}
