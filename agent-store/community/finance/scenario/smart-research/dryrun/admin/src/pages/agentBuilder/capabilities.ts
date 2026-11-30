import type { KnowledgeBase, McpService, SkillItem } from '../../types';
import type { CapabilityState, RetrievalChannel } from './types';

/**
 * 扩展能力纯逻辑：MCP 关键词归类、可信网站白名单常量、溯源派生映射、
 * 质检技能候选过滤、def.capabilities 摘要行。
 * UI 在 CapabilityCard.tsx，序列化在 definition.ts。
 */

// ---- MCP 三类检索渠道的关键词自动归类（McpService 无类别字段，dryrun 前端规则） ----

export type McpCategory = 'database' | 'websearch' | 'api';

/**
 * 系统数据库保留 key：勾选「系统数据库」行时入 mcpNames 的占位值。
 * 非 MCP 协议服务，definition.ts 序列化时会过滤此 key，不进 def.tools / def.mcp。
 * 后端实际数据链路走 REST /api/citations 直查 JDBC（见 CitationController）。
 * （J2 挪自 CapabilityCard——definition.ts 序列化要消费此 key，原住所在 UI 组件里
 * 会把 antd 依赖链拖进纯逻辑测试 bundle，常量归纯逻辑文件。）
 */
export const PLATFORM_DB_KEY = '__platform_db__';

export const RETRIEVAL_CHANNELS: { key: RetrievalChannel; label: string; desc: string }[] = [
  { key: 'rag', label: 'RAG 知识库', desc: '知识库向量检索' },
  { key: 'mcp-database', label: 'MCP 数据库', desc: '数据库类 MCP 服务' },
  { key: 'mcp-websearch', label: 'MCP 网页搜索', desc: '联网搜索类 MCP 服务' },
  { key: 'mcp-api', label: 'MCP 接口', desc: '其余 API 类 MCP 服务' },
];

/** 归类顺序 database → websearch → api 兜底：先判 database，避免「数据库检索」误判 websearch。 */
export function classifyMcp(m: McpService): McpCategory {
  const text = `${m.name} ${m.description || ''}`.toLowerCase();
  if (/数据库|工商|行情|db|database/.test(text)) return 'database';
  if (/搜索|联网|web|search|bocha|tavily/.test(text)) return 'websearch';
  return 'api';
}

/** 检索渠道 → 已勾选 MCP 中归类命中的服务名列表。 */
export function mcpsForChannel(
  channel: RetrievalChannel,
  mcps: McpService[],
  selectedNames: string[]
): McpService[] {
  if (channel === 'rag') return [];
  const cat: McpCategory = channel === 'mcp-database' ? 'database' : channel === 'mcp-websearch' ? 'websearch' : 'api';
  return mcps.filter((m) => selectedNames.includes(m.name) && classifyMcp(m) === cat);
}

/** 渠道 key → 展示名（预览/发布页用）。 */
export const CHANNEL_LABELS: Record<string, string> = Object.fromEntries(
  RETRIEVAL_CHANNELS.map((c) => [c.key, c.label]),
);

export function channelLabel(channel: RetrievalChannel): string {
  return CHANNEL_LABELS[channel] || channel;
}

/** 已启用渠道 → 勾选资源名列表（rag=知识库，mcp-*=归类命中的已勾 MCP），供预览/发布页按渠道展示。 */
export function resourcesForChannel(
  channel: RetrievalChannel,
  kbs: KnowledgeBase[],
  kbNames: string[],
  mcps: McpService[],
  mcpNames: string[],
): string[] {
  if (channel === 'rag') return kbNames;
  return mcpsForChannel(channel, mcps, mcpNames).map((m) => m.name);
}

// ---- 可信网站白名单（前端常量：金融公信力站点，dryrun 无白名单 API） ----

export interface TrustedSite {
  name: string;
  domain: string;
}

/**
 * 可信网站默认候选（可增删，候选列表编辑态在 WizardState.trustedSiteOptions）。
 * 按信源类型分组展示；平铺数组由分组推导（单一数据源，发布/回灌/模板消费平铺形态）。
 * 分组口径：披露/交易 9 + 评级机构 6 + 财经媒体 9 + 征信/企业信息 2 + 行业协会 3 + 境外监管 1 = 30。
 * 新增域示例用裸域（后缀匹配含 www 子域）。
 */
export const TRUSTED_SITE_GROUPS: { label: string; sites: TrustedSite[] }[] = [
  {
    label: '披露 / 交易',
    sites: [
      { name: '示例交易所A', domain: 'example-exchange-a.example.com' },
      { name: '示例交易所B', domain: 'example-exchange-b.example.com' },
      { name: '示例交易所C', domain: 'example-exchange-c.example.com' },
      { name: '示例交易所D', domain: 'example-exchange-d.example.com' },
      { name: '示例交易所E', domain: 'example-exchange-e.example.com' },
      { name: '示例交易所F', domain: 'example-exchange-f.example.com' },
      { name: '示例交易所G', domain: 'example-exchange-g.example.com' },
      { name: '示例交易所H', domain: 'example-exchange-h.example.com' },
      { name: '示例交易所I', domain: 'example-exchange-i.example.com' },
    ],
  },
  {
    label: '评级机构',
    sites: [
      { name: '示例评级机构A', domain: 'example-rating-a.example.com' },
      { name: '示例评级机构B', domain: 'example-rating-b.example.com' },
      { name: '示例评级机构C', domain: 'example-rating-c.example.com' },
      { name: '示例评级机构D', domain: 'example-rating-d.example.com' },
      { name: '示例评级机构E', domain: 'example-rating-e.example.com' },
      { name: '示例评级机构F', domain: 'example-rating-f.example.com' },
    ],
  },
  {
    label: '财经媒体',
    sites: [
      { name: '示例财经媒体A', domain: 'example-media-a.example.com' },
      { name: '示例财经媒体B', domain: 'example-media-b.example.com' },
      { name: '示例财经媒体C', domain: 'example-media-c.example.com' },
      { name: '示例财经媒体D', domain: 'example-media-d.example.com' },
      { name: '示例财经媒体E', domain: 'example-media-e.example.com' },
      { name: '示例财经媒体F', domain: 'example-media-f.example.com' },
      { name: '示例财经媒体G', domain: 'example-media-g.example.com' },
      { name: '示例财经媒体H', domain: 'example-media-h.example.com' },
      { name: '示例财经媒体I', domain: 'example-media-i.example.com' },
    ],
  },
  {
    label: '征信 / 企业信息',
    sites: [
      { name: '示例企业信息服务A', domain: 'example-data-a.example.com' },
      { name: '示例企业信息服务B', domain: 'example-data-b.example.com' },
    ],
  },
  {
    label: '行业协会',
    sites: [
      { name: '示例行业协会A', domain: 'example-association-a.example.com' },
      { name: '示例行业协会B', domain: 'example-association-b.example.com' },
      { name: '示例行业协会C', domain: 'example-association-c.example.com' },
    ],
  },
  {
    label: '境外监管',
    sites: [
      { name: '示例监管机构A', domain: 'example-regulator-a.example.com' },
    ],
  },
];

/** 平铺候选（由分组推导；发布/回灌/模板消费平铺形态）。 */
export const TRUSTED_SITE_OPTIONS: TrustedSite[] = TRUSTED_SITE_GROUPS.flatMap((g) => g.sites);

// ---- 溯源：与检索渠道一一对应，自动派生 ----

export const TRACE_MAP: Record<RetrievalChannel, { label: string; key: string }> = {
  rag: { label: '知识库引用（chunk 级 cid）', key: 'kb_cid' },
  'mcp-database': { label: '数据表/字段来源标注', key: 'db_field' },
  'mcp-websearch': { label: '网页链接 + 抓取时间', key: 'web_link' },
  'mcp-api': { label: '接口来源 + 调用时间', key: 'api_source' },
};

// ---- 质检技能候选：技能 name/中文名/description 关键词过滤（生产实测恰好命中 edd/ivr 两个 quality-gate） ----

export const QC_KEYWORDS = ['质检', '校验', '审核', '质量', 'quality', 'rule', 'check'];

/** 质检类技能候选（供质检区下拉；正文在 ZIP 无接口，按 name+中文名+description 关键词匹配）。 */
export function qualitySkillCandidates(skills: SkillItem[]): SkillItem[] {
  return skills.filter((s) => {
    const text = `${s.name} ${s.skillNameCn || ''} ${s.description || ''}`.toLowerCase();
    return QC_KEYWORDS.some((k) => text.includes(k.toLowerCase()));
  });
}

// ---- 多源仲裁：策略三选一 + 平局排序（值域契约与后端 ArbitrationRules.from 同 PR 锁定） ----

export const ARBITRATION_STRATEGIES = [
  { key: 'mark_conflict', label: '标记存疑', desc: '低权威值加「数据存疑待核」标记保留进材料，冲突可见可审计' },
  { key: 'prefer_authority', label: '自动取权威', desc: '直接采信权威方，落败值丢弃（仅事件日志留痕）' },
  { key: 'llm_adjudicate', label: '交 LLM 裁决', desc: '保留存疑标记，并向写作模型注入裁决指令' },
] as const;

export const ARBITRATION_SORTS = [
  { key: 'timestamp', label: '时间戳', desc: '同权威等级内后写优先（LWW）' },
  { key: 'credibility', label: '可信度', desc: '按信源可信度档位，未标注视为最低' },
] as const;

/** 权威等级固定不可配（后端 MultiSourceArbiter.authorityOf 锁定）。 */
export const ARBITRATION_AUTHORITY = '用户输入 > 数据库 > 知识库 > 接口/API > 联网搜索';

export type ArbitrationStrategyKey = (typeof ARBITRATION_STRATEGIES)[number]['key'];

/** 规则数组中的策略 token（取首命中）；仅排序 token 或空数组时回落缺省 mark_conflict（存量 ["timestamp"] 兼容，与后端缺省一致）。 */
export function arbitrationStrategyOf(list: string[]): ArbitrationStrategyKey {
  for (const s of ARBITRATION_STRATEGIES) {
    if (list.includes(s.key)) return s.key;
  }
  return 'mark_conflict';
}

/** 规则数组中的排序 token（按数组顺序=优先级；空 = 后端缺省 timestamp）。 */
export function arbitrationSortsOf(list: string[]): string[] {
  return ARBITRATION_SORTS.map((s) => s.key).filter((k) => list.includes(k));
}

// ---- 默认值与摘要（预览/发布页共用） ----

export function defaultCapabilities(): CapabilityState {
  return {
    retrieval: ['rag'],
    arbitration: [],
    trustedSites: [],
    sourceCredibility: [],
    traceability: true,
    searchProvider: undefined, // 检索源定向：默认不选 = 平台默认源（存量行为）
    qualityCheck: false,
    thoughtChain: false,
    rating: false,
  };
}

const ARBITRATION_STRATEGY_LABELS: Record<string, string> = Object.fromEntries(
  ARBITRATION_STRATEGIES.map((s) => [s.key, s.label]),
);
const ARBITRATION_SORT_LABELS: Record<string, string> = Object.fromEntries(
  ARBITRATION_SORTS.map((s) => [s.key, s.label]),
);

/** 仲裁摘要（预览/发布页与 capSummaryLines 共用）：策略取首命中缺省 mark_conflict，排序缺省时间戳。 */
export function arbitrationSummary(cap: Pick<CapabilityState, 'arbitration'>): string {
  if (cap.arbitration.length === 0) return '关';
  const strategyKey = arbitrationStrategyOf(cap.arbitration);
  const sorts = arbitrationSortsOf(cap.arbitration);
  const sortText = sorts.length > 0 ? sorts.map((s) => ARBITRATION_SORT_LABELS[s] || s).join('、') : '时间戳';
  return `开（策略：${ARBITRATION_STRATEGY_LABELS[strategyKey] || strategyKey}｜排序：${sortText}）`;
}

/**
 * 「检索：…｜仲裁：…」摘要行，供预览与发布页复用。
 * @param qualitySkillName 已绑质检技能展示名（中文名优先；undefined = 未绑定）。
 */
export function capSummaryLines(cap: CapabilityState, qualitySkillName?: string): { label: string; value: string }[] {
  const retrieval = cap.retrieval.length > 0 ? cap.retrieval.map((c) => CHANNEL_LABELS[c] || c).join('、') : '未启用';
  const arbitration = arbitrationSummary(cap);
  const trusted = cap.trustedSites.length > 0 ? `开（白名单 ${cap.trustedSites.length} 个站点）` : '关';
  const trace = !cap.traceability
    ? '已关闭'
    : cap.retrieval.length > 0
      ? cap.retrieval.map((c) => TRACE_MAP[c].label).join('、')
      : '未启用检索，无溯源';
  const quality = !cap.qualityCheck
    ? '关'
    : qualitySkillName ? `开（技能：${qualitySkillName}）` : '开';
  return [
    { label: '检索渠道', value: retrieval },
    { label: '多源仲裁', value: arbitration },
    { label: '可信网站', value: trusted },
    { label: '溯源（自动）', value: trace },
    { label: '质检', value: quality },
    { label: '可解释性', value: cap.thoughtChain ? '开' : '关' },
    { label: '评分', value: cap.rating ? '开' : '关' },
  ];
}
