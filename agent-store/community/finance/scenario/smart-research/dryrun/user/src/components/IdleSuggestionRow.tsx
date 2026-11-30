/**
 * 闲时联想行（L2 式「猜你想问」，spec 2026-10-13 §2.3）。
 *
 * 行结构对齐 quickEntryRow 先例（sem-* 变量、999 圆角、12px、行内样式零 CSS 文件）：
 * 「猜你想问：」label + ≤3 圆角胶囊 chip + ✕ 关闭。与快捷操作行（常驻动作）正交——
 * 联想只放问题，永不与 quick_actions 动作混装（上游 §10-9 两行建议打架教训）。
 *
 * 可见性（抑制矩阵渲染侧）：
 *   - streaming 中 → 隐藏（新流开始 hook 已清场，此处双保险）；
 *   - ✕ 已关闭（dismissed）→ 隐藏（本轮关闭，下一轮流结束重新评估，非永久禁用）；
 *   - loading → 行内小胶囊「联想中…」（不阻塞输入框使用）；
 *   - 空结果 → 零渲染（fetch 失败/空结果静默无行）。
 */
export interface IdleSuggestionRowProps {
  suggestions: string[];
  loading: boolean;
  dismissed: boolean;
  isStreaming: boolean;
  /** ✕ 点击：本轮关闭 */
  onDismiss: () => void;
  /** 点击候选——语义由挂载方按输入框状态分流（空=直发 / 有草稿=追加预填，spec §2.4） */
  onPick: (text: string) => void;
}

export default function IdleSuggestionRow({
  suggestions, loading, dismissed, isStreaming, onDismiss, onPick,
}: IdleSuggestionRowProps) {
  if (isStreaming || dismissed) return null;
  if (loading) {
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
  if (suggestions.length === 0) return null;
  return (
    <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', marginBottom: 6 }}>
      <span style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', flexShrink: 0 }}>猜你想问：</span>
      {suggestions.map((s) => (
        <button
          key={s}
          onClick={() => onPick(s)}
          title={s}
          style={{
            padding: '2px 10px', fontSize: 12, lineHeight: '20px', whiteSpace: 'nowrap',
            maxWidth: 240, overflow: 'hidden', textOverflow: 'ellipsis',
            border: '1px solid var(--sem-divider)', borderRadius: 999,
            background: '#fff', color: 'var(--sem-text-secondary)', cursor: 'pointer',
          }}
        >
          {s}
        </button>
      ))}
      {/* ✕ 本轮关闭（下一轮 AI 回复后重新评估），非永久禁用 */}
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
    </div>
  );
}
