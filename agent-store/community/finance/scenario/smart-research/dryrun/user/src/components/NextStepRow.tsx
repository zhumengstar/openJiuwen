import type { NextStepAction, NextStepActionKey } from '@/hooks/nextStepActions';

/**
 * 「接下来」行（spec《接下来行合并》v3 §2.2）——写作视图输入框上方单行：
 * 动作 chips（前端状态机算出，onAction 直发执行）+ 问句 chips（LLM 联想，onPick
 * 挂载方分流 hasDraft）。样式契约从 IdleSuggestionRow 全量吸收（sem-* 变量、999 圆角、
 * 12px、maxWidth 240、marginBottom 6、flexWrap），动作/问句**完全同款式**（拍板③）。
 *
 * 渲染规则（§2.2）：
 *   - isStreaming → null（整行隐藏——流式期间发送=打断当前轮）
 *   - dismissed（✕）→ **只隐藏问句 chips，动作照常**（动作是管线入口不能被误关）
 *   - actions 与可见问句全空且无 loading pill → null（零渲染）
 *   - label：有动作「接下来：」/ 纯问句「猜你想问：」
 *   - chips 序：动作前 → 问句后；问句配额：动作在场 slice(0,2) 否则 slice(0,3)
 *   - loading pill「联想中…」：仅无动作且问句空时显示（有动作时问句静默到达不闪行）
 *   - ✕：仅问句非空时渲染（点击置 dismissed，本轮关闭，下一轮回复后重新评估）
 *
 * IdleSuggestionRow 保留不动（AgentChatView 通用页继续用）。
 */
export interface NextStepRowProps {
  actions: NextStepAction[];
  suggestions: string[];
  loading: boolean;
  dismissed: boolean;
  isStreaming: boolean;
  /** 动作 chip 点击：key 回传，执行映射在挂载方 handleNextAction（发送词≠文案契约，§2.3） */
  onAction: (key: NextStepActionKey) => void;
  /** 问句 chip 点击——语义由挂载方按输入框状态分流（空=直发 / 有草稿=追加预填） */
  onPick: (text: string) => void;
  /** ✕ 点击：本轮关闭问句组（动作不受影响） */
  onDismiss: () => void;
}

/** 动作/问句 chip 完全同款式（IdleSuggestionRow 胶囊样式契约原样吸收）。
 *  hover 过渡与错峰淡入走 index.css 的 .nsr-chip / .nsr-chip-enter（内联样式无法写 :hover）。 */
const chipStyle: React.CSSProperties = {
  padding: '2px 10px', fontSize: 12, lineHeight: '20px', whiteSpace: 'nowrap',
  maxWidth: 240, overflow: 'hidden', textOverflow: 'ellipsis',
  border: '1px solid var(--sem-divider)', borderRadius: 999,
  background: '#fff', color: 'var(--sem-text-secondary)', cursor: 'pointer',
};

/** 错峰淡入步长（V3，参考上游成熟模式 `animate-fade-in-up` 的 60ms 间隔）。 */
const STAGGER_MS = 60;

export default function NextStepRow({
  actions, suggestions, loading, dismissed, isStreaming, onAction, onPick, onDismiss,
}: NextStepRowProps) {
  if (isStreaming) return null;
  const visibleSug = (dismissed ? [] : suggestions).slice(0, actions.length > 0 ? 2 : 3);

  if (actions.length === 0 && visibleSug.length === 0) {
    if (loading && !dismissed) {
      // loading pill：仅无动作时显示（有动作时问句静默到达，行不闪）
      return (
        <div style={{ display: 'flex', alignItems: 'center', gap: 6, marginBottom: 6 }}>
          <span
            style={{
              padding: '2px 10px', fontSize: 12, lineHeight: '20px', whiteSpace: 'nowrap',
              border: '1px solid var(--sem-divider)', borderRadius: 999,
              background: 'var(--sem-band-bg)', color: 'var(--sem-text-tertiary)',
            }}
          >
            联想中…
          </span>
        </div>
      );
    }
    return null;
  }

  return (
    <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', marginBottom: 6 }}>
      <span style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', flexShrink: 0 }}>
        {actions.length > 0 ? '接下来：' : '猜你想问：'}
      </span>
      {actions.map((a, i) => (
        <button
          key={a.key}
          onClick={() => onAction(a.key)}
          title={a.label}
          className="nsr-chip nsr-chip-enter"
          style={{ ...chipStyle, animationDelay: `${i * STAGGER_MS}ms` }}
        >
          {a.label}
        </button>
      ))}
      {visibleSug.map((s, j) => (
        <button
          key={s}
          onClick={() => onPick(s)}
          title={s}
          className="nsr-chip nsr-chip-enter"
          style={{ ...chipStyle, animationDelay: `${(actions.length + j) * STAGGER_MS}ms` }}
        >
          {s}
        </button>
      ))}
      {/* ✕ 仅关问句组（本轮），动作照常——问句非空才渲染 */}
      {!dismissed && suggestions.length > 0 && (
        <button
          onClick={onDismiss}
          title="本轮关闭（下一轮回复后重新出现）"
          style={{
            border: 'none', background: 'transparent', cursor: 'pointer',
            color: 'var(--sem-text-tertiary)', fontSize: 12, lineHeight: '20px', padding: '0 2px',
          }}
        >
          ✕
        </button>
      )}
    </div>
  );
}
