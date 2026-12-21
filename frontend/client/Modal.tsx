import { useEffect, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { X } from "lucide-react";
import { acquireBodyScrollLock } from "./browser";

export function Modal({
  open,
  title,
  ariaLabel,
  wide = false,
  captureEscape = false,
  backdropClassName = "",
  modalClassName = "",
  closeLabel = "关闭",
  noScrollWrapper = false,
  onClose,
  children,
}: {
  open: boolean;
  title: string;
  ariaLabel?: string;
  wide?: boolean;
  captureEscape?: boolean;
  backdropClassName?: string;
  modalClassName?: string;
  closeLabel?: string;
  noScrollWrapper?: boolean;
  onClose: () => void;
  children: ReactNode;
}) {
  useEffect(() => {
    if (!open) return;
    const releaseScroll = acquireBodyScrollLock();
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      if (captureEscape) {
        e.preventDefault();
        e.stopPropagation();
        e.stopImmediatePropagation();
      }
      onClose();
    };
    window.addEventListener("keydown", onKeyDown, captureEscape);
    return () => {
      releaseScroll();
      window.removeEventListener("keydown", onKeyDown, captureEscape);
    };
  }, [open, onClose, captureEscape]);

  if (!open) return null;

  return createPortal(
    <div
      className={`vl-modal-backdrop${backdropClassName ? ` ${backdropClassName}` : ""}`}
      role="dialog"
      aria-modal="true"
      aria-label={ariaLabel || title}
      onClick={e => { if (e.target === e.currentTarget) onClose(); }}
    >
      <div className={`vl-modal${wide ? " vl-modal-wide" : ""}${modalClassName ? ` ${modalClassName}` : ""}`}>
        <div className="vl-modal-head">
          <h3>{title}</h3>
          <button type="button" className="icon-button" onClick={onClose} aria-label={closeLabel}><X size={16} /></button>
        </div>
        {noScrollWrapper ? children : <div className="vl-modal-scroll">{children}</div>}
      </div>
    </div>,
    document.body,
  );
}
