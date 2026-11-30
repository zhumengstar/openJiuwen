import type { InlineCiteRange } from '@/components/trace/CitationMarkdown';
import type { CitationItem } from '@/components/trace/contract';
import { cleanValue } from '@/components/trace/backendSources';

/**
 * EDD 正文值匹配回填(由 dryrun/edd-report/citationValueMatcher.ts 复制进 writingKit,
 * 方案 S0.2②:本地文件不移动,旧碎片 manifest 继续引用本地版本;本共享版供
 * gen-fragment 生成的 EDD profile 碎片经模板 renderBody 引用)。
 *
 * EDD 是 DB 拉取型:正文栏位值由模板回填,没有 LLM 产出的 [cite:] 标记。
 * 本匹配器在纯文本里找出与 citations.field_value 逐字一致的片段,给出
 * db:{ticketNo}:{sectionId} 区间,由 CitationMarkdown 转成行内角标——
 * 零后端改动(mvp 正文一字不动)。
 *
 * 防误标规则:
 *   1. 唯一命中:同一值出现在多条溯源(不同 citeId)时不标(歧义);
 *   2. 短枚举值不标(< 4 字符,如"男"/"否"到处都是);
 *   3. 长值优先:值互为包含时只标最长的(短值片段不重复标);
 *   4. 同一值在文本多处出现只标第一次(区间不重叠,角标不淹没正文)。
 *
 * 匹配用 indexOf 逐值扫描(字段值含正则特殊字符也安全)。
 */
const MIN_VALUE_LEN = 4;

export function buildMatchInline(items: CitationItem[]): (text: string) => InlineCiteRange[] {
  // 值 → citeId 集合;多条溯源同值 → 歧义,不标
  const byValue = new Map<string, Set<string>>();
  for (const it of items) {
    const v = cleanValue(it.snippet || '');
    if (v.length < MIN_VALUE_LEN) continue;
    const set = byValue.get(v);
    if (set) set.add(it.citeId);
    else byValue.set(v, new Set([it.citeId]));
  }
  const candidates = [...byValue.entries()]
    .filter(([, ids]) => ids.size === 1)
    .map(([value, ids]) => ({ value, citeId: [...ids][0] }))
    // 长值优先:短值若是某长值的子串,先被长值占位后自然跳过
    .sort((a, b) => b.value.length - a.value.length);

  return (text: string): InlineCiteRange[] => {
    const claimed: InlineCiteRange[] = [];
    for (const { value, citeId } of candidates) {
      const idx = text.indexOf(value);
      if (idx === -1) continue;
      const range = { start: idx, end: idx + value.length, citeId, keepText: true };
      // 与已占位区间(更长的值)重叠 → 跳过
      if (claimed.some((c) => range.start < c.end && c.start < range.end)) continue;
      claimed.push(range);
    }
    return claimed;
  };
}
