import { TrophyOutlined, CheckCircleFilled, WarningFilled, CloseCircleFilled } from '@ant-design/icons';
import { Typography } from 'antd';
import ReactECharts from 'echarts-for-react';
import type { Thread } from '@/types';
import { useRatingResult } from '@/hooks/useRatingResult';
import type { RatingResultView, RatingDimensionView } from '@/hooks/useRatingResult';
import { SEM, FONT } from '@/design-tokens';

/**
 * 评分卡（右栏工作区「评分」页签内容，框架固定布局）。
 *
 * 数据链路：useRatingResult(thread.id, thread.agent_type) → RatingController
 * → rating_event 表（CheckReportRatingTool 落库，L2 RatingEventRecorder）。
 * agentId 用 thread.agent_type（DB 基础 id）：RatingController 对注册实例 id（基础id_时间戳）
 * 有前缀兜底定位，无需上层再解精确 id。
 *
 * 三态：
 *  - 未启用评分能力（编排页未勾 rating）→ 占位说明
 *  - 已启用无结果 → 占位 + 引导发「评一下分」
 *  - 有结果 → headline/gate + 质量/可信度双分 + 维度表 + 建议 + opinion + 事件条数
 */

const GATE_STYLE: Record<string, { color: string; bg: string; label: string }> = {
  PASS: { color: SEM.success, bg: SEM.successBg, label: '合规门 PASS' },
  WARN: { color: SEM.warning, bg: SEM.warningBg, label: '合规门 WARN' },
  FAIL: { color: SEM.error, bg: SEM.errorBg, label: '合规门 FAIL' },
};

function gateIcon(gate: string) {
  if (gate === 'PASS') return <CheckCircleFilled style={{ color: SEM.success }} />;
  if (gate === 'FAIL') return <CloseCircleFilled style={{ color: SEM.error }} />;
  return <WarningFilled style={{ color: SEM.warning }} />;
}

/** 分数配色：≥80 深绿 / ≥60 柔和金 / <60 深红（FRC UI 2026-10-08 语义色柔化，对比度 AA）。 */
function scoreColor(v: number): string {
  if (v >= 80) return SEM.success;
  if (v >= 60) return SEM.warning;
  return SEM.error;
}

const EMPTY_DIV_STYLE = { flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center', color: SEM.textTertiary, fontSize: FONT.title } as const;

/** 维度雷达图（echarts）：dimensions.normalized 为 0-100 归一值，6 维雷达直观对比强弱维度。
 *  null/缺失归一值按 0 兜底（表格态显示「—」，图表必须数值）。 */
function radarOption(dimensions: RatingDimensionView[]): Record<string, unknown> {
  return {
    radar: {
      indicator: dimensions.map((d) => ({ name: d.name || d.key || '维度', max: 100 })),
      shape: 'polygon',
      axisName: { color: SEM.textSecondary, fontSize: FONT.body },
      splitArea: { areaStyle: { color: [SEM.bandBg, '#fff'] } },
      splitLine: { lineStyle: { color: SEM.borderLight } },
      axisLine: { lineStyle: { color: SEM.borderLight } },
    },
    series: [
      {
        type: 'radar',
        data: [
          {
            value: dimensions.map((d) => d.normalized ?? 0),
            name: '维度得分',
            areaStyle: { color: 'rgba(23, 107, 117, 0.15)' },
            lineStyle: { color: SEM.primary, width: 2 },
            itemStyle: { color: SEM.primary },
          },
        ],
      },
    ],
  };
}

function ResultBlock({ result }: { result: RatingResultView }) {
  const gate = result.gate || '';
  const gateStyle = GATE_STYLE[gate] || { color: '#666', bg: '#fafafa', label: gate || '合规门未知' };
  const dimensions = result.dimensions ?? [];
  const suggestions = result.suggestions ?? [];
  return (
    <div style={{ padding: '14px 16px', overflow: 'auto', flex: 1 }}>
      {/* 顶条：headline 总分 + 合规门 */}
      <div style={{ display: 'flex', alignItems: 'center', gap: 14 }}>
        <TrophyOutlined style={{ fontSize: 30, color: scoreColor(result.headline ?? 0) }} />
        <div>
          <div style={{ fontSize: 30, fontWeight: 700, lineHeight: 1.1, color: scoreColor(result.headline ?? 0) }}>
            {result.headline ?? '—'}
            <span style={{ fontSize: FONT.body, fontWeight: 400, color: SEM.textSecondary, marginLeft: 2 }}>分</span>
          </div>
          <div style={{ fontSize: FONT.body, color: SEM.textSecondary }}>
            {[result.report_type, result.stake_tier].filter(Boolean).join(' · ') || '综合评分'}
          </div>
        </div>
        <div style={{ marginLeft: 'auto', padding: '4px 10px', borderRadius: 6, fontSize: FONT.body, fontWeight: 600, background: gateStyle.bg, color: gateStyle.color }}>
          {gateIcon(gate)} {gateStyle.label}
        </div>
      </div>
      {/* headline 口径提示（strict 档合规<60 时 Python 归 0，默认基准可能不适配——与 check_report_rating 播报口径一致） */}
      {(result.headline ?? 100) < 60 && (
        <div style={{ fontSize: FONT.meta, color: SEM.warning, marginTop: 8, lineHeight: 1.6 }}>
          ⚠ 低分可能受默认评分基准影响（strict 档下合规 &lt;60 总分归 0），基准口径见评分建议。
        </div>
      )}
      {/* 双分条 */}
      <div style={{ display: 'flex', gap: 10, marginTop: 12 }}>
        {[
          { label: '质量分', value: result.quality_score },
          { label: '可信度', value: result.credibility_score },
        ].map(({ label, value }) => (
          <div key={label} style={{ flex: 1, border: `1px solid ${SEM.divider}`, borderRadius: 8, padding: '8px 12px', background: '#fff' }}>
            <div style={{ fontSize: FONT.body, color: SEM.textSecondary }}>{label}</div>
            <div style={{ fontSize: 20, fontWeight: 600, color: value == null ? SEM.textTertiary : scoreColor(value) }}>
              {value ?? '—'}
            </div>
          </div>
        ))}
      </div>
      {/* 维度雷达图（≥3 维才画，缺归一值按 0 兜底；与表格共存，图表看形状、表格看依据） */}
      {dimensions.length > 2 && (
        <div style={{ marginTop: 12 }}>
          <div style={{ fontSize: FONT.strong, fontWeight: 600, marginBottom: 6 }}>维度雷达</div>
          <ReactECharts option={radarOption(dimensions)} style={{ height: 200 }} />
        </div>
      )}
      {/* 分维度表 */}
      {dimensions.length > 0 && (
        <div style={{ marginTop: 12 }}>
          <div style={{ fontSize: FONT.strong, fontWeight: 600, marginBottom: 6 }}>分维度得分</div>
          {dimensions.map((d, i) => (
            <div key={d.key || i} style={{ borderBottom: `1px solid ${SEM.divider}`, padding: '6px 0' }}>
              <div style={{ display: 'flex', alignItems: 'baseline', gap: 8 }}>
                <span style={{ fontSize: FONT.strong, fontWeight: 500 }}>{d.name || d.key}</span>
                {d.tier && <span style={{ fontSize: FONT.meta, color: SEM.textSecondary }}>{d.tier}</span>}
                <span style={{ marginLeft: 'auto', fontSize: FONT.strong, fontWeight: 600, color: d.normalized == null ? SEM.textTertiary : scoreColor(d.normalized) }}>
                  {d.normalized ?? '—'}
                </span>
              </div>
              {/* rationale 默认折叠两行（「一大堆字」主源——长依据不折叠会淹没维度表；antd
                  Typography ellipsis expandable，展开/收起就地切换） */}
              {d.rationale && (
                <Typography.Paragraph
                  style={{ fontSize: FONT.body, color: SEM.textTertiary, marginTop: 2, marginBottom: 0, lineHeight: 1.6 }}
                  ellipsis={{ rows: 2, expandable: true, symbol: (expanded: boolean) => (expanded ? '收起' : '展开') }}
                >
                  {d.rationale}
                </Typography.Paragraph>
              )}
            </div>
          ))}
        </div>
      )}
      {/* 改进建议 */}
      {suggestions.length > 0 && (
        <div style={{ marginTop: 12 }}>
          <div style={{ fontSize: FONT.strong, fontWeight: 600, marginBottom: 6 }}>改进建议</div>
          {suggestions.map((s, i) => (
            <div key={i} style={{ fontSize: FONT.body, color: SEM.textSecondary, marginBottom: 6, lineHeight: 1.6 }}>
              <span style={{ color: SEM.primary, fontWeight: 500 }}>{s.dim || '综合'}</span>
              {s.score != null && <span style={{ color: SEM.textTertiary }}>（现 {s.score} 分）</span>}
              ：{s.rationale}
            </div>
          ))}
        </div>
      )}
      {/* opinion 评语 */}
      {/* opinion 评语限高滚动（长评语不推爆页签） */}
      {result.opinion && (
        <div style={{ marginTop: 12, fontSize: FONT.body, color: SEM.textSecondary, lineHeight: 1.7, background: SEM.bandBg, borderRadius: 8, padding: '10px 12px', maxHeight: 120, overflow: 'auto' }}>
          {result.opinion}
        </div>
      )}
    </div>
  );
}

export default function RatingCard({ thread }: { thread: Thread | null }) {
  const { ratingEnabled, result, events, loading } = useRatingResult(thread?.id, thread?.agent_type ?? undefined);
  if (loading && !result) {
    return <div style={EMPTY_DIV_STYLE}><div>评分加载中…</div></div>;
  }
  if (!ratingEnabled) {
    return (
      <div style={EMPTY_DIV_STYLE}>
        <div style={{ textAlign: 'center' }}>
          <TrophyOutlined style={{ fontSize: 32, marginBottom: 12, display: 'block' }} />
          <div>未启用评分能力</div>
          <div style={{ fontSize: FONT.meta, color: SEM.textTertiary, marginTop: 4 }}>管理端编排页勾选「启用评分」后可用</div>
        </div>
      </div>
    );
  }
  if (!result) {
    return (
      <div style={EMPTY_DIV_STYLE}>
        <div style={{ textAlign: 'center' }}>
          <TrophyOutlined style={{ fontSize: 32, marginBottom: 12, display: 'block' }} />
          <div>暂无评分</div>
          <div style={{ fontSize: FONT.meta, color: SEM.textTertiary, marginTop: 4 }}>报告完成后发送「评一下分」触发 6 维质量评分</div>
        </div>
      </div>
    );
  }
  const latest = events[events.length - 1];
  return (
    <div style={{ flex: 1, overflow: 'hidden', display: 'flex', flexDirection: 'column' }}>
      <ResultBlock result={result} />
      {events.length > 0 && (
        <div style={{ flexShrink: 0, borderTop: `1px solid ${SEM.divider}`, padding: '8px 16px', fontSize: FONT.meta, color: SEM.textSecondary }}>
          评分事件 {events.length} 条{latest ? ` · 最新 ${latest.action || ''} ${latest.createdAt || ''}` : ''}
        </div>
      )}
    </div>
  );
}
