import { useCallback, useEffect, useMemo, useRef, useState, type DragEvent } from "react";
import {
  Check,
  ChevronRight,
  Copy,
  Download,
  Edit3,
  File as FileIcon,
  FileCode,
  FilePlus,
  FileText,
  Folder,
  FolderPlus,
  Image as ImageIcon,
  Lock,
  RefreshCw,
  Save,
  Trash2,
  UploadCloud,
} from "lucide-react";
import { apiFetch, apiFetchRaw, apiUploadMultipart } from "./api";
import { copyTextToClipboard, triggerBlobDownload } from "./browser";
import { formatBytes } from "./format";
import type { DocsFileEntry } from "./schema";

const IMAGE_EXTS = new Set(["png", "jpg", "jpeg", "gif", "webp", "svg", "bmp"]);
const CODE_EXTS = new Set(["lean", "json", "toml", "yaml", "yml", "py", "sh"]);
const BINARY_EXTS = new Set([
  "pdf", "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico",
  "zip", "tar", "gz", "zst", "7z", "xz", "bin", "exe", "so", "dylib", "olean", "docx", "pptx", "xlsx",
]);

function extOf(name: string): string {
  const i = name.lastIndexOf(".");
  return i >= 0 ? name.slice(i + 1).toLowerCase() : "";
}

function renderEntryIcon(entry: { type: "FILE" | "DIRECTORY"; name: string }) {
  if (entry.type === "DIRECTORY") return <Folder size={16} className="vl-drive-icon-dir" />;
  const ext = extOf(entry.name);
  if (IMAGE_EXTS.has(ext)) return <ImageIcon size={16} className="vl-drive-icon-img" />;
  if (ext === "pdf") return <FileText size={16} className="vl-drive-icon-pdf" />;
  if (CODE_EXTS.has(ext)) return <FileCode size={16} className="vl-drive-icon-code" />;
  if (ext === "md" || ext === "tex" || ext === "txt" || ext === "bib") return <FileText size={16} />;
  return <FileIcon size={16} />;
}

export function ProjectDocsDrive({
  projectId,
  projectSlug,
  initialPath,
  onChanged,
}: {
  projectId: string;
  projectSlug: string;
  initialPath?: string | null;
  onChanged: () => void;
}) {
  const [entries, setEntries] = useState<DocsFileEntry[]>([]);
  const [loading, setLoading] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [dragging, setDragging] = useState(false);
  const [cwd, setCwd] = useState("docs"); // "" means project root
  const [selectedPath, setSelectedPath] = useState<string | null>(null);
  const [textContent, setTextContent] = useState("");
  const [savedContent, setSavedContent] = useState("");
  const [previewBlobUrl, setPreviewBlobUrl] = useState<string | null>(null);
  const [loadingFile, setLoadingFile] = useState(false);
  const [savingFile, setSavingFile] = useState(false);
  const [copied, setCopied] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const blobUrlRef = useRef<string | null>(null);

  const revokeBlob = useCallback(() => {
    if (blobUrlRef.current) {
      URL.revokeObjectURL(blobUrlRef.current);
      blobUrlRef.current = null;
    }
    setPreviewBlobUrl(null);
  }, []);

  useEffect(() => () => revokeBlob(), [revokeBlob]);

  const loadEntries = useCallback(async () => {
    setLoading(true);
    setError("");
    try {
      const list = await apiFetch<DocsFileEntry[]>(`/api/admin/projects/${encodeURIComponent(projectId)}/files`);
      setEntries(list || []);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setLoading(false);
    }
  }, [projectId]);

  useEffect(() => {
    setCwd(initialPath ? (initialPath.includes("/") ? initialPath.slice(0, initialPath.lastIndexOf("/")) : "") : "docs");
    setSelectedPath(null);
    setTextContent("");
    setSavedContent("");
    revokeBlob();
    void loadEntries();
  }, [projectId, loadEntries, revokeBlob]);

  const dirPrefix = cwd ? `${cwd}/` : "";
  const inDocs = cwd === "docs" || cwd.startsWith("docs/");

  const visibleItems = useMemo(() => {
    const dirSet = new Map<string, DocsFileEntry>();
    const files: DocsFileEntry[] = [];
    for (const item of entries) {
      if (!item.path.startsWith(dirPrefix)) continue;
      const rest = item.path.slice(dirPrefix.length);
      if (!rest) continue;
      const slash = rest.indexOf("/");
      if (slash >= 0) {
        const subName = rest.slice(0, slash);
        const subPath = `${dirPrefix}${subName}`;
        if (!dirSet.has(subPath)) {
          dirSet.set(subPath, {
            path: subPath,
            name: subName,
            type: "DIRECTORY",
            size: 0,
            owned: subPath === "docs" || subPath.startsWith("docs/"),
          });
        }
      } else if (item.type === "DIRECTORY") {
        dirSet.set(item.path, item);
      } else if (item.name !== ".keep") {
        files.push(item);
      }
    }
    const dirs = Array.from(dirSet.values()).sort((a, b) => a.name.localeCompare(b.name));
    files.sort((a, b) => a.name.localeCompare(b.name));
    return { dirs, files };
  }, [entries, dirPrefix]);

  const breadcrumbs = useMemo(() => (cwd ? cwd.split("/").filter(Boolean) : []), [cwd]);

  const quickDirs = useMemo(() => {
    const candidates = [
      { path: "", label: "项目根目录" },
      { path: "docs", label: "docs/ (可编辑)" },
      { path: "src/Specs", label: "src/Specs/" },
      { path: "src/Targets", label: "src/Targets/" },
      { path: "src/Impl", label: "src/Impl/" },
      { path: "notes", label: "notes/" },
    ];
    return candidates.filter(c =>
      c.path === "" ||
      c.path === "docs" ||
      entries.some(e => e.path === c.path || e.path.startsWith(`${c.path}/`))
    );
  }, [entries]);

  const openReqRef = useRef(0);
  const openAbortRef = useRef<AbortController | null>(null);
  const dirtyRef = useRef(false);

  const selectedExt = selectedPath ? extOf(selectedPath) : "";
  const isSelectedPdf = selectedExt === "pdf";
  const isSelectedImage = IMAGE_EXTS.has(selectedExt);
  const isSelectedText = Boolean(selectedPath) && !BINARY_EXTS.has(selectedExt);
  const isSelectedEditable = Boolean(selectedPath && selectedPath.startsWith("docs/"));
  const isDirty = isSelectedText && isSelectedEditable && textContent !== savedContent;
  dirtyRef.current = isDirty;

  useEffect(() => {
    return () => {
      openAbortRef.current?.abort();
    };
  }, []);

  const confirmDiscardIfDirty = useCallback((nextPath?: string) => {
    if (!dirtyRef.current) return true;
    if (nextPath && nextPath === selectedPath) return true;
    return window.confirm("当前文档有未保存的修改，确定放弃修改并继续吗？");
  }, [selectedPath]);

  const changeDir = useCallback((nextDir: string) => {
    if (nextDir === cwd) return;
    if (!confirmDiscardIfDirty()) return;
    setCwd(nextDir);
  }, [cwd, confirmDiscardIfDirty]);

  const openFile = useCallback(async (entry: DocsFileEntry, skipDirtyCheck = false) => {
    if (!skipDirtyCheck && !confirmDiscardIfDirty(entry.path)) return;
    const reqId = ++openReqRef.current;
    openAbortRef.current?.abort();
    const controller = new AbortController();
    openAbortRef.current = controller;
    setSelectedPath(entry.path);
    setCopied(false);
    setError("");
    setNotice("");
    setLoadingFile(true);
    revokeBlob();
    const ext = extOf(entry.name);
    const isBin = BINARY_EXTS.has(ext);
    try {
      if (ext === "pdf" || IMAGE_EXTS.has(ext)) {
        const res = await apiFetchRaw(
          `/api/project/doc/raw?projectId=${encodeURIComponent(projectId)}&path=${encodeURIComponent(entry.path)}`,
          { signal: controller.signal }
        );
        const blob = await res.blob();
        if (controller.signal.aborted || reqId !== openReqRef.current) return;
        const url = URL.createObjectURL(blob);
        blobUrlRef.current = url;
        setPreviewBlobUrl(url);
        setTextContent("");
        setSavedContent("");
      } else if (!isBin) {
        const doc = await apiFetch<{ content: string }>(`/api/document?projectId=${encodeURIComponent(projectId)}&path=${encodeURIComponent(entry.path)}`, { signal: controller.signal });
        if (controller.signal.aborted || reqId !== openReqRef.current) return;
        setTextContent(doc.content);
        setSavedContent(doc.content);
      } else {
        setTextContent("");
        setSavedContent("");
      }
    } catch (err) {
      if (controller.signal.aborted || reqId !== openReqRef.current) return;
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      if (reqId === openReqRef.current) {
        setLoadingFile(false);
      }
    }
  }, [projectId, revokeBlob, confirmDiscardIfDirty]);

  useEffect(() => {
    if (!initialPath) return;
    const parent = initialPath.includes("/") ? initialPath.slice(0, initialPath.lastIndexOf("/")) : "";
    setCwd(parent);
    const name = initialPath.split("/").pop() || initialPath;
    void openFile({ path: initialPath, name, type: "FILE", size: 0, owned: initialPath.startsWith("docs/") }, true);
  }, [initialPath, openFile]);

  const uploadFileList = async (fileList: FileList | File[]) => {
    if (!inDocs) {
      setError("仅允许上传文件到 docs/ 目录");
      return;
    }
    const arr = Array.from(fileList);
    if (arr.length === 0) return;
    setUploading(true);
    setError("");
    setNotice("");
    try {
      const fd = new FormData();
      fd.append("dir", cwd);
      for (const f of arr) {
        fd.append("file", f, f.name);
      }
      const res = await apiUploadMultipart<{ count: string; paths: string }>(
        `/api/admin/projects/${encodeURIComponent(projectId)}/docs/upload`,
        fd
      );
      setNotice(`已上传 ${res.count || arr.length} 个文件到 ${cwd}/`);
      await loadEntries();
      onChanged();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setUploading(false);
    }
  };

  const handleDrop = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    e.stopPropagation();
    setDragging(false);
    if (!inDocs) {
      setError("当前位于只读目录，仅允许上传文件到 docs/ 下");
      return;
    }
    if (e.dataTransfer?.files?.length) {
      void uploadFileList(e.dataTransfer.files);
    }
  };

  const createFolder = async () => {
    if (!inDocs) return;
    const raw = window.prompt(`请输入新文件夹名称（将创建在 ${cwd}/ 下）:`);
    const name = raw?.trim().replace(/^\/+|\/+$/g, "");
    if (!name || name.includes("/") || name.includes("..") || name.includes("\\")) {
      if (raw !== null && raw.trim()) setError("文件夹名称不能包含斜杠或 ..");
      return;
    }
    setError("");
    setNotice("");
    try {
      const keepPath = `${dirPrefix}${name}/.keep`;
      await apiFetch(`/api/admin/projects/${encodeURIComponent(projectId)}/docs`, {
        method: "POST",
        body: JSON.stringify({ path: keepPath, content: "" }),
      });
      setNotice(`已创建文件夹 ${keepPath.replace(/\/\.keep$/, "")}`);
      await loadEntries();
      onChanged();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const createEmptyFile = async () => {
    if (!inDocs) return;
    const raw = window.prompt(`请输入新建文档文件名（位于 ${cwd}/ 下，如 theorem_notes.md 或 refs.bib）:`);
    const name = raw?.trim().replace(/^\/+|\/+$/g, "");
    if (!name || name.includes("..")) {
      if (raw !== null && raw.trim()) setError("文件名不合法");
      return;
    }
    setError("");
    setNotice("");
    try {
      const targetPath = `${dirPrefix}${name}`;
      await apiFetch(`/api/admin/projects/${encodeURIComponent(projectId)}/docs`, {
        method: "POST",
        body: JSON.stringify({ path: targetPath, content: `# ${name}\n\n` }),
      });
      setNotice(`已创建文件 ${targetPath}`);
      await loadEntries();
      onChanged();
      void openFile({ path: targetPath, name: name.split("/").pop() || name, type: "FILE", size: 0, owned: true });
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const renameEntry = async (entry: DocsFileEntry) => {
    if (!entry.path.startsWith("docs/")) return;
    const rel = entry.path.slice("docs/".length);
    const nextRelRaw = window.prompt(`重命名/移动 (${entry.path})，请输入 docs/ 下的新相对路径:`, rel);
    const nextRel = nextRelRaw?.trim().replace(/^\/+/, "");
    if (!nextRel || nextRel === rel) return;
    setError("");
    setNotice("");
    try {
      const toPath = nextRel.startsWith("docs/") ? nextRel : `docs/${nextRel}`;
      await apiFetch(`/api/admin/projects/${encodeURIComponent(projectId)}/docs/rename`, {
        method: "POST",
        body: JSON.stringify({ fromPath: entry.path, toPath }),
      });
      setNotice(`已重命名为 ${toPath}`);
      if (selectedPath === entry.path) {
        setSelectedPath(toPath);
      } else if (selectedPath && selectedPath.startsWith(`${entry.path}/`)) {
        setSelectedPath(`${toPath}${selectedPath.slice(entry.path.length)}`);
      }
      await loadEntries();
      onChanged();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const deleteEntry = async (entry: DocsFileEntry) => {
    if (!entry.path.startsWith("docs/")) return;
    const isDir = entry.type === "DIRECTORY";
    const ok = window.confirm(
      isDir ? `确定删除文件夹 "${entry.path}" 及其内部所有文档吗？此操作将写入主线新版本。` : `确定删除文件 "${entry.path}" 吗？`
    );
    if (!ok) return;
    setError("");
    setNotice("");
    try {
      await apiFetch(
        `/api/admin/projects/${encodeURIComponent(projectId)}/docs?path=${encodeURIComponent(entry.path)}&recursive=${isDir ? "true" : "false"}`,
        { method: "DELETE" }
      );
      setNotice(`已删除 ${entry.path}`);
      if (selectedPath === entry.path || (isDir && selectedPath?.startsWith(`${entry.path}/`))) {
        setSelectedPath(null);
        revokeBlob();
      }
      await loadEntries();
      onChanged();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const downloadFile = async (path: string) => {
    setError("");
    try {
      const res = await apiFetchRaw(`/api/project/doc/raw?projectId=${encodeURIComponent(projectId)}&path=${encodeURIComponent(path)}&download=true`);
      const blob = await res.blob();
      triggerBlobDownload(blob, path.split("/").pop() || "download");
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const saveTextFile = async () => {
    if (!selectedPath || !selectedPath.startsWith("docs/")) return;
    setSavingFile(true);
    setError("");
    setNotice("");
    try {
      await apiFetch(`/api/admin/projects/${encodeURIComponent(projectId)}/docs`, {
        method: "POST",
        body: JSON.stringify({ path: selectedPath, content: textContent }),
      });
      setSavedContent(textContent);
      setNotice(`已保存 ${selectedPath} 到主线新版本`);
      await loadEntries();
      onChanged();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setSavingFile(false);
    }
  };

  const copySelectedText = async () => {
    const ok = await copyTextToClipboard(textContent);
    if (ok) {
      setCopied(true);
      setTimeout(() => setCopied(false), 1800);
    } else {
      setError("浏览器未允许剪贴板复制，请点击下载。");
    }
  };

  return (
    <div className="vl-drive">
      <div className="vl-drive-toolbar">
        <div className="vl-drive-breadcrumbs" aria-label="项目目录导航">
          <button type="button" className="vl-crumb" onClick={() => changeDir("")}>
            {projectSlug}
          </button>
          {breadcrumbs.map((seg, idx) => {
            const target = breadcrumbs.slice(0, idx + 1).join("/");
            return (
              <span className="vl-crumb-seg" key={target}>
                <ChevronRight size={13} />
                <button type="button" className="vl-crumb" onClick={() => changeDir(target)}>
                  {seg}
                </button>
              </span>
            );
          })}
        </div>

        <div className="vl-drive-actions">
          <input
            ref={fileInputRef}
            type="file"
            multiple
            style={{ display: "none" }}
            onChange={e => {
              if (e.target.files?.length) {
                void uploadFileList(e.target.files);
                e.target.value = "";
              }
            }}
          />
          {inDocs ? (
            <>
              <button type="button" className="vl-btn primary" disabled={uploading} onClick={() => fileInputRef.current?.click()}>
                <UploadCloud size={14} />
                <span>{uploading ? "上传中…" : "上传文件"}</span>
              </button>
              <button type="button" className="vl-btn" onClick={() => void createEmptyFile()}>
                <FilePlus size={14} />
                <span>新建文档</span>
              </button>
              <button type="button" className="vl-btn" onClick={() => void createFolder()}>
                <FolderPlus size={14} />
                <span>新建文件夹</span>
              </button>
            </>
          ) : (
            <>
              <span className="vl-readonly-badge">
                <Lock size={12} /> 只读目录（仅 docs/ 可编辑）
              </span>
              <button type="button" className="vl-btn" onClick={() => changeDir("docs")}>
                前往 docs/ 上传
              </button>
            </>
          )}
          <button type="button" className="vl-btn" disabled={loading} onClick={() => void loadEntries()}>
            <RefreshCw size={14} />
          </button>
        </div>
      </div>

      <div className="vl-quick-paths">
        {quickDirs.map(q => (
          <button
            key={q.path || "__root__"}
            type="button"
            className={`vl-quick-path ${cwd === q.path ? "active" : ""}`}
            onClick={() => changeDir(q.path)}
          >
            {q.label}
          </button>
        ))}
      </div>

      {error && <p className="vl-error" role="alert">{error}</p>}
      {notice && <p className="vl-success" role="status">{notice}</p>}

      <div className="vl-drive-split">
        <div
          className={`vl-drive-dropzone ${dragging && inDocs ? "dragging" : ""}`}
          onDragOver={e => {
            if (!inDocs) return;
            e.preventDefault();
            setDragging(true);
          }}
          onDragLeave={e => {
            if (e.currentTarget.contains(e.relatedTarget as Node | null)) return;
            setDragging(false);
          }}
          onDrop={handleDrop}
        >
          <div className="vl-drive-drop-hint">
            {inDocs ? (
              <>
                <UploadCloud size={15} />
                <span>拖拽任意文件（`.md` / `.tex` / `.pdf` / 图片，上限 32 MiB）到此上传至 {dirPrefix || "docs/"}</span>
              </>
            ) : (
              <>
                <Lock size={14} />
                <span>当前处于 {cwd ? `${cwd}/` : "项目根目录"}（只读查看 Specs / Targets / Impl / notes；修改参考文件请切换至 docs/）</span>
              </>
            )}
          </div>

          <div className="vl-drive-list">
            {cwd && (
              <div
                className="vl-drive-row dir"
                onClick={() => changeDir(breadcrumbs.slice(0, -1).join("/"))}
              >
                <Folder size={16} className="vl-drive-icon-dir" />
                <span className="vl-drive-name">.. （返回上级目录）</span>
              </div>
            )}

            {visibleItems.dirs.map(dir => {
              const canEditDir = dir.path.startsWith("docs/");
              return (
                <div
                  key={dir.path}
                  className="vl-drive-row dir"
                  onClick={() => changeDir(dir.path)}
                >
                  {renderEntryIcon(dir)}
                  <span className="vl-drive-name">{dir.name}/</span>
                  <span className="vl-drive-size">
                    {dir.path === "docs" || dir.path.startsWith("docs/") ? "可编辑目录" : "只读目录"}
                  </span>
                  {canEditDir && (
                    <span className="vl-drive-row-btns" onClick={e => e.stopPropagation()}>
                      <button type="button" className="icon-button" title="重命名/移动" onClick={() => void renameEntry(dir)}>
                        <Edit3 size={13} />
                      </button>
                      <button type="button" className="icon-button" title="删除文件夹" onClick={() => void deleteEntry(dir)}>
                        <Trash2 size={13} />
                      </button>
                    </span>
                  )}
                </div>
              );
            })}

            {visibleItems.files.map(file => {
              const canEditFile = file.path.startsWith("docs/");
              return (
                <div
                  key={file.path}
                  className={`vl-drive-row file ${selectedPath === file.path ? "active" : ""}`}
                  onClick={() => void openFile(file)}
                >
                  {renderEntryIcon(file)}
                  <span className="vl-drive-name">{file.name}</span>
                  <span className="vl-drive-size">{formatBytes(file.size, true)}</span>
                  <span className="vl-drive-row-btns" onClick={e => e.stopPropagation()}>
                    <button type="button" className="icon-button" title="下载到本地" onClick={() => void downloadFile(file.path)}>
                      <Download size={13} />
                    </button>
                    {canEditFile && (
                      <>
                        <button type="button" className="icon-button" title="重命名/移动" onClick={() => void renameEntry(file)}>
                          <Edit3 size={13} />
                        </button>
                        <button type="button" className="icon-button" title="删除文件" onClick={() => void deleteEntry(file)}>
                          <Trash2 size={13} />
                        </button>
                      </>
                    )}
                  </span>
                </div>
              );
            })}

            {visibleItems.dirs.length === 0 && visibleItems.files.length === 0 && (
              <p className="muted" style={{ padding: "18px 12px", margin: 0 }}>
                {loading
                  ? "正在加载项目文件树…"
                  : inDocs
                    ? "当前 docs/ 目录为空，可直接拖拽论文 PDF 或 Markdown 文件到此处上传。"
                    : "该目录下暂无文件。"}
              </p>
            )}
          </div>
        </div>

        <div className="vl-drive-preview">
          {!selectedPath ? (
            <div className="vl-drive-empty">
              <FileText size={26} />
              <p>点击左侧文件进行预览 / 下载{inDocs ? " / 在线编辑" : ""}。</p>
              <small className="muted">
                可自由查看 <code>docs/</code>、<code>src/Specs/</code>、<code>src/Targets/</code>、<code>src/Impl/</code>、<code>notes/</code> 与 <code>OVERVIEW.md</code>；
                仅 <code>docs/</code> 允许上传、编辑与删除，Lean 代码与锁定契约严格保持只读。
              </small>
            </div>
          ) : (
            <>
              <div className="vl-drive-preview-head">
                <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
                  <code>{selectedPath}</code>
                  {isSelectedEditable ? (
                    <span className="vl-badge">可编辑 (docs/)</span>
                  ) : (
                    <span className="vl-readonly-badge"><Lock size={11} /> 只读</span>
                  )}
                  {isDirty && <span className="vl-badge">未保存</span>}
                </div>
                <div className="vl-drive-actions">
                  {isSelectedText && !isSelectedEditable && (
                    <button type="button" className="vl-btn" onClick={() => void copySelectedText()}>
                      {copied ? <Check size={13} /> : <Copy size={13} />} {copied ? "已复制" : "复制"}
                    </button>
                  )}
                  <button type="button" className="vl-btn" onClick={() => void downloadFile(selectedPath)}>
                    <Download size={13} /> 下载
                  </button>
                  {isSelectedText && isSelectedEditable && (
                    <button
                      type="button"
                      className="vl-btn primary"
                      disabled={savingFile || !isDirty}
                      onClick={() => void saveTextFile()}
                    >
                      <Save size={13} /> {savingFile ? "保存中…" : "保存修改"}
                    </button>
                  )}
                </div>
              </div>

              {loadingFile ? (
                <p className="muted" style={{ padding: 16 }}>正在读取文件内容…</p>
              ) : isSelectedPdf ? (
                previewBlobUrl ? (
                  <iframe className="vl-drive-pdf-frame" src={previewBlobUrl} title={selectedPath} />
                ) : (
                  <p className="muted" style={{ padding: 16 }}>PDF 预览加载失败，请点击右上角「下载」。</p>
                )
              ) : isSelectedImage ? (
                previewBlobUrl ? (
                  <div className="vl-drive-img-wrap">
                    <img className="vl-drive-img-preview" src={previewBlobUrl} alt={selectedPath} />
                  </div>
                ) : null
              ) : isSelectedText && isSelectedEditable ? (
                <textarea
                  className="vl-drive-editor"
                  value={textContent}
                  onChange={e => setTextContent(e.target.value)}
                  spellCheck={false}
                />
              ) : isSelectedText ? (
                <div className="vl-code-viewer" role="region" aria-label={`只读文件 ${selectedPath}`}>
                  {textContent.split("\n").map((lineText, idx) => (
                    <div className="vl-code-line" key={idx}>
                      <span className="vl-code-ln">{idx + 1}</span>
                      <span className="vl-code-text">{lineText || " "}</span>
                    </div>
                  ))}
                </div>
              ) : (
                <div className="vl-drive-empty">
                  <FileIcon size={24} />
                  <p>该文件为二进制格式，暂不支持网页内联预览。</p>
                  <button type="button" className="vl-btn primary" onClick={() => void downloadFile(selectedPath)}>
                    <Download size={14} /> 下载文件到本地
                  </button>
                </div>
              )}
            </>
          )}
        </div>
      </div>
    </div>
  );
}
