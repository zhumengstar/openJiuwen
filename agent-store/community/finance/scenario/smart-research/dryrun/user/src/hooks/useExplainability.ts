import { useEffect, useState } from 'react';
import { getOrFallback } from '@/services/request';

/**
 * 可解释性事件类型（event_log eventType；与 framework-sdk EventLog.TYPE_* 常量对齐）。
 */
export const EVENT_TYPE_LABELS: Record<string, string> = {
  QA_CHAPTER_GATE: '章级质检',
  QA_REPORT_GATE: '报告级质检',
  ARBITRATION_CONFLICT: '多源仲裁冲突',
  QA_RULE_OUTCOME: '规则判定',
  QA_OPTIMIZE: '质检优化',
  QA_DISMISS: '质检忽略',
  THOUGHT_STAGE: '思维链阶段',
};

/** event_log 事件行（GET /api/event-log/sessions/{tid} 返回的 events 元素，字段全可选防炸）。 */
export interface ExplainabilityEvent {
  correlationId?: string;
  eventType?: string;
  /** 质检批次/运行标识：一次手动质检=同一 runId（前端按此精确分质检批次；旧事件可能缺省） */
  runId?: string;
  basis?: string;
  reasonCode?: string;
  evidence?: string;
  artifact?: string;
  status?: string;
  qaGate?: string;
  level?: string;     // display=冲突/问题可见；audit=审计留痕
  eventKey?: string;
  createdAt?: string;
}

export interface ExplainabilityState {
  /** 存储已配置（lead 进程导出 REPORT_DB_* 或旧名 EDD_DB_*）；false=事件日志未落库（空态说明用） */
  enabled: boolean;
  total: number;
  /** eventType → 事件数（badge 分组计数） */
  counts: Record<string, number>;
  events: ExplainabilityEvent[];
  loading: boolean;
}

const EMPTY: ExplainabilityState = { enabled: false, total: 0, counts: {}, events: [], loading: false };

/**
 * 可解释性读回：GET /api/event-log/sessions/{threadId}?agentId=（EventLogController）。
 *
 * 事件日志是常驻基础设施（不占能力勾选位），端点不做勾选门控；agentId 仅归属校验。
 * 404/网络异常 → fallback 空态（getOrFallback），不抛错。
 *
 * refreshKey：外部切页签/重跑质检后可自增触发重新拉取——默认仅 [threadId, agentId]
 * 变化才 refetch，但 EDD「质检一下」在会话中途写事件，切到质检页签需同步刷新 badge。
 */
export function useExplainability(threadId?: string, agentId?: string, refreshKey?: number): ExplainabilityState {
  const [state, setState] = useState<ExplainabilityState>(EMPTY);
  useEffect(() => {
    if (!threadId || !agentId) {
      setState(EMPTY);
      return;
    }
    let alive = true;
    setState((s) => ({ ...s, loading: true }));
    getOrFallback<{ enabled?: boolean; total?: number; counts?: Record<string, number>; events?: ExplainabilityEvent[] }>(
      `/api/event-log/sessions/${encodeURIComponent(threadId)}?agentId=${encodeURIComponent(agentId)}`,
      {},
    ).then((d) => {
      if (!alive) return;
      setState({
        enabled: !!d.enabled,
        total: d.total ?? 0,
        counts: d.counts ?? {},
        events: d.events ?? [],
        loading: false,
      });
    });
    return () => { alive = false; };
  }, [threadId, agentId, refreshKey]);
  return state;
}

// ── 检查项目录（spec：质检透明化与免输入操作 2026-10-08 PR-B；三层定名对齐 2026-10-09 二轮拍板）──

/** 目录条目（GET /api/qa-catalog 下发；ruleType+中文名+一句话说明+六分类归属小签
 *  +机制（Phase A D2——「LLM 研判」小签用；旧版后端缺席时条目不带小签）。 */
export interface QaCatalogItem {
  ruleType: string;
  name: string;
  desc: string;
  category: string;
  categoryName: string;
  /** deterministic / llm_judge（与层两轴正交——报告级 8 项中 3 项是 LLM） */
  mechanism?: string;
}

/** 目录层（主分组，FRC 对外定名：章级/报告级/语义通读+生成期旁路——后端单源下发）。 */
export interface QaCatalogLayer {
  key: string;
  name: string;
  subtitle: string;
  items: QaCatalogItem[];
}

/** 六分类图例（key 与 rules[].category 同键空间——面板批次小签/入口计数用）。 */
export interface QaCatalogCategory {
  key: string;
  name: string;
}

export interface QaCatalogState {
  /** 目录拉取成功（false=旧版后端/网络失败 → 入口不渲染，页签降级为原视图） */
  loaded: boolean;
  /** 检查项总数（全部层 items 之和） */
  total: number;
  /** 生成期自动项数（write_rail 层——QualityWriteRail 旁路，目录仅披露存在） */
  writeRail: number;
  /** 层视图（目录 Modal 主分组） */
  layers: QaCatalogLayer[];
  /** 六分类图例 */
  categories: QaCatalogCategory[];
  /** ruleType → 层 key 全量映射（含非目录复核类型 metric_loser_value 等；端点
   *  layerByRuleType 单源优先，层条目推导兜底）——面板钻取行归层用（artifact.layer
   *  缺席的 legacy 事件按 ruleType 反查；仍未知兜底章级=镜像后端 layerOf） */
  layerByRuleType: Record<string, string>;
  /** ruleType → 机制 key 全量映射（Phase A D2/T5，与 layerByRuleType 同构；端点
   *  mechanismByRuleType 单源优先，条目 mechanism 推导兜底）——面板行级机制小签
   *  「仅 LLM 研判条目显示」按 ruleType 反查用（OQ-2 拍板降噪：确定性不标） */
  mechanismByRuleType: Record<string, string>;
  /** 机制 key → 展示名（确定性/LLM 研判；端点 mechanismNames 下发，前端零硬编码） */
  mechanismNames: Record<string, string>;
  /** 层 key → 层叙事图例（Phase A D4：层=范围×对照锚点；端点 layerIntents 下发） */
  layerIntents: Record<string, string>;
}

const CATALOG_EMPTY: QaCatalogState = {
  loaded: false, total: 0, writeRail: 0, layers: [], categories: [], layerByRuleType: {},
  mechanismByRuleType: {}, mechanismNames: {}, layerIntents: {},
};

/**
 * 检查项目录读回：GET /api/qa-catalog?agentId=（QaCatalogController）。
 *
 * 目录是静态声明非会话数据（两条链所有场景共用同一套检查项字典），按 agentId 拉一次即可
 * （无 refreshKey——不随质检批次变化）。失败/空目录 → loaded=false，调用方不渲染入口。
 */
export function useQaCatalog(agentId?: string): QaCatalogState {
  const [state, setState] = useState<QaCatalogState>(CATALOG_EMPTY);
  useEffect(() => {
    if (!agentId) {
      setState(CATALOG_EMPTY);
      return;
    }
    let alive = true;
    getOrFallback<{
      layers?: QaCatalogLayer[];
      categories?: QaCatalogCategory[];
      layerByRuleType?: Record<string, string>;
      mechanismByRuleType?: Record<string, string>;
      mechanismNames?: Record<string, string>;
      layerIntents?: Record<string, string>;
    }>(
      `/api/qa-catalog?agentId=${encodeURIComponent(agentId)}`,
      {},
    ).then((d) => {
      if (!alive) return;
      const layers = d.layers ?? [];
      // 层条目推导打底，端点 layerByRuleType 全量映射（含非目录复核类型）覆盖——单源在后端
      const layerByRuleType: Record<string, string> = {};
      layers.forEach((l) => l.items.forEach((it) => { layerByRuleType[it.ruleType] = l.key; }));
      Object.assign(layerByRuleType, d.layerByRuleType ?? {});
      // 机制映射同构：条目 mechanism 推导打底，端点 mechanismByRuleType 全量映射覆盖
      const mechanismByRuleType: Record<string, string> = {};
      layers.forEach((l) => l.items.forEach((it) => {
        if (it.mechanism) mechanismByRuleType[it.ruleType] = it.mechanism;
      }));
      Object.assign(mechanismByRuleType, d.mechanismByRuleType ?? {});
      const writeRailLayer = layers.find((l) => l.key === 'write_rail');
      setState({
        loaded: layers.length > 0,
        total: layers.reduce((n, l) => n + l.items.length, 0),
        writeRail: writeRailLayer ? writeRailLayer.items.length : 0,
        layers,
        categories: d.categories ?? [],
        layerByRuleType,
        mechanismByRuleType,
        mechanismNames: d.mechanismNames ?? {},
        layerIntents: d.layerIntents ?? {},
      });
    });
    return () => { alive = false; };
  }, [agentId]);
  return state;
}
