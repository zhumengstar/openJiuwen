import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, screen, waitFor, cleanup } from '@testing-library/react';
import React from 'react';
import GraphRiskBand from '@/components/writingKit/GraphRiskBand';
import { __setRequestGet } from '@/services/request';
import type { Thread } from '@/types';

/**
 * GraphRiskBand 组件层测试（jsdom 真 DOM 挂载）——补风险带 A 档收口时唯一未验层：
 * 组件从 hooks 取数 → aggregateGraphRisk → 真渲染（纯函数已有 8 测试锁，此处锁渲染链）。
 *
 * 锁五件事：
 *   ① 假绿解剖形态（章门 8 passed + 规则 6 warning + 报告门 passed）→ 带子琥珀底+
 *      「最近质检：6 项警告」真实出现在 DOM——用户报的「有风险却全绿」场景的组件级回归锁；
 *   ② 首帧防错色闪现（touched 机制）：同步渲染期只见「风险带数据载入中…」占位，
 *      绝不先闪「未质检」琥珀；
 *   ③ 零 QA 事件 → 「未质检，暂无判定数据」诚实横幅；
 *   ④ thread=null → 整带不渲染；
 *   ⑤ B 档章行小签：correlationId 归章（✗/⚠/✓ 三态色）+ 报告级分桶不落章 +
 *      未质检/未被检章不渲染章行。
 */
test.afterEach(() => cleanup());

const THREAD = { id: 't_test', agent_type: 'agent1' } as unknown as Thread;

/** demo_tenant_006 live 形态（同一 runId 批次）：8 章门 passed + 6 规则 warning + 报告门 passed。 */
function fakeGreenEvents() {
  const evs = [];
  for (let i = 0; i < 8; i++) {
    evs.push({ eventType: 'QA_CHAPTER_GATE', status: 'passed', correlationId: `ch${i + 1}`, basis: `章${i + 1}`, runId: 'r1', createdAt: '2026-09-22 22:52:56' });
  }
  for (let i = 0; i < 6; i++) {
    evs.push({ eventType: 'QA_RULE_OUTCOME', status: 'warning', correlationId: 'ch1/rule' + i, runId: 'r1', createdAt: '2026-09-22 22:52:56' });
  }
  evs.push({ eventType: 'QA_REPORT_GATE', status: 'passed', correlationId: 'report', runId: 'r1', createdAt: '2026-09-22 22:52:57' });
  return evs;
}

function colorMatch(style: string, hex: string): boolean {
  return style.includes(hex) || style.includes(hex.replace('#', 'rgb(').replace(/[0-9a-f]{2}/gi, (h) => `${parseInt(h, 16)}, `).replace(/, $/, ')'));
}

test('① 假绿解剖：带子琥珀底 + 三段自陈（6 项警告/评分 68/规则 6/6）真渲染', async () => {
  __setRequestGet(async (url) => {
    if (url.startsWith('/api/event-log/sessions/')) {
      return { data: { enabled: true, total: 15, counts: {}, events: fakeGreenEvents() } };
    }
    if (url.startsWith('/api/rating/sessions/')) {
      return {
        data: {
          ratingEnabled: true,
          result: { headline: 68, gate: 'PASS', dimensions: [{ name: '逻辑闭环', normalized: 32 }] },
          events: [{ createdAt: '2026-09-22 23:08:57' }],
        },
      };
    }
    return { data: {} };
  });
  const { container } = render(
    <GraphRiskBand thread={THREAD} graphMeta={{ ruleFired: 6, rulePassed: 6, ruleFailed: 0 }} />,
  );
  await waitFor(() => {
    assert.ok(screen.queryByText('最近质检：6 项警告'), '质检段应如实自陈 6 项警告');
  }, { timeout: 3000 });
  assert.ok(screen.queryByText('规则判定 6/6 通过'), '规则段（meta prop）应渲染');
  assert.ok(screen.queryByText(/评分 68 · 门 PASS/), '评分段应渲染');
  assert.ok(!screen.queryByText(/早于最近质检/), '评分晚于质检，不应触发时效追注');
  // 聚合色=最差段（amber）：带底琥珀浅底 + 左缘琥珀色条
  const band = container.firstElementChild as HTMLElement;
  assert.ok(colorMatch(band.style.background, '#fffbe6'), `带底应为琥珀浅底，实际=${band.style.background}`);
  assert.ok(colorMatch(band.style.borderLeft, '#c0a24a'), `左缘色条应为琥珀，实际=${band.style.borderLeft}`);
  // B 档章签（本测无 chapters prop=图失败等早退形态）：章名退「N·章」，6 警告全落 ch1
  assert.ok(screen.queryByText('1·章'), '无章名表时章签退「N·章」（章名只来自卡片 graph.chapters）');
  const ch1Chip = screen.queryByTitle(/第1章/) as HTMLElement;
  assert.ok(ch1Chip && (ch1Chip.textContent ?? '').includes('⚠6'), 'ch1 签应 ⚠6（6 警告归 ch1）');
  __setRequestGet(null);
});

test('② 首帧防错色：同步渲染期只见占位「风险带数据载入中…」，不闪「未质检」', async () => {
  let resolveRating: (v: { data: unknown }) => void = () => {};
  __setRequestGet(async (url) => {
    if (url.startsWith('/api/event-log/sessions/')) {
      return { data: { enabled: true, total: 0, counts: {}, events: [] } };
    }
    // rating 悬挂：event-log 已回，rating 未回——此时仍必须占位（rating 空数据不可当「未评分」渲染）
    return new Promise((res) => { resolveRating = res; });
  });
  const { container } = render(<GraphRiskBand thread={THREAD} graphMeta={null} />);
  // 同步渲染期（effects 未跑）：占位可见，无任何段色
  assert.ok(screen.queryByText('风险带数据载入中…'), '首帧应只显示载入占位');
  assert.equal(screen.queryByText('未质检，暂无判定数据'), null, '首帧不得闪「未质检」错色');
  // event-log 已回但 rating 悬挂 → 仍占位（任一路无真数据不得渲染终态）
  await waitFor(() => {
    assert.ok(screen.queryByText('风险带数据载入中…'), 'rating 未回前应保持占位');
  }, { timeout: 1000 });
  assert.equal(screen.queryByText('未评分'), null, 'rating 悬挂中不得渲染「未评分」');
  resolveRating({ data: { ratingEnabled: true, result: null, events: [] } });
  await waitFor(() => {
    assert.ok(screen.queryByText('未质检，暂无判定数据'), '数据齐后诚实横幅应出现');
  }, { timeout: 3000 });
  assert.equal(screen.queryByText('报告级'), null, '零 QA 事件不渲染章行（无事可说，不伪造）');
  __setRequestGet(null);
});

test('③ thread=null → 整带不渲染', () => {
  const { container } = render(<GraphRiskBand thread={null} graphMeta={null} />);
  assert.equal(container.firstElementChild, null);
});

test('④ 通道未启用：事件日志未落库/评分未勾选=灰段，不冒充「未质检」琥珀', async () => {
  // 不设 handler → getOrFallback 回落 {}：enabled=false 零事件 + ratingEnabled=false
  const { container } = render(
    <GraphRiskBand thread={THREAD} graphMeta={{ ruleFired: 1, rulePassed: 1, ruleFailed: 0 }} />,
  );
  await waitFor(() => {
    assert.ok(screen.queryByText('事件日志未启用'), 'qa 段应灰「事件日志未启用」');
    assert.ok(screen.queryByText('未启用评分'), '评分段应灰「未启用评分」');
  }, { timeout: 3000 });
  assert.equal(screen.queryByText('未质检，暂无判定数据'), null, '通道未启用≠未运行，不得琥珀');
  const band = container.firstElementChild as HTMLElement;
  assert.ok(colorMatch(band.style.borderLeft, '#389e0d'), `聚合应=规则段绿，实际=${band.style.borderLeft}`);
});

test('⑤ B档章行小签：correlationId 归章渲染 + 报告级分桶不落章 + 未质检不渲染章行', async () => {
  __setRequestGet(async (url) => {
    if (url.startsWith('/api/event-log/sessions/')) {
      return {
        data: {
          enabled: true, total: 7, counts: {},
          events: [
            { eventType: 'QA_CHAPTER_GATE', status: 'passed', correlationId: 'ch1', basis: '基本信息', runId: 'r1', createdAt: '2026-09-22 22:52:56' },
            { eventType: 'QA_CHAPTER_GATE', status: 'failed', correlationId: 'ch2', basis: '股权结构', runId: 'r1', createdAt: '2026-09-22 22:52:56' },
            { eventType: 'QA_CHAPTER_GATE', status: 'passed', correlationId: 'ch3', basis: '财务状况与经营成果', runId: 'r1', createdAt: '2026-09-22 22:52:56' },
            { eventType: 'QA_RULE_OUTCOME', status: 'warning', correlationId: 'ch3/enum_check', runId: 'r1', createdAt: '2026-09-22 22:52:56' },
            { eventType: 'QA_RULE_OUTCOME', status: 'warning', correlationId: 'ch3/min_total_words', runId: 'r1', createdAt: '2026-09-22 22:52:56' },
            { eventType: 'QA_RULE_OUTCOME', status: 'warning', correlationId: 'cross/cross_chapter_not', runId: 'r1', createdAt: '2026-09-22 22:52:56' },
            { eventType: 'QA_REPORT_GATE', status: 'failed', correlationId: 'report', runId: 'r1', createdAt: '2026-09-22 22:52:57' },
          ],
        },
      };
    }
    if (url.startsWith('/api/rating/sessions/')) {
      return { data: { ratingEnabled: true, result: null, events: [] } };
    }
    return { data: {} };
  });
  const { container } = render(
    <GraphRiskBand
      thread={THREAD}
      graphMeta={{ ruleFired: 1, rulePassed: 1, ruleFailed: 0 }}
      chapters={[{ chNum: 1, title: '基本信息' }, { chNum: 2, title: '股权结构' }, { chNum: 3, title: '财务状况与经营成果' }]}
    />,
  );
  await waitFor(() => {
    assert.ok(screen.queryByText('最近质检：2 项失败'), '带子聚合段先就位（章门+报告门各 1 失败）');
  }, { timeout: 3000 });
  // 章签三枚（chNum 升序）+ 章名截断（>6 字）
  assert.ok(screen.queryByText('1·基本信息'), 'ch1 签应在（gate passed=绿 ✓）');
  assert.ok(screen.queryByText('2·股权结构'), 'ch2 签应在（gate failed=红 ✗）');
  assert.ok(screen.queryByText('3·财务状况与经…'), 'ch3 签应在且章名截断（2 警告=琥珀 ⚠2）');
  // 报告级分桶：报告门 failed + 跨章 warning → 「报告级」签，不落到任何章
  assert.ok(screen.queryByText('报告级'), '报告级签应在');
  const reportChip = screen.queryByTitle(/不强行落到任何章/) as HTMLElement;
  assert.ok(reportChip, '报告级签 tooltip 应在');
  assert.ok(colorMatch(reportChip.style.color, '#cf1322'), `报告级签应红（fail=1），实际=${reportChip.style.color}`);
  const ch3 = screen.queryByTitle(/第3章/) as HTMLElement;
  assert.ok(ch3 && colorMatch(ch3.style.color, '#c0a24a'), `ch3 签应琥珀，实际=${ch3?.style.color}`);
  const ch2 = screen.queryByTitle(/第2章/) as HTMLElement;
  assert.ok(ch2 && colorMatch(ch2.style.color, '#cf1322'), `ch2 签应红，实际=${ch2?.style.color}`);
  const ch1 = screen.queryByTitle(/第1章/) as HTMLElement;
  assert.ok(ch1 && colorMatch(ch1.style.color, '#389e0d'), `ch1 签应绿，实际=${ch1?.style.color}`);
  assert.ok(!screen.queryByText(/4·|5·/), '未被检到的章不伪造灰签');
  assert.ok(container.firstElementChild !== null);
  __setRequestGet(null);
});
