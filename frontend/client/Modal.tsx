import { useEffect, type ReactNode } from "react";
import { X } from "lucide-react";
import { acquireBodyScrollLock } from "./browser";

export function Modal({
  open,
  title,
  ariaLabel,
  wide = false,
  onClose,
  children,
}: {
  open: boolean;
  title: string;
  ariaLabel?: string;
  wide?: boolean;
  onClose: () => void;
  children: ReactNode;
}) {
  useEffect(() => {
    if (!open) return;
    const releaseScroll = acquireBodyScrollLock();
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKeyDown);
    return () => {
      releaseScroll();
      window.removeEventListener("keydown", onKeyDown);
    };
  }, [open, onClose]);

  if (!open) return null;

  return (
    <div
      className="vl-modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label={ariaLabel || title}
      onClick={e => { if (e.target === e.currentTarget) onClose(); }}
    >
      <div className={`vl-modal${wide ? " vl-modal-wide" : ""}`}>
        <div className="vl-modal-head">
          <h3>{title}</h3>
          <button type="button" className="icon-button" onClick={onClose} aria-label="关闭"><X size={16} /></button>
        </div>
        <div className="vl-modal-scroll">
          {children}
        </div>
      </div>
    </div>
  );
}
