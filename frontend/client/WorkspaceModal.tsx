import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { CheckCircle2, Cpu, Download, Eye, EyeOff, FolderArchive, Link2, RefreshCw, ShieldOff, X } from "lucide-react";
import { apiFetch, downloadWorkerBundleZip, downloadWorkspaceZip, isAbortError, type DownloadProgress } from "./api";
import { CopyButton } from "./CodeViewer";
import { confirmDialog } from "./DialogHost";
import { duration, formatBytes } from "./format";
import { SlidingTabs } from "./FormControls";
import { Modal } from "./Modal";
import type { UserProfile, WorkerBundlePlatformView, WorkerBundleStatusResponse } from "./schema";

export type CollaborateTab = "workspace" | "worker" | "mcp";

interface WorkspaceModalProps {
  open: boolean;
  user: UserProfile | null;
  initialTab?: CollaborateTab;
  onClose: () => void;
  onUserUpdated: () => void;
}

const NODE_NAME_RE = /^[A-Za-z0-9_.-]{1,64}$/;

function detectPreferredPlatformId(platforms: WorkerBundlePlatformView[]): string {
  const ua = (navigator.userAgent || "").toLowerCase();
  const uaPlatform = ((navigator as Navigator & { userAgentData?: { platform?: string } }).userAgentData?.platform || navigator.platform || "").toLowerCase();
  const isArm = ua.includes("arm64") || ua.includes("aarch64");
  const candidates: string[] = [];
  if (uaPlatform.includes("win") || ua.includes("windows")) {
    candidates.push("windows-x64");
  } else if (uaPlatform.includes("mac") || ua.includes("mac os") || ua.includes("macintosh")) {
    candidates.push("macos-arm64", "macos-x64");
  } else if (uaPlatform.includes("linux") || ua.includes("linux")) {
    candidates.push(isArm ? "linux-arm64" : "linux-x64", "linux-x64", "linux-arm64");
  }
  for (const id of candidates) {
    if (platforms.some(p => p.id === id)) return id;
  }
  return platforms[0]?.id || "jar-only";
}

function bundleContentsHint(platform: WorkerBundlePlatformView | undefined): string {
  if (!platform) return "";
  if (!platform.includesJre) {
    return "包含 voirilean.jar、自动填好的 worker.yaml，以及全平台启动脚本（start.sh / start.ps1 / start.cmd），需本机已安装 OpenJDK 17。";
  }
  if (platform.osFamily === "windows") {
    return "包含当前运行的服务端 voirilean.jar、内置 OpenJDK 17 JRE、自动填好的 worker.yaml，以及 Windows 启动脚本（start.ps1 / start.cmd）。";
  }
  if (platform.osFamily === "macos") {
    return "包含当前运行的服务端 voirilean.jar、内置 OpenJDK 17 JRE、自动填好的 worker.yaml，以及 macOS 启动脚本（start.sh）。";
  }
  return "包含当前运行的服务端 voirilean.jar、内置 OpenJDK 17 JRE、自动填好的 worker.yaml，以及 Linux 启动脚本（start.sh）。";
}

function platformStatusLabel(p: WorkerBundlePlatformView): string {
  if (p.status === "READY") {
    const size = p.estimatedBundleBytes ? ` · 约 ${formatBytes(p.estimatedBundleBytes)}` : "";
    const ver = p.jreVersion ? ` · OpenJDK ${p.jreVersion}` : "";
    return `已就绪${ver}${size}`;
  }
  if (p.status === "DOWNLOADING") return "正在后台下载 OpenJDK 17 JRE…";
  if (p.status === "PENDING") return "等待准备 OpenJDK 17 JRE";
  return p.error ? `准备失败：${p.error}` : "准备失败";
}

function platformStatusTone(status: string): string {
  if (status === "READY") return "tone-ok";
  if (status === "DOWNLOADING" || status === "PENDING") return "tone-warn";
  if (status === "FAILED") return "tone-danger";
  return "";
}

interface ActiveDownloadState {
  kind: CollaborateTab;
  filename: string;
  progress: DownloadProgress;
  done: boolean;
}

function DownloadProgressCard({
  state,
  onCancel,
}: {
  state: ActiveDownloadState;
  onCancel: () => void;
}) {
  const { progress, done, filename } = state;
  const isIndeterminate = !done && (progress.phase === "connecting" || progress.percent == null);
  const pct = done ? 100 : progress.percent;
  const pctLabel = done
    ? "100%"
    : pct != null
      ? `${progress.totalIsExact ? "" : "约 "}${pct}%`
      : "计算中…";

  const titleText = done
    ? `下载完成，已开始保存 ${filename}`
    : progress.phase === "connecting"
      ? `正在连接服务端并准备 ${filename}…`
      : progress.phase === "saving"
        ? `正在生成本地文件 ${filename}…`
        : `正在下载 ${filename}`;

  const loadedText = formatBytes(progress.loadedBytes, true);
  const totalText = progress.totalBytes != null
    ? `${progress.totalIsExact ? "" : "约 "}${formatBytes(progress.totalBytes, true)}`
    : null;
  const speedText = !done && progress.bytesPerSecond != null && progress.bytesPerSecond > 0
    ? `${formatBytes(progress.bytesPerSecond, true)}/s`
    : null;
  const etaText = !done && progress.etaSeconds != null && progress.etaSeconds > 0.5
    ? `剩余约 ${duration(progress.etaSeconds)}`
    : null;

  return (
    <div className={`vl-download-progress${done ? " is-done" : ""}`} role="status" aria-live="polite">
      <div className="vl-download-head">
        <span className="vl-download-title" title={filename}>
          {done && <CheckCircle2 size={14} />}
          <span>{titleText}</span>
        </span>
        <div className="vl-download-right">
          <span className="vl-download-pct">{pctLabel}</span>
          {!done && (
            <button type="button" className="vl-download-cancel" onClick={onCancel} title="取消下载">
              <X size={12} /> 取消
            </button>
          )}
        </div>
      </div>
      <div
        className="vl-download-track"
        role="progressbar"
        aria-valuemin={0}
        aria-valuemax={100}
        aria-valuenow={pct ?? undefined}
      >
        <div
          className={`vl-download-fill${isIndeterminate ? " indeterminate" : ""}${done ? " is-done" : ""}`}
          style={isIndeterminate ? undefined : { width: `${Math.max(0, Math.min(100, pct ?? 0))}%` }}
        />
      </div>
      <div className="vl-download-meta">
        <span>{totalText ? `${loadedText} / ${totalText}` : `已接收 ${loadedText}`}</span>
        {speedText && <span>{speedText}</span>}
        {etaText && <span>{etaText}</span>}
      </div>
    </div>
  );
}

export function WorkspaceModal({
  open,
  user,
  initialTab = "workspace",
  onClose,
  onUserUpdated,
}: WorkspaceModalProps) {
  const [tab, setTab] = useState<CollaborateTab>(initialTab);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [bundleStatus, setBundleStatus] = useState<WorkerBundleStatusResponse | null>(null);
  const [bundleLoading, setBundleLoading] = useState(false);
  const [nodeName, setNodeName] = useState("");
  const [selectedPlatform, setSelectedPlatform] = useState("");
  const [downloadState, setDownloadState] = useState<ActiveDownloadState | null>(null);
  const [showSecretUrl, setShowSecretUrl] = useState(false);
  const [mcpNotice, setMcpNotice] = useState("");
  const userEditedNodeName = useRef(false);
  const abortControllerRef = useRef<AbortController | null>(null);

  const cancelActiveDownload = useCallback(() => {
    const ctrl = abortControllerRef.current;
    if (ctrl) {
      abortControllerRef.current = null;
      ctrl.abort();
    }
    setDownloadState(null);
  }, []);

  const loadBundleStatus = useCallback(async (silent = false) => {
    if (!silent) setBundleLoading(true);
    try {
      const res = await apiFetch<WorkerBundleStatusResponse>("/api/user/worker-bundle/status");
      setBundleStatus(res);
      setNodeName(prev => (userEditedNodeName.current && prev ? prev : res.suggestedNodeName));
      setSelectedPlatform(prev => (prev && res.platforms.some(p => p.id === prev) ? prev : detectPreferredPlatformId(res.platforms)));
    } catch (err) {
      if (!silent) setError(err instanceof Error ? err.message : String(err));
    } finally {
      if (!silent) setBundleLoading(false);
    }
  }, []);

  useEffect(() => {
    if (open) {
      setTab(initialTab);
      setError("");
      setMcpNotice("");
      setShowSecretUrl(false);
      setDownloadState(null);
      userEditedNodeName.current = false;
    } else {
      cancelActiveDownload();
    }
    return () => {
      cancelActiveDownload();
    };
  }, [open, initialTab, cancelActiveDownload]);

  // Only fetch worker-bundle status when the worker tab is active
  useEffect(() => {
    if (open && tab === "worker") {
      void loadBundleStatus(false);
    }
  }, [open, tab, loadBundleStatus]);

  const hasPreparingPlatform = useMemo(
    () => Boolean(bundleStatus?.platforms.some(p => p.status === "DOWNLOADING" || p.status === "PENDING")),
    [bundleStatus],
  );

  useEffect(() => {
    if (!open || tab !== "worker" || !hasPreparingPlatform) return;
    const timer = window.setInterval(() => {
      void loadBundleStatus(true);
    }, 3000);
    return () => window.clearInterval(timer);
  }, [open, tab, hasPreparingPlatform, loadBundleStatus]);

  if (!user) return null;

  const activePlatform = bundleStatus?.platforms.find(p => p.id === selectedPlatform);
  const trimmedNodeName = nodeName.trim();
  const nodeNameValid = NODE_NAME_RE.test(trimmedNodeName);
  const canDownloadWorker = Boolean(
    !busy &&
    bundleStatus?.enabled &&
    bundleStatus?.jarAvailable &&
    activePlatform &&
    activePlatform.status === "READY" &&
    nodeNameValid
  );

  const resetUuid = async () => {
    const ok = await confirmDialog({
      title: "重置工作区 UUID",
      message: "确定重置工作区 UUID 吗？重置后所有正在使用的 CLI 工作区与 Worker 节点都需要更换新 UUID。",
      confirmLabel: "确认重置",
      danger: true,
    });
    if (!ok) return;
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

  const resetMcpToken = async () => {
    const ok = await confirmDialog({
      title: "重置 MCP 私密网址密钥",
      message: "确定重置个人 256 位 MCP 私密网址密钥吗？旧的私密网址将立即失效，已使用私密网址接入的 Gemini 客户端需要更新链接（不影响 Work UUID 与 OAuth 授权）。",
      confirmLabel: "确认重置",
      danger: true,
    });
    if (!ok) return;
    setBusy(true);
    setError("");
    setMcpNotice("");
    try {
      await apiFetch<{ mcpToken: string; secretUrl?: string | null }>("/api/user/mcp-token/reset", { method: "POST" });
      setMcpNotice("已重置 MCP 私密网址密钥。");
      onUserUpdated();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const revokeMcpOAuth = async () => {
    const ok = await confirmDialog({
      title: "吊销全部 MCP OAuth 授权",
      message: "确定吊销当前账号下全部通过 OAuth 2.1 接入的 Gemini / MCP 客户端会话吗？已接入客户端需要重新授权登录。",
      confirmLabel: "确认吊销",
      danger: true,
    });
    if (!ok) return;
    setBusy(true);
    setError("");
    setMcpNotice("");
    try {
      const res = await apiFetch<{ revokedCount: number }>("/api/user/mcp-oauth/revoke-all", { method: "POST" });
      setMcpNotice(res.revokedCount > 0 ? `已吊销 ${res.revokedCount} 条 MCP OAuth 授权记录。` : "当前没有活跃的 MCP OAuth 授权记录。");
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const runDownload = async (
    kind: CollaborateTab,
    filename: string,
    executor: (signal: AbortSignal, onProgress: (progress: DownloadProgress) => void) => Promise<number>,
  ) => {
    const controller = new AbortController();
    abortControllerRef.current = controller;
    setBusy(true);
    setError("");
    try {
      const totalBytes = await executor(controller.signal, progress => {
        if (abortControllerRef.current === controller) {
          setDownloadState({ kind, filename, progress, done: false });
        }
      });
      if (abortControllerRef.current === controller) {
        setDownloadState({
          kind,
          filename,
          done: true,
          progress: {
            phase: "saving",
            loadedBytes: totalBytes,
            totalBytes,
            totalIsExact: true,
            percent: 100,
            bytesPerSecond: null,
            etaSeconds: 0,
          },
        });
      }
    } catch (err) {
      if (isAbortError(err, controller.signal)) {
        if (abortControllerRef.current === controller) setDownloadState(null);
      } else {
        setDownloadState(null);
        setError(err instanceof Error ? err.message : String(err));
      }
    } finally {
      if (abortControllerRef.current === controller) {
        abortControllerRef.current = null;
      }
      setBusy(false);
    }
  };

  const downloadWorkspace = () =>
    runDownload("workspace", `voirilean-workspace-${user.username}.zip`, (signal, onProgress) =>
      downloadWorkspaceZip(user.username, user.workUuid, { signal, onProgress }),
    );

  const triggerPrepare = async (platformId?: string) => {
    setBusy(true);
    setError("");
    try {
      const qs = platformId ? `?platform=${encodeURIComponent(platformId)}` : "";
      const res = await apiFetch<WorkerBundleStatusResponse>(`/api/user/worker-bundle/prepare${qs}`, { method: "POST" });
      setBundleStatus(res);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const downloadWorker = async () => {
    if (!activePlatform) return;
    if (!nodeNameValid) {
      setError("节点名称仅支持 1~64 位字母、数字、下划线、点或连字符。");
      return;
    }
    await runDownload("worker", `voirilean-worker-${trimmedNodeName}-${activePlatform.id}.zip`, (signal, onProgress) =>
      downloadWorkerBundleZip(activePlatform.id, trimmedNodeName, {
        signal,
        estimatedTotalBytes: activePlatform.estimatedBundleBytes ?? null,
        onProgress,
      }),
    );
  };

  return (
    <Modal open={open} title="参与协作" ariaLabel="参与协作" wide onClose={onClose}>
      <div className="vl-modal-body">
        <div className="vl-uuid-box">
          <span>个人 Work UUID（同时用于 Agent 工作区与名下算力节点接入）</span>
          <div className="vl-uuid-controls" style={{ display: "flex", alignItems: "center", gap: 8, minWidth: 0, maxWidth: "100%", flexWrap: "wrap" }}>
            <code>{user.workUuid}</code>
            <div className="vl-uuid-actions" style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
              <CopyButton text={user.workUuid} className="vl-btn sm" iconSize={13} onError={setError} />
              <button type="button" className="vl-btn sm" disabled={busy} onClick={() => void resetUuid()} title="重置 UUID">
                <RefreshCw size={13} /> 重置
              </button>
            </div>
          </div>
        </div>

        <div className="vl-stat-row">
          <span>权限：<strong>{user.permission}</strong></span>
          <span>活跃会话：<strong>{user.activeSessionsCount}</strong></span>
          <span>名下节点：<strong>{user.workerNodesCount}</strong></span>
        </div>

        <SlidingTabs<CollaborateTab>
          variant="tabs"
          ariaLabel="参与协作方式"
          value={tab}
          onChange={next => { setTab(next); setError(""); }}
          items={[
            { value: "workspace", label: <><FolderArchive size={14} /> 下载工作区 ZIP</> },
            { value: "worker", label: <><Cpu size={14} /> 下载算力节点 ZIP</> },
            { value: "mcp", label: <><Link2 size={14} /> Gemini MCP</> },
          ]}
        />

        {tab === "mcp" ? (
          <div className="vl-worker-bundle-panel">
            {!user.mcp?.enabled ? (
              <p className="vl-error">中央服务器未启用内置 Gemini MCP 服务。</p>
            ) : (
              <>
                <p className="muted">
                  无需下载本地工作区，直接在 Gemini Web / Mobile App 的自定义 MCP 连接中填入下方 HTTPS 端点，即可让 Gemini 以您的账号权限探索项目文档、领取任务卡、编辑会话工作区并提交远程 Lean 诊断与验收。
                </p>

                {user.mcp.allowOAuth && user.mcp.oauthUrl && (
                  <div className="vl-uuid-box">
                    <span>OAuth 2.1 标准接入地址（推荐，通过浏览器登录账号确认授权）</span>
                    <div className="vl-uuid-controls" style={{ display: "flex", alignItems: "center", gap: 8, minWidth: 0, maxWidth: "100%", flexWrap: "wrap" }}>
                      <code>{user.mcp.oauthUrl}</code>
                      <div className="vl-uuid-actions" style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
                        <CopyButton text={user.mcp.oauthUrl} className="vl-btn sm" iconSize={13} onError={setError} />
                        <button type="button" className="vl-btn sm" disabled={busy} onClick={() => void revokeMcpOAuth()} title="吊销全部 OAuth 授权">
                          <ShieldOff size={13} /> 吊销授权
                        </button>
                      </div>
                    </div>
                  </div>
                )}

                {user.mcp.allowSecretUrl && user.mcp.secretUrl && (
                  <div className="vl-uuid-box">
                    <span>256 位个人私密网址（直连免浏览器跳转，请勿泄露给他人）</span>
                    <div className="vl-uuid-controls" style={{ display: "flex", alignItems: "center", gap: 8, minWidth: 0, maxWidth: "100%", flexWrap: "wrap" }}>
                      <code>
                        {showSecretUrl
                          ? user.mcp.secretUrl
                          : `${user.mcp.secretUrl.slice(0, Math.max(0, user.mcp.secretUrl.lastIndexOf("/") + 1))}••••••••••••••••••••••••••••••••`}
                      </code>
                      <div className="vl-uuid-actions" style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
                        <button type="button" className="vl-btn sm" onClick={() => setShowSecretUrl(v => !v)} title={showSecretUrl ? "隐藏私密网址" : "显示私密网址"}>
                          {showSecretUrl ? <EyeOff size={13} /> : <Eye size={13} />} {showSecretUrl ? "隐藏" : "显示"}
                        </button>
                        <CopyButton text={user.mcp.secretUrl} className="vl-btn sm" iconSize={13} onError={setError} />
                        <button type="button" className="vl-btn sm" disabled={busy} onClick={() => void resetMcpToken()} title="重置 256 位私密网址密钥">
                          <RefreshCw size={13} /> 重置密钥
                        </button>
                      </div>
                    </div>
                  </div>
                )}

                <p className="muted">
                  提示：Gemini Web / Mobile App 要求 MCP 端点使用公网可访问的 HTTPS 域名，请通过 HTTPS 反向代理暴露本服务，并在 <code>central.yaml</code> 中将 <code>system.publicBaseUrl</code> 配置为对应的 <code>https://</code> 域名地址。
                </p>
              </>
            )}
            {mcpNotice && <p className="muted" role="status">{mcpNotice}</p>}
            {error && <p className="vl-error" role="alert">{error}</p>}
          </div>
        ) : tab === "workspace" ? (
          <>
            <p className="muted">
              下载的工作区 ZIP 包内置 <code>AGENTS.md</code>、<code>scripts/vl.sh</code>、<code>scripts/vl.ps1</code> 以及您的专属凭据文件 <code>.voirilean/credentials.json</code>，解压即可让 Agent 连接到中央服务器开始探索与证明。已下载的工作区后续可直接运行 <code>bash scripts/vl.sh update</code>（Windows：<code>.\scripts\vl.ps1 update</code>）原地自更新（保留本地 <code>sessions/</code>、<code>downloads/</code> 与当前会话）。
            </p>
            {downloadState?.kind === "workspace" && (
              <DownloadProgressCard state={downloadState} onCancel={cancelActiveDownload} />
            )}
            {error && <p className="vl-error" role="alert">{error}</p>}
            <div className="vl-form-actions">
              <button type="button" className="vl-btn primary" disabled={busy} onClick={() => void downloadWorkspace()}>
                <Download size={14} />{" "}
                {busy && downloadState?.kind === "workspace" && !downloadState.done
                  ? (downloadState.progress.percent != null ? `下载中 ${downloadState.progress.percent}%` : "打包下载中…")
                  : "下载工作区 ZIP"}
              </button>
            </div>
          </>
        ) : (
          <div className="vl-worker-bundle-panel">
            {bundleLoading && !bundleStatus ? (
              <p className="muted">正在查询中央服务器打包状态…</p>
            ) : bundleStatus && !bundleStatus.enabled ? (
              <p className="vl-error">中央服务器未开启算力节点打包下载功能。</p>
            ) : bundleStatus ? (
              <>
                <div className="vl-bundle-meta-grid">
                  <label className="vl-bundle-field">
                    <span>节点名称（同账号下唯一，写入 <code>worker.yaml</code>）</span>
                    <input
                      type="text"
                      className="vl-input"
                      value={nodeName}
                      placeholder="worker-1"
                      maxLength={64}
                      onChange={e => {
                        userEditedNodeName.current = true;
                        setNodeName(e.target.value);
                      }}
                    />
                    {trimmedNodeName && !nodeNameValid && (
                      <small className="vl-field-warn">仅支持字母、数字、<code>_</code>、<code>.</code>、<code>-</code>（1~64 字符）</small>
                    )}
                  </label>
                  <div className="vl-bundle-field">
                    <span>中央接入地址（由 <code>publicBaseUrl</code> 自动转换）</span>
                    <code className="vl-bundle-url">{bundleStatus.serverUrl}</code>
                  </div>
                </div>

                <div className="vl-bundle-platforms" role="radiogroup" aria-label="选择目标系统">
                  {bundleStatus.platforms.map(p => {
                    const selected = p.id === selectedPlatform;
                    const statusTone = platformStatusTone(p.status);
                    return (
                      <div
                        key={p.id}
                        role="radio"
                        aria-checked={selected}
                        tabIndex={0}
                        className={`vl-platform-option${selected ? " selected" : ""}`}
                        onClick={() => setSelectedPlatform(p.id)}
                        onKeyDown={e => {
                          if (e.key === "Enter" || e.key === " ") {
                            e.preventDefault();
                            setSelectedPlatform(p.id);
                          }
                        }}
                      >
                        <div className="vl-platform-main">
                          <strong>{p.label}</strong>
                          <span className={`vl-platform-status${statusTone ? ` ${statusTone}` : ""}`}>{platformStatusLabel(p)}</span>
                        </div>
                        {(p.status === "FAILED" || p.status === "PENDING") && p.includesJre && (
                          <button
                            type="button"
                            className="vl-btn"
                            disabled={busy}
                            onClick={e => {
                              e.stopPropagation();
                              void triggerPrepare(p.id);
                            }}
                          >
                            <RefreshCw size={12} /> {p.status === "FAILED" ? "重试下载" : "立即准备"}
                          </button>
                        )}
                      </div>
                    );
                  })}
                </div>

                {activePlatform && <p className="muted">{bundleContentsHint(activePlatform)}</p>}
                {!bundleStatus.jarAvailable && (
                  <p className="vl-error" role="alert">服务端未找到当前运行的 <code>voirilean.jar</code>，请联系管理员配置 <code>system.workerBundle.workerJarPath</code>。</p>
                )}
              </>
            ) : null}

            {downloadState?.kind === "worker" && (
              <DownloadProgressCard state={downloadState} onCancel={cancelActiveDownload} />
            )}
            {error && <p className="vl-error" role="alert">{error}</p>}
            <div className="vl-form-actions">
              <button type="button" className="vl-btn" disabled={busy || bundleLoading} onClick={() => void loadBundleStatus(false)}>
                <RefreshCw size={14} /> 刷新状态
              </button>
              <button type="button" className="vl-btn primary" disabled={!canDownloadWorker} onClick={() => void downloadWorker()}>
                <Download size={14} />{" "}
                {busy && downloadState?.kind === "worker" && !downloadState.done
                  ? (downloadState.progress.percent != null ? `下载中 ${downloadState.progress.percent}%` : "正在流式打包下载…")
                  : "下载算力节点 ZIP"}
              </button>
            </div>
          </div>
        )}
      </div>
    </Modal>
  );
}
