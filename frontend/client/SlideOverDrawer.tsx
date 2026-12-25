import { useState, type ReactNode } from "react";
import { Maximize2, Minimize2, X } from "lucide-react";
import { useBackdropDismiss, useDialogEscapeAndScrollLock } from "./hooks";

export function SlideOverDrawer({
  open,
  ariaLabel,
  panelClassName = "",
  maximizeTitle,
  restoreTitle,
  closeLabel = "关闭侧栏",
  onClose,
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
  onClose: () => void;
  headerLeft: ReactNode;
  headerActions?: ReactNode;
  headerExtra?: ReactNode;
  children: ReactNode;
}) {
  const [maximized, setMaximized] = useState(false);
  useDialogEscapeAndScrollLock(open, onClose);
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
            {headerLeft}
            <div style={{ display: "flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
              {headerActions}
              <button
                type="button"
                className="icon-button dossier-max-btn"
                onClick={() => setMaximized(v => !v)}
                title={maximized ? (restoreTitle || "还原侧栏宽度") : (maximizeTitle || "全屏展开")}
                aria-label={maximized ? (restoreTitle || "还原") : (maximizeTitle || "全屏")}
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
