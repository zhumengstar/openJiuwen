import test from 'node:test';
import assert from 'node:assert/strict';
import {
  lastContentChange,
  ratingFresh,
  rewritePlanFresh,
  nextStepActions,
  type NextStepArgs,
} from '@/hooks/nextStepActions';
import type { ExplainabilityEvent } from '@/hooks/useExplainability';
import type { RatingEventView } from '@/hooks/useRatingResult';

/**
 * 「接下来」行状态机红绿锁（spec《接下来行合并》v3 §2.1 十行状态表 + lastContentChange
 * 三态信号 + ratingFresh 门控）。纯函数直调零 DOM；事件构造镜像后端落库形状
 * （eventType/action + createdAt DB datetime 字符串）。
 */

// ---------- 测试数据 ----------

const qaEv = (eventType: string, at: string, runId?: string): ExplainabilityEvent =>
  ({ eventType, createdAt: at, runId, status: 'warning' });
const ratingEv = (action: string, at: string): RatingEventView => ({ action, createdAt: at });

const T = {
  // 一次真质检批（10:00）+ 其后优化回执（10:05）——optimize 信号成立的最小形状
  realQa: '2026-10-14 10:00:00',
  optimize: '2026-10-14 10:05:00',
  reQa: '2026-10-14 10:20:00',      // 手动重新质检（真身门）——optimize 信号过期
  ratingDone: '2026-10-14 11:00:00', // RATING_COMPLETED
  refreshed: '2026-10-14 11:10:00',  // QA_REFRESHED（rewrite 后刷新，晚于评分）
};

const args = (over: Partial<NextStepArgs> = {}): NextStepArgs => ({
  writingStarted: true,
  isStreaming: false,
  qa: { kind: 'done', level: 'amber', pending: 3 },
  qaEvents: [],
  rating: { enabled: true, rated: false, events: [] },
  optCenterAvailable: false,
  rewritePlanAvailable: false,
  optimizeListAvailable: false,
  ...over,
});

// ---------- lastContentChange 三态信号 ----------

test('optimize信号_QA_OPTIMIZE晚于真质检批', () => {
  const qaEvents = [
    qaEv('QA_REPORT_GATE', T.realQa, 'r1'),
    qaEv('QA_OPTIMIZE', T.optimize, 'r2'),
  ];
  assert.equal(lastContentChange(qaEvents, []), 'optimize');
});

test('optimize过期_手动重新质检后新真质检批更晚', () => {
  const qaEvents = [
    qaEv('QA_REPORT_GATE', T.realQa, 'r1'),
    qaEv('QA_OPTIMIZE', T.optimize, 'r2'),
    qaEv('QA_REPORT_GATE', T.reQa, 'r3'),
  ];
  assert.equal(lastContentChange(qaEvents, []), null, '重新质检后 optimize 信号自然过期');
});

test('内嵌复跑非真身门_QA_OPTIMIZE晚于复跑回执也算optimize', () => {
  // 优化阶段2 复跑收敛不发 REAL_QA 事件——流里 QA_OPTIMIZE 是最后一条，仍晚于旧真质检批
  const qaEvents = [qaEv('QA_REPORT_GATE', T.realQa, 'r1'), qaEv('QA_OPTIMIZE', T.optimize)];
  assert.equal(lastContentChange(qaEvents, []), 'optimize');
});

test('rewrite信号_QA_REFRESHED晚于RATING_COMPLETED', () => {
  assert.equal(lastContentChange([], [ratingEv('RATING_COMPLETED', T.ratingDone), ratingEv('QA_REFRESHED', T.refreshed)]), 'rewrite');
});

test('无RATING_COMPLETED而有QA_REFRESHED_保守null', () => {
  assert.equal(lastContentChange([], [ratingEv('QA_REFRESHED', T.refreshed)]), null, 'v2 边界延续');
});

test('QA_REFRESHED早于RATING_COMPLETED_非rewrite', () => {
  // 评分前刷新（复评链 #755：正文已变自动 QA_REFRESHED 再评分）——评分在后，评分新鲜
  assert.equal(lastContentChange([], [ratingEv('QA_REFRESHED', T.realQa), ratingEv('RATING_COMPLETED', T.ratingDone)]), null);
});

test('两态并陈_较晚者胜', () => {
  // optimize(10:05) 早于 rewrite(11:10) → rewrite
  const qaEvents = [qaEv('QA_REPORT_GATE', T.realQa), qaEv('QA_OPTIMIZE', T.optimize)];
  const ratingEvents = [ratingEv('RATING_COMPLETED', T.ratingDone), ratingEv('QA_REFRESHED', T.refreshed)];
  assert.equal(lastContentChange(qaEvents, ratingEvents), 'rewrite');
  // 反转：optimize 更晚 → optimize
  const qaEvents2 = [qaEv('QA_REPORT_GATE', T.realQa), qaEv('QA_OPTIMIZE', T.refreshed)];
  const ratingEvents2 = [ratingEv('RATING_COMPLETED', T.realQa), ratingEv('QA_REFRESHED', T.optimize)];
  assert.equal(lastContentChange(qaEvents2, ratingEvents2), 'optimize');
});

test('空流_一律null', () => {
  assert.equal(lastContentChange([], []), null);
});

// ---------- ratingFresh 门控 ----------

test('ratingFresh_评分晚于一切正文变更', () => {
  const qaEvents = [qaEv('QA_OPTIMIZE', T.optimize)];
  const events = [ratingEv('RATING_COMPLETED', T.ratingDone)];
  assert.ok(ratingFresh(events, qaEvents), '评分在优化后 → 新鲜');
});

test('ratingFresh_评分早于优化_过期', () => {
  const qaEvents = [qaEv('QA_OPTIMIZE', T.refreshed)];
  const events = [ratingEv('RATING_COMPLETED', T.ratingDone)];
  assert.ok(!ratingFresh(events, qaEvents), '评分后优化过 → 评分过期');
});

test('ratingFresh_评分早于QA_REFRESHED_过期_真质检批不参比', () => {
  const qaEvents = [qaEv('QA_REPORT_GATE', T.reQa, 'r3')]; // 重新质检（不改正文）
  const events = [ratingEv('RATING_COMPLETED', T.ratingDone), ratingEv('QA_REFRESHED', T.refreshed)];
  assert.ok(!ratingFresh(events, qaEvents), 'QA_REFRESHED 晚于评分 → 过期');
  // 无正文变更信号（仅真质检批晚于评分）→ 新鲜
  const qaEventsOnlyQa = [qaEv('QA_REPORT_GATE', T.reQa, 'r3')];
  assert.ok(ratingFresh([ratingEv('RATING_COMPLETED', T.ratingDone)], qaEventsOnlyQa), '重新质检不改正文，评分仍新鲜');
});

test('ratingFresh_无RATING_COMPLETED_false', () => {
  assert.ok(!ratingFresh([], [qaEv('QA_OPTIMIZE', T.optimize)]));
});

// ---------- 10 行状态表 ----------

test('行1_纯对话_零动作零stage', () => {
  const out = nextStepActions(args({ writingStarted: false, qa: { kind: 'done', level: 'amber', pending: 5 } }));
  assert.deepEqual(out.actions, []);
  assert.equal(out.stage, null, '不发 stage（纯问句现状不变）');
});

test('行2_写作已开始从未质检_质检一下draft_done', () => {
  const a = args({ qa: { kind: 'never' }, rating: { enabled: true, rated: false, events: [] } });
  const out = nextStepActions(a);
  assert.deepEqual(out.actions.map((x) => x.key), ['qa']);
  assert.equal(out.actions[0].label, '质检一下');
  assert.equal(out.stage, 'draft_done');
});

test('行3_流式一律空_即便质检完成', () => {
  const out = nextStepActions(args({ isStreaming: true }));
  assert.deepEqual(out.actions, []);
  assert.equal(out.stage, null);
});

test('行3_质检运行中_空', () => {
  const out = nextStepActions(args({ qa: { kind: 'running' } }));
  assert.deepEqual(out.actions, []);
  assert.equal(out.stage, null);
});

test('行4_optimize态_评分未启用_仅重新质检', () => {
  const a = args({
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1'), qaEv('QA_OPTIMIZE', T.optimize, 'r2')],
    rating: { enabled: false, rated: false, events: [] },
  });
  const out = nextStepActions(a);
  assert.deepEqual(out.actions.map((x) => x.key), ['reQa']);
  assert.equal(out.stage, 'optimized');
  assert.equal(out.actions[0].label, '重新质检');
});

test('行5_optimize态_启用未评分_重新质检加评一下分', () => {
  const a = args({
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1'), qaEv('QA_OPTIMIZE', T.optimize, 'r2')],
    rating: { enabled: true, rated: false, events: [] },
  });
  const out = nextStepActions(a);
  assert.deepEqual(out.actions.map((x) => x.key), ['reQa', 'rate']);
  assert.equal(out.actions[1].label, '评一下分');
});

test('行6_optimize态_启用已评分_重新质检加复评一下', () => {
  const a = args({
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1'), qaEv('QA_OPTIMIZE', T.optimize, 'r2')],
    rating: { enabled: true, rated: true, events: [ratingEv('RATING_COMPLETED', T.realQa)] },
  });
  const out = nextStepActions(a);
  assert.deepEqual(out.actions.map((x) => x.key), ['reQa', 'reRate']);
  assert.equal(out.actions[1].label, '复评一下');
});

test('行7_rewrite态_复评一下加导出', () => {
  const a = args({
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1')],
    rating: {
      enabled: true, rated: true,
      events: [ratingEv('RATING_COMPLETED', T.ratingDone), ratingEv('QA_REFRESHED', T.refreshed)],
    },
  });
  const out = nextStepActions(a);
  assert.deepEqual(out.actions.map((x) => x.key), ['reRate', 'export']);
  assert.equal(out.stage, 'revised');
});

test('行8_已评分且新鲜_修改意见评分卡导出', () => {
  const a = args({
    qa: { kind: 'done', level: 'amber', pending: 3 },
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1')],
    rating: { enabled: true, rated: true, events: [ratingEv('RATING_COMPLETED', T.ratingDone)] },
  });
  const out = nextStepActions(a);
  assert.deepEqual(out.actions.map((x) => x.key), ['revise', 'ratingTab', 'export']);
  assert.equal(out.stage, 'rated');
  assert.equal(out.actions[0].label, '按评分建议生成修改意见', 'v3 对齐既有锚 :159 逐字');
});

test('行8优先于行9_评分新鲜时不给生成优化清单', () => {
  // pending>0 但评分新鲜 → revise 链（优化会让评分过期，先改再复评更顺）
  const a = args({
    qa: { kind: 'done', level: 'red', pending: 7 },
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1')],
    rating: { enabled: true, rated: true, events: [ratingEv('RATING_COMPLETED', T.ratingDone)] },
  });
  const out = nextStepActions(a);
  assert.equal(out.stage, 'rated');
  assert.ok(!out.actions.some((x) => x.key === 'optimize'));
});

test('行9_质检待处理_未评分_优化加面板入口加评一下分', () => {
  const a = args({ rating: { enabled: true, rated: false, events: [] } });
  const out = nextStepActions(a);
  assert.deepEqual(out.actions.map((x) => x.key), ['optimize', 'optCenter', 'rate']);
  assert.equal(out.actions[0].label, '生成优化清单(3)', '(N)=findings 计数（pending=3）；文案改口径=名副其实（点击零修改只生成清单）');
  assert.equal(out.actions[1].label, '待处理问题(3)', 'P3② 面板常驻入口，N 与页签 badge 同源');
  assert.equal(out.stage, 'qa_pending');
});

test('行9_评分过期不落行8_优化态复评一下兜住', () => {
  // 评分后优化（QA_OPTIMIZE 晚于 RATING_COMPLETED 与真质检批）→ revise 不出（评分已过期），
  // 行 6 优化态带复评一下——v3 行 8 门控升级 ratingFresh 的动机场景
  const a = args({
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1'), qaEv('QA_OPTIMIZE', T.refreshed, 'r9')],
    rating: { enabled: true, rated: true, events: [ratingEv('RATING_COMPLETED', T.ratingDone)] },
  });
  const out = nextStepActions(a);
  assert.equal(out.stage, 'optimized');
  assert.deepEqual(out.actions.map((x) => x.key), ['reQa', 'reRate']);
  assert.ok(!out.actions.some((x) => x.key === 'revise'), '评分过期不误导生成修改意见');
});

test('行9_已评分但events缺RATING_COMPLETED_防御落行9', () => {
  // rated=true（result 在）但 events 空（数据不一致防御）：ratingFresh 无锚 false → 不落行 8
  const a = args({
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1')],
    rating: { enabled: true, rated: true, events: [] },
  });
  const out = nextStepActions(a);
  assert.equal(out.stage, 'qa_pending');
  assert.deepEqual(out.actions.map((x) => x.key), ['optimize', 'optCenter', 'reRate'], '已评分出复评一下');
});

test('行9_质检待处理_评分未启用_优化加面板入口', () => {
  const out = nextStepActions(args({ rating: { enabled: false, rated: false, events: [] } }));
  assert.deepEqual(out.actions.map((x) => x.key), ['optimize', 'optCenter']);
  assert.equal(out.stage, 'qa_pending');
});

test('行9_面板入口常驻_消息组不在场也在_解刷新即失', () => {
  // P3② 顺带解接下来行 spec 未决#6：optCenterAvailable=消息流渲染态（刷新即失），
  // 而 qa_pending 的「待处理问题(N)」由 qaTabState（events 派生）撑——刷新后仍常驻
  const out = nextStepActions(args({
    optCenterAvailable: false,
    qa: { kind: 'done', level: 'red', pending: 7 },
    rating: { enabled: true, rated: false, events: [] },
  }));
  assert.equal(out.actions[1].label, '待处理问题(7)');
});

test('行9_消息组在场_不重复追加通用优化中心', () => {
  // qa_pending 行已有 optCenter key（带计数文案）——行尾追加去重，一个执行一个入口
  const out = nextStepActions(args({
    optCenterAvailable: true,
    qa: { kind: 'done', level: 'amber', pending: 3 },
    rating: { enabled: true, rated: false, events: [] },
  }));
  const optChips = out.actions.filter((x) => x.key === 'optCenter');
  assert.equal(optChips.length, 1, '面板入口唯一（P3① 单点粒度承接后无重复入口）');
  assert.equal(optChips[0].label, '待处理问题(3)', 'qa_pending 优先带计数文案');
});

test('行10_质检全过_启用未评分_仅评一下分', () => {
  const a = args({ qa: { kind: 'done', level: 'green', pending: 0 }, rating: { enabled: true, rated: false, events: [] } });
  const out = nextStepActions(a);
  assert.deepEqual(out.actions.map((x) => x.key), ['rate']);
  assert.equal(out.stage, 'qa_clean');
});

test('行10_质检全过_未启用_导出报告', () => {
  const a = args({ qa: { kind: 'done', level: 'green', pending: 0 }, rating: { enabled: false, rated: false, events: [] } });
  const out = nextStepActions(a);
  assert.deepEqual(out.actions.map((x) => x.key), ['export']);
  assert.equal(out.stage, 'qa_clean');
});

test('行10_质检全过_已评分且新鲜_落行8不落行10', () => {
  const a = args({
    qa: { kind: 'done', level: 'green', pending: 0 },
    qaEvents: [],
    rating: { enabled: true, rated: true, events: [ratingEv('RATING_COMPLETED', T.ratingDone)] },
  });
  const out = nextStepActions(a);
  assert.equal(out.stage, 'rated');
});

// ---------- rewritePlanFresh 门控（S2，#42 P6） ----------

test('rewritePlanFresh_PLAN在场未被消费_true', () => {
  assert.ok(rewritePlanFresh([ratingEv('REWRITE_PLAN_CREATED', T.optimize)]), '首份意见未执行亦在场');
  assert.ok(rewritePlanFresh([
    ratingEv('RATING_COMPLETED', T.ratingDone),
    ratingEv('REWRITE_PLAN_CREATED', T.refreshed),
  ]));
});

test('rewritePlanFresh_EXECUTED晚于PLAN_已消费_false', () => {
  assert.ok(!rewritePlanFresh([
    ratingEv('REWRITE_PLAN_CREATED', T.optimize),
    ratingEv('REWRITE_EXECUTED', T.ratingDone),
  ]), '定向重写已执行，意见清单已消费——chip 退场');
});

test('rewritePlanFresh_多轮循环_取最新一对', () => {
  // 第一轮 plan→execute 后第二轮新 plan 晚于首轮 execute → 在场（后端 RewriteRunLinkage 同构）
  assert.ok(rewritePlanFresh([
    ratingEv('REWRITE_PLAN_CREATED', T.realQa),
    ratingEv('REWRITE_EXECUTED', T.optimize),
    ratingEv('REWRITE_PLAN_CREATED', T.ratingDone),
  ]));
  assert.ok(!rewritePlanFresh([
    ratingEv('REWRITE_PLAN_CREATED', T.realQa),
    ratingEv('REWRITE_PLAN_CREATED', T.optimize),
    ratingEv('REWRITE_EXECUTED', T.refreshed),
  ]));
});

test('rewritePlanFresh_空流_false', () => {
  assert.ok(!rewritePlanFresh([]));
});

// ---------- S2 rewriteNow 镜像 chip（#42 P6） ----------

test('S2_行8_rated态意见在场_尾追加按意见定向重写', () => {
  const a = args({
    rewritePlanAvailable: true,
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1')],
    rating: { enabled: true, rated: true, events: [ratingEv('RATING_COMPLETED', T.ratingDone)] },
  });
  const out = nextStepActions(a);
  assert.deepEqual(out.actions.map((x) => x.key), ['revise', 'ratingTab', 'export', 'rewriteNow']);
  assert.equal(out.actions[3].label, '按意见定向重写');
});

test('S2_行8_意见不在场_不追加', () => {
  const a = args({
    rewritePlanAvailable: false,
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1')],
    rating: { enabled: true, rated: true, events: [ratingEv('RATING_COMPLETED', T.ratingDone)] },
  });
  assert.deepEqual(nextStepActions(a).actions.map((x) => x.key), ['revise', 'ratingTab', 'export']);
});

test('S2_行4-6_optimized态意见在场_尾追加', () => {
  const a = args({
    rewritePlanAvailable: true,
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1'), qaEv('QA_OPTIMIZE', T.optimize, 'r2')],
    rating: { enabled: true, rated: false, events: [] },
  });
  assert.deepEqual(nextStepActions(a).actions.map((x) => x.key), ['reQa', 'rate', 'rewriteNow']);
});

test('S2_行10_qa_clean态意见在场_尾追加', () => {
  const a = args({
    rewritePlanAvailable: true,
    qa: { kind: 'done', level: 'green', pending: 0 },
    rating: { enabled: false, rated: false, events: [] },
  });
  assert.deepEqual(nextStepActions(a).actions.map((x) => x.key), ['export', 'rewriteNow']);
});

test('S2_行7_revised态构造面不含rewriteNow_双保险', () => {
  // 重写执行后 QA_REFRESHED → 行 7；此刻 PLAN≤EXECUTED 意见已消费（真实运行两信号不可同时
  // 成立），且行 7 构造本就不含 chip——门控信号即便异常为 true 也不出（结构性双保险）
  const a = args({
    rewritePlanAvailable: true,
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1')],
    rating: {
      enabled: true, rated: true,
      events: [ratingEv('RATING_COMPLETED', T.ratingDone), ratingEv('QA_REFRESHED', T.refreshed)],
    },
  });
  assert.deepEqual(nextStepActions(a).actions.map((x) => x.key), ['reRate', 'export']);
});

// ---------- S3 清单确认期变体（P2-①） ----------

test('S3_行9_清单在场_主行动变体执行优化清单', () => {
  const a = args({ optimizeListAvailable: true });
  const out = nextStepActions(a);
  assert.equal(out.stage, 'qa_pending');
  assert.deepEqual(out.actions.map((x) => x.key), ['execList', 'optCenter', 'rate']);
  assert.equal(out.actions[0].label, '执行优化清单', '不带(N)——qa.pending 与可批执行数两可语义');
});

test('S3_行9_清单不在场_回落生成优化清单N', () => {
  const out = nextStepActions(args({ optimizeListAvailable: false }));
  assert.deepEqual(out.actions.map((x) => x.key), ['optimize', 'optCenter', 'rate']);
  assert.equal(out.actions[0].label, '生成优化清单(3)', '组退场（渲染态刷新即失）自然回落');
});

test('S3_清单变体仅行9_其他行不受optimizeListAvailable影响', () => {
  // 行 8（评分新鲜）即使信号误传 true 也不出 execList——变体只在 qa_pending 分支内
  const a = args({
    optimizeListAvailable: true,
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa, 'r1')],
    rating: { enabled: true, rated: true, events: [ratingEv('RATING_COMPLETED', T.ratingDone)] },
  });
  const out = nextStepActions(a);
  assert.equal(out.stage, 'rated');
  assert.ok(!out.actions.some((x) => x.key === 'execList'));
});

// ---------- optCenter 追加 ----------

test('optCenterAvailable_非空行尾追加优化中心', () => {
  const out = nextStepActions(args({ optCenterAvailable: true, qa: { kind: 'never' }, rating: { enabled: true, rated: false, events: [] } }));
  assert.deepEqual(out.actions.map((x) => x.key), ['qa', 'optCenter']);
});

test('optCenterAvailable_空行不追加', () => {
  const out = nextStepActions(args({ optCenterAvailable: true, writingStarted: false }));
  assert.deepEqual(out.actions, [], '纯问句行不挂动作');
  const out2 = nextStepActions(args({ optCenterAvailable: true, isStreaming: true }));
  assert.deepEqual(out2.actions, []);
});

// ---------- 优先级链端到端 ----------

test('优先级链_流式压过一切内容变更信号', () => {
  const a = args({
    isStreaming: true,
    qaEvents: [qaEv('QA_REPORT_GATE', T.realQa), qaEv('QA_OPTIMIZE', T.optimize)],
    rating: { enabled: true, rated: true, events: [ratingEv('RATING_COMPLETED', T.ratingDone)] },
  });
  assert.deepEqual(nextStepActions(a).actions, []);
});
