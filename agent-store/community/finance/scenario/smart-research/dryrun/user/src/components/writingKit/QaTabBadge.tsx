import { LoadingOutlined } from '@ant-design/icons';
import { latestQaBatch, qaSegment } from './graphRisk';
import type { RiskQaEvent } from './graphRisk';
import type { ExplainabilityEvent } from '@/hooks/useExplainability';

/**
 * 质检页签徽标三态（spec 2026-10-12 P0a，修 MINOR9「从未质检与无徽标不可辨」）：
 *   未质检（灰「未质检」） / 质检中（蓝 spinner） / 已质检（红/琥珀/绿 ·「N 项」）。
 *
 * 已质检态取「最新批次」最差态——批次判定/色阶判据与推导图风险带单源
 * （graphRisk.latestQaBatch/qaSegment：runId 精确分组取最新组，旧批 fatal
 * 不污染新批全过）。「已质检」只认真质检事件（REAL_QA 三类）——QA_OPTIMIZE/
 * QA_DISMISS 回执不算，否则一键修正回执会让灰签误亮成已质检态。
 * pending 口径 = RULE_OUTCOME fatal+warning（OQ-4 拍板，与完成卡一致；hint 不进计数）；
 * gate 失败但零行级 finding → 红「!」（门失败而无待处理行）。
 */
export type QaTabBadgeState =
  | { kind: 'never' }
  | { kind: 'running' }
  | { kind: 'done'; level: 'red' | 'amber' | 'green'; pending: number };

export function qaTabState(events: ExplainabilityEvent[] | undefined, running = false): QaTabBadgeState {
  if (running) return { kind: 'running' };
  const batch = latestQaBatch(events ?? []);
  if (batch.length === 0) return { kind: 'never' };
  const seg = qaSegment(batch);
  const pending = batch.filter((e) =>
    e.eventType === 'QA_RULE_OUTCOME' && (e.status === 'fatal' || e.status === 'warning')).length;
  // 非空 batch 的 qaSegment 只出 red/amber/green（muted 仅空批+qaDisabled 分支）——三元收窄给类型系统
  return { kind: 'done', level: seg.level === 'muted' ? 'green' : seg.level, pending };
}

const BADGE_BASE: React.CSSProperties = {
  fontSize: 10.5, lineHeight: '16px', padding: '0 5px', borderRadius: 8, flexShrink: 0, whiteSpace: 'nowrap',
};

/** 页签徽标渲染（纯展示；语义色常驻不随 active 淡出——常驻可见性正是本组件的存在理由）。 */
export default function QaTabBadge({ state }: { state: QaTabBadgeState }) {
  if (state.kind === 'never') {
    return <span style={{ ...BADGE_BASE, background: 'var(--sem-border)', color: 'var(--sem-text-secondary)' }}>未质检</span>;
  }
  if (state.kind === 'running') {
    return <LoadingOutlined spin style={{ fontSize: 11, color: 'var(--sem-primary)' }} />;
  }
  const text = state.level === 'green' ? '✓' : state.pending > 0 ? `${state.pending} 项` : '!';
  const background = state.level === 'red' ? 'var(--sem-error)'
    : state.level === 'amber' ? 'var(--sem-warning)' : 'var(--sem-success)';
  return <span style={{ ...BADGE_BASE, background, color: '#fff' }}>{text}</span>;
}
