import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, screen, waitFor, cleanup } from '@testing-library/react';
import React from 'react';
import ExplainabilityGraphCard from '@/components/writingKit/ExplainabilityGraphCard';
import { __setRequestGet } from '@/services/request';
import type { Thread } from '@/types';

/**
 * ExplainabilityGraphCard 卡片级测试（jsdom 真 DOM）——锁风险带 A 档最险的一次重构：
 * 五个早退 return 收敛为 earlyBody 三元式（含 TS 收窄锚 if (!graph) return null）后，
 * 「带子先于一切早退渲染」此前只有 tsc 验类型、无任何行为测试（GraphRiskBand 组件测试
 * 只孤立渲染带子，未测卡内挂载）。若收敛写错，图拉取失败/零链时带子整段消失
 * = 退化回用户最初报的「风险信息随图消失、只见全绿」。
 *
 * 锁四件事（覆盖 earlyBody 全部早退分支 + 主路径）：
 *   ① 图反查失败（error && !graph）→ 错误空态在、带子仍在（meta 缺失如实降灰「无规则数据」）；
 *   ② 零链图（chains=[]）→ 「本章无机械评估规则」空态在、带子仍在——meta.ruleFired=0 →
 *      「规则未触发」琥珀，实证 meta 从卡片流入带子（零链≠无规则信号）；
 *   ③ 主路径（有链）→ 图 SVG 与带子同卡共存、三段真渲染，带子=卡片根首子；
 *   ④ 首拉骨架期 → 骨架屏 + 带子「风险带数据载入中…」占位，不闪「未质检」错色。
 */
test.afterEach(() => cleanup());

/** 每测独立 thread（id+票号唯一）：useExplainabilityGraph 模块级 GRAPH_CACHE 会跨测试串图。 */
function mkThread(id: string, ticketNo: string): Thread {
  return { id, agent_type: 'agent1', ticket_no: ticketNo } as unknown as Thread;
}

/** 四层节点最小构造（layer 0输入/1规则/2评估/3产出；结论节点 layer 4）。 */
function mkNode(id: string, layer: number, cls: string, k: string, v: string) {
  return { id, layer, col: 0, cls, k, v, tag: '', detail: '', fields: [], evidence: null };
}

/** jsdom 会把十六进制色归一化成 rgb()——两种形态都认（与 graphRiskBand.test 同款）。 */
function colorMatch(style: string, hex: string): boolean {
  return style.includes(hex) || style.includes(hex.replace('#', 'rgb(').replace(/[0-9a-f]{2}/gi, (h) => `${parseInt(h, 16)}, `).replace(/, $/, ')'));
}

/** 带子的卡片根首子（earlyBody 与主路径两个 return 的首子恒为 riskBand——本套件的核心断言对象）。 */
function firstChildBand(container: HTMLElement): HTMLElement {
  const root = container.firstElementChild as HTMLElement;
  const band = root.firstElementChild as HTMLElement;
  assert.ok(band, '卡片根应有首子（风险带）');
  return band;
}

/** QA/评分两路的默认响应（qa=已启用零事件→未质检；rating=已启用未跑→未评分）。 */
const QA_EMPTY = { data: { enabled: true, total: 0, counts: {}, events: [] } };
const RATING_IDLE = { data: { ratingEnabled: true, result: null, events: [] } };

test('① 图反查失败：错误空态在，风险带仍在（无规则数据/未质检/未评分），带子=卡片根首子', async () => {
  __setRequestGet(async (url) => {
    if (url.startsWith('/api/explainability/')) {
      return { data: { ok: false, reason: 'agent-def 解析失败' } };
    }
    if (url.startsWith('/api/event-log/sessions/')) return QA_EMPTY;
    if (url.startsWith('/api/rating/sessions/')) return RATING_IDLE;
    return { data: {} };
  });
  const { container } = render(<ExplainabilityGraphCard thread={mkThread('t_err', 'TICKET801')} />);
  await waitFor(() => {
    assert.ok(screen.queryByText('事后反查不可用'), '图反查失败应呈错误空态');
  }, { timeout: 3000 });
  // 带子三段在错误空态下如实自陈：meta 无（graph=null）→ 灰；零 QA → 琥珀；未跑评分 → 灰
  assert.ok(screen.queryByText('无规则数据'), 'meta 缺失时规则段应如实降灰');
  assert.ok(screen.queryByText('未质检，暂无判定数据'), '零 QA 事件应呈未质检诚实横幅');
  assert.ok(screen.queryByText('未评分'), '已启用未跑评分应灰「未评分」');
  const band = firstChildBand(container as unknown as HTMLElement);
  assert.ok(colorMatch(band.style.borderLeft, '#c0a24a'), `聚合=未质检琥珀，实际=${band.style.borderLeft}`);
  assert.ok((band.textContent ?? '').includes('未质检'), '卡片根首子应为风险带且含未质检横幅');
  __setRequestGet(null);
});

test('② 零链图：「本章无机械评估规则」空态在，风险带仍在（规则未触发琥珀=meta 流入带子实证）', async () => {
  const graph = {
    conclusion: { node: mkNode('c0', 4, 'final', '§9.4 反调结论', '（空）'), basedOn: 'rebuilt' },
    chapters: [],
    chains: [],
    meta: { ruleFired: 0, rulePassed: 0, ruleFailed: 0 },
    honestNotes: [],
  };
  __setRequestGet(async (url) => {
    if (url.startsWith('/api/explainability/')) return { data: { ok: true, graph, scenario: 'edd' } };
    if (url.startsWith('/api/event-log/sessions/')) return QA_EMPTY;
    if (url.startsWith('/api/rating/sessions/')) return RATING_IDLE;
    return { data: {} };
  });
  const { container } = render(<ExplainabilityGraphCard thread={mkThread('t_zero', 'TICKET802')} />);
  await waitFor(() => {
    assert.ok(screen.queryByText(/本章无机械评估规则/), '零链应呈「本章无机械评估规则」空态');
    assert.ok(screen.queryByText('规则未触发'), 'meta.ruleFired=0 → 规则段应琥珀「规则未触发」');
  }, { timeout: 3000 });
  assert.ok(screen.queryByText('未质检，暂无判定数据'), '零 QA → 未质检横幅');
  const band = firstChildBand(container as unknown as HTMLElement);
  assert.ok(colorMatch(band.style.borderLeft, '#c0a24a'), '聚合=琥珀（规则未触发+未质检）');
  __setRequestGet(null);
});

test('③ 主路径：图 SVG 与带子同卡共存、三段真渲染，带子=卡片根首子', async () => {
  const graph = {
    conclusion: { node: mkNode('c0', 4, 'final', '§9.4 反调结论', '综合结论：一致'), basedOn: 'rebuilt' },
    chapters: [{ chNum: 1, chapterId: 'ch1', skillName: 'ch1', title: '基本信息', chainCount: 1 }],
    chains: [{
      id: 'chain1', chNum: 1, chapterId: 'ch1', skillName: 'ch1', sectionId: '1.1', sectionTitle: '基本信息',
      rule: { type: 'enum_check' }, fired: true, passed: true,
      nodes: [
        mkNode('n0', 0, 'val', '资金来源', '工资收入'),
        mkNode('n1', 1, 'rule', 'rule', 'enum_check'),
        mkNode('n2', 2, 'eval', '评估', '通过'),
        mkNode('n3', 3, 'out', '产出', '工资收入'),
      ],
      convergesTo: 'c0',
    }],
    meta: { ruleFired: 1, rulePassed: 1, ruleFailed: 0 },
    honestNotes: [],
  };
  __setRequestGet(async (url) => {
    if (url.startsWith('/api/explainability/')) return { data: { ok: true, graph, scenario: 'edd' } };
    if (url.startsWith('/api/event-log/sessions/')) {
      return {
        data: {
          enabled: true, total: 3, counts: {},
          events: [
            { eventType: 'QA_CHAPTER_GATE', status: 'passed', correlationId: 'ch1', basis: '基本信息', runId: 'r1', createdAt: '2026-09-22 22:52:56' },
            { eventType: 'QA_RULE_OUTCOME', status: 'warning', correlationId: 'ch1/enum_check', runId: 'r1', createdAt: '2026-09-22 22:52:56' },
            { eventType: 'QA_RULE_OUTCOME', status: 'warning', correlationId: 'ch1/min_total_words', runId: 'r1', createdAt: '2026-09-22 22:52:56' },
          ],
        },
      };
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
  const { container } = render(<ExplainabilityGraphCard thread={mkThread('t_happy', 'TICKET803')} />);
  await waitFor(() => {
    assert.ok(screen.queryAllByText(/共 1 条机械评估/).length > 0, '主路径 meta 对账行应渲染');
    assert.ok(screen.queryAllByText('§9.4 反调结论').length > 0, '图 SVG 结论卡应真实渲染');
    assert.ok(screen.queryByText('规则判定 1/1 通过'), '规则段应绿');
  }, { timeout: 3000 });
  assert.ok(screen.queryByText('最近质检：2 项警告'), '质检段应琥珀「2 项警告」');
  assert.ok(screen.queryByText(/评分 68 · 门 PASS/), '评分段应渲染');
  assert.ok(!screen.queryByText(/早于最近质检/), '评分晚于质检不触发时效追注');
  // B 档章行：整卡内章签与图 SVG 同卡共存（ch1 gate 过+2 警告=琥珀 ⚠2）
  assert.ok(screen.queryByText('1·基本信息'), '章签应在卡内（correlationId=ch1 归章）');
  const ch1 = screen.queryByTitle(/第1章/) as HTMLElement;
  assert.ok(ch1 && (ch1.textContent ?? '').includes('基本信息'), '章签 tooltip 带章名');
  const band = firstChildBand(container as unknown as HTMLElement);
  assert.ok(colorMatch(band.style.borderLeft, '#c0a24a'), `聚合=警告琥珀，实际=${band.style.borderLeft}`);
  __setRequestGet(null);
});

test('④ 首拉骨架期：骨架屏 + 带子「风险带数据载入中…」占位，不闪「未质检」错色', () => {
  // 三路全部悬挂：图未回（骨架屏在）、qa/rating 未回（带子占位在）——首帧形态定格
  __setRequestGet(() => new Promise(() => {}));
  const { container } = render(<ExplainabilityGraphCard thread={mkThread('t_load', 'TICKET804')} />);
  assert.ok(container.querySelector('[aria-label="正在反查推导图"]'), '首拉应呈骨架屏');
  assert.ok(screen.queryByText('风险带数据载入中…'), '带子应呈载入占位');
  assert.equal(screen.queryByText('未质检，暂无判定数据'), null, '骨架期不得闪「未质检」错色');
  assert.equal(screen.queryByText('未评分'), null, '骨架期不得闪「未评分」');
  __setRequestGet(null);
});

/**
 * ⑤ 结构退化图（2026-10-27 客户侧白屏事故）：后端 `ok:true` 但 graph 是 `{}`。
 *
 * 事故机理（实测）：混淆后的 SDK 丢掉 record 的 Record 属性 + 组件名，Jackson 3（Boot 4）
 * 把 DerivationGraph 当「无可序列化属性的 POJO」返回 `{}`；`ok` 仍为 true。
 * 旧代码三处放行 ⇒ `for (const c of undefined)` → TypeError → **整页白屏**（不是空态）。
 * 修复后应：hook 拒收（不入缓存）→ 卡片走错误空态并给出可排障的具体原因；风险带仍在。
 *
 * 注：本用例同时锁 hook 的 isUsableGraph 判据与卡片的 Array.isArray 兜底——
 * 哪怕只有一层生效，也必须是「空态」而不是「白屏」。
 */
test('⑤ 结构退化图（ok:true + graph={}）：不白屏、呈错误空态、风险带仍在', async () => {
  __setRequestGet(async (url) => {
    if (url.startsWith('/api/explainability/')) {
      // 实测抓包形态：95B，graph 为空对象，ok 仍为 true
      return { data: { ok: true, graph: {}, scenario: 'edd' } };
    }
    if (url.startsWith('/api/event-log/sessions/')) return QA_EMPTY;
    if (url.startsWith('/api/rating/sessions/')) return RATING_IDLE;
    return { data: {} };
  });
  const { container } = render(<ExplainabilityGraphCard thread={mkThread('t_badgraph', 'TICKET805')} />);
  await waitFor(() => {
    assert.ok(screen.queryByText(/推导图数据不完整/), '应如实提示结构不完整，而不是白屏或谎报零链');
  }, { timeout: 3000 });
  assert.ok(screen.queryByText('事后反查不可用'), '应落错误空态（可重试）');
  assert.equal(screen.queryByText(/本章无机械评估规则/), null, '不得把缺失的 chains 谎报成「零链」');
  const band = firstChildBand(container as unknown as HTMLElement);
  assert.ok(band, '白屏事故下风险带仍必须是卡片根首子');
  __setRequestGet(null);
});
