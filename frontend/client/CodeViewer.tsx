import { useEffect, useMemo, useRef } from "react";
import { detectCodeLanguage, tokenizeCodeLines, type CodeLanguage } from "./highlight";

export function CodeViewer({
  content,
  path,
  language,
  targetLine,
  wrapLines = false,
  ariaLabel,
  className = "",
}: {
  content: string;
  path?: string;
  language?: CodeLanguage;
  targetLine?: number;
  wrapLines?: boolean;
  ariaLabel?: string;
  className?: string;
}) {
  const resolvedLanguage = language ?? detectCodeLanguage(path);
  const tokenizedLines = useMemo(() => tokenizeCodeLines(content, resolvedLanguage), [content, resolvedLanguage]);
  const highlightRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (targetLine && highlightRef.current) {
      highlightRef.current.scrollIntoView({ block: "center", behavior: "smooth" });
    }
  }, [targetLine, content]);

  return (
    <div
      className={`vl-code-viewer${wrapLines ? " is-wrapped" : ""}${className ? ` ${className}` : ""}`}
      role="region"
      aria-label={ariaLabel}
      data-lang={resolvedLanguage}
    >
      {tokenizedLines.map((tokens, idx) => {
        const lineNo = idx + 1;
        const isTarget = targetLine === lineNo;
        return (
          <div
            className={`vl-code-line${isTarget ? " highlight" : ""}`}
            key={idx}
            ref={isTarget ? highlightRef : undefined}
          >
            <span className="vl-code-ln">{lineNo}</span>
            <span className="vl-code-text">
              {tokens.length === 0
                ? " "
                : tokens.map((tok, ti) =>
                  tok.kind === "plain"
                    ? tok.text
                    : <span key={ti} className={`hl-${tok.kind}`}>{tok.text}</span>,
                )}
            </span>
          </div>
        );
      })}
    </div>
  );
}

export function FileImportButton({
  accept,
  label = "导入文件",
  onText,
}: {
  accept?: string;
  label?: string;
  onText: (text: string) => void;
}) {
  const inputRef = useRef<HTMLInputElement | null>(null);
  return (
    <>
      <button type="button" className="vlm-btn" onClick={() => inputRef.current?.click()}>
        {label}
      </button>
      <input
        ref={inputRef}
        type="file"
        accept={accept}
        style={{ display: "none" }}
        onChange={async e => {
          const f = e.target.files?.[0];
          if (f) {
            onText(await f.text());
            e.target.value = "";
          }
        }}
      />
    </>
  );
}
