import { LoadingOutlined, ThunderboltOutlined } from '@ant-design/icons';
import type { BubbleProps, WritingRenderBodyProps } from '@/fragment-contract';
import Markdown from '@/components/Markdown';
import CitedReportBody from './CitedReportBody';
import { splitChapterSlices, ChapterSliceBody } from './chapterSlices';

/**
 * 右栏章节气泡缺省渲染器（框架级，编排版无碎片 agent 经运行时 manifest 零声明生效）。
 *
 * 根因（2026-09-16 用户实测「第一章中栏有角标、右栏章节气泡链接裸落」）：chapter phase
 * 气泡在 renderers.chapter 未声明时落 DefaultBubble——纯 Markdown，[来源：X, URL] 注记
 * 与裸 URL 原样呈现，与中栏「报告结果」的 CitedReportBody 口径不一致（同一正文两栏两样）。
 * 本组件气泡壳样式与 DefaultBubble 完全一致，仅把助手正文换为 CitedReportBody：同一套
 * sourceMarkMatcher 语义——命中注记整体替换为角标（hover 来源名、点击跳溯源页签），
 * 未命中静默剥离；溯源池未加载/无注记时渲染与纯 Markdown 相同（宁缺毋错标）。
 * messages/thread 缺省（碎片自带 chapter 渲染器、或非 manifest 路径）时回落 Markdown 分支。
 */
export interface WritingChapterBubbleProps extends BubbleProps {
  /** 当前会话消息（溯源池与场景键提取所需，透传给 CitedReportBody） */
  messages?: WritingRenderBodyProps['messages'];
  thread?: WritingRenderBodyProps['thread'] | null;
}

export default function WritingChapterBubble({ msg, streaming, messages, thread }: WritingChapterBubbleProps) {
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
          <div style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-word' }}>
            {msg.isAction && <ThunderboltOutlined style={{ marginRight: 6 }} />}
            {msg.content}
          </div>
        ) : messages && thread ? (
          // 按节 memo 渲染（2026-09-23 流式节奏修复）：与中栏 ReportPanel 同款——流式期间只有
          // 正在写的节片重新解析，右栏气泡不再整章全量重渲染
          splitChapterSlices(msg.content).map((slice, i) => (
            <ChapterSliceBody
              key={i}
              content={slice}
              renderBody={CitedReportBody}
              variant="chat"
              messages={messages}
              thread={thread}
            />
          ))
        ) : (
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
