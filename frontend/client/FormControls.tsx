import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState, type CSSProperties, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { Check, ChevronDown, ChevronLeft, ChevronRight, Copy, Maximize2, Minus, Plus, Search, X } from "lucide-react";
import { acquireBodyScrollLock, copyTextToClipboard } from "./browser";
import { sortAriaValue, sortGlyph, useBackdropDismiss, useMediaQuery, type SortDir } from "./hooks";

export type VlSelectOption<T extends string = string> = { value: T; label: string; disabled?: boolean; dotColor?: string; meta?: ReactNode; };

const MOBILE_SELECT_QUERY = "(max-width: 640px)";

function findEnabledOption<T extends string>(
  options: readonly VlSelectOption<T>[],
  start: number,
  delta: 1 | -1,
): number {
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
  searchable = false,
  searchPlaceholder = "搜索选项…",
}: {
  value: T;
  options: VlSelectOption<T>[];
  onChange: (value: T) => void;
  ariaLabel?: string;
  placeholder?: string;
  disabled?: boolean;
  size?: "sm" | "md";
  className?: string;
  searchable?: boolean;
  searchPlaceholder?: string;
}) {
  const [open, setOpen] = useState(false);
  const [searchQuery, setSearchQuery] = useState("");
  const [activeIndex, setActiveIndex] = useState(-1);
  const isMobile = useMediaQuery(MOBILE_SELECT_QUERY);
  const [popoverStyle, setPopoverStyle] = useState<CSSProperties | null>(null);
  const [placement, setPlacement] = useState<"bottom" | "top">("bottom");

  const triggerRef = useRef<HTMLButtonElement>(null);
  const menuRef = useRef<HTMLDivElement>(null);
  const listRef = useRef<HTMLDivElement>(null);
  const searchInputRef = useRef<HTMLInputElement>(null);
  const listboxId = useId();

  const normalizedQuery = searchable ? searchQuery.trim().toLowerCase() : "";
  const visibleOptions = normalizedQuery
    ? options.filter(o => o.label.toLowerCase().includes(normalizedQuery) || o.value.toLowerCase().includes(normalizedQuery))
    : options;

  const selectedIndex = options.findIndex(o => o.value === value);
  const selectedOption = selectedIndex >= 0 ? options[selectedIndex] : undefined;

  const openMenu = useCallback(() => {
    if (disabled) return;
    setSearchQuery("");
    const initial = selectedIndex >= 0 && !options[selectedIndex]?.disabled
      ? selectedIndex
      : findEnabledOption(options, -1, 1);
    setActiveIndex(initial);
    setOpen(true);
    if (searchable) {
      requestAnimationFrame(() => searchInputRef.current?.focus());
    }
  }, [disabled, selectedIndex, options, searchable]);

  const closeMenu = useCallback((restoreFocus = false) => {
    setOpen(false);
    setSearchQuery("");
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

    const capWidth = Math.min(Math.max(360, Math.ceil(rect.width)), vw - margin * 2);
    const maxAllowedWidth = Math.max(160, capWidth);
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
      style.maxWidth = `${Math.max(desiredMinWidth, Math.min(capWidth, vw - rightOffset - margin))}px`;
    } else {
      const leftOffset = Math.max(margin, Math.min(Math.round(rect.left), vw - desiredMinWidth - margin));
      style.left = `${leftOffset}px`;
      style.maxWidth = `${Math.max(desiredMinWidth, Math.min(capWidth, vw - leftOffset - margin))}px`;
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
      if (event.key === "Tab") { closeMenu(false); return; }
      const inSearch = searchable && event.target === searchInputRef.current;
      const handledKeys = inSearch
        ? ["Escape", "ArrowDown", "ArrowUp", "Enter"]
        : ["Escape", "ArrowDown", "ArrowUp", "Home", "End", "Enter", " "];
      if (!handledKeys.includes(event.key)) return;
      event.preventDefault();
      event.stopPropagation();
      if (event.key === "Escape") { event.stopImmediatePropagation(); closeMenu(true); }
      else if (event.key === "ArrowDown") setActiveIndex(prev => findEnabledOption(visibleOptions, prev, 1));
      else if (event.key === "ArrowUp") setActiveIndex(prev => findEnabledOption(visibleOptions, prev, -1));
      else if (event.key === "Home") setActiveIndex(findEnabledOption(visibleOptions, -1, 1));
      else if (event.key === "End") setActiveIndex(findEnabledOption(visibleOptions, -1, -1));
      else {
        const opt = activeIndex >= 0 ? visibleOptions[activeIndex] : visibleOptions.find(o => !o.disabled);
        if (opt && !opt.disabled) selectOption(opt);
      }
    };
    window.addEventListener("keydown", onKeyDown, true);
    return () => window.removeEventListener("keydown", onKeyDown, true);
  }, [open, activeIndex, visibleOptions, searchable, closeMenu, selectOption]);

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

  const optionItems = visibleOptions.map((opt, idx) => {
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
        <span className="vl-select-opt-label">
          {opt.dotColor && (
            <span className="vl-select-dot" style={{ background: opt.dotColor }} aria-hidden="true" />
          )}
          <span className="vl-select-text">{opt.label}</span>
          {opt.meta && <span className="vl-select-opt-meta">{opt.meta}</span>}
        </span>
        {isSelected && <Check size={14} className="vl-select-check" aria-hidden="true" />}
      </button>
    );
  });

  const searchBarEl = searchable ? (
    <div style={{ padding: "6px 6px 4px", borderBottom: "1px solid var(--border)" }}>
      <input
        ref={searchInputRef}
        type="search"
        value={searchQuery}
        onChange={e => { setSearchQuery(e.target.value); setActiveIndex(0); }}
        placeholder={searchPlaceholder}
        style={{ width: "100%", padding: "6px 9px", fontSize: 12.5, borderRadius: 7, border: "1px solid var(--border)", background: "var(--surface-2)", color: "var(--text-1)" }}
      />
    </div>
  ) : null;

  const listboxEl = (
    <>
      {searchBarEl}
      <div ref={listRef} id={listboxId} role="listbox" aria-label={sheetTitle} className={isMobile ? "vl-select-sheet-list" : "vl-select-list"}>
        {optionItems.length > 0 ? optionItems : (
          <div className="muted" style={{ padding: "10px 12px", fontSize: 12.5 }}>无匹配选项</div>
        )}
      </div>
    </>
  );

  const dismissFromEvent = (event: React.MouseEvent) => {
    event.preventDefault();
    event.stopPropagation();
    closeMenu(true);
  };
  const sheetBackdropProps = useBackdropDismiss(dismissFromEvent);

  const portalMenu = open
    ? createPortal(
      isMobile ? (
        <div className="vl-select-sheet-backdrop" role="dialog" aria-modal="true" aria-label={sheetTitle} {...sheetBackdropProps}>
          <div ref={menuRef} className="vl-select-sheet">
            <div className="mobile-sheet-handle" aria-hidden="true" />
            <div className="vl-select-sheet-head">
              <h3>{sheetTitle}</h3>
              <button type="button" className="icon-button" aria-label="关闭选项" onClick={dismissFromEvent}>
                <X size={16} />
              </button>
            </div>
            {listboxEl}
          </div>
        </div>
      ) : (
        <div
          ref={menuRef}
          className={`vl-select-popover${placement === "top" ? " is-top" : ""}`}
          style={popoverStyle ?? { position: "fixed", top: 0, left: 0, visibility: "hidden", pointerEvents: "none" }}
        >
          {listboxEl}
        </div>
      ),
      document.body,
    )
    : null;

  return (
    <>
      <button
        ref={triggerRef}
        type="button"
        role="combobox"
        aria-label={ariaLabel || placeholder || undefined}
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
        <span className={`vl-select-value${selectedOption ? "" : " is-placeholder"}`}>
          {selectedOption?.dotColor && (
            <span className="vl-select-dot" style={{ background: selectedOption.dotColor }} aria-hidden="true" />
          )}
          <span className="vl-select-text">{selectedOption ? selectedOption.label : (placeholder || "")}</span>
          {selectedOption?.meta && <span className="vl-select-opt-meta">{selectedOption.meta}</span>}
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
      <input type="checkbox" className="vl-chk-input" checked={checked} disabled={disabled} onChange={e => onChange(e.target.checked)} />
      <span className="vl-chk-box" aria-hidden="true">
        {checked && <Check size={12} strokeWidth={2.8} />}
      </span>
      {label != null && <span className="vl-chk-label">{label}</span>}
    </label>
  );
}

export interface SlidingTabItem<T extends string = string> { value: T; label: ReactNode; title?: string; disabled?: boolean; }

export type SlidingTabsVariant = "domain" | "rail" | "dock-inline" | "seg";

const VARIANT_CLASSES: Record<SlidingTabsVariant, string> = {
  domain: "vl-slide-domain",
  rail: "vl-slide-rail",
  "dock-inline": "vl-slide-dock-inline",
  seg: "vl-slide-seg",
};

/** Sliding segmented switcher with animated active indicator pill. */
export function SlidingTabs<T extends string = string>({
  value,
  items,
  onChange,
  variant = "seg",
  ariaLabel,
  role = "tablist",
  className = "",
}: {
  value: T | null;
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
    left: number;
    width: number;
    height: number;
  }>({ ready: false, top: 0, left: 0, width: 0, height: 0 });

  const itemsSig = items.map(i => i.value).join("|");

  const measure = useCallback(() => {
    const track = trackRef.current;
    const btn = value != null ? btnMapRef.current.get(value) : undefined;
    if (!track || !btn) {
      setInset(prev => (prev.ready ? { ...prev, ready: false } : prev));
      return;
    }
    const left = btn.offsetLeft;
    const top = btn.offsetTop;
    const width = btn.offsetWidth;
    const height = btn.offsetHeight;
    if (width <= 0 || height <= 0) return;
    setInset(prev => {
      if (
        prev.ready &&
        Math.abs(prev.top - top) < 0.25 &&
        Math.abs(prev.left - left) < 0.25 &&
        Math.abs(prev.width - width) < 0.25 &&
        Math.abs(prev.height - height) < 0.25
      ) {
        return prev;
      }
      return { ready: true, top, left, width, height };
    });
  }, [value]);

  useLayoutEffect(() => {
    measure();
    const raf = window.requestAnimationFrame(measure);
    return () => window.cancelAnimationFrame(raf);
  }, [measure, items]);

  // Keep active tab visible when track overflows horizontally without scrolling the window
  useEffect(() => {
    const track = trackRef.current;
    const btn = value != null ? btnMapRef.current.get(value) : undefined;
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
    const ro = new ResizeObserver(measure);
    ro.observe(track);
    btnMapRef.current.forEach(el => {
      try { ro.observe(el, { box: "border-box" }); } catch { ro.observe(el); }
    });
    window.addEventListener("resize", measure);
    track.addEventListener("scroll", measure, { passive: true });
    let cancelled = false;
    if ("fonts" in document) {
      void document.fonts.ready.then(() => {
        if (!cancelled) measure();
      });
    }
    return () => {
      cancelled = true;
      ro.disconnect();
      window.removeEventListener("resize", measure);
      track.removeEventListener("scroll", measure);
    };
  }, [measure, itemsSig]);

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
            aria-label={item.title || undefined}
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
          transform: `translate3d(${inset.left.toFixed(2)}px, ${inset.top.toFixed(2)}px, 0)`,
          width: `${inset.width.toFixed(2)}px`,
          height: `${inset.height.toFixed(2)}px`,
          opacity: inset.ready ? 1 : 0,
        }}
      />
    </div>
  );
}

function buildPageNumbers(page: number, totalPages: number): Array<number | "ellipsis"> {
  if (totalPages <= 7) return Array.from({ length: totalPages }, (_, i) => i + 1);
  const nums = new Set<number>([1, totalPages, page, page - 1, page + 1].filter(p => p >= 1 && p <= totalPages));
  if (page <= 3) { nums.add(2); nums.add(3); nums.add(4); }
  if (page >= totalPages - 2) { nums.add(totalPages - 1); nums.add(totalPages - 2); nums.add(totalPages - 3); }
  const sorted = [...nums].sort((a, b) => a - b);
  const out: Array<number | "ellipsis"> = [];
  for (let i = 0; i < sorted.length; i++) {
    if (i > 0 && sorted[i]! - sorted[i - 1]! > 1) out.push("ellipsis");
    out.push(sorted[i]!);
  }
  return out;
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
  const [jumpVal, setJumpVal] = useState("");
  const pageNums = totalPages > 1 ? buildPageNumbers(page, totalPages) : null;
  const submitJump = (e: React.FormEvent) => {
    e.preventDefault();
    const num = Number.parseInt(jumpVal.trim(), 10);
    if (Number.isFinite(num) && num >= 1 && num <= totalPages) {
      onPageChange(num);
      setJumpVal("");
    }
  };
  return (
    <div className="leaderboard-pagination" style={style}>
      <span className="leaderboard-page-info">
        <span className="vl-page-total">共 {total.toLocaleString()} {unit}</span>
        <span className="vl-page-compact-pos">{page.toLocaleString()} / {totalPages.toLocaleString()} 页 · 共 {total.toLocaleString()} {unit}</span>
      </span>
      <div className="vl-page-controls">
        <nav className="vl-page-nav" aria-label="分页导航">
          <button
            type="button"
            className="vl-page-step-btn"
            disabled={disabled || page <= 1}
            aria-label="上一页"
            title="上一页"
            onClick={() => onPageChange(Math.max(1, page - 1))}
          >
            <ChevronLeft size={14} aria-hidden="true" />
          </button>
          {pageNums && (
            <div className="vl-page-nums">
              {pageNums.map((item, idx) =>
                item === "ellipsis" ? (
                  <span key={`e-${idx}`} className="vl-page-ellipsis" aria-hidden="true">…</span>
                ) : (
                  <button
                    key={item}
                    type="button"
                    className={`vl-page-num-btn${item === page ? " active" : ""}`}
                    disabled={disabled}
                    aria-label={`第 ${item} 页`}
                    aria-current={item === page ? "page" : undefined}
                    onClick={() => onPageChange(item)}
                  >
                    {item}
                  </button>
                ),
              )}
            </div>
          )}
          <button
            type="button"
            className="vl-page-step-btn"
            disabled={disabled || page >= totalPages}
            aria-label="下一页"
            title="下一页"
            onClick={() => onPageChange(Math.min(totalPages, page + 1))}
          >
            <ChevronRight size={14} aria-hidden="true" />
          </button>
        </nav>
        {totalPages > 7 && (
          <>
            <span className="vl-page-sep" aria-hidden="true" />
            <form className="vl-page-jump" onSubmit={submitJump}>
              <input
                type="number"
                min={1}
                max={totalPages}
                disabled={disabled}
                className="vl-page-jump-input"
                value={jumpVal}
                onChange={e => setJumpVal(e.target.value)}
                placeholder="页码"
                aria-label={`跳转到指定页码 (1-${totalPages})`}
                title={`输入 1-${totalPages} 回车直达`}
              />
              <button type="submit" className="vl-page-jump-btn" disabled={disabled || !jumpVal.trim()} title="跳转到输入的页码">
                跳转
              </button>
            </form>
          </>
        )}
      </div>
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
      {value && (
        <button
          type="button"
          className="icon-button"
          style={{ position: "absolute", right: 4, width: 22, height: 22 }}
          onClick={() => onChange("")}
          aria-label="清空搜索"
        >
          <X size={12} />
        </button>
      )}
    </div>
  );
}

export function EmailCodeField({
  label = "邮箱验证码",
  value,
  onChange,
  sending,
  cooldownSeconds,
  onSend,
}: {
  label?: string;
  value: string;
  onChange: (value: string) => void;
  sending: boolean;
  cooldownSeconds: number;
  onSend: () => void;
}) {
  return (
    <label>
      <span>{label}</span>
      <div className="vl-code-row">
        <input required inputMode="numeric" maxLength={6} value={value} onChange={e => onChange(e.target.value)} placeholder="6 位数字验证码" />
        <button type="button" className="vlm-btn" disabled={sending || cooldownSeconds > 0} onClick={onSend}>
          {sending ? "发送中…" : cooldownSeconds > 0 ? `${cooldownSeconds}s 后重发` : "发送验证码"}
        </button>
      </div>
    </label>
  );
}

export function DagZoomControls({
  onZoomIn,
  onZoomOut,
  onFit,
  extra,
}: {
  onZoomIn: () => void;
  onZoomOut: () => void;
  onFit: () => void;
  extra?: ReactNode;
}) {
  return (
    <div className="vl-dag-controls vl-glass" onPointerDown={e => e.stopPropagation()}>
      {extra}
      <button type="button" className="icon-button" onClick={onZoomIn} title="放大" aria-label="放大"><Plus size={14} /></button>
      <button type="button" className="icon-button" onClick={onZoomOut} title="缩小" aria-label="缩小"><Minus size={14} /></button>
      <button type="button" className="icon-button" onClick={onFit} title="适应画布" aria-label="适应画布"><Maximize2 size={14} /></button>
    </div>
  );
}

export function SkeletonLines({
  widths,
  gap = 8,
  className,
  style,
  ariaLabel,
}: {
  widths: ReadonlyArray<number | string | readonly [number | string, number]>;
  gap?: number;
  className?: string;
  style?: CSSProperties;
  ariaLabel?: string;
}) {
  return (
    <div
      className={className}
      style={{ display: "flex", flexDirection: "column", gap, ...style }}
      role={ariaLabel ? "status" : undefined}
      aria-label={ariaLabel}
    >
      {widths.map((w, i) => {
        const [width, height] = Array.isArray(w) ? w : [w, undefined];
        return <span key={i} className="vl-inline-skel" style={height ? { width, height } : { width }} />;
      })}
    </div>
  );
}

export function TableSkeletonRows({ rows, widths }: { rows: number; widths: readonly (number | string)[] }) {
  return (
    <>
      {Array.from({ length: rows }, (_, r) => (
        <tr key={r}>
          {widths.map((width, c) => (
            <td key={c}><span className="vl-inline-skel" style={{ width }} /></td>
          ))}
        </tr>
      ))}
    </>
  );
}

export function isLongExpandableText(text: string, maxChars = 240, maxLines = 4): boolean {
  return text.length > maxChars || text.split("\n").length > maxLines;
}

export function ExpandableText({ text, className = "" }: { text: string; className?: string }) {
  const [expanded, setExpanded] = useState(false);
  const isLong = isLongExpandableText(text);
  return (
    <div className={className}>
      <p className={isLong && !expanded ? "vl-text-clamp-4" : undefined} style={{ margin: 0, whiteSpace: "pre-wrap", lineHeight: 1.6, overflowWrap: "anywhere" }}>
        {text}
      </p>
      {isLong && (
        <button type="button" className="vl-expand-btn" onClick={() => setExpanded(v => !v)}>
          {expanded ? "收起内容" : "展开全部"}
        </button>
      )}
    </div>
  );
}

export function SortTh<K extends string>({
  sort,
  col,
  label,
  defaultDir = "desc",
  glyphClassName,
  onToggle,
}: {
  sort: { key: K; dir: SortDir };
  col: K;
  label: string;
  defaultDir?: SortDir;
  glyphClassName?: string;
  onToggle: (col: K, defaultDir: SortDir) => void;
}) {
  const active = sort.key === col;
  return (
    <th aria-sort={sortAriaValue(active, sort.dir)}>
      <button
        type="button"
        className={`vlm-th-sort${active ? " is-active" : ""}`}
        onClick={() => onToggle(col, defaultDir)}
      >
        <span>{label}</span>
        <span className={glyphClassName}>{sortGlyph(active, sort.dir)}</span>
      </button>
    </th>
  );
}

export function SegmentedBar({
  segments,
  total,
  className,
  segmentClassName,
  title,
  ariaHidden,
}: {
  segments: readonly { key: string; value: number; color: string }[];
  total: number;
  className: string;
  segmentClassName?: string;
  title?: string;
  ariaHidden?: boolean;
}) {
  const denom = total > 0 ? total : segments.reduce((a, s) => a + s.value, 0);
  return (
    <span className={className} title={title} aria-hidden={ariaHidden ?? (title ? undefined : true)}>
      {denom > 0 && segments.map(s => (s.value > 0 ? (
        <span
          key={s.key}
          className={segmentClassName}
          style={{ width: `${(s.value / denom) * 100}%`, background: s.color }}
        />
      ) : null))}
    </span>
  );
}

export interface MetricPopoverRow { key?: string; label: string; value: ReactNode; swatch?: string; meta?: string; }

export function CopyButton({
  text,
  label = "复制",
  copiedLabel = "已复制",
  className = "vlm-btn",
  iconSize = 13,
  showIcon = true,
  iconOnly = false,
  icon,
  ariaLabel,
  disabled = false,
  onError,
}: {
  text: string;
  label?: string;
  copiedLabel?: string;
  className?: string;
  iconSize?: number;
  showIcon?: boolean;
  iconOnly?: boolean;
  icon?: ReactNode;
  ariaLabel?: string;
  disabled?: boolean;
  onError?: (msg: string) => void;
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
      if (timerRef.current != null) window.clearTimeout(timerRef.current);
      timerRef.current = window.setTimeout(() => setCopied(false), 1800);
    } else {
      onError?.("浏览器未允许剪贴板复制，请手动复制或下载。");
    }
  };
  const resolvedLabel = copied ? copiedLabel : label;
  const glyph = copied ? <Check size={iconSize} /> : (icon ?? <Copy size={iconSize} />);
  return (
    <button
      type="button"
      className={`${className}${copied ? " is-copied" : ""}`}
      disabled={disabled}
      onClick={() => void handleClick()}
      title={resolvedLabel}
      aria-label={ariaLabel ?? resolvedLabel}
    >
      {(showIcon || iconOnly) && glyph}
      {!iconOnly && <> {resolvedLabel}</>}
    </button>
  );
}

export function TabStrip<T extends string>({
  value,
  items,
  onChange,
  variant = "utabs",
  ariaLabel,
  className = "",
  tabClassName = "",
}: {
  value: T;
  items: readonly { value: T; label: ReactNode }[];
  onChange: (value: T) => void;
  variant?: "utabs" | "seg";
  ariaLabel: string;
  className?: string;
  tabClassName?: string;
}) {
  const base = variant === "seg" ? "vlm-seg" : "vlm-utabs";
  const btn = variant === "seg" ? "vlm-seg-btn" : "vlm-utab";
  return (
    <div className={`${base}${className ? ` ${className}` : ""}`} role="tablist" aria-label={ariaLabel}>
      {items.map(item => (
        <button
          key={item.value}
          type="button"
          role="tab"
          aria-selected={value === item.value}
          className={`${btn}${tabClassName ? ` ${tabClassName}` : ""}${value === item.value ? " is-active" : ""}`}
          onClick={() => onChange(item.value)}
        >
          {item.label}
        </button>
      ))}
    </div>
  );
}

export function SecretClearInput({
  label,
  value,
  hasSecret,
  cleared,
  canClear,
  onChange,
  onClear,
  configuredPlaceholder = "已配置（留空保持不变）",
  emptyPlaceholder = "未配置",
}: {
  label: string;
  value: string;
  hasSecret: boolean;
  cleared: boolean;
  canClear: boolean;
  onChange: (next: string) => void;
  onClear: () => void;
  configuredPlaceholder?: string;
  emptyPlaceholder?: string;
}) {
  return (
    <label>
      <span>{label}</span>
      <div className="vl-code-row">
        <input
          type="password"
          value={value}
          onChange={e => onChange(e.target.value)}
          placeholder={hasSecret && !cleared ? configuredPlaceholder : emptyPlaceholder}
        />
        {canClear && hasSecret && !cleared && (
          <button type="button" className="vlm-btn vlm-btn-sm" onClick={onClear}>清除密钥</button>
        )}
      </div>
    </label>
  );
}

export function MetricPopover({
  id,
  className = "",
  headClassName = "",
  rowClassName = "",
  footClassName = "",
  swatchClassName,
  style,
  title,
  badge,
  bar,
  rows,
  foot,
  children,
}: {
  id?: string;
  className?: string;
  headClassName?: string;
  rowClassName?: string;
  footClassName?: string;
  swatchClassName?: string;
  style?: CSSProperties;
  title: string;
  badge?: ReactNode;
  bar?: ReactNode;
  rows?: readonly MetricPopoverRow[];
  foot?: ReactNode;
  children?: ReactNode;
}) {
  return (
    <div id={id} className={`vlm-popover vlm-stack${className ? ` ${className}` : ""}`} style={style} role="tooltip">
      <div className={`vlm-row-between${headClassName ? ` ${headClassName}` : ""}`}>
        <strong>{title}</strong>
        {badge && <span className="vlm-mono">{badge}</span>}
      </div>
      {bar}
      {rows && rows.length > 0 && (
        <div className="vlm-stack vlm-gap-xs">
          {rows.map(r => (
            <div key={r.key ?? r.label} className={`vlm-row-between${rowClassName ? ` ${rowClassName}` : ""}`}>
              <span className="vlm-row vlm-gap-sm vlm-trunc">
                {r.swatch && <span className={swatchClassName} style={{ background: r.swatch }} />}
                <span>{r.label}</span>
                {r.meta && <small className="vlm-mono">{r.meta}</small>}
              </span>
              <strong className="vlm-mono">{r.value}</strong>
            </div>
          ))}
        </div>
      )}
      {children}
      {foot && <div className={`vlm-row-wrap vlm-mono${footClassName ? ` ${footClassName}` : ""}`}>{foot}</div>}
    </div>
  );
}
