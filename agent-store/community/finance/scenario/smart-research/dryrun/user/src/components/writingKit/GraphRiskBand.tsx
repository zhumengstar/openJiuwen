import { useEffect, useMemo, useState } from 'react';
import type { Thread } from '@/types';
import { useExplainability } from '@/hooks/useExplainability';
import { useRatingResult } from '@/hooks/useRatingResult';
import {
  aggregateGraphRisk, type GraphRiskMeta, type RiskLevel, type RiskSegment,
} from './graphRisk';

/**
 * 推导图风险带（A 档主体 + B 档章行，spec doc/plans/推导图风险带-spec-2026-10-01.md §2.3/§2.4）。
 *
 * 三段信号横向排布各自如实自陈（规则判定/最近质检批次/评分+时效），整体色=最差段
 * （红＞琥珀＞绿＞灰），左缘色条+浅底呈现。纯渲染组件——状态机全在 graphRisk.ts（12 测试锁）。
 *
 * B 档章行（2026-10-04 拍板）：最新质检批次按章下钻的小签行——「哪章有风险」在带内直接回答
 * （此前要切质检页签人肉读事件流）。归位=correlationId 显式分桶（ch{N}→章行，报告门/跨章→
 * 「报告级」签），不落链列（字数/占位符类 finding 不属于任何链=C 档边界）；定向质检只列被检章。
 *
 * 诚实边界：链的红绿只含机械规则电池；QA 语义 finding（warning/fatal）、评分低维不进链
 * （不冒充链判定）——由本带承接「有风险却全绿」的可见性缺口（live 解剖样本 demo_tenant_006：
 * 章门 8 passed + 规则 6 warning，旧图全绿）。
 *
 * 数据三路全现成零重复：graph.meta 由 ExplainabilityGraphCard 已拉的图传入；
 * 质检/评分事件本卡自取（与 QaCard/RatingCard 同端点各拉一次=接受的双拉 trade-off，spec §2.4）。
 */
const LEVEL_COLOR: Record<RiskLevel, string> = {
  red: '#cf1322', amber: '#c0a24a', green: '#389e0d', muted: '#9aa1ad',
};
/** 带底色（aggregate 级别浅底，同卡内降级横幅的轻量样式语言） */
const LEVEL_BG: Record<RiskLevel, string> = {
  red: '#fff1f0', amber: '#fffbe6', green: '#f6ffed', muted: '#fafbfc',
};
const SEG_TITLE: Record<RiskSegment['key'], string> = {
  rules: '机械规则电池（schema 规则触发与判定）：链的红绿只含这一路信号，语义类风险看质检/评分段',
  qa: '最近一次质检批次（同一 runId）：门失败/致命=红 · 警告=琥珀 · 全过=绿；「未质检」=本会话还没跑过质检',
  rating: '评分门与时效：gate=FAIL 红；评分早于最近质检=琥珀追注（分数描述的是旧版报告状态）',
};

/** 章行小签状态符：✗失败/⚠警告/✓过（hint 不进符号，只进 tooltip——spec §2.2 hint 不进色阶）。 */
function chipSuffix(r: { fail: number; warn: number }): string {
  if (r.fail > 0) return `✗${r.fail}`;
  if (r.warn > 0) return `⚠${r.warn}`;
  return '✓';
}

function trunc(s: string | undefined, n: number): string {
  if (!s) return '';
  return s.length > n ? s.slice(0, n) + '…' : s;
}

/** B 档章行小签（章/报告级同款样式；纯渲染，状态在 graphRisk.chapterRows）。 */
function RiskChip({ label, level, row, title }: {
  label: string; level: RiskLevel; row: { fail: number; warn: number; hint: number; gateSummary?: string }; title: string;
}) {
  const parts = [title];
  if (row.gateSummary) parts.push(row.gateSummary);
  parts.push(`失败 ${row.fail} · 警告 ${row.warn}${row.hint > 0 ? ` · 提示 ${row.hint}（不进色阶）` : ''}`);
  return (
    <span
      title={parts.join('｜')}
      style={{
        display: 'inline-flex', alignItems: 'center', gap: 3, flexShrink: 0,
        padding: '0 6px', borderRadius: 4, fontSize: 10.5, lineHeight: '17px',
        color: LEVEL_COLOR[level], background: LEVEL_BG[level],
      }}
    >
      <span style={{ fontWeight: 600 }}>{label}</span>
      <span>{chipSuffix(row)}</span>
    </span>
  );
}

export default function GraphRiskBand({ thread, graphMeta, chapters, refreshKey }: {
  thread: Thread | null;
  graphMeta?: GraphRiskMeta | null;
  /** 章名表（卡片 graph.chapters 传入；图失败/零链时缺省→章签退「N·章」）。章名不可取自章门 basis——
   *  DD 侧 basis=「章级质检[chN]：…」总结句非章标题（live demo_tenant_006 实证），basis 只进 tooltip。 */
  chapters?: Array<{ chNum?: number; title?: string }> | null;
  refreshKey?: number;
}) {
  const qa = useExplainability(thread?.id, thread?.agent_type ?? undefined, refreshKey);
  const rating = useRatingResult(thread?.id, thread?.agent_type ?? undefined);
  // 首帧（effects 未跑）hooks 返回 EMPTY 且 loading=false——直接渲染会拿「未质检琥珀」
  // 闪一帧错色（空态不可与终态区分）。touched=任一 hook 进入过 loading 才渲染真色。
  const [touched, setTouched] = useState(false);
  useEffect(() => {
    if (qa.loading || rating.loading) setTouched(true);
  }, [qa.loading, rating.loading]);
  const summary = useMemo(() => aggregateGraphRisk({
    meta: graphMeta ?? null,
    qaEvents: qa.events,
    // enabled=false 且零事件=存储未落库（不可知≠还没跑，灰而非琥珀，graphRisk 测试⑧）
    qaDisabled: !qa.enabled && qa.events.length === 0,
    ratingResult: rating.result,
    ratingEvents: rating.events,
    ratingDisabled: !rating.ratingEnabled,
  }), [graphMeta, qa.enabled, qa.events, rating.ratingEnabled, rating.result, rating.events]);
  // 章名查表（chNum→title）：B 档章签标题来源；缺章名退「N·章」（图失败/零链时 chapters 无从取）
  const titleByCh = useMemo(() => {
    const m = new Map<number, string>();
    for (const c of chapters ?? []) {
      if (c.chNum != null && c.title) m.set(c.chNum, c.title);
    }
    return m;
  }, [chapters]);

  if (!thread) return null;
  // 占位只在该路「尚无任何真数据可示」时出现；后台刷新（有旧数据）保持旧色不闪占位
  const blank = !touched
    || (qa.loading && qa.events.length === 0)
    || (rating.loading && rating.result == null && rating.events.length === 0);
  if (blank) {
    return (
      <div style={{
        margin: '4px 14px 0', padding: '5px 10px', fontSize: 11.5, color: '#9aa1ad',
        background: '#fafbfc', borderLeft: '3px solid #dfe4f0', borderRadius: 6,
      }}>
        风险带数据载入中…
      </div>
    );
  }
  return (
    <div
      title="风险带=三路信号（规则判定·最近质检·评分）各自如实自陈；整体色=最差段（红＞琥珀＞绿＞灰）。链的红绿只含机械规则判定，语义类风险以质检/评分段为准"
      style={{
        display: 'flex', alignItems: 'flex-start', flexWrap: 'wrap', columnGap: 12, rowGap: 3,
        margin: '4px 14px 0', padding: '5px 10px', fontSize: 11.5,
        background: LEVEL_BG[summary.level], borderLeft: `3px solid ${LEVEL_COLOR[summary.level]}`,
        borderRadius: 6,
      }}
    >
      <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', columnGap: 12, rowGap: 2 }}>
        <span style={{ color: '#666', fontWeight: 600, flexShrink: 0 }}>风险</span>
        {summary.segments.map((seg) => (
          <span key={seg.key} title={SEG_TITLE[seg.key]} style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
            <span style={{
              width: 7, height: 7, borderRadius: '50%', flexShrink: 0,
              background: LEVEL_COLOR[seg.level],
              border: seg.level === 'muted' ? '1px solid #c6cdd9' : undefined,
            }} />
            <span style={{ color: LEVEL_COLOR[seg.level] }}>{seg.label}</span>
          </span>
        ))}
      </div>
      {/* B 档章行：最新批次按章下钻（width:100% 强制换行到第二行）。空批次/未质检不渲染——
          带子段已如实说「未质检」，章行无事可说；定向质检只列被检章（缺章不伪造灰签）。 */}
      {summary.chapters.length > 0 || summary.report ? (
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4, width: '100%', paddingTop: 1 }}>
          {summary.chapters.map((c) => (
            <RiskChip
              key={c.chNum}
              label={`${c.chNum}·${trunc(titleByCh.get(c.chNum), 6) || '章'}`}
              level={c.level}
              row={c}
              title={`第${c.chNum}章 ${titleByCh.get(c.chNum) ?? ''}（最新质检批次按章归位）`}
            />
          ))}
          {summary.report ? (
            <RiskChip
              label="报告级"
              level={summary.report.level}
              row={summary.report}
              title="报告门/跨章/未识别章归因（不强行落到任何章）（最新质检批次）"
            />
          ) : null}
        </div>
      ) : null}
    </div>
  );
}
