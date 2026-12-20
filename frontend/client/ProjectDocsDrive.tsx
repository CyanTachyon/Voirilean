import { useCallback, useEffect, useMemo, useRef, useState, type DragEvent } from "react";
import {
  ChevronRight,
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
import { apiFetch, apiFetchRaw } from "./api";
import { triggerBlobDownload } from "./browser";
import { CodeViewer, CopyButton } from "./CodeViewer";
import { confirmDialog, promptDialog } from "./DialogHost";
import { SlidingTabs } from "./FormControls";
import { formatBytes } from "./format";
import { detectRenderableDocKind, RenderedMathView, useRenderedMath } from "./RenderedMathView";
import type { DocsFileEntry } from "./schema";

const IMAGE_EXTS = new Set(["png", "jpg", "jpeg", "gif", "webp", "svg", "bmp"]);
const CODE_EXTS = new Set(["lean", "json", "toml", "yaml", "yml", "py", "sh"]);
const BINARY_EXTS = new Set([
  "pdf", "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico",
  "zip", "tar", "gz", "zst", "7z", "xz", "bin", "exe", "so", "dylib", "olean", "docx", "pptx", "xlsx",
]);

function isDocsPath(path: string): boolean {
  return path === "docs" || path.startsWith("docs/");
}

function isSharedDocsPath(path: string): boolean {
  return path === "docs/shared" || path.startsWith("docs/shared/");
}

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
  moduleRoot,
  initialPath,
  readOnly = false,
  onChanged,
}: {
  projectId: string;
  projectSlug: string;
  moduleRoot?: string;
  initialPath?: string | null;
  readOnly?: boolean;
  onChanged: () => void;
}) {
  const [entries, setEntries] = useState<DocsFileEntry[]>([]);
  const [loading, setLoading] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [dragging, setDragging] = useState(false);
  const [cwd, setCwd] = useState(""); // "" means project root
  const [selectedPath, setSelectedPath] = useState<string | null>(null);
  const [viewMode, setViewMode] = useState<"preview" | "source" | "edit">("source");
  const [textContent, setTextContent] = useState("");
  const [savedContent, setSavedContent] = useState("");
  const [previewBlobUrl, setPreviewBlobUrl] = useState<string | null>(null);
  const [loadingFile, setLoadingFile] = useState(false);
  const [savingFile, setSavingFile] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const previewRef = useRef<HTMLDivElement | null>(null);
  const blobUrlRef = useRef<string | null>(null);
  const selectedPathRef = useRef<string | null>(null);
  selectedPathRef.current = selectedPath;
  const lastInitialPathRef = useRef<string | null>(null);
  const entriesAbortRef = useRef<AbortController | null>(null);
  const openReqRef = useRef(0);
  const openAbortRef = useRef<AbortController | null>(null);
  const dirtyRef = useRef(false);

  const revokeBlob = useCallback(() => {
    if (blobUrlRef.current) {
      URL.revokeObjectURL(blobUrlRef.current);
      blobUrlRef.current = null;
    }
    setPreviewBlobUrl(null);
  }, []);

  useEffect(() => () => {
    revokeBlob();
    entriesAbortRef.current?.abort();
  }, [revokeBlob]);

  const loadEntries = useCallback(async () => {
    entriesAbortRef.current?.abort();
    const controller = new AbortController();
    entriesAbortRef.current = controller;
    setLoading(true);
    setError("");
    try {
      const list = await apiFetch<DocsFileEntry[]>(
        `/api/projects/${encodeURIComponent(projectId)}/files`,
        { signal: controller.signal },
      );
      if (controller.signal.aborted) return;
      setEntries(list || []);
    } catch (err) {
      if (controller.signal.aborted || (err instanceof DOMException && err.name === "AbortError")) return;
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      if (!controller.signal.aborted) setLoading(false);
    }
  }, [projectId]);

  useEffect(() => {
    openReqRef.current++;
    openAbortRef.current?.abort();
    openAbortRef.current = null;
    setLoadingFile(false);
    lastInitialPathRef.current = null;
    setCwd(initialPath ? (initialPath.includes("/") ? initialPath.slice(0, initialPath.lastIndexOf("/")) : "") : "");
    setSelectedPath(null);
    setTextContent("");
    setSavedContent("");
    revokeBlob();
    void loadEntries();
  }, [projectId, loadEntries, revokeBlob]);

  const dirPrefix = cwd ? `${cwd}/` : "";
  const inDocs = isDocsPath(cwd);
  const inSharedDocs = isSharedDocsPath(cwd);
  const canEditDocs = !readOnly && inDocs;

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
    const modRoot = moduleRoot || entries.find(e => /^src\/[^/]+\/(?:Specs|Impl)\//.test(e.path))?.path.split("/")[1] || "";
    const candidates = [
      { path: "", label: "项目根目录" },
      { path: "docs", label: readOnly ? "docs/" : "docs/ (可编辑)" },
      { path: "docs/shared", label: "docs/shared/ (Agent 共享)" },
      ...(modRoot ? [{ path: `src/${modRoot}/Specs`, label: `src/${modRoot}/Specs/` }] : []),
      ...(modRoot ? [{ path: `src/${modRoot}/Impl`, label: `src/${modRoot}/Impl/` }] : []),
      { path: "src/Targets", label: "src/Targets/" },
      { path: ".deps", label: ".deps/ (上游依赖)" },
      { path: "notes", label: "notes/" },
    ];
    return candidates.filter(c =>
      c.path === "" ||
      c.path === "docs" ||
      c.path === "docs/shared" ||
      entries.some(e => e.path === c.path || e.path.startsWith(`${c.path}/`))
    );
  }, [entries, readOnly, moduleRoot]);

  const selectedExt = selectedPath ? extOf(selectedPath) : "";
  const isSelectedPdf = selectedExt === "pdf";
  const isSelectedImage = IMAGE_EXTS.has(selectedExt);
  const isSelectedText = Boolean(selectedPath) && !isSelectedPdf && !isSelectedImage && !BINARY_EXTS.has(selectedExt);
  const isSelectedEditable = !readOnly && Boolean(selectedPath && selectedPath.startsWith("docs/"));
  const renderKind = useMemo(
    () => (isSelectedText && selectedPath ? detectRenderableDocKind(selectedPath) : null),
    [isSelectedText, selectedPath],
  );
  const effectiveViewMode: "preview" | "source" | "edit" =
    viewMode === "edit" && isSelectedEditable
      ? "edit"
      : viewMode === "preview" && renderKind
        ? "preview"
        : "source";
  const renderedDoc = useRenderedMath(
    isSelectedText && effectiveViewMode === "preview" ? textContent : null,
    renderKind,
  );
  const isDirty = isSelectedText && isSelectedEditable && textContent !== savedContent;
  dirtyRef.current = isDirty;

  useEffect(() => {
    return () => {
      openAbortRef.current?.abort();
    };
  }, []);

  const confirmDiscardIfDirty = useCallback(async (nextPath?: string) => {
    if (!dirtyRef.current) return true;
    if (nextPath && nextPath === selectedPathRef.current) return true;
    return confirmDialog({
      title: "放弃未保存修改",
      message: "当前文档有未保存的修改，确定放弃修改并继续吗？",
      confirmLabel: "放弃修改",
      danger: true,
    });
  }, []);

  const changeDir = useCallback(async (nextDir: string) => {
    if (nextDir === cwd) return;
    if (!(await confirmDiscardIfDirty())) return;
    setCwd(nextDir);
  }, [cwd, confirmDiscardIfDirty]);

  const openFile = useCallback(async (
    entry: DocsFileEntry,
    skipDirtyCheck = false,
    preserveNotice = false,
    openMode: "auto" | "edit" = "auto",
  ) => {
    if (!skipDirtyCheck && !(await confirmDiscardIfDirty(entry.path))) return;
    const reqId = ++openReqRef.current;
    openAbortRef.current?.abort();
    const controller = new AbortController();
    openAbortRef.current = controller;
    setSelectedPath(entry.path);
    setViewMode(
      openMode === "edit"
        ? "edit"
        : detectRenderableDocKind(entry.path)
          ? "preview"
          : "source",
    );
    if (!skipDirtyCheck && typeof window !== "undefined" && window.matchMedia("(max-width: 768px)").matches) {
      window.requestAnimationFrame(() => {
        previewRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
      });
    }
    setError("");
    if (!preserveNotice) setNotice("");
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
    if (!initialPath || initialPath === lastInitialPathRef.current) return;
    lastInitialPathRef.current = initialPath;
    const parent = initialPath.includes("/") ? initialPath.slice(0, initialPath.lastIndexOf("/")) : "";
    setCwd(parent);
    const name = initialPath.split("/").pop() || initialPath;
    void openFile({ path: initialPath, name, type: "FILE", size: 0 }, true);
  }, [projectId, initialPath, openFile]);

  const runAction = async (fn: () => Promise<string | void>, setBusy?: (v: boolean) => void) => {
    setBusy?.(true);
    setError("");
    setNotice("");
    try {
      const msg = await fn();
      if (msg) setNotice(msg);
      await loadEntries();
      onChanged();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy?.(false);
    }
  };

  const uploadFileList = async (fileList: FileList | File[]) => {
    if (readOnly) return;
    if (!inDocs) { setError("仅允许上传文件到 docs/ 目录"); return; }
    const arr = Array.from(fileList);
    if (arr.length === 0) return;
    await runAction(async () => {
      const fd = new FormData();
      fd.append("dir", cwd);
      for (const f of arr) fd.append("file", f, f.name);
      const res = await apiFetch<{ count: number; paths: string[] }>(`/api/admin/projects/${encodeURIComponent(projectId)}/docs/upload`, { method: "POST", body: fd });
      return `已上传 ${res.count || arr.length} 个文件到 ${cwd}/`;
    }, setUploading);
  };

  const handleDrop = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    e.stopPropagation();
    setDragging(false);
    if (readOnly) return;
    if (!inDocs) { setError("当前位于只读目录，仅允许上传文件到 docs/ 下"); return; }
    if (e.dataTransfer?.files?.length) void uploadFileList(e.dataTransfer.files);
  };

  const createFolder = async () => {
    if (readOnly || !inDocs) return;
    const raw = await promptDialog({
      title: "新建文件夹",
      message: `请输入新文件夹名称（将创建在 ${cwd}/ 下）：`,
      placeholder: "例如 papers 或 references",
      confirmLabel: "创建文件夹",
    });
    const name = raw?.trim().replace(/^\/+|\/+$/g, "");
    if (!name || name.includes("/") || name.includes("..") || name.includes("\\")) {
      if (raw !== null && raw.trim()) setError("文件夹名称不能包含斜杠或 ..");
      return;
    }
    const keepPath = `${dirPrefix}${name}/.keep`;
    await runAction(async () => {
      await apiFetch(`/api/admin/projects/${encodeURIComponent(projectId)}/docs`, { method: "POST", body: JSON.stringify({ path: keepPath, content: "" }) });
      return `已创建文件夹 ${keepPath.replace(/\/\.keep$/, "")}`;
    });
  };

  const createEmptyFile = async () => {
    if (readOnly || !inDocs) return;
    if (!(await confirmDiscardIfDirty())) return;
    const raw = await promptDialog({
      title: "新建文档",
      message: `请输入新建文档文件名（位于 ${cwd}/ 下，如 theorem_notes.md 或 refs.bib）：`,
      placeholder: "theorem_notes.md",
      confirmLabel: "创建文档",
    });
    const name = raw?.trim().replace(/^\/+|\/+$/g, "");
    if (!name || name.includes("..")) {
      if (raw !== null && raw.trim()) setError("文件名不合法");
      return;
    }
    const targetPath = `${dirPrefix}${name}`;
    const initialBody = `# ${name}\n\n`;
    await runAction(async () => {
      await apiFetch(`/api/admin/projects/${encodeURIComponent(projectId)}/docs`, { method: "POST", body: JSON.stringify({ path: targetPath, content: initialBody }) });
      await openFile({ path: targetPath, name: name.split("/").pop() || name, type: "FILE", size: initialBody.length }, true, true, "edit");
      return `已创建文件 ${targetPath}`;
    });
  };

  const previewCategory = (path: string): "pdf" | "image" | "binary" | "text" => {
    const e = extOf(path);
    if (e === "pdf") return "pdf";
    if (IMAGE_EXTS.has(e)) return "image";
    if (BINARY_EXTS.has(e)) return "binary";
    return "text";
  };

  const renameEntry = async (entry: DocsFileEntry) => {
    if (readOnly || !entry.path.startsWith("docs/")) return;
    const rel = entry.path.slice("docs/".length);
    const rawNext = await promptDialog({
      title: "重命名 / 移动",
      message: `当前路径：${entry.path}\n请输入 docs/ 下的新相对路径：`,
      defaultValue: rel,
      placeholder: rel,
      confirmLabel: "确认移动",
    });
    const nextRel = rawNext?.trim().replace(/^\/+/, "");
    if (!nextRel || nextRel === rel) return;
    const requestedTo = nextRel.startsWith("docs/") ? nextRel : `docs/${nextRel}`;
    await runAction(async () => {
      const resp = await apiFetch<{ fromPath: string; toPath: string }>(
        `/api/admin/projects/${encodeURIComponent(projectId)}/docs/rename`,
        { method: "POST", body: JSON.stringify({ fromPath: entry.path, toPath: requestedTo }) },
      );
      const finalTo = resp.toPath || requestedTo;
      if (selectedPath === entry.path) {
        if (previewCategory(entry.path) !== previewCategory(finalTo) || detectRenderableDocKind(entry.path) !== detectRenderableDocKind(finalTo)) {
          await openFile({ ...entry, path: finalTo, name: finalTo.split("/").pop() || finalTo }, true, true);
        } else {
          setSelectedPath(finalTo);
        }
      } else if (selectedPath?.startsWith(`${entry.path}/`)) {
        setSelectedPath(`${finalTo}${selectedPath.slice(entry.path.length)}`);
      }
      return `已重命名为 ${finalTo}`;
    });
  };

  const deleteEntry = async (entry: DocsFileEntry) => {
    if (readOnly || !entry.path.startsWith("docs/")) return;
    const isDir = entry.type === "DIRECTORY";
    const ok = await confirmDialog({
      title: isDir ? "删除文件夹" : "删除文件",
      message: isDir
        ? `确定删除文件夹 "${entry.path}" 及其内部所有文档吗？此操作将写入主线新版本。`
        : `确定删除文件 "${entry.path}" 吗？`,
      confirmLabel: "确认删除",
      danger: true,
    });
    if (!ok) return;
    await runAction(async () => {
      await apiFetch(`/api/admin/projects/${encodeURIComponent(projectId)}/docs?path=${encodeURIComponent(entry.path)}&recursive=${isDir ? "true" : "false"}`, { method: "DELETE" });
      if (selectedPath === entry.path || (isDir && selectedPath?.startsWith(`${entry.path}/`))) {
        setSelectedPath(null);
        revokeBlob();
      }
      return `已删除 ${entry.path}`;
    });
  };

  const downloadFile = async (path: string) => {
    setError("");
    try {
      const res = await apiFetchRaw(`/api/project/doc/raw?projectId=${encodeURIComponent(projectId)}&path=${encodeURIComponent(path)}&download=true`);
      triggerBlobDownload(await res.blob(), path.split("/").pop() || "download");
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const saveTextFile = async () => {
    if (readOnly || !selectedPath || !selectedPath.startsWith("docs/")) return;
    await runAction(async () => {
      await apiFetch(`/api/admin/projects/${encodeURIComponent(projectId)}/docs`, { method: "POST", body: JSON.stringify({ path: selectedPath, content: textContent }) });
      setSavedContent(textContent);
      return `已保存 ${selectedPath} 到主线新版本`;
    }, setSavingFile);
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
          {!readOnly && (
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
          )}
          {readOnly ? (
            <span className="vl-readonly-badge">
              <Lock size={12} /> 只读浏览模式
            </span>
          ) : canEditDocs ? (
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
          <button
            type="button"
            className="vl-btn"
            disabled={loading}
            aria-label="刷新文件列表"
            title="刷新文件列表"
            onClick={() => void loadEntries()}
          >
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
          className={`vl-drive-dropzone ${dragging && canEditDocs ? "dragging" : ""}`}
          onDragOver={e => {
            if (!canEditDocs) return;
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
            {readOnly ? (
              <>
                <Lock size={14} />
                <span>
                  {inSharedDocs
                    ? "当前位于 docs/shared/（Agent 共享资料区：Agent 可经 CLI vl.sh doc-upload / doc-write 读写上传论文与笔记；网页端仅全局管理员或本项目管理员可直接编辑）"
                    : "当前为只读浏览模式（可自由预览与下载 docs / Specs / Targets / Impl / notes；网页端仅全局管理员或本项目管理员可编辑 docs/，Agent 可通过 CLI 编辑 docs/shared/）"}
                </span>
              </>
            ) : canEditDocs ? (
              <>
                <UploadCloud size={15} />
                <span>
                  {inSharedDocs
                    ? `Agent 共享资料区（Agent 可经 CLI vl.sh doc-upload / doc-write 读写；管理员亦可在此拖拽上传任意文件至 ${dirPrefix}，上限 32 MiB）`
                    : `拖拽任意文件（.md / .tex / .pdf / 图片，上限 32 MiB）到此上传至 ${dirPrefix || "docs/"}`}
                </span>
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
              const isSharedRoot = dir.path === "docs/shared";
              const canEditDir = !readOnly && dir.path.startsWith("docs/") && !isSharedRoot;
              const dirLabel = isSharedRoot
                ? (!readOnly ? "Agent 共享 · 可编辑" : "Agent 共享目录")
                : !readOnly && isDocsPath(dir.path)
                  ? "可编辑目录"
                  : "只读目录";
              return (
                <div
                  key={dir.path}
                  className="vl-drive-row dir"
                  onClick={() => changeDir(dir.path)}
                >
                  {renderEntryIcon(dir)}
                  <span className="vl-drive-name">{dir.name}/</span>
                  <span className="vl-drive-size">{dirLabel}</span>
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
              const canEditFile = !readOnly && file.path.startsWith("docs/");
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
                  : canEditDocs
                    ? "当前 docs/ 目录为空，可直接拖拽论文 PDF 或 Markdown 文件到此处上传。"
                    : "该目录下暂无文件。"}
              </p>
            )}
          </div>
        </div>

        <div className="vl-drive-preview" ref={previewRef}>
          {!selectedPath ? (
            <div className="vl-drive-empty">
              <FileText size={26} />
              <p>点击左侧文件进行预览 / 下载{canEditDocs ? " / 在线编辑" : ""}。</p>
              <small className="muted">
                可自由查看 <code>docs/</code>、<code>{moduleRoot ? `src/${moduleRoot}/Specs/` : "src/<ModuleRoot>/Specs/"}</code>、<code>{moduleRoot ? `src/${moduleRoot}/Impl/` : "src/<ModuleRoot>/Impl/"}</code>、<code>src/Targets/</code>、<code>.deps/</code>、<code>notes/</code> 与 <code>OVERVIEW.md</code>
                {readOnly ? "（当前账号为只读浏览模式）。" : "；仅 docs/ 允许上传、编辑与删除，Lean 代码、上游依赖与锁定契约严格保持只读。"}
              </small>
            </div>
          ) : (
            <>
              <div className="vl-drive-preview-head">
                <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
                  <code>{selectedPath}</code>
                  {isSelectedEditable ? (
                    <span className="vl-badge">
                      {isSharedDocsPath(selectedPath) ? "Agent 共享 (可编辑)" : "可编辑 (docs/)"}
                    </span>
                  ) : isSharedDocsPath(selectedPath) ? (
                    <span className="vl-readonly-badge"><Lock size={11} /> Agent 共享 (只读浏览)</span>
                  ) : (
                    <span className="vl-readonly-badge"><Lock size={11} /> 只读</span>
                  )}
                  {isDirty && <span className="vl-badge">未保存</span>}
                </div>
                <div className="vl-drive-actions">
                  {isSelectedText && (renderKind !== null || isSelectedEditable) && (
                    <SlidingTabs<"preview" | "source" | "edit">
                      variant="sm"
                      ariaLabel="查看模式"
                      value={effectiveViewMode}
                      onChange={setViewMode}
                      items={[
                        ...(renderKind !== null ? [{ value: "preview" as const, label: "阅读预览" }] : []),
                        { value: "source", label: "源码" },
                        ...(isSelectedEditable ? [{ value: "edit" as const, label: "编辑" }] : []),
                      ]}
                    />
                  )}
                  {isSelectedText && (
                    <CopyButton text={textContent} onError={setError} />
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

              <div className="vl-drive-preview-body">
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
                ) : isSelectedText && effectiveViewMode === "edit" ? (
                  <textarea
                    className="vl-drive-editor"
                    value={textContent}
                    onChange={e => setTextContent(e.target.value)}
                    spellCheck={false}
                  />
                ) : isSelectedText && effectiveViewMode === "preview" && renderedDoc && renderKind ? (
                  <RenderedMathView
                    rendered={renderedDoc}
                    renderKind={renderKind}
                    currentPath={selectedPath}
                    className="vl-drive-rendered"
                    onNavigate={async (nextPath) => {
                      if (!(await confirmDiscardIfDirty(nextPath))) return;
                      const parent = nextPath.includes("/") ? nextPath.slice(0, nextPath.lastIndexOf("/")) : "";
                      setCwd(parent);
                      const name = nextPath.split("/").pop() || nextPath;
                      void openFile({ path: nextPath, name, type: "FILE", size: 0 }, true);
                    }}
                  />
                ) : isSelectedText ? (
                  <CodeViewer content={textContent} path={selectedPath} ariaLabel={`文件源码 ${selectedPath}`} />
                ) : (
                  <div className="vl-drive-empty">
                    <FileIcon size={24} />
                    <p>该文件为二进制格式，暂不支持网页内联预览。</p>
                    <button type="button" className="vl-btn primary" onClick={() => void downloadFile(selectedPath)}>
                      <Download size={14} /> 下载文件到本地
                    </button>
                  </div>
                )}
              </div>
            </>
          )}
        </div>
      </div>
    </div>
  );
}
