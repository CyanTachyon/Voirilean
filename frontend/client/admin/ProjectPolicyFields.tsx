import { useEffect, useState } from "react";
import { VlCheckbox } from "../FormControls";
import type { ProjectPolicyConfig } from "../schema";

export type EditableProjectPolicy = ProjectPolicyConfig;

type NumericPolicyKey = "maxChildrenPerSplit" | "maxSplitDepth" | "invalidStatementThreshold" | "tooHardThreshold";
type BoolPolicyKey = "requireTerminalApproval" | "deduplicateInvalidBySameUser" | "autoRollbackGenesis" | "requireCardNotes";

const NUMERIC_FIELDS: ReadonlyArray<[NumericPolicyKey, string, string, number]> = [
  ["maxChildrenPerSplit", "单次 Split 最大子卡", "单次 Split 最大子卡数", 1],
  ["maxSplitDepth", "最大拆卡深度", "最大拆卡深度", 1],
  ["invalidStatementThreshold", "报错回退阈值", "连续命题错误回滚阈值", 1],
  ["tooHardThreshold", "太难回退阈值(0禁用)", "连续太难自动取消阈值（0 禁用）", 0],
];

const CHECKBOX_FIELDS: ReadonlyArray<[BoolPolicyKey, string, string]> = [
  ["requireTerminalApproval", "TERMINAL 需人工审批", "提交 TERMINAL 终极卡后需人工审批"],
  ["deduplicateInvalidBySameUser", "命题错误同用户去重", "同一用户重复上报命题错误仅计 1 次"],
  ["autoRollbackGenesis", "TERMINAL 错误自动退回 GENESIS", "TERMINAL 连续错误自动退回 GENESIS"],
  ["requireCardNotes", "强制要求数学笔记", "验收强制要求提交非空数学笔记 (.tex)"],
];

export function ProjectPolicyFields({
  policy,
  onChange,
  compact = false,
  disabled = false,
}: {
  policy: EditableProjectPolicy;
  onChange: (patch: Partial<EditableProjectPolicy>) => void;
  compact?: boolean;
  disabled?: boolean;
}) {
  const [drafts, setDrafts] = useState<Record<NumericPolicyKey, string>>({
    maxChildrenPerSplit: String(policy.maxChildrenPerSplit),
    maxSplitDepth: String(policy.maxSplitDepth),
    invalidStatementThreshold: String(policy.invalidStatementThreshold),
    tooHardThreshold: String(policy.tooHardThreshold),
  });

  useEffect(() => {
    setDrafts({
      maxChildrenPerSplit: String(policy.maxChildrenPerSplit),
      maxSplitDepth: String(policy.maxSplitDepth),
      invalidStatementThreshold: String(policy.invalidStatementThreshold),
      tooHardThreshold: String(policy.tooHardThreshold),
    });
  }, [policy.maxChildrenPerSplit, policy.maxSplitDepth, policy.invalidStatementThreshold, policy.tooHardThreshold]);

  const handleNumericChange = (key: NumericPolicyKey, raw: string, minVal: number) => {
    setDrafts(prev => ({ ...prev, [key]: raw }));
    const parsed = Number.parseInt(raw.trim(), 10);
    if (Number.isFinite(parsed) && parsed >= minVal) onChange({ [key]: parsed });
  };

  const handleNumericBlur = (key: NumericPolicyKey, minVal: number) => {
    const parsed = Number.parseInt(drafts[key].trim(), 10);
    const fallback = Math.max(minVal, policy[key] ?? minVal);
    const clamped = Number.isFinite(parsed) && parsed >= minVal ? parsed : fallback;
    setDrafts(prev => ({ ...prev, [key]: String(clamped) }));
    if (clamped !== policy[key]) onChange({ [key]: clamped });
  };

  const checkboxes = CHECKBOX_FIELDS.map(([key, compactLabel, fullLabel]) => (
    <VlCheckbox
      key={key}
      checked={policy[key]}
      disabled={disabled}
      onChange={v => onChange({ [key]: v })}
      label={compact ? compactLabel : fullLabel}
    />
  ));

  return (
    <>
      <div className="vl-stat-row">
        {NUMERIC_FIELDS.map(([key, compactLabel, fullLabel, minVal]) => (
          <label key={key}>
            <span>{compact ? compactLabel : fullLabel}</span>
            <input
              type="number"
              inputMode="numeric"
              min={minVal}
              disabled={disabled}
              value={drafts[key]}
              onChange={e => handleNumericChange(key, e.target.value, minVal)}
              onBlur={() => handleNumericBlur(key, minVal)}
            />
          </label>
        ))}
      </div>
      {compact ? <div className="vl-policy-checks">{checkboxes}</div> : checkboxes}
    </>
  );
}
