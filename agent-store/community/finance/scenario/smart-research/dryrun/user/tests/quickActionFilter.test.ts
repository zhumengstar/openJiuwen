import test from 'node:test';
import assert from 'node:assert/strict';
import {
  STATEFUL_QUICK_ACTION_IDS,
  dropStatefulQuickActions,
  isItemQuickAction,
  writingViewQuickActionFilter,
  dropWritingViewQuickActions,
  extractHandledTopics,
  latestGroupMessage,
} from '@/components/writingKit/eventFlow';
import type { QuickActionGroup, QuickActionData } from '@/types';
import type { ExplainabilityEvent } from '@/hooks/useExplainability';

/**
 * 状态级动线收敛过滤红绿锁（spec《接下来行合并》v3 §2.7）：
 * 正文状态级按钮（生成优化清单/重新质检/复评/修改意见/质检入口/评分入口/优化中心）
 * 收敛进「接下来」行——前端白名单过滤，后端挂载零改动。fail-open：
 * 只滤已知状态级 id，未知 id 一律保留（后端新增动线最坏=两套并存，不误杀）。
 *
 * P3⑤（spec《操作收编》决策点②）：写作视图内 optimize_list 逐项按钮（fix_/fill_/detail_/
 * dismiss_ + confirm_all）随面板单点粒度（P3①）撤退——dropStatefulQuickActions 保持
 * !976 原语义（状态级单滤）给既有消费方，写作视图统一走 writingViewQuickActionFilter
 * （状态级+项级同源，渲染与联想抑制一致）。
 *
 * S2（spec《猜你想问与接下来行全链状态联动》#42 P6）：dropWritingViewQuickActions 组级
 * 追加 rewrite_now 特例滤除——接下来行已有持久镜像 chip「按意见定向重写」，联想不再被
 * rewrite_plan 组抑制；正文渲染谓词不动（意见 Modal 指纹仍在消息级）。组级抑制面 ≠
 * 正文渲染面的唯一分歧点。
 */

const mkAction = (id: string): QuickActionData =>
  ({ id, label: id, message: '', mode: 'send', kind: 'primary' });
const mkGroup = (anchor: string, ids: string[]): QuickActionGroup =>
  ({ anchor, actions: ids.map(mkAction) });

test('集合锁_七id与后端QuickActionBuilderTest状态级id清单锁互锁', () => {
  // 跨栈契约：后端锁七组构造点字面量，前端锁集合——任一侧增删状态级 id 两侧测试都要过
  assert.deepEqual(
    [...STATEFUL_QUICK_ACTION_IDS].sort(),
    ['gen_list', 'gen_rewrite_plan', 'open_opt_center', 'qa_entry', 'rate_entry', 're_rate', 'recheck'].sort(),
  );
});

test('状态级七id全滤掉', () => {
  const groups = [mkGroup('a1', ['gen_list', 'recheck', 're_rate', 'gen_rewrite_plan', 'qa_entry', 'rate_entry', 'open_opt_center'])];
  assert.deepEqual(dropStatefulQuickActions(groups), []);
});

test('实例级保留_fix_fill_detail_dismiss_adopt前缀与confirm_all_rewrite_now', () => {
  const groups = [mkGroup('a1', ['fix_F-1', 'fill_F-2', 'detail_F-3', 'dismiss_F-4', 'adopt_F-5', 'confirm_all', 'rewrite_now'])];
  const out = dropStatefulQuickActions(groups);
  assert.equal(out.length, 1);
  assert.deepEqual(out[0].actions.map((a) => a.id), ['fix_F-1', 'fill_F-2', 'detail_F-3', 'dismiss_F-4', 'adopt_F-5', 'confirm_all', 'rewrite_now']);
});

test('混合组_滤状态级留实例级_组内原序', () => {
  const groups = [mkGroup('qa_result', ['gen_list', 'fix_F-1', 'recheck', 'dismiss_F-2'])];
  const out = dropStatefulQuickActions(groups);
  assert.equal(out.length, 1);
  assert.deepEqual(out[0].actions.map((a) => a.id), ['fix_F-1', 'dismiss_F-2']);
  assert.equal(out[0].anchor, 'qa_result', 'anchor/agentId 组字段原样');
});

test('组滤后空_整组丢弃_非空组保留', () => {
  const groups = [
    mkGroup('optimization_center', ['open_opt_center']),
    mkGroup('finding_panel', ['fix_F-9']),
    mkGroup('report_done', ['qa_entry', 'rate_entry']),
  ];
  const out = dropStatefulQuickActions(groups);
  assert.deepEqual(out.map((g) => g.anchor), ['finding_panel']);
});

test('fail_open_未知id一律保留', () => {
  const groups = [mkGroup('a1', ['brand_new_action', 'gen_list'])];
  const out = dropStatefulQuickActions(groups);
  assert.deepEqual(out[0].actions.map((a) => a.id), ['brand_new_action']);
});

test('纯函数_入参零副作用_空入空出', () => {
  assert.deepEqual(dropStatefulQuickActions([]), []);
  const groups = [mkGroup('a1', ['gen_list', 'fix_F-1'])];
  const snapshot = JSON.parse(JSON.stringify(groups));
  dropStatefulQuickActions(groups);
  assert.deepEqual(groups, snapshot, '原数组与组对象不被就地修改');
});

// ── P3⑤ 写作视图项级撤退（决策点②：真按钮进面板后消息尾组撤退）──

test('P3⑤_项级判定_fix_fill_detail_dismiss前缀与confirm_all', () => {
  assert.ok(isItemQuickAction('fix_F-abc123def456'));
  assert.ok(isItemQuickAction('fill_F-2'));
  assert.ok(isItemQuickAction('detail_F-3'));
  assert.ok(isItemQuickAction('dismiss_F-4'));
  assert.ok(isItemQuickAction('confirm_all'), '批级执行入口随组撤退（面板勾选批执行承接）');
  assert.ok(!isItemQuickAction('adopt_F-5'), 'adopt_=链B意见采纳，不在撤退面');
  assert.ok(!isItemQuickAction('rewrite_now'), 'rewrite_now=B链定向重写，不在撤退面');
  assert.ok(!isItemQuickAction('gen_list'), '状态级归 !976 集合，不重复判定');
});

test('P3⑤_写作视图过滤_状态级项级同滤_adopt_保留', () => {
  const groups = [mkGroup('optimize_list', [
    'fix_F-1', 'fill_F-2', 'detail_F-3', 'dismiss_F-4', 'confirm_all',
  ])];
  assert.deepEqual(dropWritingViewQuickActions(groups), [], 'optimize_list 组全成分都是项级——整组丢弃');
  const mixed = [mkGroup('a1', ['gen_list', 'fix_F-1', 'adopt_F-5', 'brand_new'])];
  const out = dropWritingViewQuickActions(mixed);
  assert.deepEqual(out[0].actions.map((a) => a.id), ['adopt_F-5', 'brand_new'],
    'adopt_/未知 id 保留（fail-open），状态级+项级滤掉；rewrite_now 归 S2 特例段');
});

test('P3⑤_谓词与组级完全同源_rewrite_now两形态同滤', () => {
  const ids = ['gen_list', 'fix_F-1', 'confirm_all', 'rewrite_now', 'other'];
  const viaPredicate = ids.filter(writingViewQuickActionFilter);
  const viaGroup = dropWritingViewQuickActions([mkGroup('a', ids)])[0].actions.map((x) => x.id);
  // 2026-10-15 去重：rewrite_now 收进谓词本体（接下来行镜像 chip 承接），组级抑制面 == 正文渲染面
  assert.deepEqual(viaGroup, viaPredicate, '组级抑制与正文渲染完全一套判定，无特例分歧');
  assert.deepEqual(viaPredicate, ['other'], '状态级+项级+rewrite_now 全滤，仅未知 id fail-open 保留');
});

// ── S2 rewrite_now 特例（#42 P6 镜像 chip 承接后联想不再抑制）──

test('S2_组级滤rewrite_now_单成分组整组丢弃联想照常弹', () => {
  const groups = [mkGroup('rewrite_plan', ['rewrite_now'])];
  assert.deepEqual(dropWritingViewQuickActions(groups), [],
    'rewrite_plan 组滤空=无联想抑制（镜像 chip 已承接，解 P6「正文按钮不进猜你想问」残余)');
});

test('去重_正文渲染谓词滤rewrite_now_镜像chip已承接', () => {
  assert.ok(!writingViewQuickActionFilter('rewrite_now'),
    '接下来行已有持久镜像 chip「按意见定向重写」——正文同语义按钮=无用气泡，渲染面一并滤除');
});

test('去重_rewrite_plan组滤空整组丢弃_前缀标签不渲染', () => {
  assert.deepEqual(dropWritingViewQuickActions([mkGroup('rewrite_plan', ['rewrite_now'])]), [],
    'rewrite_plan 组唯一成分 rewrite_now 被滤——整组丢弃（QuickActions 前缀标签随之不渲染）');
});

test('去重_adopt不受影响_链B意见采纳仍留正文', () => {
  const out = dropWritingViewQuickActions([mkGroup('rewrite_plan', ['adopt_F-1', 'rewrite_now'])]);
  assert.deepEqual(out[0].actions.map((a) => a.id), ['adopt_F-1'],
    'adopt_=链 B 意见采纳（无接下来行镜像 chip）——照旧保留');
});

// ── S4 extractHandledTopics（spec《猜你想问消费处理状态》：联想 body.handled 摘要提取）──

const qaReceipt = (eventType: string, artifact: string, at: string): ExplainabilityEvent =>
  ({ eventType, artifact, createdAt: at });

test('S4_optimize取appliedItems原样_dismiss加已忽略前缀_最新优先', () => {
  const out = extractHandledTopics([
    qaReceipt('QA_OPTIMIZE', JSON.stringify({ appliedItems: ['F-a1 盈利能力 第2章 数据过时', 'F-b2 叙事 第3章 口径不一致'] }), '2026-10-15 10:05:00'),
    qaReceipt('QA_DISMISS', JSON.stringify({ findingIds: ['F-c3'] }), '2026-10-15 10:06:00'),
  ]);
  assert.deepEqual(out,
    ['已忽略 F-c3', 'F-a1 盈利能力 第2章 数据过时', 'F-b2 叙事 第3章 口径不一致'],
    'QA_DISMISS 回执更新→排首；appliedItems 原样、findingIds 加「已忽略 」前缀');
});

test('S4_fid去重_同一finding只收最新回执形态', () => {
  const out = extractHandledTopics([
    qaReceipt('QA_OPTIMIZE', JSON.stringify({ appliedItems: ['F-a1 修正后的账本摘要'] }), '2026-10-15 10:05:00'),
    qaReceipt('QA_DISMISS', JSON.stringify({ findingIds: ['F-a1'] }), '2026-10-15 10:06:00'),
  ]);
  assert.deepEqual(out, ['已忽略 F-a1'], 'F-id 去重，较晚回执形态胜出');
});

test('S4_烂artifact跳过_非字符串与空串丢弃', () => {
  const out = extractHandledTopics([
    qaReceipt('QA_OPTIMIZE', '{ticketNo:"t1",appliedItems:', '2026-10-15 10:05:00'),   // 历史行非法 JSON
    qaReceipt('QA_DISMISS', JSON.stringify({ findingIds: ['F-x1', 123, '', '  '] }), '2026-10-15 10:06:00'),
  ]);
  assert.deepEqual(out, ['已忽略 F-x1'], '烂 JSON 跳过不炸，非字符串/空串项丢弃');
});

test('S4_至多五条_空流与无artifact空出', () => {
  const events = Array.from({ length: 7 }, (_, i) =>
    qaReceipt('QA_DISMISS', JSON.stringify({ findingIds: [`F-${i}`] }), `2026-10-15 10:0${i}:00`));
  assert.equal(extractHandledTopics(events).length, 5, '≤5 条（后端 HANDLED_MAX_ITEMS 同额）');
  assert.deepEqual(extractHandledTopics([]), []);
  assert.deepEqual(extractHandledTopics([qaReceipt('QA_OPTIMIZE', '', '2026-10-15 10:00:00')]), [], '无 artifact 事件跳过');
});

// ── S3 镜像执行词提取（latestGroupMessage）──

test('S3_latestGroupMessage_取最新组message_同anchor替换语义', () => {
  const a1: QuickActionData = { id: 'confirm_all', label: '⚡ 执行全部', message: '一键修正 第1项、第2项', mode: 'send', kind: 'primary' };
  const a2: QuickActionData = { id: 'confirm_all', label: '⚡ 执行全部', message: '一键修正 第1项、第2项、第3项', mode: 'send', kind: 'primary' };
  const msgs = [
    { quickActions: [{ anchor: 'optimize_list', actions: [a1] }] },
    { quickActions: [{ anchor: 'other', actions: [{ id: 'confirm_all', label: 'x', message: '错组', mode: 'send', kind: 'primary' }] }] },
    { quickActions: [{ anchor: 'optimize_list', actions: [a2] }] },
  ];
  assert.equal(latestGroupMessage(msgs, 'optimize_list', 'confirm_all'),
    '一键修正 第1项、第2项、第3项', '同 anchor 新组替换旧组——后写覆盖取最新');
});

test('S3_latestGroupMessage_组不在场或id缺失_undefined', () => {
  assert.equal(latestGroupMessage([], 'optimize_list', 'confirm_all'), undefined, '空消息流');
  assert.equal(latestGroupMessage([{ quickActions: [mkGroup('a1', ['fix_F-1'])] }], 'optimize_list', 'confirm_all'),
    undefined, 'anchor 不匹配');
  assert.equal(latestGroupMessage([{ quickActions: [mkGroup('optimize_list', ['fix_F-1'])] }], 'optimize_list', 'confirm_all'),
    undefined, '组在场但无该 id');
});
