import { useEffect, useState } from 'react';
import type { Thread } from '@/types';
import { getOrFallback } from '@/services/request';

/**
 * EDD 事后反查可解释性推导图类型（TS 镜像 DerivationAnalyzer records，键名 snake_case）。
 *
 * 推导图 = 结论树：ch9 结论为根，汇入全报告逐条规则的四节点链（输入→规则→评估→产出）。
 * 每个节点是真实规则执行的产物（含中间证据 evidence），不是文案拼接。
 */

/** 推导图节点。cls: val(输入蓝)/rule(规则橙)/eval(评估紫,可带 nofire 灰)/out(产出绿,可带 unrecorded)/final(结论金边)。 */
export interface ExplainabilityNode {
  id: string;
  layer: number;
  col: number;
  cls: string;
  /** 节点角色：输入/规则/评估/产出/ch9 结论 */
  k: string;
  /** 节点值（短文本，卡面主展示） */
  v: string;
  /** 归属（skill 名 / sectionId） */
  tag: string;
  /** 长描述（详情面板） */
  detail: string;
  /** 规则实际读取的栏位 sid 列表 */
  fields: string[];
  /** 评估节点中间证据（fired/passed/result/各规则类型计算键），其余节点 null */
  evidence: Record<string, unknown> | null;
  /** 值来源语义（仅输入/产出节点有值，可选——SWR 旧缓存 JSON 无此字段不崩）：db_raw/db_normalized/cross_chapter/eval_conclusion/judgment_unrecorded/report_final/db_value */
  origin?: string;
  /** 卡面灰色辅行（展示层 decorateChain 注入，非后端字段）：规则节点=[英文类型, 阈值参数]，对齐原型三行卡面 */
  sub?: string[];
}

/** 单条规则推导链（四节点 + 归属章 + 规则定义）。 */
export interface ExplainabilityChain {
  id: string;
  chNum: number;
  chapterId: string;
  skillName: string;
  sectionId: string;
  sectionTitle: string;
  rule: Record<string, unknown>;
  fired: boolean;
  passed: boolean;
  nodes: ExplainabilityNode[];
  convergesTo: string;
}

/** 章节选择器数据。dependsOn=章间依赖章 id（账3：schema depends_on_chapters 派生；EDD/旧缓存无此键=undefined 不崩）。 */
export interface ExplainabilityChapterMeta {
  chNum: number;
  chapterId: string;
  skillName: string;
  title: string;
  chainCount: number;
  dependsOn?: string[];
}

/** 结论节点 + 依据口径。basedOn: rebuilt=基于产物重建 / unrecorded=判定产物未记录。 */
export interface ExplainabilityConclusion {
  node: ExplainabilityNode;
  basedOn: 'rebuilt' | 'unrecorded';
}

export interface ExplainabilityMeta {
  fieldCount?: number;
  chapterCount?: number;
  ruleEvaluated?: number;
  ruleNotFired?: number;
  ruleEmptySkipped?: number;
  ruleLlmsJudge?: number;
  /** 规则电池聚合三元组（后端 DerivationAnalyzer 已算好下发，此前前端未声明未消费——风险带 A 档接入） */
  ruleFired?: number | null;
  rulePassed?: number | null;
  ruleFailed?: number | null;
  reportGenerated?: boolean;
  /** 结论来源标签（后端按实际命中通道下发：「§9.4 栏位表」/「叙述段「五、结论」」；缺失=旧缓存走 §9.4 文案） */
  conclusionSource?: string | null;
  generatedAt?: string;
  fromMock?: boolean;
}

export interface HonestNoteRule {
  section?: string;
  type?: string;
}

export interface HonestNote {
  code: string;
  label: string;
  desc: string;
  fields?: string[];
  rules?: HonestNoteRule[];
}

/**
 * LLM 语义矛盾判定（consistency_note_required，TS 镜像 framework-sdk LlmsJudgeFinding record，camelCase）。
 * verdict 五态：consistent（一致）/ conflict_noted（矛盾已注明原因，合规）/
 * conflict_unnoted（矛盾未注明，缺陷）/ no_data（栏位或正文缺失）/ skipped（LLM 不可用）。
 * evidence = LLM prompt/response 原文（存库可审计，卡面不上传）。
 */
export interface LlmsJudgeFinding {
  sectionId: string;
  ruleType: string;
  verdict: string;
  confidence: number;
  basis: string;
  evidence: Record<string, unknown> | null;
}

export interface ExplainabilityGraph {
  conclusion: ExplainabilityConclusion;
  chapters: ExplainabilityChapterMeta[];
  chains: ExplainabilityChain[];
  meta: ExplainabilityMeta;
  honestNotes: HonestNote[];
  /** 该票 LLM 语义矛盾判定（llm_judgement 落库读回；无判定/未配置 → 空列表/缺省） */
  llmFindings?: LlmsJudgeFinding[];
}

export interface ExplainabilityGraphState {
  loading: boolean;
  /** 首拉是否完成（false 期间骨架；无 ticketNo 无请求可发立即置 true） */
  hasFetched: boolean;
  graph: ExplainabilityGraph | null;
  /** ok=false 的原因（agent-def 未找到/解析失败等），前端回退事件流 */
  error: string | null;
  ticketNo: string | null;
  /** 场景标识（后端 resp.scenario：edd=信贷报告 / dd=尽调）——前端据此切换 DD 文案与布局 */
  scenario?: string;
  /** 最近一次成功反查时间（ms epoch），供「已更新 HH:mm」新鲜度标注 */
  refreshedAt?: number;
}

const EMPTY: Omit<ExplainabilityGraphState, 'ticketNo'> = {
  loading: false,
  hasFetched: false,
  graph: null,
  error: null,
};

/** 从 thread 提取工单号：优先会话级持久化 ticket_no（权威），降级 TICKET\d+ 正则（兼容老会话）。 */
export function extractTicketNo(thread?: Thread | null): string | null {
  if (thread?.ticket_no) return thread.ticket_no;
  const re = /TICKET\d+/i;
  if (thread?.title) {
    const hit = re.exec(thread.title);
    if (hit) return hit[0].toUpperCase();
  }
  return null;
}

/** 模块级结果缓存（SWR / stale-while-revalidate）。 */
const GRAPH_CACHE = new Map<string, { graph: ExplainabilityGraph; at: number }>();
const GRAPH_CACHE_MAX = 12;

/**
 * 图可用判据（2026-10-27 客户侧白屏事故）：后端 `ok:true` 不代表图可用——混淆后的 SDK 里
 * record 丢掉 Record 属性/组件名时，Jackson 把 DerivationGraph 当空 POJO 序列化成 `{}`
 * （实测响应体 95B：`{"ticketNo":"...","ok":true,"graph":{}}`）。原判定 `d.ok && d.graph`
 * 会把 `{}` 当成功图缓存下来，卡片里 `graph.chains` 是 undefined → `for...of` 抛
 * TypeError → 整页白屏。
 * 这里以「chains 必须是数组」为最小结构契约：不满足 ⇒ 拒绝入缓存、拒绝当成功图展示，
 * 卡片降级到错误空态（如实提示「数据不完整」），而不是把空对象当真。
 */
function isUsableGraph(g: unknown): g is ExplainabilityGraph {
  return Array.isArray((g as Partial<ExplainabilityGraph> | null | undefined)?.chains);
}

function cacheKey(ticketNo: string, agentId: string, sessionId: string): string {
  return `${ticketNo}|${agentId}|${sessionId}`;
}

/**
 * 事后反查推导图读回（EDD/尽调共用）：GET /api/explainability/{ticketNo}?agentId=&sessionId=。
 *
 * - SWR：有缓存立即回放并后台刷新；刷新失败保留已展示结果（error 由卡片以横幅降级提示）
 * - ok=false 且无缓存 → error=reason（agent-def 不可解析/无 edd-chapter 技能等，回退过程事件流）
 * - 404/网络异常 → fallback { ok:false }（getOrFallback 不抛错）
 * - refreshKey：会话中途重跑/切页签后可自增重新拉取；手动刷新同机制
 */
export function useExplainabilityGraph(
  thread?: Thread | null,
  refreshKey?: number,
): ExplainabilityGraphState {
  const agentId = thread?.agent_type || '';
  // 路由键：有工单号用工单号（EDD）；无票会话（DD 尽调）退 thread.id 作请求 key——
  // 后端 GET /api/explainability/{key} 对 DD 场景把该 key 当 sessionId 读检索来源
  const ticketNo = extractTicketNo(thread) ?? thread?.id ?? null;
  const sessionId = thread?.id || '';

  const [state, setState] = useState<ExplainabilityGraphState>({
    ...EMPTY,
    ticketNo,
  });

  useEffect(() => {
    if (!ticketNo) {
      setState({ ...EMPTY, hasFetched: true, ticketNo });
      return;
    }
    if (!agentId) {
      // 有工单号无智能体 id：无法解析 skill schema，诚实提示（不是故障）
      setState({ ...EMPTY, hasFetched: true, error: '未识别到智能体，无法反查 skill 规则', ticketNo });
      return;
    }
    const key = cacheKey(ticketNo, agentId, sessionId);
    const cached = GRAPH_CACHE.get(key);
    let cancelled = false;
    // SWR 回放：命中缓存先展示（避免跨会话串图，未命中则清空旧图）；随后一律后台刷新
    setState((s) => ({
      ...s,
      loading: true,
      error: null,
      ticketNo,
      graph: cached ? cached.graph : null,
      hasFetched: s.hasFetched || !!cached,
      refreshedAt: cached ? cached.at : undefined,
    }));
    const url = `/api/explainability/${encodeURIComponent(ticketNo)}`
      + `?agentId=${encodeURIComponent(agentId)}`
      + (sessionId ? `&sessionId=${encodeURIComponent(sessionId)}` : '');
    getOrFallback<{ ok?: boolean; reason?: string; graph?: ExplainabilityGraph; scenario?: string }>(
      url,
      { ok: false, reason: '请求失败' },
    ).then((d) => {
      if (cancelled) return;
      if (d.ok && isUsableGraph(d.graph)) {
        const at = Date.now();
        // 缓存写入 + 容量淘汰（Map 保序，删最早的键）
        if (!GRAPH_CACHE.has(key) && GRAPH_CACHE.size >= GRAPH_CACHE_MAX) {
          const oldest = GRAPH_CACHE.keys().next().value;
          if (oldest !== undefined) GRAPH_CACHE.delete(oldest);
        }
        GRAPH_CACHE.set(key, { graph: d.graph, at });
        setState({ loading: false, hasFetched: true, graph: d.graph, error: null, ticketNo, scenario: d.scenario, refreshedAt: at });
      } else {
        // 降级：保留当前已展示的图（stale），横幅提示刷新失败；无图时卡片走错误空态。
        // ok:true 但结构不可用（见 isUsableGraph）= 后端序列化退化，给出可反馈的具体原因，
        // 不要笼统的「请求失败」——否则排障时会误查网络。
        const reason = d.ok && d.graph
          ? '推导图数据不完整（后端返回空结构，缺少 chains），已隐藏该图'
          : (d.reason || '反查不可用');
        setState((s) => ({ ...s, loading: false, hasFetched: true, error: reason, ticketNo, scenario: d.scenario }));
      }
    });
    return () => { cancelled = true; };
  }, [ticketNo, agentId, sessionId, refreshKey]);

  return state;
}
