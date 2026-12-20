export async function copyTextToClipboard(text: string): Promise<boolean> {
  if (typeof navigator !== "undefined" && navigator.clipboard && window.isSecureContext) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {
      // Fall back to execCommand below for restricted clipboard contexts.
    }
  }
  const textarea = document.createElement("textarea");
  textarea.value = text;
  textarea.setAttribute("readonly", "");
  textarea.style.position = "fixed";
  textarea.style.top = "0";
  textarea.style.left = "0";
  textarea.style.opacity = "0";
  textarea.style.pointerEvents = "none";
  document.body.appendChild(textarea);
  try {
    textarea.focus({ preventScroll: true });
    textarea.select();
    textarea.setSelectionRange(0, text.length);
    return document.execCommand("copy");
  } catch {
    return false;
  } finally {
    document.body.removeChild(textarea);
  }
}

export function triggerBlobDownload(blob: Blob, filename: string): void {
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
}

let bodyScrollLockCount = 0;
let prevHtmlOverflow = "";
let prevBodyOverflow = "";
let prevHtmlPaddingRight = "";

export function acquireBodyScrollLock(): () => void {
  if (typeof document === "undefined") return () => {};
  if (bodyScrollLockCount === 0) {
    const docEl = document.documentElement;
    const sbWidth =
      typeof window !== "undefined"
        ? Math.max(0, window.innerWidth - docEl.clientWidth)
        : 0;
    prevHtmlOverflow = docEl.style.overflow;
    prevBodyOverflow = document.body.style.overflow;
    prevHtmlPaddingRight = docEl.style.paddingRight;
    docEl.style.overflow = "hidden";
    document.body.style.overflow = "hidden";
    if (sbWidth > 0) {
      docEl.style.paddingRight = prevHtmlPaddingRight
        ? `calc(${prevHtmlPaddingRight} + ${sbWidth}px)`
        : `${sbWidth}px`;
      docEl.style.setProperty("--vl-scroll-lock-pad", `${sbWidth}px`);
    } else {
      docEl.style.setProperty("--vl-scroll-lock-pad", "0px");
    }
  }
  bodyScrollLockCount += 1;
  let released = false;
  return () => {
    if (released) return;
    released = true;
    bodyScrollLockCount = Math.max(0, bodyScrollLockCount - 1);
    if (bodyScrollLockCount === 0) {
      const docEl = document.documentElement;
      docEl.style.overflow = prevHtmlOverflow;
      document.body.style.overflow = prevBodyOverflow;
      docEl.style.paddingRight = prevHtmlPaddingRight;
      docEl.style.removeProperty("--vl-scroll-lock-pad");
    }
  };
}
