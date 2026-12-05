import { useEffect, useState } from "react";
import { Copy, Download, RefreshCw, X } from "lucide-react";
import { apiFetch, downloadWorkspaceZip, type UserProfile } from "./api";

interface WorkspaceModalProps {
  open: boolean;
  user: UserProfile | null;
  onClose: () => void;
  onUserUpdated: () => void;
}

async function copyTextToClipboard(text: string): Promise<boolean> {
  if (typeof navigator !== "undefined" && navigator.clipboard && window.isSecureContext) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {
      // Fall back to execCommand below for restricted clipboard contexts.
    }
  }
  const textarea = document.createElement("textarea");
  textarea.value = text;
  textarea.setAttribute("readonly", "");
  textarea.style.position = "fixed";
  textarea.style.top = "0";
  textarea.style.left = "0";
  textarea.style.opacity = "0";
  textarea.style.pointerEvents = "none";
  document.body.appendChild(textarea);
  try {
    textarea.focus({ preventScroll: true });
    textarea.select();
    textarea.setSelectionRange(0, text.length);
    return document.execCommand("copy");
  } catch {
    return false;
  } finally {
    document.body.removeChild(textarea);
  }
}

export function WorkspaceModal({ open, user, onClose, onUserUpdated }: WorkspaceModalProps) {
  const [busy, setBusy] = useState(false);
  const [copied, setCopied] = useState(false);
  const [error, setError] = useState("");

  useEffect(() => {
    if (!open || !user) return;
    setError("");
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [open, user, onClose]);

  if (!open || !user) return null;

  const copyUuid = async () => {
    setError("");
    const ok = await copyTextToClipboard(user.workUuid);
    if (ok) {
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } else {
      setError("浏览器未允许访问剪贴板，请手动复制");
    }
  };

  const resetUuid = async () => {
    if (!window.confirm("确定重置工作区 UUID 吗？重置后所有正在使用的 CLI 工作区与 Worker 节点都需要更换新 UUID。")) {
      return;
    }
    setBusy(true);
    setError("");
    try {
      await apiFetch<{ workUuid: string }>("/api/user/uuid/reset", { method: "POST" });
      onUserUpdated();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const downloadZip = async () => {
    setBusy(true);
    setError("");
    try {
      await downloadWorkspaceZip(user.username);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div
      className="vl-modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label="个人工作区"
      onClick={e => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div className="vl-modal">
        <div className="vl-modal-head">
          <h3>个人工作区工具包</h3>
          <button type="button" className="icon-button" onClick={onClose} aria-label="关闭"><X size={16} /></button>
        </div>
        <div className="vl-modal-body">
          <p className="muted">
            下载的工作区 ZIP 包内置 <code>AGENTS.md</code>、<code>scripts/vl.sh</code>、<code>scripts/vl.ps1</code> 以及您的专属凭据文件 <code>.voirilean/credentials.json</code>，解压即可让 Agent 连接到中央服务器开始工作。
          </p>
          <div className="vl-uuid-box">
            <span>个人 Work UUID（同时用于 Agent 与名下从属节点接入）</span>
            <div>
              <code>{user.workUuid}</code>
              <button type="button" onClick={() => void copyUuid()} title="复制 UUID">
                <Copy size={14} /> {copied ? "已复制" : "复制"}
              </button>
            </div>
          </div>
          <div className="vl-stat-row">
            <span>权限：<strong>{user.permission}</strong></span>
            <span>活跃会话：<strong>{user.activeSessionsCount}</strong></span>
            <span>名下节点：<strong>{user.workerNodesCount}</strong></span>
          </div>
          {error && <p className="vl-error" role="alert">{error}</p>}
          <div className="vl-form-actions">
            <button type="button" disabled={busy} onClick={() => void resetUuid()}>
              <RefreshCw size={14} /> 重置 UUID
            </button>
            <button type="button" className="primary" disabled={busy} onClick={() => void downloadZip()}>
              <Download size={14} /> 下载工作区 ZIP
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}
