import { useEffect, useId, useRef, useState, type KeyboardEvent, type ReactNode } from "react";
import { Check, ChevronDown } from "lucide-react";

export type VlSelectOption<T extends string = string> = {
  value: T;
  label: string;
  disabled?: boolean;
};

export function VlSelect<T extends string = string>({
  value,
  options,
  onChange,
  ariaLabel,
  placeholder = "请选择",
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
  const [activeIdx, setActiveIdx] = useState<number>(-1);
  const rootRef = useRef<HTMLDivElement>(null);
  const listboxId = useId();

  const selected = options.find(opt => opt.value === value);

  useEffect(() => {
    if (disabled && open) setOpen(false);
  }, [disabled, open]);

  useEffect(() => {
    if (!open) return;
    const onPointerDown = (e: Event) => {
      if (rootRef.current && !rootRef.current.contains(e.target as Node)) {
        setOpen(false);
      }
    };
    const onKeyDown = (e: globalThis.KeyboardEvent) => {
      if (e.key === "Escape") {
        e.stopPropagation();
        setOpen(false);
      }
    };
    window.addEventListener("pointerdown", onPointerDown);
    window.addEventListener("keydown", onKeyDown, true);
    return () => {
      window.removeEventListener("pointerdown", onPointerDown);
      window.removeEventListener("keydown", onKeyDown, true);
    };
  }, [open]);

  const openMenu = () => {
    if (disabled) return;
    const idx = options.findIndex(opt => opt.value === value && !opt.disabled);
    setActiveIdx(idx >= 0 ? idx : options.findIndex(opt => !opt.disabled));
    setOpen(prev => !prev);
  };

  const selectOption = (opt: VlSelectOption<T>) => {
    if (opt.disabled) return;
    setOpen(false);
    if (opt.value !== value) onChange(opt.value);
  };

  const handleKeyDown = (e: KeyboardEvent<HTMLButtonElement>) => {
    if (disabled) return;
    if (e.key === "ArrowDown" || e.key === "ArrowUp") {
      e.preventDefault();
      const step = e.key === "ArrowDown" ? 1 : -1;
      if (!open) {
        openMenu();
        return;
      }
      if (options.length === 0) return;
      let next = activeIdx;
      for (let i = 0; i < options.length; i++) {
        next = (next + step + options.length) % options.length;
        if (!options[next]?.disabled) {
          setActiveIdx(next);
          break;
        }
      }
    } else if (e.key === "Enter" || e.key === " ") {
      if (open && activeIdx >= 0 && options[activeIdx] && !options[activeIdx].disabled) {
        e.preventDefault();
        selectOption(options[activeIdx]);
      } else if (!open && e.key === "Enter") {
        e.preventDefault();
        openMenu();
      }
    } else if (e.key === "Tab") {
      setOpen(false);
    }
  };

  return (
    <div
      ref={rootRef}
      className={`vl-select vl-select-${size}${open ? " open" : ""}${disabled ? " disabled" : ""}${className ? ` ${className}` : ""}`}
    >
      <button
        type="button"
        className="vl-select-trigger"
        aria-label={ariaLabel}
        aria-haspopup="listbox"
        aria-expanded={open}
        aria-controls={open ? listboxId : undefined}
        disabled={disabled}
        onClick={openMenu}
        onKeyDown={handleKeyDown}
      >
        <span className="vl-select-value">{selected?.label ?? placeholder}</span>
        <ChevronDown size={14} className="vl-select-caret" aria-hidden="true" />
      </button>
      {open && (
        <div id={listboxId} role="listbox" aria-label={ariaLabel} className="vl-select-menu">
          {options.length === 0 ? (
            <div className="vl-select-empty">暂无可选项</div>
          ) : (
            options.map((opt, idx) => {
              const isSelected = opt.value === value;
              const isActive = idx === activeIdx;
              return (
                <button
                  key={`${idx}:${opt.value}`}
                  type="button"
                  role="option"
                  aria-selected={isSelected}
                  disabled={opt.disabled}
                  className={`vl-select-option${isSelected ? " selected" : ""}${isActive ? " active" : ""}`}
                  onMouseEnter={() => !opt.disabled && setActiveIdx(idx)}
                  onClick={() => selectOption(opt)}
                >
                  <span className="vl-select-option-label">{opt.label}</span>
                  {isSelected && <Check size={13} className="vl-select-check" aria-hidden="true" />}
                </button>
              );
            })
          )}
        </div>
      )}
    </div>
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
    <label
      className={`vl-chk${checked ? " checked" : ""}${disabled ? " disabled" : ""}${className ? ` ${className}` : ""}`}
      title={title}
    >
      <input
        type="checkbox"
        className="vl-chk-input"
        checked={checked}
        disabled={disabled}
        onChange={e => onChange(e.target.checked)}
      />
      <span className="vl-chk-box" aria-hidden="true">
        {checked && <Check size={11} strokeWidth={3} />}
      </span>
      {label != null && <span className="vl-chk-label">{label}</span>}
    </label>
  );
}
