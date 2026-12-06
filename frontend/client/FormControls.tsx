import type { ReactNode } from "react";

type VlSelectOption<T extends string = string> = {
  value: T;
  label: string;
  disabled?: boolean;
};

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
  return (
    <select
      aria-label={ariaLabel}
      disabled={disabled}
      value={value}
      onChange={e => onChange(e.target.value as T)}
      className={`vl-select vl-select-${size}${className ? ` ${className}` : ""}`}
    >
      {placeholder && !options.some(o => o.value === value) && (
        <option value="" disabled>{placeholder}</option>
      )}
      {options.map((opt, idx) => (
        <option key={`${idx}:${opt.value}`} value={opt.value} disabled={opt.disabled}>
          {opt.label}
        </option>
      ))}
    </select>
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
    <label className={`vl-chk${disabled ? " disabled" : ""}${className ? ` ${className}` : ""}`} title={title}>
      <input
        type="checkbox"
        className="vl-chk-input"
        checked={checked}
        disabled={disabled}
        onChange={e => onChange(e.target.checked)}
      />
      {label != null && <span className="vl-chk-label">{label}</span>}
    </label>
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
        className="vl-btn"
        disabled={disabled || page <= 1}
        onClick={() => onPageChange(Math.max(1, page - 1))}
      >上一页</button>
      <span className="leaderboard-page-info">
        第 {page} / {totalPages} 页（共 {total} {unit}）
      </span>
      <button
        type="button"
        className="vl-btn"
        disabled={disabled || page >= totalPages}
        onClick={() => onPageChange(Math.min(totalPages, page + 1))}
      >下一页</button>
    </div>
  );
}
