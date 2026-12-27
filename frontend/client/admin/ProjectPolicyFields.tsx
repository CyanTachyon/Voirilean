import { useEffect, useState } from "react";
import { VlCheckbox } from "../FormControls";
import type { ProjectPolicyConfig } from "../schema";

export type EditableProjectPolicy = ProjectPolicyConfig;

type NumericPolicyKey = "maxChildrenPerSplit" | "maxSplitDepth" | "invalidStatementThreshold";
type BoolPolicyKey = "requireTerminalApproval" | "deduplicateInvalidBySameUser" | "autoRollbackGenesis" | "requireCardNotes" | "requireSplitProof";

const NUMERIC_FIELDS: ReadonlyArray<[NumericPolicyKey, string, string]> = [
  ["maxChildrenPerSplit", "单次 Split 最大子卡", "单次 Split 最大子卡数"],
  ["maxSplitDepth", "最大拆卡深度", "最大拆卡深度"],
  ["invalidStatementThreshold", "报错回退阈值", "连续命题错误回滚阈值"],
];

const CHECKBOX_FIELDS: ReadonlyArray<[BoolPolicyKey, string, string]> = [
  ["requireTerminalApproval", "TERMINAL 需人工审批", "提交 TERMINAL 终极卡后需人工审批"],
  ["deduplicateInvalidBySameUser", "命题错误同用户去重", "同一用户重复上报命题错误仅计 1 次"],
  ["autoRollbackGenesis", "TERMINAL 错误自动退回 GENESIS", "TERMINAL 连续错误自动退回 GENESIS"],
  ["requireCardNotes", "强制要求数学笔记", "验收强制要求提交非空数学笔记 (.tex)"],
  ["requireSplitProof", "拆卡需归约证明且平铺直拆", "拆卡强制平铺一级子卡、提供父卡归约证明 (reductionFiles) 并启用自动多米诺验收"],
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
  });

  useEffect(() => {
    setDrafts({
      maxChildrenPerSplit: String(policy.maxChildrenPerSplit),
      maxSplitDepth: String(policy.maxSplitDepth),
      invalidStatementThreshold: String(policy.invalidStatementThreshold),
    });
  }, [policy.maxChildrenPerSplit, policy.maxSplitDepth, policy.invalidStatementThreshold]);

  const handleNumericChange = (key: NumericPolicyKey, raw: string) => {
    setDrafts(prev => ({ ...prev, [key]: raw }));
    const parsed = Number.parseInt(raw.trim(), 10);
    if (Number.isFinite(parsed) && parsed >= 1) onChange({ [key]: parsed });
  };

  const handleNumericBlur = (key: NumericPolicyKey) => {
    const parsed = Number.parseInt(drafts[key].trim(), 10);
    const clamped = Number.isFinite(parsed) && parsed >= 1 ? parsed : Math.max(1, policy[key] || 1);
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
        {NUMERIC_FIELDS.map(([key, compactLabel, fullLabel]) => (
          <label key={key}>
            <span>{compact ? compactLabel : fullLabel}</span>
            <input
              type="number"
              inputMode="numeric"
              min={1}
              disabled={disabled}
              value={drafts[key]}
              onChange={e => handleNumericChange(key, e.target.value)}
              onBlur={() => handleNumericBlur(key)}
            />
          </label>
        ))}
      </div>
      {compact ? <div className="vl-policy-checks">{checkboxes}</div> : checkboxes}
    </>
  );
}
