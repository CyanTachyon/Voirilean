import { useEffect, useState } from "react";
import { ExternalLink, FileCode, Lock } from "lucide-react";
import { apiFetch, approveTerminalCard } from "../api";
import { CodeViewer, CopyButton } from "../CodeViewer";
import { CARD_STATUS_NAMES } from "../domain";
import type { ApprovalReviewFile, CardApprovalContext, ProjectCardItem } from "../schema";

export function ApprovalReviewPanel({
  projectId,
  targets,
  readOnly = false,
  onOpenProjectFile,
  onActionDone,
  onError,
}: {
  projectId: string;
  targets: ProjectCardItem[];
  readOnly?: boolean;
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
              nextErrs[key] = err instanceof Error ? err.message : String(err);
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
  }, [projectId, targetCodesKey]);

  const approveTerminal = async (cardCode: string, approved: boolean) => {
    if (readOnly) return;
    const key = cacheKey(cardCode);
    if (actionBusy[key]) return;
    setActionBusy(prev => ({ ...prev, [key]: true }));
    onError("");
    const customReason = (reasons[key] || "").trim();
    try {
      await approveTerminalCard(
        projectId,
        cardCode,
        approved,
        customReason || (approved ? "Approved via AdminPanel" : "Rejected via AdminPanel"),
      );
      await onActionDone(approved ? `已审批通过 TERMINAL (${cardCode})` : "已拒绝并将项目退回 GENESIS");
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setActionBusy(prev => ({ ...prev, [key]: false }));
    }
  };

  const rollbackAction = async (cardCode: string, action: string) => {
    if (readOnly) return;
    const key = cacheKey(cardCode);
    if (actionBusy[key]) return;
    setActionBusy(prev => ({ ...prev, [key]: true }));
    onError("");
    const customReason = (reasons[key] || "").trim();
    try {
      await apiFetch(`/api/admin/cards/${encodeURIComponent(cardCode)}/rollback?projectId=${encodeURIComponent(projectId)}`, {
        method: "POST",
        body: JSON.stringify({ action, reason: customReason || `Admin action: ${action}` }),
      });
      await onActionDone(`已对 ${cardCode} 执行 ${action}`);
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setActionBusy(prev => ({ ...prev, [key]: false }));
    }
  };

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
                <div>
                  <strong>{c.code} · {c.title}</strong>
                  {ctx?.card.targetPath && (
                    <code style={{ marginLeft: 8 }}>{ctx.card.targetPath}</code>
                  )}
                </div>
                <span className="vl-badge">{isApproval ? "PENDING_APPROVAL" : "NEEDS_HUMAN_REVIEW"}</span>
              </div>

              <div className="vl-review-meta">
                {(ctx?.card.description || c.description) && (
                  <p>{ctx?.card.description || c.description}</p>
                )}
                {ctx?.genesisReview && (
                  <p className="muted">GENESIS 审查摘要：{ctx.genesisReview}</p>
                )}
                {ctx && ctx.specCards.length > 0 && (
                  <div className="vl-review-spec-cards">
                    <span>前置 SPEC 定义卡：</span>
                    {ctx.specCards.map(sc => (
                      <span className="vl-badge" key={sc.code}>
                        {sc.code} ({CARD_STATUS_NAMES[sc.status.toLowerCase()] || sc.status}) · {sc.ownedPaths.filter(p => /^src\/[^/]+\/Specs\//.test(p)).join(", ")}
                      </span>
                    ))}
                  </div>
                )}
              </div>

              {contextErrors[key] && (
                <p className="vl-error" role="alert">加载审批上下文失败：{contextErrors[key]}</p>
              )}

              {reviewFiles.length > 0 ? (
                <div className="vl-review-code-box">
                  <div className="vl-review-tabs">
                    {reviewFiles.map(({ file, role }) => (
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
                    ))}
                  </div>

                  {activeItem && (
                    <>
                      <div className="vl-drive-preview-head" style={{ padding: "8px 12px" }}>
                        <code style={{ overflowWrap: "anywhere", minWidth: 0 }}>{activeItem.file.path}</code>
                        <div className="vl-drive-actions">
                          <CopyButton text={activeItem.file.content} label="复制代码" iconSize={12} onError={onError} />
                          <button type="button" className="vl-btn" onClick={() => onOpenProjectFile(activeItem.file.path)}>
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
                  <p className="muted" style={{ margin: 0 }}>
                    {loaded[key] ? "暂无可预览的 Target/Specs 代码" : "正在加载待审 Lean 目标与 Specs 代码…"}
                  </p>
                )
              )}

              {ctx && ctx.card.feedbacks.length > 0 && (
                <div className="vl-review-feedbacks">
                  <strong>历史反馈 / 报错依据：</strong>
                  {ctx.card.feedbacks.map(fb => (
                    <div className="vl-review-fb-item" key={fb.id}>
                      <span className="vl-badge">{fb.kind}{fb.reason ? ` · ${fb.reason}` : ""}</span>
                      <span>{fb.message}</span>
                    </div>
                  ))}
                </div>
              )}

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
                        <button type="button" className="vl-btn primary" disabled={!!actionBusy[key]} onClick={() => void approveTerminal(c.code, true)}>审批通过 TERMINAL</button>
                        <button type="button" className="vl-btn danger" disabled={!!actionBusy[key]} onClick={() => void approveTerminal(c.code, false)}>拒绝并退回 GENESIS</button>
                      </>
                    ) : (
                      <>
                        <button type="button" className="vl-btn" disabled={!!actionBusy[key]} onClick={() => void rollbackAction(c.code, "reopen")}>清零计数并重新开放</button>
                        {c.cardKind === "TERMINAL" && (
                          <button type="button" className="vl-btn danger" disabled={!!actionBusy[key]} onClick={() => void rollbackAction(c.code, "rollback_to_genesis")}>回退到 GENESIS</button>
                        )}
                      </>
                    )}
                  </div>
                </div>
              )}
            </article>
          );
        })}
      </div>
    </div>
  );
}
