import { CheckCircleFilled } from '@ant-design/icons';
import type { BubbleProps } from '../../fragment-contract';
import Markdown from '../Markdown';

/**
 * writingKit 通用结果气泡（phase='result'）。
 * 供自动生成的 writing 碎片引用：中栏已逐章展示正文，右栏 result 仅为完成信号 —
 * 短内容渲染紧凑绿色完成卡；长内容（兜底为全文）退回 Markdown 报告卡。章节无关。
 */
export default function WritingResultBubble({ msg }: BubbleProps) {
  const content = (msg.content || '').trim();
  const isShortSignal = content.length < 30;

  if (isShortSignal) {
    return (
      <div style={{ marginBottom: 16, display: 'flex', justifyContent: 'flex-start' }}>
        <div style={{
          display: 'inline-flex', alignItems: 'center', gap: 8,
          padding: '10px 16px', borderRadius: 8,
          background: 'var(--sem-success-bg)', border: '1px solid rgba(47,125,79,0.35)',
          color: 'var(--sem-success-deep)', fontSize: 14,
        }}>
          <CheckCircleFilled />
          <span>{content || '报告已生成完成'}</span>
        </div>
      </div>
    );
  }

  return (
    <div style={{ marginBottom: 16, display: 'flex', justifyContent: 'flex-start' }}>
      <div style={{
        maxWidth: '92%', width: '100%',
        padding: '16px 20px', borderRadius: 8,
        background: '#fff', border: '1px solid var(--sem-border)',
        boxShadow: '0 1px 2px rgba(0,0,0,0.04)',
      }}>
        <Markdown content={content} variant="report" />
        {msg.agent && (
          <div style={{ fontSize: 11, color: 'var(--sem-text-secondary)', marginTop: 10, paddingTop: 6, borderTop: '1px solid var(--sem-divider)' }}>
            {msg.agent}
          </div>
        )}
      </div>
    </div>
  );
}
