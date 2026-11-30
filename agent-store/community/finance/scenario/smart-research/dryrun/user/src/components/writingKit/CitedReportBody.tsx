import { useMemo } from 'react';
import CitationMarkdown from '@/components/trace/CitationMarkdown';
import { useTraceFocus } from '@/components/trace/TraceFocusContext';
import type { WritingRenderBodyProps } from '@/fragment-contract';
import { useWritingCitations } from './useWritingCitations';
import { buildSourceMarkMatchInline, protectSourceMarkUrls } from './sourceMarkMatcher';

/**
 * writingKit 缺省章节正文渲染器(框架级,声明了溯源卡的自动碎片零声明生效)。
 *
 * 在框架 Markdown 排版之上做来源注记回填:正文里 LLM 写的 [来源：X] 自由文本注记
 * 经 sourceMarkMatcher 模糊对齐到 web 溯源记录——命中的注记**整体替换**为行内角标
 * (来源名保留在角标 hover,相邻同源合并;CitationMarkdown 的 matchInline 插槽)。
 * 角标点击走 TraceFocusContext.openTrace → 右栏溯源页签定位对应证据卡——与 EDD 的
 * CitationReportBody(DB 字段值精确匹配,场景专属 renderBody)同一套「正文角标 →
 * 证据卡」交互规范。无命中的注记静默剥离,正文只留角标不留注记文本
 * (PDF 导出走后端原文,仍保留全部注记)。
 *
 * 2026-10-08 降级补齐(客户报障「下载件有角标、前端没链接」治本):
 * - 注记自带 URL 但池未命中/池空 → 外链角标(点击直接开原文),保证
 *   「下载有角标 ⇒ 前端必有可点链接」;KB 材料注记不降级维持隐藏(「只管 web 搜索的」)。
 *
 * 跨章互引注记([来源:第X章…]) 2026-10-14 起一律静默剥离(回退 10-08「可点滚章」,
 * 与导出面同语义)——详见 sourceMarkMatcher.CROSS_REF_RE 注。
 *
 * 无注记/无溯源数据的正文渲染结果与纯 Markdown 完全一致(宁缺毋错标)。
 * 显式 [cite:db|kb|web|api:…] 标记由 CitationMarkdown 自行处理,优先级更高。
 */
export default function CitedReportBody({ content, variant, messages, thread }: WritingRenderBodyProps) {
  const { items, status } = useWritingCitations(messages, thread);
  const { openTrace } = useTraceFocus();
  // 溯源池未就绪(loading/failed/empty)时开占位角标模式:注记渲染成「点不开的溯源」
  // 占位角标而非裸显(2026-09-23 用户定案:正文绝无提示文字);ready 后自动变真角标。
  const matchInline = useMemo(
    () => buildSourceMarkMatchInline(items, {
      placeholderWhenPoolEmpty: status !== 'ready',
    }),
    [items, status],
  );
  // 渲染前置保护:注记内裸 URL 会被 remarkGfm autolink 在解析期吞成 <a> 节点、撕碎注记,
  // 导致 matchInline 永不命中(2026-09-17 无头重放实证 136 注记仅 2 角标)。
  // 仅在 [来源：…] 区段内注入零宽字符打断 autolink,匹配端 stripZw 消化,详见 sourceMarkMatcher。
  const safeContent = useMemo(() => protectSourceMarkUrls(content), [content]);

  return (
    <CitationMarkdown
      content={safeContent}
      variant={variant}
      matchInline={matchInline}
      onOpen={openTrace}
    />
  );
}
