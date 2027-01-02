import type { ReactNode } from "react";
import { createPortal } from "react-dom";
import { X } from "lucide-react";
import { useBackdropDismiss, useDialogEscapeAndScrollLock } from "./hooks";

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
  footer,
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
  footer?: ReactNode;
  onClose: () => void;
  children: ReactNode;
}) {
  useDialogEscapeAndScrollLock(open, onClose, captureEscape);
  const backdropProps = useBackdropDismiss(onClose);
  if (!open) return null;

  return createPortal(
    <div
      className={`vl-modal-backdrop${backdropClassName ? ` ${backdropClassName}` : ""}`}
      role="dialog"
      aria-modal="true"
      aria-label={ariaLabel || title}
      {...backdropProps}
    >
      <div className={`vl-modal${wide ? " vl-modal-wide" : ""}${modalClassName ? ` ${modalClassName}` : ""}`}>
        <div className="vl-modal-head">
          <h3>{title}</h3>
          <button type="button" className="vlm-btn vlm-btn-icon vlm-btn-ghost vl-modal-close" onClick={onClose} aria-label={closeLabel}><X size={16} /></button>
        </div>
        {noScrollWrapper ? children : <div className="vl-modal-scroll">{children}</div>}
        {footer && <div className="vl-modal-foot">{footer}</div>}
      </div>
    </div>,
    document.body,
  );
}
