/**
 * graphRisk 风险带聚合回归测试（node --test 版，经 esbuild bundle 后执行）——
 * 推导图风险带 spec（doc/plans/推导图风险带-spec-2026-10-01.md）六锁用例：
 *   ① 全绿样本（规则过+质检过+评分 PASS）→ level=green；
 *   ② 假绿解剖样本（章门 8 passed + 规则 6 warning + 报告门 passed）→ level=amber
 *      且质检段含「6 项警告」——本 spec 起源用例（demo_tenant_006 live 对账）；
 *   ③ gate failed / rule fatal → red；
 *   ④ 零 QA 事件 → 质检段=「未质检」+ qaRan=false（诚实横幅路径，不呈沉默全绿）；
 *   ⑤ 评分落后于最近质检 → 评分段琥珀 +「早于最近质检」追注；
 *   ⑥ EDD 形态 ruleFired=0 → 规则段琥珀「规则未触发」（无判定证据不冒充通过）。
 * 运行：npm run test:risk（esbuild bundle → node --test）
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { aggregateGraphRisk } from '@/components/writingKit/graphRisk';

function qa(o: { type: string; status: string; runId?: string; at?: string; cid?: string; basis?: string }) {
  return {
    eventType: o.type, status: o.status,
    correlationId: o.cid, basis: o.basis,
    runId: o.runId ?? 'r1', createdAt: o.at ?? '2026-09-22 22:52:56',
  };
}

/** demo_tenant_006 live 形态：8 章门 passed + 报告门 passed + 6 条 RULE_OUTCOME warning。 */
function fakeGreenFixture() {
  const evs = [];
  for (let i = 0; i < 8; i++) evs.push(qa({ type: 'QA_CHAPTER_GATE', status: 'passed' }));
  evs.push(qa({ type: 'QA_REPORT_GATE', status: 'passed' }));
  for (let i = 0; i < 6; i++) evs.push(qa({ type: 'QA_RULE_OUTCOME', status: 'warning' }));
  return evs;
}

test('① 全绿：规则过+质检过+评分 PASS 新鲜 → green', () => {
  const s = aggregateGraphRisk({
    meta: { ruleFired: 3, rulePassed: 3, ruleFailed: 0 },
    qaEvents: [qa({ type: 'QA_CHAPTER_GATE', status: 'passed' }), qa({ type: 'QA_REPORT_GATE', status: 'passed' })],
    ratingResult: { headline: 88, gate: 'PASS', dimensions: [{ name: '数据溯源', normalized: 92 }, { name: '逻辑闭环', normalized: 80 }] },
    ratingEvents: [{ createdAt: '2026-09-22 23:10:00' }],
  });
  assert.equal(s.level, 'green');
  assert.equal(s.qaRan, true);
  const rules = s.segments.find((x) => x.key === 'rules')!;
  const qc = s.segments.find((x) => x.key === 'qa')!;
  const rt = s.segments.find((x) => x.key === 'rating')!;
  assert.equal(rules.level, 'green');
  assert.ok(rules.label.includes('3/3'));
  assert.equal(qc.level, 'green');
  assert.ok(qc.label.includes('通过'));
  assert.equal(rt.level, 'green');
  assert.ok(rt.label.includes('88') && rt.label.includes('逻辑闭环 80'));
});

test('② 假绿解剖：章门全 passed + 规则 6 warning → amber 且「6 项警告」', () => {
  const s = aggregateGraphRisk({
    meta: { ruleFired: 6, rulePassed: 6, ruleFailed: 0 },
    qaEvents: fakeGreenFixture(),
    ratingResult: { headline: 68, gate: 'PASS', dimensions: [{ name: '逻辑闭环', normalized: 32 }] },
    ratingEvents: [{ createdAt: '2026-09-22 23:00:00' }],
  });
  assert.equal(s.level, 'amber');
  const qc = s.segments.find((x) => x.key === 'qa')!;
  assert.equal(qc.level, 'amber');
  assert.ok(qc.label.includes('6 项警告'), `label=${qc.label}`);
});

test('③ gate failed / rule fatal → red', () => {
  const s = aggregateGraphRisk({
    meta: { ruleFired: 2, rulePassed: 1, ruleFailed: 1 },
    qaEvents: [
      qa({ type: 'QA_CHAPTER_GATE', status: 'failed' }),
      qa({ type: 'QA_RULE_OUTCOME', status: 'fatal' }),
      qa({ type: 'QA_REPORT_GATE', status: 'passed' }),
    ],
    ratingResult: null,
  });
  assert.equal(s.level, 'red');
  const qc = s.segments.find((x) => x.key === 'qa')!;
  assert.equal(qc.level, 'red');
  assert.ok(qc.label.includes('项失败') && qc.label.includes('项致命'), `label=${qc.label}`);
  const rules = s.segments.find((x) => x.key === 'rules')!;
  assert.equal(rules.level, 'red');
});

test('④ 零 QA 事件 → 未质检琥珀 + qaRan=false', () => {
  const s = aggregateGraphRisk({
    meta: { ruleFired: 1, rulePassed: 1, ruleFailed: 0 },
    qaEvents: [],
    ratingResult: null,
  });
  assert.equal(s.qaRan, false);
  assert.equal(s.level, 'amber');
  const qc = s.segments.find((x) => x.key === 'qa')!;
  assert.equal(qc.level, 'amber');
  assert.ok(qc.label.includes('未质检'), `label=${qc.label}`);
});

test('⑤ 评分落后于最近质检 → 评分段琥珀 + 早于最近质检追注', () => {
  const s = aggregateGraphRisk({
    meta: { ruleFired: 1, rulePassed: 1, ruleFailed: 0 },
    qaEvents: [qa({ type: 'QA_CHAPTER_GATE', status: 'passed', at: '2026-09-22 22:52:56' })],
    ratingResult: { headline: 68, gate: 'PASS', dimensions: [{ name: '逻辑闭环', normalized: 32 }] },
    ratingEvents: [{ createdAt: '2026-09-22 22:00:00' }],
  });
  const rt = s.segments.find((x) => x.key === 'rating')!;
  assert.equal(rt.level, 'amber');
  assert.ok(rt.label.includes('早于最近质检'), `label=${rt.label}`);
});

test('⑥ EDD 形态 ruleFired=0 → 规则段琥珀未触发；meta 缺失 → 灰', () => {
  const s = aggregateGraphRisk({
    meta: { ruleFired: 0, rulePassed: 0, ruleFailed: 0 },
    qaEvents: [qa({ type: 'QA_CHAPTER_GATE', status: 'passed' })],
    ratingResult: null,
  });
  const rules = s.segments.find((x) => x.key === 'rules')!;
  assert.equal(rules.level, 'amber');
  assert.ok(rules.label.includes('规则未触发'), `label=${rules.label}`);

  const s2 = aggregateGraphRisk({ meta: null, qaEvents: [], ratingResult: null });
  const rules2 = s2.segments.find((x) => x.key === 'rules')!;
  assert.equal(rules2.level, 'muted');
  assert.ok(rules2.label.includes('无规则数据'));
  // 全空会话聚合=琥珀：未质检是琥珀态（诚实横幅），不因规则/评分灰而整体变灰
  assert.equal(s2.level, 'amber');
});

test('⑧ 通道未启用≠未运行：事件日志未落库/评分未启用=灰，不冒充「未质检」琥珀', () => {
  // qaDisabled（REPORT_DB 未配置，enabled=false）=「不可知」，不是「还没跑」——
  // 琥珀未质检横幅会误导用户去跑质检（跑了也看不到），如实降灰。
  const s = aggregateGraphRisk({
    meta: { ruleFired: 1, rulePassed: 1, ruleFailed: 0 },
    qaEvents: [],
    qaDisabled: true,
    ratingResult: null,
    ratingDisabled: true,
  });
  const qc = s.segments.find((x) => x.key === 'qa')!;
  assert.equal(qc.level, 'muted');
  assert.ok(qc.label.includes('事件日志未启用'), `label=${qc.label}`);
  const rt = s.segments.find((x) => x.key === 'rating')!;
  assert.equal(rt.level, 'muted');
  assert.ok(rt.label.includes('未启用评分'), `label=${rt.label}`);
  // 通道未启用不触发「未质检琥珀主导」：聚合按其余段如实（规则绿→整体绿）
  assert.equal(s.level, 'green');
  assert.equal(s.qaRan, false);
});

test('⑦ 只看最新批次：旧批次 failed 不污染当前态', () => {
  const s = aggregateGraphRisk({
    meta: { ruleFired: 1, rulePassed: 1, ruleFailed: 0 },
    qaEvents: [
      qa({ type: 'QA_CHAPTER_GATE', status: 'failed', runId: 'r-old', at: '2026-09-22 20:00:00' }),
      qa({ type: 'QA_CHAPTER_GATE', status: 'passed', runId: 'r-new', at: '2026-09-22 22:52:56' }),
      qa({ type: 'QA_REPORT_GATE', status: 'passed', runId: 'r-new', at: '2026-09-22 22:52:57' }),
    ],
    ratingResult: null,
  });
  const qc = s.segments.find((x) => x.key === 'qa')!;
  assert.equal(qc.level, 'green');
  assert.ok(qc.label.includes('通过'));
});

// ── B 档章行（spec 开放问题落地：QA 按章归位，不落链列）──────────────────────────
// 归章判据=correlationId：章门 /^ch(\d+)$/；规则判定剥 /ruleType 后缀同判；
// 报告门与未识别章归因 → report 桶（不强行映射=spec 标注的歧义显式化）。

test('⑨ B档章行：gate+rule outcome 按 correlationId 归章，章色=最差，title 取 basis', () => {
  const s = aggregateGraphRisk({
    meta: { ruleFired: 2, rulePassed: 2, ruleFailed: 0 },
    qaEvents: [
      qa({ type: 'QA_CHAPTER_GATE', status: 'passed', cid: 'ch1', basis: '基本信息' }),
      qa({ type: 'QA_CHAPTER_GATE', status: 'failed', cid: 'ch2', basis: '股权结构' }),
      qa({ type: 'QA_CHAPTER_GATE', status: 'passed', cid: 'ch3', basis: '财务状况' }),
      qa({ type: 'QA_RULE_OUTCOME', status: 'warning', cid: 'ch3/enum_check' }),
      qa({ type: 'QA_RULE_OUTCOME', status: 'warning', cid: 'ch3/min_total_words' }),
      qa({ type: 'QA_REPORT_GATE', status: 'passed', cid: 'report' }),
    ],
    ratingResult: null,
  });
  assert.deepEqual(s.chapters.map((c) => c.chNum), [1, 2, 3], '章行按 chNum 升序');
  const c1 = s.chapters[0], c2 = s.chapters[1], c3 = s.chapters[2];
  assert.equal(c1.level, 'green');
  assert.equal(c1.gateSummary, '基本信息', '章门 basis=章级摘要句（tooltip 用，非章标题）');
  assert.equal(c2.level, 'red', '章门 failed → 章红');
  assert.equal(c3.level, 'amber', '章门过+2 警告 → 章琥珀');
  assert.equal(c3.warn, 2);
  assert.equal(c3.fail, 0);
  assert.equal(s.report, null, '报告门 passed 且无报告级 finding → 无 report 行');
});

test('⑩ B档报告桶：报告门 failed / 跨章 finding 不落任何章，进 report 行', () => {
  const s = aggregateGraphRisk({
    meta: { ruleFired: 1, rulePassed: 1, ruleFailed: 0 },
    qaEvents: [
      qa({ type: 'QA_CHAPTER_GATE', status: 'passed', cid: 'ch1', basis: '基本信息' }),
      qa({ type: 'QA_REPORT_GATE', status: 'failed', cid: 'report' }),
      qa({ type: 'QA_RULE_OUTCOME', status: 'warning', cid: 'cross/cross_chapter_not' }),
    ],
    ratingResult: null,
  });
  assert.equal(s.chapters.length, 1);
  assert.equal(s.chapters[0].level, 'green', 'ch1 自身干净=绿，不背报告级的锅');
  assert.ok(s.report, '报告门 failed → report 行存在');
  assert.equal(s.report!.level, 'red');
  assert.equal(s.report!.fail, 1);
  assert.equal(s.report!.warn, 1, '跨章 finding 归报告桶');
});

test('⑪ B档 hint 不进色阶：章色不因 hint 变琥珀，hint 只计数', () => {
  const s = aggregateGraphRisk({
    meta: { ruleFired: 1, rulePassed: 1, ruleFailed: 0 },
    qaEvents: [
      qa({ type: 'QA_CHAPTER_GATE', status: 'passed', cid: 'ch1', basis: '基本信息' }),
      qa({ type: 'QA_RULE_OUTCOME', status: 'hint', cid: 'ch1/placeholder_residue' }),
    ],
    ratingResult: null,
  });
  assert.equal(s.chapters[0].level, 'green', 'hint 不进色阶（spec §2.2）');
  assert.equal(s.chapters[0].hint, 1);
});

test('⑫ B档最新批次口径：旧批次章 failed 不算；定向质检只含被检章（缺章不伪造灰行）', () => {
  const s = aggregateGraphRisk({
    meta: { ruleFired: 1, rulePassed: 1, ruleFailed: 0 },
    qaEvents: [
      qa({ type: 'QA_CHAPTER_GATE', status: 'failed', cid: 'ch1', basis: '旧批', runId: 'r-old', at: '2026-09-22 20:00:00' }),
      qa({ type: 'QA_CHAPTER_GATE', status: 'passed', cid: 'ch3', basis: '财务状况', runId: 'r-new', at: '2026-09-22 22:52:56' }),
    ],
    ratingResult: null,
  });
  assert.deepEqual(s.chapters.map((c) => c.chNum), [3], '定向质检=只列被检章');
  assert.equal(s.chapters[0].level, 'green');
  // 零 QA 事件 → 章行空（带子本体已是未质检琥珀，章行无事可说）
  const s0 = aggregateGraphRisk({ meta: null, qaEvents: [], ratingResult: null });
  assert.deepEqual(s0.chapters, []);
  assert.equal(s0.report, null);
});
