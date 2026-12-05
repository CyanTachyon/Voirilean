import { useEffect, useState } from "react";
import { Download, RefreshCw } from "lucide-react";
import { apiFetch, downloadWorkspaceZip } from "./api";
import { CopyButton } from "./CodeViewer";
import { Modal } from "./Modal";
import type { UserProfile } from "./schema";

interface WorkspaceModalProps {
  open: boolean;
  user: UserProfile | null;
  onClose: () => void;
  onUserUpdated: () => void;
}

export function WorkspaceModal({ open, user, onClose, onUserUpdated }: WorkspaceModalProps) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  useEffect(() => {
    if (open) setError("");
  }, [open]);

  if (!user) return null;

  const resetUuid = async () => {
    if (!window.confirm("确定重置工作区 UUID 吗？重置后所有正在使用的 CLI 工作区与 Worker 节点都需要更换新 UUID。")) return;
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
    <Modal open={open} title="个人工作区工具包" ariaLabel="个人工作区" onClose={onClose}>
      <div className="vl-modal-body">
        <p className="muted">
          下载的工作区 ZIP 包内置 <code>AGENTS.md</code>、<code>scripts/vl.sh</code>、<code>scripts/vl.ps1</code> 以及您的专属凭据文件 <code>.voirilean/credentials.json</code>，解压即可让 Agent 连接到中央服务器开始工作。
        </p>
        <div className="vl-uuid-box">
          <span>个人 Work UUID（同时用于 Agent 与名下从属节点接入）</span>
          <div>
            <code>{user.workUuid}</code>
            <CopyButton text={user.workUuid} className="" iconSize={14} onError={setError} />
          </div>
        </div>
        <div className="vl-stat-row">
          <span>权限：<strong>{user.permission}</strong></span>
          <span>活跃会话：<strong>{user.activeSessionsCount}</strong></span>
          <span>名下节点：<strong>{user.workerNodesCount}</strong></span>
        </div>
        {error && <p className="vl-error" role="alert">{error}</p>}
        <div className="vl-form-actions">
          <button type="button" disabled={busy} onClick={() => void resetUuid()}><RefreshCw size={14} /> 重置 UUID</button>
          <button type="button" className="primary" disabled={busy} onClick={() => void downloadZip()}><Download size={14} /> 下载工作区 ZIP</button>
        </div>
      </div>
    </Modal>
  );
}
