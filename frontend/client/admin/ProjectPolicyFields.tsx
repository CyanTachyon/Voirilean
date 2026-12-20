import { useEffect, useState } from "react";
import { VlCheckbox } from "../FormControls";
import type { ProjectPolicyConfig } from "../schema";

export type EditableProjectPolicy = ProjectPolicyConfig;

type NumericPolicyKey = "maxChildrenPerSplit" | "maxSplitDepth" | "invalidStatementThreshold";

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
    const trimmed = raw.trim();
    if (!trimmed) return;
    const parsed = Number.parseInt(trimmed, 10);
    if (Number.isFinite(parsed) && parsed >= 1) {
      onChange({ [key]: parsed });
    }
  };

  const handleNumericBlur = (key: NumericPolicyKey) => {
    const parsed = Number.parseInt(drafts[key].trim(), 10);
    const clamped = Number.isFinite(parsed) && parsed >= 1 ? parsed : Math.max(1, policy[key] || 1);
    setDrafts(prev => ({ ...prev, [key]: String(clamped) }));
    if (clamped !== policy[key]) {
      onChange({ [key]: clamped });
    }
  };

  const checkboxes = (
    <>
      <VlCheckbox
        checked={policy.requireTerminalApproval}
        disabled={disabled}
        onChange={v => onChange({ requireTerminalApproval: v })}
        label={compact ? "TERMINAL 需人工审批" : "提交 TERMINAL 后需人工审批 (requireTerminalApproval)"}
      />
      <VlCheckbox
        checked={policy.deduplicateInvalidBySameUser}
        disabled={disabled}
        onChange={v => onChange({ deduplicateInvalidBySameUser: v })}
        label={compact ? "INVALID_STATEMENT 同用户去重" : "INVALID_STATEMENT 按同用户去重 (deduplicateInvalidBySameUser)"}
      />
      <VlCheckbox
        checked={policy.autoRollbackGenesis}
        disabled={disabled}
        onChange={v => onChange({ autoRollbackGenesis: v })}
        label={compact ? "TERMINAL 错误自动退回 GENESIS" : "TERMINAL 连续错误自动退回 GENESIS"}
      />
      <VlCheckbox
        checked={policy.requireCardNotes}
        disabled={disabled}
        onChange={v => onChange({ requireCardNotes: v })}
        label={compact ? "强制填写 notes/<Code>.tex" : "验收强制要求非空 notes/<Code>.tex"}
      />
    </>
  );

  return (
    <>
      <div className="vl-stat-row">
        <label>
          <span>{compact ? "单次 Split 最大子卡" : "单次 Split 最大子卡数"}</span>
          <input
            type="number"
            inputMode="numeric"
            min={1}
            disabled={disabled}
            value={drafts.maxChildrenPerSplit}
            onChange={e => handleNumericChange("maxChildrenPerSplit", e.target.value)}
            onBlur={() => handleNumericBlur("maxChildrenPerSplit")}
          />
        </label>
        <label>
          <span>最大拆卡深度</span>
          <input
            type="number"
            inputMode="numeric"
            min={1}
            disabled={disabled}
            value={drafts.maxSplitDepth}
            onChange={e => handleNumericChange("maxSplitDepth", e.target.value)}
            onBlur={() => handleNumericBlur("maxSplitDepth")}
          />
        </label>
        <label>
          <span>{compact ? "报错回退阈值" : "连续命题错误回滚阈值"}</span>
          <input
            type="number"
            inputMode="numeric"
            min={1}
            disabled={disabled}
            value={drafts.invalidStatementThreshold}
            onChange={e => handleNumericChange("invalidStatementThreshold", e.target.value)}
            onBlur={() => handleNumericBlur("invalidStatementThreshold")}
          />
        </label>
      </div>
      {compact ? (
        <div className="vl-policy-checks">
          {checkboxes}
        </div>
      ) : checkboxes}
    </>
  );
}
