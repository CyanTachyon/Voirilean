import { useEffect, useState } from "react";
import { Copy, ExternalLink, FileCode } from "lucide-react";
import { apiFetch } from "../api";
import { copyTextToClipboard } from "../browser";
import type { ApprovalReviewFile, CardApprovalContext, ProjectCardItem } from "../schema";

export function ApprovalReviewPanel({
  projectId,
  targets,
  onOpenProjectFile,
  onActionDone,
  onError,
}: {
  projectId: string;
  targets: ProjectCardItem[];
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
  const [copiedPath, setCopiedPath] = useState<string | null>(null);

  const targetCodesKey = targets.map(t => `${t.code}:${t.status}`).join(",");

  useEffect(() => {
    if (!projectId || targets.length === 0) return;
    const controller = new AbortController();
    void (async () => {
      const next: Record<string, CardApprovalContext> = {};
      const loadedFlags: Record<string, boolean> = {};
      const nextErrs: Record<string, string> = {};
      await Promise.all(
        targets.map(async n => {
          try {
            const ctx = await apiFetch<CardApprovalContext>(
              `/api/cards/${encodeURIComponent(n.code)}/approval-context?projectId=${encodeURIComponent(projectId)}`,
              { signal: controller.signal }
            );
            next[n.code] = ctx;
          } catch (err) {
            if (!controller.signal.aborted) {
              nextErrs[n.code] = err instanceof Error ? err.message : String(err);
            }
          } finally {
            loadedFlags[n.code] = true;
          }
        })
      );
      if (!controller.signal.aborted) {
        setContexts(prev => ({ ...prev, ...next }));
        setLoaded(prev => ({ ...prev, ...loadedFlags }));
        setContextErrors(prev => ({ ...prev, ...nextErrs }));
      }
    })();
    return () => controller.abort();
  }, [projectId, targetCodesKey]);

  const approveTerminal = async (cardCode: string, approved: boolean) => {
    if (actionBusy[cardCode]) return;
    setActionBusy(prev => ({ ...prev, [cardCode]: true }));
    onError("");
    const customReason = (reasons[cardCode] || "").trim();
    try {
      await apiFetch(`/api/cards/${encodeURIComponent(cardCode)}/approve?projectId=${encodeURIComponent(projectId)}`, {
        method: "POST",
        body: JSON.stringify({
          approved,
          reason: customReason || (approved ? "Approved via AdminPanel" : "Rejected via AdminPanel"),
        }),
      });
      await onActionDone(approved ? `已审批通过 TERMINAL (${cardCode})` : "已拒绝并将项目退回 GENESIS");
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setActionBusy(prev => ({ ...prev, [cardCode]: false }));
    }
  };

  const rollbackAction = async (cardCode: string, action: string) => {
    if (actionBusy[cardCode]) return;
    setActionBusy(prev => ({ ...prev, [cardCode]: true }));
    onError("");
    const customReason = (reasons[cardCode] || "").trim();
    try {
      await apiFetch(`/api/admin/cards/${encodeURIComponent(cardCode)}/rollback?projectId=${encodeURIComponent(projectId)}`, {
        method: "POST",
        body: JSON.stringify({ action, reason: customReason || `Admin action: ${action}` }),
      });
      await onActionDone(`已对 ${cardCode} 执行 ${action}`);
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    } finally {
      setActionBusy(prev => ({ ...prev, [cardCode]: false }));
    }
  };

  const copyReviewCode = async (path: string, content: string) => {
    const ok = await copyTextToClipboard(content);
    if (ok) {
      setCopiedPath(path);
      setTimeout(() => setCopiedPath(null), 1800);
    } else {
      onError("剪贴板复制失败，请在「项目文件」中查看或下载。");
    }
  };

  if (targets.length === 0) return null;

  return (
    <div>
      <h4>待人工审批 / 异常干预（含完整 TCB 代码核验）</h4>
      <div className="vl-project-list">
        {targets.map(c => {
          const isApproval = c.status === "pending_approval";
          const ctx = contexts[c.code];
          const reviewFiles: { file: ApprovalReviewFile; role: string }[] = [];
          if (ctx?.targetFile) reviewFiles.push({ file: ctx.targetFile, role: "锁定目标契约" });
          if (ctx?.specFiles) {
            for (const sf of ctx.specFiles) {
              reviewFiles.push({ file: sf, role: "TCB 公共定义" });
            }
          }
          const chosenPath = activeFileByCard[c.code];
          const activeItem = reviewFiles.find(x => x.file.path === chosenPath) || reviewFiles[0] || null;

          return (
            <article className="vl-review-panel" key={c.code}>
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
                {(ctx?.card.description || c.scope) && (
                  <p>{ctx?.card.description || c.scope}</p>
                )}
                {ctx?.genesisReview && (
                  <p className="muted">GENESIS 审查摘要：{ctx.genesisReview}</p>
                )}
                {ctx && ctx.specCards.length > 0 && (
                  <div className="vl-review-spec-cards">
                    <span>前置 SPEC 定义卡：</span>
                    {ctx.specCards.map(sc => (
                      <span className="vl-badge" key={sc.code}>
                        {sc.code} ({sc.status}) · {sc.ownedPaths.filter(p => p.startsWith("src/Specs/")).join(", ")}
                      </span>
                    ))}
                  </div>
                )}
              </div>

              {contextErrors[c.code] && (
                <p className="vl-error" role="alert">加载审批上下文失败：{contextErrors[c.code]}</p>
              )}

              {reviewFiles.length > 0 ? (
                <div className="vl-review-code-box">
                  <div className="vl-review-tabs">
                    {reviewFiles.map(({ file, role }) => (
                      <button
                        key={file.path}
                        type="button"
                        className={`vl-review-tab ${activeItem?.file.path === file.path ? "active" : ""}`}
                        onClick={() => setActiveFileByCard(prev => ({ ...prev, [c.code]: file.path }))}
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
                        <code>{activeItem.file.path}</code>
                        <div className="vl-drive-actions">
                          <button
                            type="button"
                            className="vl-btn"
                            onClick={() => void copyReviewCode(activeItem.file.path, activeItem.file.content)}
                          >
                            <Copy size={12} /> {copiedPath === activeItem.file.path ? "已复制" : "复制代码"}
                          </button>
                          <button
                            type="button"
                            className="vl-btn"
                            onClick={() => onOpenProjectFile(activeItem.file.path)}
                          >
                            <ExternalLink size={12} /> 在项目文件中查看
                          </button>
                        </div>
                      </div>
                      <div className="vl-code-viewer vl-review-viewer">
                        {activeItem.file.content.split("\n").map((lineText, idx) => (
                          <div className="vl-code-line" key={idx}>
                            <span className="vl-code-ln">{idx + 1}</span>
                            <span className="vl-code-text">{lineText || " "}</span>
                          </div>
                        ))}
                      </div>
                    </>
                  )}
                </div>
              ) : (
                !contextErrors[c.code] && (
                  <p className="muted" style={{ margin: 0 }}>
                    {loaded[c.code] ? "暂无可预览的 Target/Specs 代码" : "正在加载待审 Lean 目标与 Specs 代码…"}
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

              <div className="vl-review-reason-row">
                <input
                  type="text"
                  placeholder={isApproval ? "填写审批意见 / 拒绝退回原因（可选）" : "填写人工处理备注（可选）"}
                  value={reasons[c.code] || ""}
                  onChange={e => setReasons(prev => ({ ...prev, [c.code]: e.target.value }))}
                />
                <div className="vl-project-item-actions">
                  {isApproval ? (
                    <>
                      <button type="button" className="primary" disabled={!!actionBusy[c.code]} onClick={() => void approveTerminal(c.code, true)}>审批通过 TERMINAL</button>
                      <button type="button" className="danger" disabled={!!actionBusy[c.code]} onClick={() => void approveTerminal(c.code, false)}>拒绝并退回 GENESIS</button>
                    </>
                  ) : (
                    <>
                      <button type="button" disabled={!!actionBusy[c.code]} onClick={() => void rollbackAction(c.code, "reopen")}>清零计数并重新开放</button>
                      {c.cardKind === "TERMINAL" && (
                        <button type="button" className="danger" disabled={!!actionBusy[c.code]} onClick={() => void rollbackAction(c.code, "rollback_to_genesis")}>回退到 GENESIS</button>
                      )}
                    </>
                  )}
                </div>
              </div>
            </article>
          );
        })}
      </div>
    </div>
  );
}
