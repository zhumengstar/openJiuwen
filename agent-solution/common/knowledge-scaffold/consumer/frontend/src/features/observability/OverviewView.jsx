// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import {
  DataTable,
  ObservabilityPanel,
  ObservabilityState,
  RunIdButton,
  StatusPill,
} from './components.jsx';
import {
  averageStepRows,
  clickableRowProps,
  formatCompact,
  formatDuration,
  formatMetric,
  formatPercent,
  formatTimestamp,
  percentileRows,
  runWorkspaceLabel,
  toolRankRows,
  trendChart,
  workspaceLabels,
} from './model.js';
import { formatSampleMetric } from './summaryMetrics.js';

function Kpi({ label, value, title = '', onClick = null }) {
  const content = (
    <>
      <span>{label}</span>
      <strong>{value}</strong>
    </>
  );
  if (onClick) {
    return (
      <button type="button" className="obs-metric obs-metric-action" title={title} onClick={onClick}>
        {content}
      </button>
    );
  }
  return <div className="obs-metric" title={title}>{content}</div>;
}

function TokenKpi({ tokens }) {
  const hitRate = optionalRatio(tokens.cache_hit_rate);
  return (
    <div
      className="obs-metric obs-metric-token"
      title="输入 / 输出为运行内全部模型调用之和；缓存命中率 = 缓存命中 Token ÷ 输入"
    >
      <span>Token 消耗</span>
      <strong>{formatCompact(tokens.total)}</strong>
      <dl className="obs-token-split">
        <div><dt>输入</dt><dd>{formatCompact(tokens.input)}</dd></div>
        <div><dt>输出</dt><dd>{formatCompact(tokens.output)}</dd></div>
      </dl>
      <div className="obs-token-cache">
        <span>缓存命中率</span>
        <strong>{formatSampleMetric(tokens.cache_hit_rate, tokens.input, formatPercent)}</strong>
      </div>
      {hitRate !== null && (
        <span className="obs-meter" title="缓存命中率：缓存命中 Token ÷ 输入 Token" aria-hidden="true">
          <i style={{ width: `${hitRate * 100}%` }} />
        </span>
      )}
    </div>
  );
}

function optionalRatio(value) {
  const number = Number(value);
  return value === null || value === undefined || !Number.isFinite(number) ? null : Math.min(1, Math.max(0, number));
}

function KpiRow({ summary, onDrill }) {
  const runCount = summary.run_count;
  const p95 = summary.duration_ms?.p95;
  const tokens = summary.tokens || {};
  return (
    <div className="obs-metric-grid">
      <Kpi label="运行量" value={formatMetric(runCount)} title="点击查看运行列表" onClick={() => onDrill({})} />
      <Kpi
        label="成功率"
        value={formatSampleMetric(summary.success_rate, runCount, formatPercent)}
        title="（成功 + 请求输入）÷ 运行量；取消计入分母"
      />
      <div className="obs-metric">
        <span>失败 / 取消</span>
        <strong>
          <button
            type="button"
            className="obs-link"
            aria-label={`失败 ${formatMetric(summary.error_count)} 次，查看失败的运行`}
            onClick={() => onDrill({ status: 'error' })}
          >
            {formatMetric(summary.error_count)}
          </button>
          {' / '}
          <button
            type="button"
            className="obs-link"
            aria-label={`取消 ${formatMetric(summary.cancelled_count)} 次，查看取消的运行`}
            onClick={() => onDrill({ status: 'cancelled' })}
          >
            {formatMetric(summary.cancelled_count)}
          </button>
        </strong>
      </div>
      <Kpi
        label="P95 运行耗时"
        value={formatSampleMetric(p95, runCount, formatDuration)}
        title="点击查看总耗时 ≥ P95 的运行"
        onClick={runCount > 0 && p95 != null ?
          () => onDrill({ min_ms: String(Math.round(p95)), sort: 'duration_ms' }) :
          null}
      />
      <TokenKpi tokens={tokens} />
    </div>
  );
}

function trendTitle(bar) {
  return `${bar.range} · 运行 ${bar.runCount}（成功 ${bar.successCount}，取消 ${bar.cancelledCount}，失败 ${
    bar.errorCount}）· 失败率 ${formatPercent(bar.failureRate)}`;
}

const shareOf = (share) => ({ flexBasis: `${share * 100}%` });

function TrendLegend() {
  return (
    <div className="obs-trend-legend" aria-hidden="true">
      <span title="含请求输入"><i className="obs-trend-swatch is-ok" />成功</span>
      <span><i className="obs-trend-swatch is-cancelled" />取消</span>
      <span><i className="obs-trend-swatch is-error" />失败</span>
    </div>
  );
}

function TrendPanel({ trend, bucketMs, onDrill }) {
  const { bars, yTicks } = trendChart(trend, bucketMs);
  return (
    <ObservabilityPanel
      title="运行量趋势"
      description="按运行开始时间计数 · 点击柱子查看该时段的运行"
      actions={bars.length > 0 && <TrendLegend />}
    >
      {bars.length === 0 ? (
        <ObservabilityState compact title="当前窗口没有趋势数据" />
      ) : (
        <figure className="obs-trend-chart">
          <div className="obs-trend-plot">
            <div className="obs-trend-yaxis" aria-hidden="true">
              {yTicks.map((tick) => (
                <span key={tick.value} style={{ bottom: `${tick.pct}%` }}>{formatMetric(tick.value)}</span>
              ))}
            </div>
            <div className="obs-trend-area">
              {yTicks.map((tick) => (
                <i key={tick.value} className="obs-trend-grid" style={{ bottom: `${tick.pct}%` }} />
              ))}
              <div
                className="obs-trend"
                role="group"
                aria-label="运行量趋势：每根柱子为一个时段的运行数，自下而上依次为失败、取消、成功（含请求输入）"
              >
                {bars.map((bar) => (
                  <button
                    key={bar.key}
                    type="button"
                    className="obs-trend-bar"
                    disabled={!bar.runCount}
                    title={trendTitle(bar)}
                    aria-label={trendTitle(bar)}
                    onClick={() => onDrill({ from: String(bar.startMs), to: String(bar.endMs) })}
                  >
                    {bar.runCount > 0 && (
                      <span className="obs-trend-stack" style={{ height: `${bar.heightPct}%` }}>
                        {bar.successCount > 0 && <i className="is-ok" />}
                        {bar.cancelledCount > 0 && <i className="is-cancelled" style={shareOf(bar.cancelledShare)} />}
                        {bar.errorCount > 0 && <i className="is-error" style={shareOf(bar.errorShare)} />}
                      </span>
                    )}
                  </button>
                ))}
              </div>
            </div>
          </div>
          <div className="obs-trend-xaxis" aria-hidden="true">
            {bars.map((bar) => <span key={bar.key}>{bar.showLabel ? bar.label : ''}</span>)}
          </div>
        </figure>
      )}
    </ObservabilityPanel>
  );
}

// Spelled out so the CSS reachability check can see every emitted class:
// the bars deepen from P50 to P99, toward the slow tail.
const PERCENTILE_TONES = {
  p50: { className: 'is-p50' },
  p75: { className: 'is-p75' },
  p90: { className: 'is-p90' },
  p95: { className: 'is-p95' },
  p99: { className: 'is-p99' },
};

function SlowestNote({ rows, runCount }) {
  const slowest = rows.filter((row) => row.isSlowest);
  if (!slowest.length) {
    return null;
  }
  const labels = slowest.map((row) => row.label).join('、');
  const needs = slowest.map((row) => `${row.label} ≥ ${formatMetric(row.minSamples)} 次`).join('、');
  return (
    <p className="obs-panel-note">
      {`样本 ${formatMetric(runCount)} 次：${labels} ${slowest.length > 1 ? '均' : ''}取到最慢一次运行；` +
        `样本达到 ${needs}后才能与之区分。`}
    </p>
  );
}

function DistributionPanel({ durations, runCount, onDrill }) {
  const rows = percentileRows(durations, runCount);
  const tagged = rows.some((row) => row.isSlowest);
  return (
    <ObservabilityPanel
      title="运行耗时分布"
      description={`已结束运行（含失败、取消）· 样本 ${formatMetric(runCount)} 次 · 点击查看不低于该耗时的运行`}
    >
      {rows.length === 0 ? (
        <ObservabilityState compact title="暂无运行样本" />
      ) : (
        <div className={`obs-pct-list${tagged ? ' has-tags' : ''}`}>
          {rows.map((row) => (
            <button
              key={row.key}
              type="button"
              className="obs-pct-row"
              title={`查看总耗时 ≥ ${formatDuration(row.value)} 的运行`}
              onClick={() => onDrill({ min_ms: String(Math.round(row.value)), sort: 'duration_ms' })}
            >
              <span className="obs-pct-label">{row.label}</span>
              <span className="obs-pct-track">
                <i className={PERCENTILE_TONES[row.key]?.className} style={{ width: `${row.widthPct}%` }} />
              </span>
              <strong className="obs-pct-value">{formatDuration(row.value)}</strong>
              {tagged && <span className="obs-pct-tag">{row.isSlowest ? '最慢一次' : ''}</span>}
            </button>
          ))}
        </div>
      )}
      <SlowestNote rows={rows} runCount={runCount} />
    </ObservabilityPanel>
  );
}

function ToolRankPanel({ tools, onDrill }) {
  const rows = toolRankRows(tools);
  return (
    <ObservabilityPanel title="工具调用瓶颈排行" description="工具注册名 · 不含嵌套 · Σ耗时 ÷ Σ调用 · Top 5">
      {rows.length === 0 ? (
        <ObservabilityState compact title="没有工具调用记录" />
      ) : (
        <div className="obs-bars">
          {rows.map((row) => (
            <button
              key={row.toolName}
              type="button"
              className="obs-bar-row"
              title={`${row.toolName} · 调用 ${row.calls} · 失败 ${row.failures} · 查看调用过该工具的运行`}
              onClick={() => onDrill({ tool: row.toolName })}
            >
              <span>{row.rank} {row.toolName}</span>
              <span className="obs-bar-track"><i style={{ width: `${row.widthPct}%` }} /></span>
              <strong>{formatDuration(row.avgMs)}</strong>
            </button>
          ))}
        </div>
      )}
    </ObservabilityPanel>
  );
}

function StepPanel({ breakdown, avgDuration, runCount }) {
  const rows = averageStepRows(breakdown);
  return (
    <ObservabilityPanel
      title="各环节平均耗时"
      description={`平均每次运行 · 四段之和 = 平均总耗时 ${formatSampleMetric(avgDuration, runCount, formatDuration)}`}
    >
      {rows.length === 0 ? (
        <ObservabilityState compact title="暂无运行样本" />
      ) : (
        <div className="obs-bars">
          {rows.map((row) => (
            <div key={row.key} className="obs-bar-row" title={`${row.label} · 平均 ${formatDuration(row.value)} · 占比 ${
              row.sharePct.toFixed(1)}%`}>
              <span>{row.label}</span>
              <span className="obs-bar-track">
                <i className={row.className} style={{ width: `${row.sharePct}%` }} />
              </span>
              <strong>{formatDuration(row.value)}</strong>
            </div>
          ))}
        </div>
      )}
    </ObservabilityPanel>
  );
}

function RecentRuns({ rows, workspaces, onOpenRun, onViewAll }) {
  const labels = workspaceLabels(workspaces);
  return (
    <ObservabilityPanel
      title="最近运行"
      description="按开始时间倒序 · 点击行进入运行详情"
      actions={<button type="button" className="obs-link" onClick={onViewAll}>查看全部 →</button>}
    >
      <DataTable
        columns={['运行 ID', '工作空间', '状态', '总耗时', 'LLM 次数', '工具次数', '开始时间']}
        emptyText="当前窗口没有运行"
      >
        {rows.map((row) => (
          <tr key={row.run_id} {...clickableRowProps(() => onOpenRun(row))}>
            <td><RunIdButton runId={row.run_id} onOpen={() => onOpenRun(row)} /></td>
            <td title={row.workspace_id}>{runWorkspaceLabel(row, labels)}</td>
            <td><StatusPill status={row.status} /></td>
            <td>{formatDuration(row.duration_ms)}</td>
            <td>{formatMetric(row.llm_calls)}</td>
            <td>{formatMetric(row.tool_calls)}</td>
            <td>{formatTimestamp(row.start_ms)}</td>
          </tr>
        ))}
      </DataTable>
    </ObservabilityPanel>
  );
}

export default function OverviewView({ overview, onDrill, onOpenRun }) {
  const { summary } = overview;
  return (
    <>
      <KpiRow summary={summary} onDrill={onDrill} />
      {summary.run_count === 0 && (
        <div className="obs-banner">当前窗口没有匹配的运行：这表示暂无数据，不代表零故障。可调整时间窗或筛选条件。</div>
      )}
      <div className="obs-grid-2">
        <TrendPanel trend={overview.trend} bucketMs={overview.window.bucket_ms} onDrill={onDrill} />
        <DistributionPanel durations={summary.duration_ms} runCount={summary.run_count} onDrill={onDrill} />
      </div>
      <div className="obs-grid-2">
        <ToolRankPanel tools={overview.tools} onDrill={onDrill} />
        <StepPanel breakdown={overview.breakdown} avgDuration={summary.avg_duration_ms} runCount={summary.run_count} />
      </div>
      <RecentRuns
        rows={overview.recentRuns}
        workspaces={overview.options.workspaces}
        onOpenRun={onOpenRun}
        onViewAll={() => onDrill({})}
      />
    </>
  );
}
