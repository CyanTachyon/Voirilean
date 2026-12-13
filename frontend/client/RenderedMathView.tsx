import { useMemo, useRef, type MouseEvent } from "react";
import DOMPurify from "dompurify";
import "katex/dist/katex.min.css";
import "./reader.css";
import {
  linkDeclarationCodes,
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
): RenderedMathDocument | null {
  return useMemo(() => {
    if (content == null || !renderKind) return null;
    try {
      const converted = renderKind === "tex" ? renderTex(content) : renderMarkdownMath(content);
      const clean = sanitizeReadingHtml(converted.html, DOMPurify);
      const html = declarationLinks.length > 0 && typeof globalThis.document !== "undefined"
        ? linkDeclarationCodes(clean, declarationLinks, globalThis.document)
        : clean;
      return { ...converted, html };
    } catch {
      return { html: "", warnings: ["预览转换失败，可切换到源码继续阅读。"], mathCount: 0 };
    }
  }, [content, renderKind, declarationLinks]);
}

export function RenderedMathView({
  rendered,
  renderKind,
  currentPath,
  className = "",
  showTexNote = true,
  onNavigate,
}: {
  rendered: RenderedMathDocument;
  renderKind: RenderableDocKind;
  currentPath: string;
  className?: string;
  showTexNote?: boolean;
  onNavigate?: (path: string, line?: number) => void;
}) {
  const containerRef = useRef<HTMLDivElement>(null);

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
        <p className="doc-message doc-preview-note">
          浏览器阅读视图 · 支持常用 TeX 结构与 KaTeX 公式（{rendered.mathCount} 个公式）；完整源码随时可查。
        </p>
      )}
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
      <div
        className={`doc-content${className ? ` ${className}` : ""}`}
        ref={containerRef}
        onClick={followLink}
      >
        <div className="rendered-document" dangerouslySetInnerHTML={{ __html: rendered.html }} />
      </div>
    </>
  );
}
