import { memo } from 'react';
import type { ComponentType } from 'react';
import type { WritingRenderBodyProps } from '@/fragment-contract';
import Markdown from '@/components/Markdown';

/**
 * 按编号标题把整章正文切成节片（2026-09-23 流式节奏修复）：与后端 SectionBlocks.splitByHeadings
 * 同切点语义（##/###/#### + 多段编号行起新片，首片=前言/章标题）。配合 ChapterSliceBody 的
 * 按值 memo，流式期间只有"正在写的那一片"重新解析渲染，其余节片字符串值未变直接跳过——
 * 治"整章 markdown 每 50ms 全量重渲染跟不上打字机节拍（4字/45ms，2026-09-23 提速）→ 十几个字一蹦"。
 */
export function splitChapterSlices(content: string): string[] {
  if (!content) return [];
  const headingRe = /^#{2,4}\s*\d+(?:\.\d+){1,2}(?:\s|$)/;
  const slices: string[] = [];
  let cur: string[] = [];
  for (const line of content.split('\n')) {
    if (headingRe.test(line) && cur.length) {
      slices.push(cur.join('\n'));
      cur = [];
    }
    cur.push(line);
  }
  if (cur.length) slices.push(cur.join('\n'));
  return slices;
}

/**
 * 从节片起始行解析编号标题的节号（"### 1.3.2 xxx" → "1.3.2"）。
 * 与 splitChapterSlices 同切点语义：除首片（章标题/前言）外每片必以编号标题开头，
 * 故锚定字符串起始即可；首片返回 null（选段落在章级，引用不带节号）。
 * 供 ReportPanel 选中引用（2026-09-27）：选段 → data 属性定位节号 → 预填对话输入框。
 */
export function sliceSectionNo(slice: string): string | null {
  const m = slice.match(/^#{2,4}\s*(\d+(?:\.\d+)*)/);
  return m ? m[1] : null;
}

export interface ChapterSliceBodyProps {
  content: string;
  renderBody?: ComponentType<WritingRenderBodyProps>;
  variant?: 'report' | 'chat';
  messages?: WritingRenderBodyProps['messages'];
  thread?: WritingRenderBodyProps['thread'] | null;
}

/**
 * 节片渲染器（memo）：自定义比较只看 content（字符串按值相等）/消息条数/线程 id/渲染器身份——
 * 刻意忽略 messages/thread 的对象引用（流式期间 store 每次全量重建导致引用恒变，比较它们
 * memo 永远失效）。代价：素材/溯源上下文在节片文本不变时的新增不即时反映——章节完成时的
 * 末次 content 变更会带出最终渲染，可接受。
 */
export const ChapterSliceBody = memo(function ChapterSliceBody({
  content,
  renderBody: RB,
  variant = 'report',
  messages,
  thread,
}: ChapterSliceBodyProps) {
  if (RB && thread) {
    return <RB content={content} variant={variant} messages={messages || []} thread={thread} />;
  }
  return <Markdown content={content} variant={variant} />;
}, (prev, next) =>
  prev.content === next.content
  && prev.messages?.length === next.messages?.length
  && prev.thread?.id === next.thread?.id
  && prev.renderBody === next.renderBody
  && prev.variant === next.variant);
