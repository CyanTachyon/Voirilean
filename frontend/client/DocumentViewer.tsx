import { useEffect, useMemo, useRef, useState } from "react";
import type { DeclarationLink } from "./math";
import type { ProjectDocument } from "./schema";
import { apiFetchWithHeaders } from "./api";
import { CopyButton } from "./CodeViewer";
import { detectCodeLanguage, tokenizeCodeLines } from "./highlight";
import { detectRenderableDocKind, RenderedMathView, useRenderedMath } from "./RenderedMathView";

interface DocumentViewerProps {
  projectId?: string;
  path: string;
  line?: number;
  embedded?: boolean;
  onClose: () => void;
  onNavigate?: (path: string, line?: number) => void;
  declarationLinks?: DeclarationLink[];
}

/** All previews remain local. This component never invokes Lean, TeX, or the shell. */
export function DocumentViewer({ projectId, path, line, embedded = false, onClose, onNavigate, declarationLinks = [] }: DocumentViewerProps) {
  const [document, setDocument] = useState<ProjectDocument | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [mode, setMode] = useState<"preview" | "source">(line != null ? "source" : "preview");
  const [copyError, setCopyError] = useState<string | null>(null);
  const [refresh, setRefresh] = useState(0);
  const sourceRef = useRef<HTMLDivElement>(null);
  const etagRef = useRef<string | undefined>(undefined);
  const loadedKeyRef = useRef<string>("");

  useEffect(() => {
    setMode(line != null ? "source" : "preview");
  }, [projectId, path, line]);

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
        etagRef.current = res.headers.get("ETag") || undefined;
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

  const renderKind = useMemo(
    () => (document ? detectRenderableDocKind(document.path, document.kind) : null),
    [document],
  );
  const rendered = useRenderedMath(document?.content, renderKind, declarationLinks);
  const codeLanguage = useMemo(
    () => (document ? detectCodeLanguage(document.path, document.kind) : "plain"),
    [document],
  );
  const sourceVisible = mode === "source" || !rendered;
  const tokenizedLines = useMemo(
    () => (document && sourceVisible ? tokenizeCodeLines(document.content, codeLanguage) : []),
    [document, sourceVisible, codeLanguage],
  );

  const download = useMemo(() => {
    if (!document) return null;
    return URL.createObjectURL(new Blob([document.content], { type: "text/plain;charset=utf-8" }));
  }, [document]);

  useEffect(() => () => { if (download) URL.revokeObjectURL(download); }, [download]);

  const targetLine = line ?? undefined;
  useEffect(() => {
    if (!sourceVisible || !targetLine || !document) return;
    const target = sourceRef.current?.querySelector(`[data-source-line="${Number(targetLine)}"]`);
    target?.scrollIntoView({ block: "center", behavior: "instant" });
  }, [sourceVisible, targetLine, document?.path]);

  return (
    <section className="document-viewer" aria-label="项目文档阅读器">
      {!embedded && (
        <header className="doc-toolbar">
          <div className="doc-title">
            <span className="eyebrow">PROJECT DOCUMENT</span>
            <h3 title={path}>{path.split("/").at(-1)}</h3>
            <p title={path}>{path}{targetLine ? `:${targetLine}` : ""}</p>
          </div>
          <button type="button" className="icon-button" onClick={onClose} aria-label="关闭文档">×</button>
        </header>
      )}
      <div className="doc-tabs" role="tablist" aria-label="阅读模式">
        {rendered != null && (
          <button type="button" role="tab" aria-selected={mode === "preview"} onClick={() => setMode("preview")}>阅读预览</button>
        )}
        <button type="button" role="tab" aria-selected={rendered == null || mode === "source"} onClick={() => setMode("source")}>原文</button>
        <div className="doc-actions">
          <button type="button" onClick={() => setRefresh((value) => value + 1)} aria-label="重新读取文档">刷新</button>
          <CopyButton
            text={document?.content ?? ""}
            className=""
            showIcon={false}
            disabled={!document}
            onCopied={() => setCopyError(null)}
            onError={setCopyError}
          />
          {download && document && <a href={download} download={document.path.split("/").at(-1)}>下载</a>}
        </div>
      </div>
      {loading && <div className="doc-message" role="status">正在读取文档…</div>}
      {error && <div className="doc-message doc-error" role="alert">{error}</div>}
      {copyError && <div className="doc-message" role="status">{copyError}</div>}
      {document && (sourceVisible ? (
        <div className="doc-content doc-source-content" ref={sourceRef}>
          <pre className="lean-source" aria-label={`${codeLanguage} 原文`} data-lang={codeLanguage}>
            <code>
              {tokenizedLines.map((tokens, index) => (
                <span
                  key={index}
                  data-source-line={index + 1}
                  className={`source-line${index + 1 === targetLine ? " source-highlight" : ""}`}
                >
                  <span className="line-number" aria-hidden="true">{index + 1}</span>
                  <span className="line-text">
                    {tokens.length === 0
                      ? " "
                      : tokens.map((tok, ti) =>
                        tok.kind === "plain"
                          ? <span key={ti}>{tok.text}</span>
                          : <span key={ti} className={`hl-${tok.kind}`}>{tok.text}</span>,
                      )}
                  </span>
                  {"\n"}
                </span>
              ))}
            </code>
          </pre>
        </div>
      ) : (
        <RenderedMathView
          rendered={rendered!}
          renderKind={renderKind!}
          currentPath={document.path}
          onNavigate={onNavigate}
        />
      ))}
      {document && (
        <footer className="doc-footer">
          <span>{document.totalLines} 行{rendered && !sourceVisible ? ` · ${rendered.mathCount} 个公式` : ""}</span>
          <span>只读主线原文</span>
        </footer>
      )}
    </section>
  );
}
