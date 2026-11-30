import { useEffect, useState } from 'react';
import { getOrFallback } from '@/services/request';

/**
 * 评分结果类型（TS 镜像后端 RatingResult snake_case 键，全可空容忍演进）。
 * 见 framework-sdk RatingResult.java / Python engine.synthesize()。
 */
export interface RatingDimensionView {
  key?: string;
  name?: string;
  axis?: string;
  tier?: string;
  score?: number | null;
  normalized?: number | null;
  rationale?: string;
  judge_std?: number | null;
}

export interface RatingSuggestionView {
  dim?: string;
  score?: number | null;
  impact?: number | null;
  rationale?: string;
}

export interface RatingResultView {
  report_type?: string;
  stake_tier?: string;
  headline?: number | null;
  quality_score?: number | null;
  credibility_score?: number | null;
  alpha?: number | null;
  gate?: string;
  dimensions?: RatingDimensionView[];
  suggestions?: RatingSuggestionView[];
  opinion?: string;
}

/** rating_event 事件行（时间线展示用，字段全可选防炸）。 */
export interface RatingEventView {
  runId?: string;
  action?: string;
  basis?: string;
  reasonCode?: string;
  createdAt?: string;
}

export interface RatingState {
  ratingEnabled: boolean;
  result: RatingResultView | null;
  events: RatingEventView[];
  loading: boolean;
}

const EMPTY: RatingState = { ratingEnabled: false, result: null, events: [], loading: false };

/**
 * 评分结果读回：GET /api/rating/sessions/{threadId}?agentId=（RatingController）。
 *
 * - ratingEnabled=false → 未勾选评分能力（占位）
 * - result=null（后端空占位 {}）→ 已启用但本会话尚未评分（占位：引导发「评一下分」）
 * - 404/网络异常 → fallback 空态（getOrFallback），不抛错
 * - refreshKey（v3《接下来行合并》§2.5）：外部自增触发重查（QaCard refreshKey 惯例）——
 *   写作视图流结束沿传 streamEndTick，评分/修订/优化轮跑完重读终态；旧调用方不传零破坏。
 */
export function useRatingResult(threadId?: string, agentId?: string, refreshKey?: number): RatingState {
  const [state, setState] = useState<RatingState>(EMPTY);
  useEffect(() => {
    if (!threadId || !agentId) {
      setState(EMPTY);
      return;
    }
    let alive = true;
    setState((s) => ({ ...s, loading: true }));
    getOrFallback<{ ratingEnabled?: boolean; result?: RatingResultView | Record<string, never>; events?: RatingEventView[] }>(
      `/api/rating/sessions/${encodeURIComponent(threadId)}?agentId=${encodeURIComponent(agentId)}`,
      {},
    ).then((d) => {
      if (!alive) return;
      // 后端无结果时 result 为空占位 {}（Map.of 不存 null）——归一为 null
      const result = d.result && Object.keys(d.result).length > 0 ? (d.result as RatingResultView) : null;
      setState({
        ratingEnabled: !!d.ratingEnabled,
        result,
        events: d.events ?? [],
        loading: false,
      });
    });
    return () => { alive = false; };
  }, [threadId, agentId, refreshKey]);
  return state;
}
