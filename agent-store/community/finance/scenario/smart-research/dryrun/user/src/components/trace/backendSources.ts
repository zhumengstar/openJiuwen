import type { CitationItem, CitationSourceKind } from './contract';

/**
 * 四源溯源后端响应 → 前端 CitationItem 的统一映射层(EDD/IVR 场景碎片共用)。
 *
 * 场景 hooks(eddCitations/IvrCitations)各自负责 URL/参数构造,拉回的
 * sources[] 统一交本文件归一,避免两份漂移的映射代码(样式统一任务收编)。
 */

/** CitationController sources[] 条目(四源统一平铺,字段名对齐 CitationItem)。 */
export interface BackendSource {
  citeId?: string;
  title?: string;
  source?: string; // 'db' | 'kb' | 'web' | 'api'(后端 CitationSource 小写)
  snippet?: string;
  link?: string;
  sectionId?: string;
  table?: string;
  column?: string;
  ticketNo?: string;
  // kb 源 payload
  chunkId?: string;
  docName?: string;
  // web 源 payload
  domain?: string;
  fetchedAt?: string;
  // api 源 payload
  method?: string;
  endpoint?: string;
  reqDigest?: string;
  respDigest?: string;
  status?: number;
  durationMs?: number;
}

/** traceability key → 源显示名(与 TRACE_MAP/SourceMeta 对齐)。 */
export const TRACE_KEY_LABELS: Record<string, string> = {
  db_field: '数据库',
  kb_cid: '知识库',
  web_link: '网页',
  api_source: '接口',
};

/** 剥掉后端 toCard 拼进 snippet 尾部的〔表.列 · 工单〕注记,只留字段值本身。 */
export function cleanValue(snippet: string): string {
  const i = snippet.indexOf('〔');
  return (i > -1 ? snippet.slice(0, i) : snippet).trim();
}

/** citeId 规范化:角标/证据卡组件靠 {source}:{id} 前缀解析,后端老数据裸 hash 时补前缀。 */
export function normalizeCiteId(citeId: string | undefined, source: CitationSourceKind): string {
  const raw = citeId || '';
  return /^(db|kb|web|api):/.test(raw) ? raw : `${source}:${raw}`;
}

/** 后端 sources[] → 统一 CitationItem[]。
 *
 * db 源:EDD 工单形态,citeId 前端自拼 db:{ticketNo}:{sectionId}(后端 db 条目
 * 无 citeId),snippet 剥〔…〕注记,携带 table/column/ticketNo;无 sectionId 跳过。
 * kb/web/api 源:直传 payload,citeId 裸 hash 时补 {source}: 前缀。
 * ticketNo:db 条目后端未带时的自拼兜底(EDD 场景必传,IVR 可不传)。 */
export function toCitationItems(sources: BackendSource[], ticketNo?: string): CitationItem[] {
  const out: CitationItem[] = [];
  for (const s of sources) {
    const kind = (s.source || 'web') as CitationSourceKind;
    if (kind === 'db') {
      if (!s.sectionId) continue;
      out.push({
        citeId: s.citeId
          ? normalizeCiteId(s.citeId, 'db')
          : `db:${s.ticketNo || ticketNo || ''}:${s.sectionId}`,
        source: 'db',
        sourceName: s.title || (ticketNo ? `EDD工单 ${ticketNo}` : s.title || ''),
        snippet: cleanValue(s.snippet || ''),
        link: s.link || undefined,
        sectionId: s.sectionId,
        table: s.table,
        column: s.column,
        ticketNo: s.ticketNo || ticketNo,
      });
      continue;
    }
    out.push({
      citeId: normalizeCiteId(s.citeId, kind),
      source: kind,
      sourceName: kind === 'kb' ? (s.title || s.docName || '') : (s.title || ''),
      snippet: s.snippet || '',
      link: s.link || undefined,
      sectionId: s.sectionId || undefined,
      title: s.title,
      chunkId: s.chunkId,
      docName: s.docName,
      domain: s.domain,
      fetchedAt: s.fetchedAt,
      method: s.method,
      endpoint: s.endpoint,
      reqDigest: s.reqDigest,
      respDigest: s.respDigest,
      status: s.status,
      durationMs: s.durationMs,
    });
  }
  return out;
}
