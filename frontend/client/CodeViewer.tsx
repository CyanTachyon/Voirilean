import { useEffect, useMemo, useRef, useState } from "react";
import { Check, Copy } from "lucide-react";
import { copyTextToClipboard } from "./browser";
import { detectCodeLanguage, tokenizeCodeLines, type CodeLanguage } from "./highlight";

export function CodeViewer({
  content,
  path,
  language,
  ariaLabel,
  className = "",
}: {
  content: string;
  path?: string;
  language?: CodeLanguage;
  ariaLabel?: string;
  className?: string;
}) {
  const resolvedLanguage = language ?? detectCodeLanguage(path);
  const tokenizedLines = useMemo(
    () => tokenizeCodeLines(content, resolvedLanguage),
    [content, resolvedLanguage],
  );

  return (
    <div
      className={`vl-code-viewer${className ? ` ${className}` : ""}`}
      role="region"
      aria-label={ariaLabel}
      data-lang={resolvedLanguage}
    >
      {tokenizedLines.map((tokens, idx) => (
        <div className="vl-code-line" key={idx}>
          <span className="vl-code-ln">{idx + 1}</span>
          <span className="vl-code-text">
            {tokens.length === 0
              ? " "
              : tokens.map((tok, ti) =>
                tok.kind === "plain"
                  ? <span key={ti}>{tok.text}</span>
                  : <span key={ti} className={`hl-${tok.kind}`}>{tok.text}</span>,
              )}
          </span>
        </div>
      ))}
    </div>
  );
}

export function CopyButton({
  text,
  label = "复制",
  copiedLabel = "已复制",
  className = "vl-btn",
  iconSize = 13,
  showIcon = true,
  disabled = false,
  onError,
  onCopied,
}: {
  text: string;
  label?: string;
  copiedLabel?: string;
  className?: string;
  iconSize?: number;
  showIcon?: boolean;
  disabled?: boolean;
  onError?: (msg: string) => void;
  onCopied?: () => void;
}) {
  const [copied, setCopied] = useState(false);
  const timerRef = useRef<number | null>(null);

  useEffect(() => () => {
    if (timerRef.current != null) window.clearTimeout(timerRef.current);
  }, []);

  const handleClick = async () => {
    if (disabled) return;
    const ok = await copyTextToClipboard(text);
    if (ok) {
      setCopied(true);
      onCopied?.();
      if (timerRef.current != null) window.clearTimeout(timerRef.current);
      timerRef.current = window.setTimeout(() => setCopied(false), 1800);
    } else {
      onError?.("浏览器未允许剪贴板复制，请手动复制或下载。");
    }
  };
  return (
    <button type="button" className={className} disabled={disabled} onClick={() => void handleClick()} title={label}>
      {showIcon && (copied ? <Check size={iconSize} /> : <Copy size={iconSize} />)} {copied ? copiedLabel : label}
    </button>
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
  return (
    <label className="vl-btn" style={{ cursor: "pointer" }}>
      {label}
      <input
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
    </label>
  );
}
