import { useEffect, useMemo, useRef, useState } from "react";
import type { MouseEvent } from "react";
import DOMPurify from "dompurify";
import "katex/dist/katex.min.css";
import "./reader.css";
import { linkDeclarationCodes, renderMarkdownMath, renderTex, resolveDocumentLink, safeNavigationUrl, sanitizeReadingHtml } from "./math";
import type { DeclarationLink } from "./math";
import type { ProjectDocument } from "./schema";
import { apiFetchWithHeaders } from "./api";
import { copyTextToClipboard } from "./browser";

interface DocumentViewerProps {
  projectId?: string;
  path: string;
  line?: number;
  onClose: () => void;
  onNavigate?: (path: string, line?: number) => void;
  declarationLinks?: DeclarationLink[];
}

/** All previews remain local. This component never invokes Lean, TeX, or the shell. */
export function DocumentViewer({ projectId, path, line, onClose, onNavigate, declarationLinks = [] }: DocumentViewerProps) {
  const [document, setDocument] = useState<ProjectDocument | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [mode, setMode] = useState<"preview" | "source">("preview");
  const [copied, setCopied] = useState(false);
  const [copyError, setCopyError] = useState<string | null>(null);
  const [refresh, setRefresh] = useState(0);
  const contentRef = useRef<HTMLDivElement>(null);
  const etagRef = useRef<string | undefined>(undefined);
  const loadedKeyRef = useRef<string>("");

  useEffect(() => {
    let disposed = false;
    const controller = new AbortController();
    const docKey = `${projectId || ""}:${path}`;
    if (loadedKeyRef.current !== docKey) {
      loadedKeyRef.current = docKey;
      etagRef.current = undefined;
      setDocument(null);
      setLoading(true);
    }
    setError(null);
    setCopied(false);
    setCopyError(null);
    const read = async () => {
      try {
        const query = new URLSearchParams({ path });
        if (projectId) query.set("projectId", projectId);
        const res = await apiFetchWithHeaders<ProjectDocument>(`/api/document?${query}`, {
          cache: "no-store",
          signal: controller.signal,
          headers: etagRef.current ? { "If-None-Match": etagRef.current } : {},
        });
        if (disposed) return;
        if (res.status === 304) {
          setError(null);
          return;
        }
        const next = res.data;
        if (!next || typeof next.content !== "string" || typeof next.path !== "string" || !["lean", "tex", "markdown", "json"].includes(next.kind)) {
          throw new Error("文档接口返回了无效数据。");
        }
        etagRef.current = res.headers.get("ETag") || `"${next.contentHash}"`;
        setDocument((current) => current?.contentHash === next.contentHash && current.path === next.path ? current : next);
        setError(null);
      } catch (problem) {
        if (!disposed && !(problem instanceof DOMException && problem.name === "AbortError")) {
          setError(problem instanceof Error ? problem.message : "文档读取失败。");
        }
      } finally {
        if (!disposed) {
          setLoading(false);
        }
      }
    };
    void read();
    return () => { disposed = true; controller.abort(); };
  }, [projectId, path, refresh]);

  const rendered = useMemo(() => {
    if (!document || !["tex", "markdown"].includes(document.kind)) return null;
    try {
      const converted = document.kind === "tex" ? renderTex(document.content) : renderMarkdownMath(document.content);
      // Single DOMPurify pass; linkDeclarationCodes uses safe DOM APIs with validated href regexes.
      const clean = sanitizeReadingHtml(converted.html, DOMPurify);
      return {
        ...converted,
        html: linkDeclarationCodes(clean, declarationLinks, globalThis.document),
      };
    } catch {
      return { html: "", warnings: ["预览转换失败，可切换到原文继续阅读。"], mathCount: 0 };
    }
  }, [document, declarationLinks]);

  const download = useMemo(() => {
    if (!document) return null;
    return URL.createObjectURL(new Blob([document.content], { type: "text/plain;charset=utf-8" }));
  }, [document]);

  useEffect(() => () => { if (download) URL.revokeObjectURL(download); }, [download]);

  const sourceVisible = mode === "source" || !rendered;
  const targetLine = line ?? document?.line;
  useEffect(() => {
    if (!sourceVisible || !targetLine || !document) return;
    const target = contentRef.current?.querySelector(`[data-source-line="${Number(targetLine)}"]`);
    target?.scrollIntoView({ block: "center", behavior: "instant" });
  }, [sourceVisible, targetLine, document?.path]);

  useEffect(() => {
    if (!copied) return;
    const timer = setTimeout(() => setCopied(false), 2000);
    return () => clearTimeout(timer);
  }, [copied]);

  const copy = async () => {
    if (!document) return;
    const ok = await copyTextToClipboard(document.content);
    if (ok) {
      setCopied(true);
      setCopyError(null);
    } else {
      setCopyError("浏览器未允许复制，请使用原文下载。");
    }
  };

  const followLink = (event: MouseEvent<HTMLDivElement>) => {
    const target = event.target instanceof Element ? event.target.closest("a") : null;
    if (!target) return;
    const href = target.getAttribute("href");
    if (!href) return;
    event.preventDefault();
    if (href.startsWith("#")) {
      const id = href.slice(1);
      if (id.length > 0) {
        contentRef.current?.querySelector(`#${CSS.escape(id)}`)?.scrollIntoView({ block: "center", behavior: "smooth" });
      }
      return;
    }
    const local = resolveDocumentLink(href, document?.path ?? path);
    if (local && onNavigate) { onNavigate(local.path, local.line); return; }
    const safe = safeNavigationUrl(href);
    if (safe && /^(https?:|mailto:)/i.test(safe)) window.open(safe, "_blank", "noopener,noreferrer");
  };

  return <section className="document-viewer" aria-label="项目文档阅读器">
    <header className="doc-toolbar">
      <div className="doc-title"><span className="eyebrow">PROJECT DOCUMENT</span><h3 title={path}>{path.split("/").at(-1)}</h3><p title={path}>{path}{targetLine ? `:${targetLine}` : ""}</p></div>
      <button type="button" className="icon-button" onClick={onClose} aria-label="关闭文档">×</button>
    </header>
    <div className="doc-tabs" role="tablist" aria-label="阅读模式">
      {rendered != null && (
        <button type="button" role="tab" aria-selected={mode === "preview"} onClick={() => setMode("preview")}>阅读预览</button>
      )}
      <button type="button" role="tab" aria-selected={rendered == null || mode === "source"} onClick={() => setMode("source")}>原文</button>
      <div className="doc-actions">
        <button type="button" onClick={() => setRefresh((value) => value + 1)} aria-label="重新读取文档">刷新</button>
        <button type="button" onClick={() => void copy()} disabled={!document}>{copied ? "已复制" : "复制"}</button>
        {download && document && <a href={download} download={document.path.split("/").at(-1)}>下载</a>}
      </div>
    </div>
    {loading && <div className="doc-message" role="status">正在读取文档…</div>}
    {error && <div className="doc-message doc-error" role="alert">{error}</div>}
    {copyError && <div className="doc-message" role="status">{copyError}</div>}
    {document?.kind === "tex" && mode === "preview" && <p className="doc-message doc-preview-note">浏览器阅读视图 · 支持常用 TeX 结构与 KaTeX 公式；完整原文随时可查。</p>}
    {rendered && mode === "preview" && rendered.warnings.length > 0 && <details className="doc-message doc-preview-warnings"><summary>{rendered.warnings.length} 项预览提示</summary><ul>{rendered.warnings.map((warning) => <li key={warning}>{warning}</li>)}</ul></details>}
    <div className={`doc-content${sourceVisible ? " doc-source-content" : ""}`} ref={contentRef} onClick={followLink}>
      {document && (sourceVisible ? <pre className="lean-source" aria-label={`${document.kind} 原文`}><code>{document.content.split("\n").map((text, index) => <span key={index} data-source-line={index + 1} className={`source-line${index + 1 === targetLine ? " source-highlight" : ""}`}><span className="line-number" aria-hidden="true">{index + 1}</span><span className="line-text">{text || " "}</span>{"\n"}</span>)}</code></pre> : <div className="rendered-document" dangerouslySetInnerHTML={{ __html: rendered!.html }} />)}
    </div>
    {document && <footer className="doc-footer"><span>{document.totalLines} 行{rendered && !sourceVisible ? ` · ${rendered.mathCount} 个公式` : ""}</span><span>只读主线原文</span></footer>}
  </section>;
}
