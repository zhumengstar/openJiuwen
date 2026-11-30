import { useMemo } from 'react';
import CitationMarkdown from '@/components/trace/CitationMarkdown';
import { useTraceFocus } from '@/components/trace/TraceFocusContext';
import type { WritingRenderBodyProps } from '@/fragment-contract';
import { useWritingCitations } from './useWritingCitations';
import { buildMatchInline } from './citationValueMatcher';

/**
 * 值匹配回填正文渲染器(EDD profile,writing.renderBody 扩展点)。
 *
 * 由 dryrun/edd-report/ 场景版 CitationReportBody 复制改造进 writingKit(方案 S0.2②,
 * 本地文件不移动,旧碎片 manifest 继续引用本地版本):gen-fragment 检测 def 技能集含
 * EDD 技能时,模板 EDD 分支把 renderBody 显式声明为本组件——否则缺省回落 CitedReportBody,
 * 其 sourceMarkMatcher 只认 [来源：X] 注记,EDD 的引用标记会被静默剥离。
 *
 * 在框架 Markdown 排版之上做值匹配回填:拉取本会话的 DB 溯源记录(useWritingCitations
 * 共享 hook,32 位 TSK_ID 降级提取随 manifest.writing.tskIdTicketFallback 启用),
 * 正文里与字段值逐字一致的片段加行内溯源角标(citationValueMatcher 的 matchInline 插槽)。
 * 角标点击走 TraceFocusContext.openTrace → 右栏溯源页签定位对应证据卡。
 * 零后端改动:正文原文一字不动。
 */
export default function CitationReportBody({ content, variant, messages, thread }: WritingRenderBodyProps) {
  const { items } = useWritingCitations(messages, thread);
  const { openTrace } = useTraceFocus();
  const matchInline = useMemo(() => buildMatchInline(items), [items]);

  return (
    <CitationMarkdown
      content={content}
      variant={variant}
      matchInline={matchInline}
      onOpen={openTrace}
    />
  );
}
