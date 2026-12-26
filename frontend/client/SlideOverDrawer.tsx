import { useState, type ReactNode } from "react";
import { Maximize2, Minimize2, X } from "lucide-react";
import { useBackdropDismiss, useDialogEscapeAndScrollLock } from "./hooks";

export function SlideOverDrawer({
  open,
  ariaLabel,
  panelClassName = "",
  maximizeTitle = "全屏展开",
  restoreTitle = "还原宽度",
  closeLabel = "关闭面板",
  maximized: controlledMaximized,
  onToggleMaximized,
  onClose,
  onEscape,
  headerLeft,
  headerActions,
  headerExtra,
  children,
}: {
  open: boolean;
  ariaLabel: string;
  panelClassName?: string;
  maximizeTitle?: string;
  restoreTitle?: string;
  closeLabel?: string;
  maximized?: boolean;
  onToggleMaximized?: () => void;
  onClose: () => void;
  onEscape?: () => void;
  headerLeft: ReactNode;
  headerActions?: ReactNode;
  headerExtra?: ReactNode;
  children: ReactNode;
}) {
  const [internalMaximized, setInternalMaximized] = useState(false);
  const maximized = controlledMaximized ?? internalMaximized;
  const toggleMaximized = onToggleMaximized ?? (() => setInternalMaximized(v => !v));
  useDialogEscapeAndScrollLock(open, onEscape || onClose);
  const backdropProps = useBackdropDismiss(onClose);
  if (!open) return null;

  return (
    <div
      className="dossier-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label={ariaLabel}
      {...backdropProps}
    >
      <aside className={`dossier-panel${panelClassName ? ` ${panelClassName}` : ""}${maximized ? " maximized" : ""}`}>
        <header className="dossier-head">
          <div className="dossier-head-top">
            <div className="dossier-head-left">{headerLeft}</div>
            {headerActions && <div className="dossier-head-actions">{headerActions}</div>}
            <div className="dossier-win-btns">
              <button
                type="button"
                className="icon-button dossier-max-btn"
                onClick={toggleMaximized}
                title={maximized ? restoreTitle : maximizeTitle}
                aria-label={maximized ? restoreTitle : maximizeTitle}
              >
                {maximized ? <Minimize2 size={15} /> : <Maximize2 size={15} />}
              </button>
              <button type="button" className="icon-button" onClick={onClose} title={`${closeLabel} (Esc)`} aria-label={closeLabel}>
                <X size={16} />
              </button>
            </div>
          </div>
          {headerExtra}
        </header>
        {children}
      </aside>
    </div>
  );
}
