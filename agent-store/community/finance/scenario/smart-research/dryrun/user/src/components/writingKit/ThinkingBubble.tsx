import { useState } from 'react';
import { LoadingOutlined, ThunderboltOutlined } from '@ant-design/icons';
import type { Message } from '../../types';

/**
 * 思考气泡（批3 step3，2026-09-10 用户拍板）：上游 reasoning_content 原文的流式折叠展示——
 * 不合成不改写；不落库（刷新不回看，消息本就是会话内存态非持久层）。
 *
 * 消费方（共享层，新发布智能体免碎片即得）：
 * - 写作视图 WritingAgentView（写作等待期，对话框内新气泡）；
 * - 对话链 MessageRenderer 统一拦截 phase==='thinking'（对话链也展示思考折叠）。
 *
 * 交互：默认折叠只显摘要行（思考中…/已深度思考 N 字），点击展开；streaming 时实时显示
 * 尾部内容（最新思考最有信息量）；超长截断只保留尾部（防超长块内存/渲染爆）。
 * 节流由 MainView useStreamAccumulator 的 rAF 批量 flush 承担，本组件不自行节流。
 */
const COLLAPSED_TAIL_CHARS = 800;   // 折叠态显示尾部字数
const MAX_CHARS = 60000;            // 硬截断：超出丢头部（保尾部）

export default function ThinkingBubble({ msg }: { msg: Message }) {
  const raw = msg.content || '';
  const text = raw.length > MAX_CHARS ? '…' + raw.slice(-MAX_CHARS) : raw;
  const streaming = !!msg.streaming;
  const [expanded, setExpanded] = useState(false);
  const truncated = !expanded && text.length > COLLAPSED_TAIL_CHARS;
  const shown = truncated ? text.slice(-COLLAPSED_TAIL_CHARS) : text;
  // 整卡可点（2026-10-13 报障修复）：此前只有标题行挂 onClick，点下面 96px 的思考正文区没反应
  // ——用户报「被收起的气泡点击后无法展开」。拖动选中正文时不切换（选中复制不误触）。
  const toggle = () => {
    if (typeof window !== 'undefined' && (window.getSelection?.()?.toString() || '').length > 0) return;
    setExpanded((v) => !v);
  };

  return (
    <div style={{ marginBottom: 8, display: 'flex', justifyContent: 'flex-start' }}>
      <div
        onClick={toggle}
        style={{
          maxWidth: '80%', minWidth: 200, padding: '6px 12px', fontSize: 12.5, lineHeight: 1.5,
          color: 'var(--sem-text-tertiary)', background: 'var(--sem-band-bg)', border: '1px dashed var(--sem-border)',
          borderRadius: '18px 18px 18px 4px', wordBreak: 'break-word', cursor: 'pointer',
        }}
      >
        <div
          style={{ userSelect: 'none', display: 'flex', alignItems: 'center', gap: 6, fontWeight: 600 }}
        >
          <ThunderboltOutlined style={{ fontSize: 11, color: 'var(--sem-text-tertiary)' }} />
          <span>{streaming ? '思考中…' : `已深度思考（${text.length} 字）`}</span>
          {streaming && <LoadingOutlined style={{ fontSize: 11, color: 'var(--sem-text-tertiary)' }} />}
          <span style={{ fontSize: 11, color: 'var(--sem-text-tertiary)', marginLeft: 'auto' }}>{expanded ? '收起' : '展开'}</span>
        </div>
        <div style={{
          marginTop: 4, whiteSpace: 'pre-wrap', color: 'var(--sem-text-tertiary)',
          maxHeight: expanded ? 360 : 96, overflowY: 'auto',
        }}>
          {truncated ? '…' + shown : shown}
        </div>
      </div>
    </div>
  );
}
