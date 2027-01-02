import { useEffect, useMemo, useRef, useState, type MouseEvent } from "react";
import DOMPurify from "dompurify";
import "katex/dist/katex.min.css";
import { CodeViewer } from "./CodeViewer";
import {
  insertCodePathBreaks,
  linkDeclarationCodes,
  renderInlineMathHtml,
  renderMarkdownMath,
  renderTex,
  resolveDocumentLink,
  safeNavigationUrl,
  sanitizeReadingHtml,
  type DeclarationLink,
  type RenderedMathDocument,
} from "./math";

export type RenderableDocKind = "tex" | "markdown";

/**
 * Determines whether a project file should offer rich TeX or Markdown+KaTeX preview.
 * Inspects file extension first so `.toml`/`.yaml`/`.bib`/`.py`/`lean-toolchain` stay source-only
 * even when backend `/api/document` defaults unknown text extensions to `kind = "markdown"`.
 */
export function detectRenderableDocKind(path?: string | null, apiKind?: string | null): RenderableDocKind | null {
  const clean = (path || "").trim();
  const base = clean.split("/").pop()?.toLowerCase() || "";
  const dot = base.lastIndexOf(".");
  if (dot > 0) {
    const ext = base.slice(dot + 1);
    if (ext === "tex" || ext === "latex") return "tex";
    if (ext === "md" || ext === "markdown") return "markdown";
    return null;
  }
  if (base === "lean-toolchain" || base === "makefile" || base === "dockerfile") return null;
  if (apiKind === "tex") return "tex";
  if (apiKind === "markdown") return "markdown";
  return null;
}

export function useRenderedMath(
  content: string | null | undefined,
  renderKind: RenderableDocKind | null,
  declarationLinks: readonly DeclarationLink[] = [],
  projectId?: string,
): RenderedMathDocument | null {
  return useMemo(() => {
    if (content == null || !renderKind) return null;
    try {
      const converted = renderKind === "tex" ? renderTex(content) : renderMarkdownMath(content);
      const clean = sanitizeReadingHtml(converted.html, DOMPurify);
      const linked = declarationLinks.length > 0
        ? linkDeclarationCodes(clean, declarationLinks, document, projectId)
        : clean;
      const html = insertCodePathBreaks(linked, document);
      return { ...converted, html };
    } catch {
      return { html: "", warnings: ["预览转换失败，可切换到源码继续阅读。"], mathCount: 0 };
    }
  }, [content, renderKind, declarationLinks, projectId]);
}

export function InlineMathText({ text, className }: { text: string; className?: string }) {
  const hasMathCandidate = /[$\\^_]/.test(text);
  const html = useMemo(
    () => (hasMathCandidate ? sanitizeReadingHtml(renderInlineMathHtml(text), DOMPurify) : ""),
    [text, hasMathCandidate],
  );
  if (!hasMathCandidate) return className ? <span className={className}>{text}</span> : <>{text}</>;
  return <span className={className} dangerouslySetInnerHTML={{ __html: html }} />;
}

export function RenderedMathView({
  rendered,
  renderKind,
  currentPath,
  rawContent,
  className = "",
  showTexNote = true,
  wrapRaw = true,
  onNavigate,
}: {
  rendered: RenderedMathDocument;
  renderKind: RenderableDocKind;
  currentPath: string;
  rawContent?: string;
  className?: string;
  showTexNote?: boolean;
  wrapRaw?: boolean;
  onNavigate?: (path: string, line?: number) => void;
}) {
  const containerRef = useRef<HTMLDivElement>(null);
  const [showRaw, setShowRaw] = useState(false);
  const [toc, setToc] = useState<{ id: string; text: string; level: number }[]>([]);

  useEffect(() => {
    const root = containerRef.current;
    if (!root || showRaw) {
      setToc([]);
      return;
    }
    const headings = [...root.querySelectorAll<HTMLHeadingElement>("h1, h2, h3")];
    const items: { id: string; text: string; level: number }[] = [];
    headings.forEach((el, idx) => {
      const text = (el.textContent || "").replace(/\s+/g, " ").trim();
      if (!text) return;
      if (!el.id) el.id = `doc-sec-${idx + 1}`;
      items.push({ id: el.id, text, level: Number(el.tagName.slice(1)) || 2 });
    });
    setToc(items.length >= 4 ? items : []);
  }, [rendered.html, showRaw]);

  useEffect(() => {
    const root = containerRef.current;
    if (!root || showRaw) return;
    const blocks = [...root.querySelectorAll<HTMLElement>(".math-block")];
    if (blocks.length === 0) return;

    const syncBlock = (el: HTMLElement) => {
      const overflow = el.scrollWidth > el.clientWidth + 2;
      if (overflow) {
        el.classList.add("is-scrollable");
        el.setAttribute("tabindex", "0");
        el.setAttribute("aria-label", "公式较宽，可横向滑动查看");
        if (el.scrollLeft + el.clientWidth >= el.scrollWidth - 2) {
          el.setAttribute("data-scroll-end", "1");
        } else {
          el.removeAttribute("data-scroll-end");
        }
      } else {
        el.classList.remove("is-scrollable");
        el.removeAttribute("data-scroll-end");
        el.removeAttribute("tabindex");
        el.removeAttribute("aria-label");
      }
    };

    const syncAll = () => blocks.forEach(syncBlock);
    let rafId = 0;
    const scheduleSync = () => {
      if (rafId) return;
      rafId = window.requestAnimationFrame(() => {
        rafId = 0;
        syncAll();
      });
    };
    scheduleSync();
    const handlers = blocks.map(el => {
      const onScroll = () => syncBlock(el);
      el.addEventListener("scroll", onScroll, { passive: true });
      return [el, onScroll] as const;
    });
    const ro = typeof ResizeObserver !== "undefined" ? new ResizeObserver(scheduleSync) : null;
    if (ro) {
      ro.observe(root);
      blocks.forEach(el => ro.observe(el));
    }
    return () => {
      if (rafId) window.cancelAnimationFrame(rafId);
      ro?.disconnect();
      handlers.forEach(([el, fn]) => el.removeEventListener("scroll", fn));
    };
  }, [rendered.html, showRaw]);

  const followLink = (event: MouseEvent<HTMLDivElement>) => {
    const target = event.target instanceof Element ? event.target.closest("a") : null;
    if (!target) return;
    const href = target.getAttribute("href");
    if (!href) return;
    event.preventDefault();
    if (href.startsWith("#")) {
      const id = href.slice(1);
      if (id.length > 0) {
        containerRef.current?.querySelector(`#${CSS.escape(id)}`)?.scrollIntoView({ block: "center", behavior: "smooth" });
      }
      return;
    }
    const local = resolveDocumentLink(href, currentPath);
    if (local && onNavigate) {
      onNavigate(local.path, local.line);
      return;
    }
    const safe = safeNavigationUrl(href);
    if (safe && /^(https?:|mailto:)/i.test(safe)) {
      window.open(safe, "_blank", "noopener,noreferrer");
    }
  };

  return (
    <>
      {showTexNote && renderKind === "tex" && (
        <div className="doc-message doc-preview-note" style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8, flexWrap: "wrap" }}>
          <span>数学笔记预览 · 已渲染 {rendered.mathCount} 处公式</span>
          {rawContent != null && (
            <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => setShowRaw(v => !v)}>
              {showRaw ? "返回渲染预览" : "查看原始 .tex"}
            </button>
          )}
        </div>
      )}
      {showRaw && rawContent != null ? (
        <CodeViewer content={rawContent} path={currentPath} language="tex" wrapLines={wrapRaw} />
      ) : (
        <>
          {rendered.warnings.length > 0 && (
            <details className="doc-message doc-preview-warnings">
              <summary>{rendered.warnings.length} 项预览提示</summary>
              <ul>
                {rendered.warnings.map((warning) => (
                  <li key={warning}>{warning}</li>
                ))}
              </ul>
            </details>
          )}
          {toc.length >= 4 && (
            <details className="doc-toc">
              <summary className="doc-toc-summary">文档目录 ({toc.length})</summary>
              <nav className="doc-toc-list" aria-label="文档目录">
                {toc.map(h => (
                  <button
                    key={h.id}
                    type="button"
                    className={`doc-toc-item lvl-${h.level}`}
                    onClick={() => {
                      containerRef.current?.querySelector(`#${CSS.escape(h.id)}`)?.scrollIntoView({ behavior: "smooth", block: "start" });
                    }}
                  >
                    {h.text}
                  </button>
                ))}
              </nav>
            </details>
          )}
          <div
            className={`doc-content${className ? ` ${className}` : ""}`}
            ref={containerRef}
            onClick={followLink}
          >
            <div className="rendered-document" dangerouslySetInnerHTML={{ __html: rendered.html }} />
          </div>
        </>
      )}
    </>
  );
}
