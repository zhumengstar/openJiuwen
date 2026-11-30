import { LoadingOutlined, ThunderboltOutlined } from '@ant-design/icons';
import type { BubbleProps } from '../fragment-contract';
import Markdown from './Markdown';

/**
 * 默认气泡渲染器(兜底)— 用户右对齐浅青底深字,助手左对齐白色 + markdown 渲染。
 * 无碎片 agent、或碎片渲染器抛错被 ErrorBoundary 降级时使用。
 * 实现 BubbleProps 契约,故也可作为碎片 renderers.default。
 * (FRC UI 2026-10-08:用户气泡亮蓝底白字 → 浅青底深字;助手白底细边框;内边距加大)
 */
export default function DefaultBubble({ msg, streaming }: BubbleProps) {
  const isUser = msg.role === 'user';
  const isDone = msg.phase_event === 'done' || (streaming ?? msg.streaming) !== true;
  return (
    <div style={{ marginBottom: 16, display: 'flex', justifyContent: isUser ? 'flex-end' : 'flex-start' }}>
      <div
        style={{
          maxWidth: '85%',
          padding: '12px 16px',
          borderRadius: 10,
          background: isUser ? 'var(--sem-primary-tint)' : '#fff',
          color: 'var(--sem-text-strong)',
          border: isUser ? 'none' : '1px solid var(--sem-border)',
          fontSize: 14,
          lineHeight: 1.6,
        }}
      >
        {isUser ? (
          // 用户消息纯文本(pre-wrap 保留换行)；isAction=动线按钮发出 → ⚡前缀操作气泡
          <div style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-word' }}>
            {msg.isAction && <ThunderboltOutlined style={{ marginRight: 6 }} />}
            {msg.content}
          </div>
        ) : (
          // 助手消息 markdown 渲染(对话风格)
          <Markdown content={msg.content} />
        )}
        {!isDone && <LoadingOutlined style={{ marginLeft: 6 }} />}
        {!isUser && msg.agent && isDone && (
          <div style={{ fontSize: 11, color: 'var(--sem-text-secondary)', marginTop: 4 }}>{msg.agent}</div>
        )}
      </div>
    </div>
  );
}
