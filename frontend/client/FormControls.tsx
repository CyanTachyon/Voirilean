import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState, type CSSProperties, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { Check, ChevronDown, Search, X } from "lucide-react";
import { acquireBodyScrollLock } from "./browser";

export type VlSelectOption<T extends string = string> = {
  value: T;
  label: string;
  disabled?: boolean;
  dotColor?: string;
};

const MOBILE_SELECT_QUERY = "(max-width: 640px)";

function readIsMobileViewport(): boolean {
  return window.matchMedia(MOBILE_SELECT_QUERY).matches;
}

export function VlSelect<T extends string = string>({
  value,
  options,
  onChange,
  ariaLabel,
  placeholder,
  disabled = false,
  size = "md",
  className = "",
}: {
  value: T;
  options: VlSelectOption<T>[];
  onChange: (value: T) => void;
  ariaLabel?: string;
  placeholder?: string;
  disabled?: boolean;
  size?: "sm" | "md";
  className?: string;
}) {
  const [open, setOpen] = useState(false);
  const [activeIndex, setActiveIndex] = useState(-1);
  const [isMobile, setIsMobile] = useState(readIsMobileViewport);
  const [popoverStyle, setPopoverStyle] = useState<CSSProperties | null>(null);
  const [placement, setPlacement] = useState<"bottom" | "top">("bottom");

  const triggerRef = useRef<HTMLButtonElement>(null);
  const menuRef = useRef<HTMLDivElement>(null);
  const listRef = useRef<HTMLDivElement>(null);
  const listboxId = useId();

  const selectedIndex = options.findIndex(o => o.value === value);
  const selectedOption = selectedIndex >= 0 ? options[selectedIndex] : undefined;

  const findFirstEnabled = useCallback((): number => {
    return options.findIndex(o => !o.disabled);
  }, [options]);

  const findLastEnabled = useCallback((): number => {
    for (let i = options.length - 1; i >= 0; i -= 1) {
      if (!options[i].disabled) return i;
    }
    return -1;
  }, [options]);

  const findNextEnabled = useCallback((start: number, delta: 1 | -1): number => {
    const len = options.length;
    if (len === 0) return -1;
    let idx = start;
    for (let step = 0; step < len; step += 1) {
      idx = idx < 0
        ? (delta === 1 ? 0 : len - 1)
        : (idx + delta + len) % len;
      if (!options[idx].disabled) return idx;
    }
    return -1;
  }, [options]);

  const openMenu = useCallback(() => {
    if (disabled) return;
    const initial = selectedIndex >= 0 && !options[selectedIndex]?.disabled
      ? selectedIndex
      : findFirstEnabled();
    setActiveIndex(initial);
    setOpen(true);
  }, [disabled, selectedIndex, options, findFirstEnabled]);

  const closeMenu = useCallback((restoreFocus = false) => {
    setOpen(false);
    if (restoreFocus) {
      triggerRef.current?.focus();
    }
  }, []);

  const selectOption = useCallback((opt: VlSelectOption<T>) => {
    if (opt.disabled) return;
    if (opt.value !== value) {
      onChange(opt.value);
    }
    closeMenu(true);
  }, [value, onChange, closeMenu]);

  // Track mobile breakpoint (<= 640px)
  useEffect(() => {
    const mq = window.matchMedia(MOBILE_SELECT_QUERY);
    const sync = () => setIsMobile(mq.matches);
    sync();
    mq.addEventListener("change", sync);
    return () => mq.removeEventListener("change", sync);
  }, []);

  // Auto-close if disabled flips true while open
  useEffect(() => {
    if (disabled && open) setOpen(false);
  }, [disabled, open]);

  // Lock body scroll while mobile bottom-sheet picker is open
  useEffect(() => {
    if (!open || !isMobile) return;
    return acquireBodyScrollLock();
  }, [open, isMobile]);

  // Compute desktop popover viewport coordinates & flip direction
  const updatePopoverPosition = useCallback(() => {
    const trigger = triggerRef.current;
    if (!trigger) return;
    const rect = trigger.getBoundingClientRect();
    const vw = window.innerWidth;
    const vh = window.innerHeight;
    const margin = 8;
    const gap = 6;

    const spaceBelow = vh - rect.bottom - gap - margin;
    const spaceAbove = rect.top - gap - margin;
    const openAbove = spaceBelow < 180 && spaceAbove > spaceBelow;
    const availSpace = Math.max(120, Math.floor(openAbove ? spaceAbove : spaceBelow));
    const maxHeight = Math.min(304, availSpace);

    const maxAllowedWidth = Math.max(160, Math.min(360, vw - margin * 2));
    const desiredMinWidth = Math.min(Math.max(Math.ceil(rect.width), 160), maxAllowedWidth);
    const preferRight = rect.left + Math.max(rect.width, 220) > vw - margin && rect.right > vw / 2;

    const style: CSSProperties = {
      position: "fixed",
      minWidth: `${desiredMinWidth}px`,
      maxHeight: `${maxHeight}px`,
    };

    if (preferRight) {
      const rightOffset = Math.max(margin, Math.round(vw - rect.right));
      style.right = `${rightOffset}px`;
      style.maxWidth = `${Math.max(desiredMinWidth, Math.min(360, vw - rightOffset - margin))}px`;
    } else {
      const leftOffset = Math.max(margin, Math.min(Math.round(rect.left), vw - desiredMinWidth - margin));
      style.left = `${leftOffset}px`;
      style.maxWidth = `${Math.max(desiredMinWidth, Math.min(360, vw - leftOffset - margin))}px`;
    }

    if (openAbove) {
      style.bottom = `${Math.max(margin, Math.round(vh - rect.top + gap))}px`;
    } else {
      style.top = `${Math.max(margin, Math.round(rect.bottom + gap))}px`;
    }

    setPlacement(openAbove ? "top" : "bottom");
    setPopoverStyle(style);
  }, []);

  useLayoutEffect(() => {
    if (!open || isMobile) {
      setPopoverStyle(null);
      return;
    }
    updatePopoverPosition();

    const onResize = () => updatePopoverPosition();
    const onScroll = (event: Event) => {
      const target = event.target;
      if (target instanceof Node && menuRef.current?.contains(target)) return;
      const trigger = triggerRef.current;
      if (!trigger) {
        setOpen(false);
        return;
      }
      const rect = trigger.getBoundingClientRect();
      if (rect.bottom < 0 || rect.top > window.innerHeight || rect.right < 0 || rect.left > window.innerWidth) {
        setOpen(false);
        return;
      }
      updatePopoverPosition();
    };

    window.addEventListener("resize", onResize);
    window.addEventListener("scroll", onScroll, true);
    return () => {
      window.removeEventListener("resize", onResize);
      window.removeEventListener("scroll", onScroll, true);
    };
  }, [open, isMobile, updatePopoverPosition]);

  // Outside pointerdown dismissal for desktop popover
  useEffect(() => {
    if (!open || isMobile) return;
    const onPointerDown = (event: PointerEvent) => {
      const target = event.target;
      if (!(target instanceof Node)) return;
      if (triggerRef.current?.contains(target)) return;
      if (menuRef.current?.contains(target)) return;
      setOpen(false);
    };
    window.addEventListener("pointerdown", onPointerDown, true);
    return () => window.removeEventListener("pointerdown", onPointerDown, true);
  }, [open, isMobile]);

  // Capture-phase keyboard handling while open so Escape closes only the dropdown (not enclosing Modal/Inspector)
  useEffect(() => {
    if (!open) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.preventDefault();
        event.stopPropagation();
        event.stopImmediatePropagation();
        closeMenu(true);
        return;
      }
      if (event.key === "ArrowDown") {
        event.preventDefault();
        event.stopPropagation();
        setActiveIndex(prev => findNextEnabled(prev, 1));
        return;
      }
      if (event.key === "ArrowUp") {
        event.preventDefault();
        event.stopPropagation();
        setActiveIndex(prev => findNextEnabled(prev, -1));
        return;
      }
      if (event.key === "Home") {
        event.preventDefault();
        event.stopPropagation();
        setActiveIndex(findFirstEnabled());
        return;
      }
      if (event.key === "End") {
        event.preventDefault();
        event.stopPropagation();
        setActiveIndex(findLastEnabled());
        return;
      }
      if (event.key === "Enter" || event.key === " ") {
        event.preventDefault();
        event.stopPropagation();
        const opt = activeIndex >= 0 ? options[activeIndex] : undefined;
        if (opt && !opt.disabled) {
          selectOption(opt);
        }
        return;
      }
      if (event.key === "Tab") {
        setOpen(false);
      }
    };
    window.addEventListener("keydown", onKeyDown, true);
    return () => window.removeEventListener("keydown", onKeyDown, true);
  }, [open, activeIndex, options, closeMenu, findNextEnabled, findFirstEnabled, findLastEnabled, selectOption]);

  // Keep active option visible inside scrollable list without affecting ancestor/window scroll
  useEffect(() => {
    if (!open || activeIndex < 0) return;
    const list = listRef.current;
    const item = list?.querySelector<HTMLElement>(`[data-opt-idx="${activeIndex}"]`);
    if (!list || !item) return;
    const listRect = list.getBoundingClientRect();
    const itemRect = item.getBoundingClientRect();
    if (itemRect.top < listRect.top) {
      list.scrollTop -= listRect.top - itemRect.top;
    } else if (itemRect.bottom > listRect.bottom) {
      list.scrollTop += itemRect.bottom - listRect.bottom;
    }
  }, [open, activeIndex]);

  const sheetTitle = ariaLabel || placeholder || "请选择";

  const optionItems = options.map((opt, idx) => {
    const isSelected = opt.value === value;
    const isActive = idx === activeIndex;
    return (
      <button
        key={`${idx}:${opt.value}`}
        id={`${listboxId}-opt-${idx}`}
        type="button"
        role="option"
        aria-selected={isSelected}
        aria-disabled={opt.disabled || undefined}
        disabled={opt.disabled}
        data-opt-idx={idx}
        className={`vl-select-option${isSelected ? " is-selected" : ""}${isActive ? " is-active" : ""}`}
        onMouseEnter={() => { if (!opt.disabled) setActiveIndex(idx); }}
        onClick={event => {
          event.preventDefault();
          event.stopPropagation();
          selectOption(opt);
        }}
      >
        {opt.dotColor && (
          <span className="vl-select-dot" style={{ background: opt.dotColor }} aria-hidden="true" />
        )}
        <span className="vl-select-opt-label">{opt.label}</span>
        {isSelected && <Check size={14} className="vl-select-check" aria-hidden="true" />}
      </button>
    );
  });

  const portalMenu = open
    ? createPortal(
      <div className="vl-select-portal">
        {isMobile ? (
          <div
            className="vl-select-sheet-backdrop"
            role="dialog"
            aria-modal="true"
            aria-label={sheetTitle}
            onClick={event => {
              if (event.target === event.currentTarget) {
                event.preventDefault();
                event.stopPropagation();
                closeMenu(true);
              }
            }}
          >
            <div ref={menuRef} className="vl-select-sheet">
              <div className="mobile-sheet-handle" aria-hidden="true" />
              <div className="vl-select-sheet-head">
                <h3>{sheetTitle}</h3>
                <button
                  type="button"
                  className="icon-button"
                  aria-label="关闭选项"
                  onClick={event => {
                    event.preventDefault();
                    event.stopPropagation();
                    closeMenu(true);
                  }}
                >
                  <X size={16} />
                </button>
              </div>
              <div
                ref={listRef}
                id={listboxId}
                role="listbox"
                aria-label={sheetTitle}
                className="vl-select-sheet-list"
              >
                {optionItems}
              </div>
            </div>
          </div>
        ) : (
          <div
            ref={menuRef}
            className={`vl-select-popover${placement === "top" ? " is-top" : ""}`}
            style={popoverStyle ?? { position: "fixed", top: 0, left: 0, visibility: "hidden", pointerEvents: "none" }}
          >
            <div
              ref={listRef}
              id={listboxId}
              role="listbox"
              aria-label={sheetTitle}
              className="vl-select-list"
            >
              {optionItems}
            </div>
          </div>
        )}
      </div>,
      document.body,
    )
    : null;

  return (
    <>
      <button
        ref={triggerRef}
        type="button"
        role="combobox"
        aria-label={ariaLabel}
        aria-haspopup="listbox"
        aria-expanded={open}
        aria-controls={open ? listboxId : undefined}
        aria-activedescendant={open && activeIndex >= 0 ? `${listboxId}-opt-${activeIndex}` : undefined}
        disabled={disabled}
        className={`vl-select vl-select-${size}${open ? " is-open" : ""}${className ? ` ${className}` : ""}`}
        onClick={event => {
          event.preventDefault();
          event.stopPropagation();
          if (open) {
            closeMenu(false);
          } else {
            openMenu();
          }
        }}
        onKeyDown={event => {
          if (open) return;
          if (event.key === "ArrowDown" || event.key === "ArrowUp") {
            event.preventDefault();
            openMenu();
          }
        }}
      >
        {selectedOption?.dotColor && (
          <span className="vl-select-dot" style={{ background: selectedOption.dotColor }} aria-hidden="true" />
        )}
        <span className={`vl-select-value${selectedOption ? "" : " is-placeholder"}`}>
          {selectedOption ? selectedOption.label : (placeholder || "")}
        </span>
        <ChevronDown size={size === "sm" ? 13 : 14} className="vl-select-chevron" aria-hidden="true" />
      </button>
      {portalMenu}
    </>
  );
}

export function VlCheckbox({
  checked,
  onChange,
  label,
  disabled = false,
  title,
  className = "",
}: {
  checked: boolean;
  onChange: (checked: boolean) => void;
  label?: ReactNode;
  disabled?: boolean;
  title?: string;
  className?: string;
}) {
  return (
    <label className={`vl-chk${disabled ? " is-disabled" : ""}${className ? ` ${className}` : ""}`} title={title}>
      <input
        type="checkbox"
        className="vl-chk-input"
        checked={checked}
        disabled={disabled}
        onChange={e => onChange(e.target.checked)}
      />
      <span className="vl-chk-box" aria-hidden="true">
        {checked && <Check size={12} strokeWidth={2.8} />}
      </span>
      {label != null && <span className="vl-chk-label">{label}</span>}
    </label>
  );
}

export interface SlidingTabItem<T extends string = string> {
  value: T;
  label: ReactNode;
  title?: string;
  disabled?: boolean;
}

export type SlidingTabsVariant = "domain" | "dock" | "dock-inline" | "seg" | "tabs" | "sm";

const VARIANT_CLASSES: Record<SlidingTabsVariant, string> = {
  domain: "vl-slide-domain",
  dock: "vl-slide-dock",
  "dock-inline": "vl-slide-dock-inline",
  seg: "vl-slide-seg",
  tabs: "vl-slide-tabs",
  sm: "vl-slide-sm",
};

/**
 * Dual-layer clip-path sliding segmented switcher (DeepSeek-style live color-inverting pill).
 * Layer 1 renders interactive base buttons; Layer 2 renders an exact inverted clone clipped by
 * `clip-path: inset(top right bottom left round 9999px)` so characters split cleanly mid-slide.
 */
export function SlidingTabs<T extends string = string>({
  value,
  items,
  onChange,
  variant = "seg",
  ariaLabel,
  role = "tablist",
  className = "",
}: {
  value: T;
  items: readonly SlidingTabItem<T>[];
  onChange: (value: T) => void;
  variant?: SlidingTabsVariant;
  ariaLabel?: string;
  role?: "tablist" | "group" | "navigation";
  className?: string;
}) {
  const trackRef = useRef<HTMLDivElement | null>(null);
  const btnMapRef = useRef<Map<string, HTMLButtonElement>>(new Map());
  const [animated, setAnimated] = useState(false);
  const [inset, setInset] = useState<{
    ready: boolean;
    top: number;
    right: number;
    bottom: number;
    left: number;
    overlayWidth: number | null;
  }>({ ready: false, top: 0, right: 0, bottom: 0, left: 0, overlayWidth: null });

  const itemsSig = items.map(i => i.value).join("|");

  const measure = useCallback(() => {
    const track = trackRef.current;
    const btn = btnMapRef.current.get(value);
    if (!track || !btn) {
      setInset(prev => (prev.ready ? { ...prev, ready: false } : prev));
      return;
    }
    const cw = track.clientWidth;
    const sw = track.scrollWidth;
    const tw = Math.max(cw, sw);
    const th = Math.max(track.clientHeight, track.scrollHeight);
    if (tw <= 0 || th <= 0) return;
    const left = btn.offsetLeft;
    const top = btn.offsetTop;
    const right = Math.max(0, tw - (left + btn.offsetWidth));
    const bottom = Math.max(0, th - (top + btn.offsetHeight));
    const overlayWidth = sw > cw + 1 ? sw : null;
    setInset(prev => {
      if (
        prev.ready &&
        Math.abs(prev.top - top) < 0.25 &&
        Math.abs(prev.right - right) < 0.25 &&
        Math.abs(prev.bottom - bottom) < 0.25 &&
        Math.abs(prev.left - left) < 0.25 &&
        prev.overlayWidth === overlayWidth
      ) {
        return prev;
      }
      return { ready: true, top, right, bottom, left, overlayWidth };
    });
  }, [value]);

  useLayoutEffect(() => {
    measure();
  }, [measure, items]);

  // Keep active tab visible when track overflows horizontally without scrolling the window
  useEffect(() => {
    const track = trackRef.current;
    const btn = btnMapRef.current.get(value);
    if (!track || !btn || track.scrollWidth <= track.clientWidth + 1) return;
    const btnLeft = btn.offsetLeft;
    const btnRight = btnLeft + btn.offsetWidth;
    const pad = 6;
    if (btnLeft - pad < track.scrollLeft) {
      track.scrollTo({ left: Math.max(0, btnLeft - pad), behavior: "smooth" });
    } else if (btnRight + pad > track.scrollLeft + track.clientWidth) {
      track.scrollTo({ left: Math.max(0, btnRight + pad - track.clientWidth), behavior: "smooth" });
    }
  }, [value, itemsSig]);

  useEffect(() => {
    if (!inset.ready) {
      setAnimated(false);
      return;
    }
    let raf2 = 0;
    const raf1 = window.requestAnimationFrame(() => {
      raf2 = window.requestAnimationFrame(() => setAnimated(true));
    });
    return () => {
      window.cancelAnimationFrame(raf1);
      if (raf2) window.cancelAnimationFrame(raf2);
    };
  }, [inset.ready]);

  useEffect(() => {
    const track = trackRef.current;
    if (!track) return;
    const ro = new ResizeObserver(() => measure());
    ro.observe(track);
    btnMapRef.current.forEach(el => ro.observe(el));
    const onResize = () => measure();
    const onScroll = () => measure();
    window.addEventListener("resize", onResize);
    track.addEventListener("scroll", onScroll, { passive: true });
    let cancelled = false;
    if ("fonts" in document) {
      void document.fonts.ready.then(() => {
        if (!cancelled) measure();
      });
    }
    return () => {
      cancelled = true;
      ro.disconnect();
      window.removeEventListener("resize", onResize);
      track.removeEventListener("scroll", onScroll);
    };
  }, [measure, itemsSig]);

  const clipPath = `inset(${inset.top.toFixed(2)}px ${inset.right.toFixed(2)}px ${inset.bottom.toFixed(2)}px ${inset.left.toFixed(2)}px round 9999px)`;

  return (
    <div
      ref={trackRef}
      className={`vl-slide-track ${VARIANT_CLASSES[variant]}${className ? ` ${className}` : ""}`}
      role={role}
      aria-label={ariaLabel}
    >
      {items.map(item => {
        const isActive = item.value === value;
        return (
          <button
            key={item.value}
            ref={el => {
              if (el) btnMapRef.current.set(item.value, el);
              else btnMapRef.current.delete(item.value);
            }}
            type="button"
            role={role === "tablist" ? "tab" : undefined}
            aria-selected={role === "tablist" ? isActive : undefined}
            title={item.title}
            disabled={item.disabled}
            className={`vl-slide-btn${isActive ? " is-active" : ""}`}
            onClick={() => onChange(item.value)}
          >
            {item.label}
          </button>
        );
      })}

      <div
        className={`vl-slide-overlay${animated ? " is-animated" : ""}`}
        aria-hidden="true"
        style={{
          clipPath,
          WebkitClipPath: clipPath,
          opacity: inset.ready ? 1 : 0,
          width: inset.overlayWidth != null ? `${inset.overlayWidth}px` : undefined,
        }}
      >
        {items.map(item => (
          <span
            key={item.value}
            className={`vl-slide-btn vl-slide-btn-inv${item.disabled ? " is-disabled" : ""}`}
          >
            {item.label}
          </span>
        ))}
      </div>
    </div>
  );
}

export function PaginationBar({
  page,
  totalPages,
  total,
  unit = "项",
  disabled = false,
  onPageChange,
  style,
}: {
  page: number;
  totalPages: number;
  total: number;
  unit?: string;
  disabled?: boolean;
  onPageChange: (nextPage: number) => void;
  style?: React.CSSProperties;
}) {
  return (
    <div className="leaderboard-pagination" style={style}>
      <button
        type="button"
        className="vl-btn sm"
        disabled={disabled || page <= 1}
        onClick={() => onPageChange(Math.max(1, page - 1))}
      >上一页</button>
      <span className="leaderboard-page-info">
        {page} / {totalPages} 页 · {total} {unit}
      </span>
      <button
        type="button"
        className="vl-btn sm"
        disabled={disabled || page >= totalPages}
        onClick={() => onPageChange(Math.min(totalPages, page + 1))}
      >下一页</button>
    </div>
  );
}

export function SearchInput({
  value,
  onChange,
  placeholder,
  ariaLabel,
  iconSize = 14,
  paddingLeft = 32,
  className = "",
  style,
}: {
  value: string;
  onChange: (value: string) => void;
  placeholder?: string;
  ariaLabel?: string;
  iconSize?: number;
  paddingLeft?: number;
  className?: string;
  style?: CSSProperties;
}) {
  return (
    <div className={`vl-search-wrap${className ? ` ${className}` : ""}`} style={style}>
      <Search size={iconSize} className="vl-search-icon" aria-hidden="true" />
      <input
        className="vl-input sm"
        style={{ width: "100%", paddingLeft }}
        value={value}
        aria-label={ariaLabel || placeholder}
        onChange={e => onChange(e.target.value)}
        placeholder={placeholder}
      />
    </div>
  );
}
