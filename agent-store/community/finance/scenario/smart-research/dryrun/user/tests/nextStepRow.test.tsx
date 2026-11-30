import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, screen, fireEvent, cleanup } from '@testing-library/react';
import React from 'react';
import NextStepRow from '@/components/NextStepRow';
import ChatContainer from '@/components/ChatContainer';
import { ANCHOR_LABELS } from '@/components/QuickActions';
import { STATEFUL_QUICK_ACTION_IDS } from '@/components/writingKit/eventFlow';
import type { NextStepAction } from '@/hooks/nextStepActions';
import type { Message, QuickActionGroup } from '@/types';

/**
 * NextStepRow 组件行为 + ChatContainer quickActionFilter 收敛（spec《接下来行合并》
 * v3 §2.2/§2.7，§5 测试锚「NextStepRow 组件」「ChatContainer」两条）。
 */

test.afterEach(() => cleanup());

// ---------- 测试数据 ----------

const qaChip: NextStepAction = { key: 'qa', label: '质检一下' };
const rateChip: NextStepAction = { key: 'rate', label: '评一下分' };
const noop = () => {};

function renderRow(over: Partial<React.ComponentProps<typeof NextStepRow>> = {}) {
  return render(
    <NextStepRow
      actions={[]} suggestions={[]} loading={false} dismissed={false} isStreaming={false}
      onAction={noop} onPick={noop} onDismiss={noop}
      {...over}
    />
  );
}

// ---------- 可见性矩阵 ----------

test('isStreaming整行null_即便动作问句在场', () => {
  const { container } = renderRow({ isStreaming: true, actions: [qaChip], suggestions: ['问一？'] });
  assert.ok(!container.firstChild);
});

test('动作问句全空且非loading_零渲染', () => {
  const { container } = renderRow();
  assert.ok(!container.firstChild);
});

test('loading pill仅无动作时显示', () => {
  // 无动作+loading+问句空 → 「联想中…」
  const { rerender } = renderRow({ loading: true });
  assert.ok(screen.getByText('联想中…'));
  // 有动作+loading+问句空 → pill 不出（问句静默到达不闪行），动作照常
  rerender(
    <NextStepRow actions={[qaChip]} suggestions={[]} loading dismissed={false} isStreaming={false}
      onAction={noop} onPick={noop} onDismiss={noop} />
  );
  assert.ok(!screen.queryByText('联想中…'));
  assert.ok(screen.getByRole('button', { name: '质检一下' }));
});

test('dismissed_问句组消失动作照常_无✕', () => {
  renderRow({ actions: [qaChip], suggestions: ['问一？'], dismissed: true });
  assert.ok(screen.getByRole('button', { name: '质检一下' }), '动作是管线入口不能被误关');
  assert.ok(!screen.queryByRole('button', { name: '问一？' }), '✕ 只关问句 chips');
  assert.ok(!screen.queryByTitle('本轮关闭（下一轮回复后重新出现）'), 'dismissed 后无 ✕');
});

// ---------- label / 混排 / 配额 ----------

test('label切换_有动作接下来纯问句猜你想问', () => {
  const { rerender } = renderRow({ actions: [qaChip] });
  assert.ok(screen.getByText('接下来：'));
  rerender(
    <NextStepRow actions={[]} suggestions={['问一？']} loading={false} dismissed={false} isStreaming={false}
      onAction={noop} onPick={noop} onDismiss={noop} />
  );
  assert.ok(screen.getByText('猜你想问：'));
});

test('混排顺序_动作前问句后_✕殿后', () => {
  renderRow({ actions: [qaChip, rateChip], suggestions: ['问一？', '问二？'] });
  const labels = screen.getAllByRole('button').map((b) => b.textContent);
  assert.deepEqual(labels, ['质检一下', '评一下分', '问一？', '问二？', '✕']);
});

test('问句配额_动作在场slice2_纯问句slice3', () => {
  const { rerender } = renderRow({ actions: [qaChip], suggestions: ['问一？', '问二？', '问三？'] });
  assert.ok(screen.queryByRole('button', { name: '问三？' }) === null, '动作在场只显 2 问句');
  rerender(
    <NextStepRow actions={[]} suggestions={['问一？', '问二？', '问三？', '问四？']} loading={false}
      dismissed={false} isStreaming={false} onAction={noop} onPick={noop} onDismiss={noop} />
  );
  assert.ok(screen.queryByRole('button', { name: '问四？' }) === null, '纯问句只显 3');
  assert.ok(screen.getByRole('button', { name: '问三？' }));
});

// ---------- 回调 ----------

test('onAction回传key_onPick回传全文_✕触发onDismiss', () => {
  const keys: string[] = []; const picked: string[] = []; let dismisses = 0;
  renderRow({
    actions: [rateChip], suggestions: ['问一？'],
    onAction: (k) => keys.push(k), onPick: (t) => picked.push(t), onDismiss: () => dismisses++,
  });
  fireEvent.click(screen.getByRole('button', { name: '评一下分' }));
  fireEvent.click(screen.getByRole('button', { name: '问一？' }));
  fireEvent.click(screen.getByTitle('本轮关闭（下一轮回复后重新出现）'));
  assert.deepEqual(keys, ['rate'], '动作 chip 回传 key 非 label（执行映射在挂载方）');
  assert.deepEqual(picked, ['问一？']);
  assert.equal(dismisses, 1);
});

test('✕仅问句非空时渲染', () => {
  const { rerender } = renderRow({ actions: [qaChip], suggestions: ['问一？'] });
  assert.ok(screen.getByTitle('本轮关闭（下一轮回复后重新出现）'));
  rerender(
    <NextStepRow actions={[qaChip]} suggestions={[]} loading={false} dismissed={false} isStreaming={false}
      onAction={noop} onPick={noop} onDismiss={noop} />
  );
  assert.ok(!screen.queryByTitle('本轮关闭（下一轮回复后重新出现）'), '纯动作行无 ✕');
});

// ---------- ChatContainer quickActionFilter（§2.7 收敛） ----------

const mkAction = (id: string, label: string, over: Partial<{ message: string; mode: 'send' | 'panel'; kind: 'primary' | 'ghost' }> = {}) =>
  ({ id, label, message: over.message ?? '', mode: over.mode ?? 'send', kind: over.kind ?? 'primary' } as const);

const QA_GROUP: QuickActionGroup = {
  anchor: 'qa_result',
  actions: [
    { ...mkAction('gen_list', '生成优化清单', { message: '优化' }) },
    { ...mkAction('recheck', '重新质检', { message: '质检一下' }) },
    { ...mkAction('fix_F-1', '⚡修正 F-1', { message: '一键修正 F-1', kind: 'ghost' }) },
  ],
};
const OPT_CENTER_GROUP: QuickActionGroup = {
  anchor: 'optimization_center',
  actions: [{ ...mkAction('open_opt_center', '🧾 优化中心', { mode: 'panel' }) }],
};

const msgsWithActions = (groups: QuickActionGroup[]): Message[] => [
  { role: 'assistant', content: '报告已完成', ts: 1, quickActions: groups },
];

const noopRender = (m: Message) => <div>{m.content}</div>;

test('ChatContainer传quickActionFilter_状态级不渲染实例级照常_空组整组丢弃', () => {
  render(
    <ChatContainer
      messages={msgsWithActions([QA_GROUP, OPT_CENTER_GROUP])}
      onSend={noop} isStreaming={false} renderMessage={noopRender}
      quickActionFilter={(id) => !STATEFUL_QUICK_ACTION_IDS.has(id)}
    />
  );
  // 状态级滤除
  assert.ok(!screen.queryByText('生成优化清单'));
  assert.ok(!screen.queryByText('重新质检'));
  // 实例级保留（P1 行内操作照常）
  assert.ok(screen.getByText('⚡修正 F-1'));
  // optimization_center 组滤后空 → 整组丢弃（按钮与锚点行都不渲染）
  assert.ok(!screen.queryByText('🧾 优化中心'));
});

test('ChatContainer不传quickActionFilter_现行为全渲染（通用页零波及）', () => {
  render(
    <ChatContainer
      messages={msgsWithActions([QA_GROUP, OPT_CENTER_GROUP])}
      onSend={noop} isStreaming={false} renderMessage={noopRender}
    />
  );
  assert.ok(screen.getByText('生成优化清单'));
  assert.ok(screen.getByText('重新质检'));
  assert.ok(screen.getByText('⚡修正 F-1'));
  assert.ok(screen.getByText('🧾 优化中心'));
  // 过滤后不产生就地修改：原组对象 actions 数不变
  assert.equal(QA_GROUP.actions.length, 3);
});

test('ChatContainer过滤_实例级独组照常渲染且可点击发送', () => {
  const sent: string[] = [];
  render(
    <ChatContainer
      messages={msgsWithActions([QA_GROUP])}
      onSend={(t) => sent.push(t)} isStreaming={false} renderMessage={noopRender}
      quickActionFilter={(id) => !STATEFUL_QUICK_ACTION_IDS.has(id)}
    />
  );
  // 保留组内按钮点击仍走 onSend（收敛不改变实例级行为）
  const fixBtn = screen.getByText('⚡修正 F-1').closest('button')!;
  fireEvent.click(fixBtn);
  assert.deepEqual(sent, ['一键修正 F-1']);
});

test('ChatContainer插槽行渲染在输入框上方（DOM序先于TextArea，qaEntryRow迁移断言）', () => {
  // 常驻入口长在对话框里不挂视图角落（2026-10-13 挪位拍板；v3 起插槽内容=NextStepRow）
  const { container } = render(
    <ChatContainer messages={[]} onSend={noop} isStreaming={false} renderMessage={noopRender}
      renderAboveInput={() => (
        <NextStepRow actions={[qaChip]} suggestions={[]} loading={false} dismissed={false}
          isStreaming={false} onAction={noop} onPick={noop} onDismiss={noop} />
      )} />
  );
  const chipBtn = screen.getByRole('button', { name: '质检一下' });
  const ta = container.querySelector('textarea');
  assert.ok(ta, '输入框存在');
  assert.ok(
    // compareDocumentPosition：chip 在 ta 之前（ta 的 FOLLOWING 方向含 chip）
    (ta.compareDocumentPosition(chipBtn) & Node.DOCUMENT_POSITION_PRECEDING) !== 0,
    '「接下来」行渲染在输入框上方（DOM 序先于 TextArea）',
  );
});

// ---------- 视觉增强（spec《气泡体验增强》V3/V5） ----------

test('chip带hover过渡类_nsr-chip（V5）', () => {
  renderRow({ actions: [qaChip, rateChip], suggestions: ['问一？'] });
  const chips = screen.getAllByRole('button').filter((b) => b.textContent !== '✕');
  assert.equal(chips.length, 3, '两动作+一问句');
  chips.forEach((b) => assert.ok(b.className.includes('nsr-chip'), `chip 需 nsr-chip 类：${b.textContent}`));
});

test('chip错峰淡入_animationDelay按序递增60ms（V3）', () => {
  renderRow({ actions: [qaChip, rateChip], suggestions: ['问一？'] });
  assert.equal(screen.getByRole('button', { name: '质检一下' }).style.animationDelay, '0ms');
  assert.equal(screen.getByRole('button', { name: '评一下分' }).style.animationDelay, '60ms');
  assert.equal(
    screen.getByRole('button', { name: '问一？' }).style.animationDelay, '120ms',
    '问句接在动作之后继续错峰（index = actions.length + j）',
  );
});

// ---------- 跨栈锚点标签全集锁（2026-10-15 用户拍板「所有状态都要能进气泡」） ----------

test('锚点标签全集锁_后端七锚逐一有前缀标签', () => {
  // ⚠ 跨栈契约：与后端发射点一一对应——
  //   qa_result   ← CheckReportQualityTool:164 / WriteChapterTool:1326
  //   optimize_list ← WriteChapterTool:1450/:1822 / RefreshFactEvidenceTool:347
  //   optimize_done ← WriteChapterTool:1765/:2150
  //   rating_result ← CheckReportRatingTool:316
  //   rewrite_plan  ← CreateRewritePlanTool:211
  //   rewrite_done  ← OrchestratorController:1935
  //   report_done   ← OrchestratorController:1898
  // （optimization_center ← OrchestratorController:1845 单点追加，见文末第二断言）
  // 后端新增锚点若不同步本表，该组渲染无前缀（rewrite_done 曾漏，本测试即其回归锁）。
  const BACKEND_ANCHORS = [
    'qa_result', 'optimize_list', 'optimize_done', 'rating_result',
    'rewrite_plan', 'rewrite_done', 'report_done',
  ];
  BACKEND_ANCHORS.forEach((a) =>
    assert.ok(ANCHOR_LABELS[a], `后端锚点 ${a} 必须有前缀标签（否则整组渲染无前缀）`));
  // optimization_center 有意不设前缀：按钮 label 自带「🧾 优化中心」（未知锚点不显标签的回退天然适用）
  assert.equal(ANCHOR_LABELS['optimization_center'], undefined, '优化中心组不设前缀标签（设计如此）');
});
