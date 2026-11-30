/**
 * 四源溯源统一契约(前端)。
 *
 * 计划:tasks/plan.md「SDK 封装与编排对接对齐」——四源 = 一个 SDK 门面、四种
 * provider、四个门控 key、一套交互骨架。本文件是前端侧的单一契约源:
 * 类型、citeId 命名规范、正文标记语法、旧格式兼容映射、源元数据。
 *
 * 门控(编排页 → 运行时,复用既有):agent-def 勾选检索渠道 → TRACE_MAP 派生
 *   rag→kb_cid / mcp-database→db_field / mcp-websearch→web_link / mcp-api→api_source
 * → 溯源端点按 key 门控返回。未勾的源不出现在溯源面板分组里。
 */

/** 四源类型(对应 framework-sdk CitationSource,DB/KB/WEB/API;USER_INPUT 不进溯源面板)。 */
export type CitationSourceKind = 'db' | 'kb' | 'web' | 'api';

/**
 * 四源统一溯源条目。字段平铺(demo 期务实;SDK 统一重构时收进 payload 结构)。
 *
 * citeId 命名规范:`{source}:{id}`——
 *   db:{ticketNo}:{sectionId}(如 db:TICKET001:1.2,与后端 CitationRecord.db 一致)
 *   kb:{chunkId}(如 kb:ivr_demo_00001)
 *   web:{urlHash}(如 web:9f2c1a)
 *   api:{callHash}(如 api:7e01b3)
 */
export interface CitationItem {
  citeId: string;
  source: CitationSourceKind;
  /** 展示名:示例工单 TICKET001 / 示例招股书.pdf / 示例网 / 示例工商信息查询API */
  sourceName: string;
  /** 摘要/字段值(角标 hover 预览复用此字段,60 字截断由渲染层做) */
  snippet: string;
  /** 外链:WEB=网页地址;KB=源文档;DB/API 一般为空 */
  link?: string;
  createdAt?: string;
  /** 报告章节编号(如 1.2,DB 源按此对齐报告结构排序) */
  sectionId?: string;

  // ---- db 源 payload ----
  table?: string;
  column?: string;
  ticketNo?: string;

  // ---- kb 源 payload ----
  chunkId?: string;
  docName?: string;
  breadcrumb?: string;
  page?: number;

  // ---- web 源 payload ----
  title?: string;
  domain?: string;
  fetchedAt?: string;

  // ---- api 源 payload ----
  method?: string;
  endpoint?: string;
  reqDigest?: string;
  respDigest?: string;
  status?: number;
  durationMs?: number;
}

/** 源显示元数据(角标/证据卡/分组头共用;图标在组件层按 source 映射 antd 图标)。
 *  color 供 antd Tag 用;hex/bg 供自绘角标/高亮底色用(antd preset 色系)。 */
export const SOURCE_META: Record<
  CitationSourceKind,
  { label: string; color: string; hex: string; bg: string }
> = {
  db: { label: '数据库', color: 'blue', hex: '#1677ff', bg: '#e6f4ff' },
  kb: { label: '知识库', color: 'purple', hex: '#722ed1', bg: '#f9f0ff' },
  web: { label: '网页', color: 'cyan', hex: '#13c2c2', bg: '#e6fffb' },
  api: { label: '接口', color: 'orange', hex: '#fa8c16', bg: '#fff7e6' },
};

/** 统一分组组序(固定,稳定心智位置;plan 决议 3)。 */
export const SOURCE_ORDER: CitationSourceKind[] = ['db', 'kb', 'web', 'api'];

/** citeId 解析:`db:TICKET001:1.2` → { source:'db', id:'TICKET001:1.2' };非法返回 null。 */
export function parseCiteId(citeId: string): { source: CitationSourceKind; id: string } | null {
  const m = /^(db|kb|web|api):(.+)$/.exec(citeId || '');
  return m ? { source: m[1] as CitationSourceKind, id: m[2] } : null;
}

/**
 * 旧格式归一(渲染层收口,旧报告不坏):
 *   `ivr_xxx`(IVR chunk cid)→ kb:ivr_xxx
 *   `uuid`(prospectus chunk id)→ kb:{uuid}
 *   已带源前缀的原样返回。
 */
export function toCiteId(raw: string): string {
  if (!raw) return '';
  if (/^(db|kb|web|api):/.test(raw)) return raw;
  if (/^ivr_/.test(raw)) return `kb:${raw}`;
  if (/^[0-9a-fA-F-]{36}$/.test(raw)) return `kb:${raw}`;
  return raw;
}

/**
 * 正文溯源标记统一扫描正则(渲染层用,三格式合一):
 *   新统一: [cite:db:TICKET001:1.2]
 *   IVR 旧: [ivr_xxx]
 *   prospectus 旧: [uuid]
 * match[1] 统一经 toCiteId 归一为 citeId。
 */
export const CITATION_MARK_RE =
  /\[cite:((?:db|kb|web|api):[^\]]+)\]|\[(ivr_[^\]]+)\]|(\[[0-9a-fA-F-]{36}\])/g;

/** 从 CITATION_MARK_RE 的 match 结果取原始 id(未归一)。 */
export function markMatchToRawId(m: RegExpExecArray): string {
  return m[1] || m[2] || m[3]?.slice(1, -1) || '';
}
