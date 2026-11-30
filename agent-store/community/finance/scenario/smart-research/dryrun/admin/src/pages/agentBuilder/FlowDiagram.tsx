import type { BatchDraft } from './types';

/**
 * 写作顺序流程图（对齐 v14 原型 flowHTML）：批次节点纵向排布、↓ 箭头衔接，
 * 并行批次绿色高亮，末尾固定「自动组装 → 完整报告」终止节点。
 * 右栏实时预览与发布确认页共用。
 */

function FlowArrow() {
  return <div style={{ textAlign: 'center', color: '#c7c7cc', fontSize: 12, lineHeight: '16px', padding: '2px 0' }}>↓</div>;
}

export default function FlowDiagram({ batches }: { batches: BatchDraft[] }) {
  return (
    <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'stretch' }}>
      {batches.map((b, i) => (
        <div key={b.id}>
          {i > 0 && <FlowArrow />}
          <div style={{
            border: `1px solid ${b.par ? '#91d5a0' : 'var(--sem-border)'}`, borderRadius: 8, padding: '8px 12px',
            background: b.par ? 'rgba(82,196,26,.06)' : '#fff',
          }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 6 }}>
              <span style={{ fontSize: 12, fontWeight: 600, color: '#6e6e73' }}>批次 {i + 1}</span>
              <span style={{
                fontSize: 11.5, padding: '1px 10px', borderRadius: 980,
                background: b.par ? 'rgba(82,196,26,.12)' : 'var(--sem-divider)',
                color: b.par ? 'var(--sem-success-deep)' : '#6e6e73',
              }}>{b.par ? '同时写' : '依次写'}</span>
            </div>
            <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 6 }}>
              {b.chapters.length === 0 ? (
                <span style={{ fontSize: 12, color: 'var(--sem-text-tertiary)' }}>（空批次 · 发布时自动跳过）</span>
              ) : b.chapters.map((c, ci) => (
                <span key={c.id} style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                  {ci > 0 && <span style={{ color: '#c7c7cc', fontSize: 12 }}>·</span>}
                  <span style={{
                    fontSize: 12.5, padding: '3px 12px', borderRadius: 980, background: '#fff',
                    border: `1px solid ${b.par ? '#b7eb8f' : 'var(--sem-border)'}`, whiteSpace: 'nowrap',
                  }}>{c.name || '未命名章节'}</span>
                </span>
              ))}
            </div>
          </div>
        </div>
      ))}
      {batches.length > 0 && <FlowArrow />}
      <div style={{
        border: '1px dashed var(--sem-border)', borderRadius: 8, padding: '8px 12px', background: 'var(--sem-band-bg)',
        display: 'flex', alignItems: 'center', gap: 8,
      }}>
        <span style={{ fontSize: 12, fontWeight: 600, color: '#6e6e73' }}>自动组装</span>
        <span style={{
          fontSize: 12.5, padding: '3px 12px', borderRadius: 980, fontWeight: 600,
          background: 'rgba(23,107,117,.08)', border: '1px solid var(--sem-primary)', color: 'var(--sem-primary)',
        }}>完整报告</span>
      </div>
    </div>
  );
}
