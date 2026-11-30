import type { Message, Thread } from '@/types';
import { useWritingCitations } from './useWritingCitations';

/**
 * 溯源页签右上角计数 badge(与质检/可解释性页签 badge 同形态同尺寸,2026-09-24 补齐)。
 *
 * 计数口径=溯源池总条数(items.length):与溯源卡统计条/分组「N 条」同端点同映射
 * (GET /api/citations,useWritingCitations 的 8s TTL 缓存与正文角标渲染器共用——
 * EDD 场景 renderBody=CitationReportBody 本就在拉,badge 不新增请求面)。
 * 仅碎片声明真溯源卡(manifest.cards.trace)时由 WritingAgentView 挂载:静态占位
 * fallback(「报告生成后可溯源」)无数据可数,也不给无溯源能力场景新增 citations 请求面。
 * refreshKey 镜像 useExplainability:切溯源页签/正文角标跳转/生成结束自增触发重拉,
 * 常驻实例不滞留挂载时点旧值;0 条/loading/failed 一律不渲染(宁缺勿错)。
 */
export default function TraceTabBadge({
  messages,
  thread,
  active,
  refreshKey,
}: {
  messages: Message[];
  thread: Thread;
  active: boolean;
  refreshKey?: number;
}) {
  const { items } = useWritingCitations(messages, thread, refreshKey);
  if (items.length === 0) return null;
  return (
    <span style={{
      fontSize: 10.5, lineHeight: '16px', padding: '0 5px', borderRadius: 8,
      background: active ? 'var(--sem-primary)' : 'var(--sem-border)', color: active ? '#fff' : 'var(--sem-text-secondary)',
    }}>{items.length}</span>
  );
}
