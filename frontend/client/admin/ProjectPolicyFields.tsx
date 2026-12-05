import { VlCheckbox } from "../FormControls";
import type { ProjectPolicyConfig } from "../schema";

export type EditableProjectPolicy = Omit<ProjectPolicyConfig, "allowSorryPaths">;

export function ProjectPolicyFields({
  policy,
  onChange,
  compact = false,
}: {
  policy: EditableProjectPolicy;
  onChange: (patch: Partial<EditableProjectPolicy>) => void;
  compact?: boolean;
}) {
  const checkboxes = (
    <>
      <VlCheckbox
        checked={policy.requireTerminalApproval}
        onChange={v => onChange({ requireTerminalApproval: v })}
        label={compact ? "TERMINAL 需人工审批" : "提交 TERMINAL 后需人工审批 (requireTerminalApproval)"}
      />
      <VlCheckbox
        checked={policy.deduplicateInvalidBySameUser}
        onChange={v => onChange({ deduplicateInvalidBySameUser: v })}
        label={compact ? "INVALID_STATEMENT 同用户去重" : "INVALID_STATEMENT 按同用户去重 (deduplicateInvalidBySameUser)"}
      />
      <VlCheckbox
        checked={policy.autoRollbackGenesis}
        onChange={v => onChange({ autoRollbackGenesis: v })}
        label={compact ? "TERMINAL 错误自动退回 GENESIS" : "TERMINAL 连续错误自动退回 GENESIS"}
      />
      <VlCheckbox
        checked={policy.requireCardNotes}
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
          <input type="number" min={1} max={100} value={policy.maxChildrenPerSplit} onChange={e => onChange({ maxChildrenPerSplit: Number(e.target.value) })} />
        </label>
        <label>
          <span>最大拆卡深度</span>
          <input type="number" min={1} max={32} value={policy.maxSplitDepth} onChange={e => onChange({ maxSplitDepth: Number(e.target.value) })} />
        </label>
        <label>
          <span>{compact ? "报错回退阈值" : "连续命题错误回滚阈值"}</span>
          <input type="number" min={1} max={20} value={policy.invalidStatementThreshold} onChange={e => onChange({ invalidStatementThreshold: Number(e.target.value) })} />
        </label>
      </div>
      {compact ? (
        <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fit,minmax(240px,1fr))", gap: 8 }}>
          {checkboxes}
        </div>
      ) : checkboxes}
    </>
  );
}
