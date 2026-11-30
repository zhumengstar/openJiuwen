import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, screen, fireEvent, cleanup, waitFor, act } from '@testing-library/react';
import React from 'react';
import { shouldFetchIdleSuggestions } from '@/hooks/shouldFetchIdleSuggestions';
import { useIdleSuggestions, type IdleSuggestionsApi } from '@/hooks/useIdleSuggestions';
import IdleSuggestionRow from '@/components/IdleSuggestionRow';
import ChatContainer from '@/components/ChatContainer';
import AgentChatView from '@/components/AgentChatView';
import { useConversationStore } from '@/store/conversationStore';
import { __setRequestPost, lastPost } from '@/services/request';
import type { Message, QuickActionGroup, QuickActionData } from '@/types';

/**
 * 闲时联想建议通道测试（spec《闲时联想建议通道》2026-10-13 §5 测试锚）。
 * 四层：
 *   ① shouldFetchIdleSuggestions 纯函数抑制矩阵（五条件全分支）
 *   ② ChatContainer 插槽 ctx：hasDraft 分流（空=直发信号 / 有草稿=追加预填不覆盖）
 *   ③ IdleSuggestionRow 渲染矩阵 + useIdleSuggestions hook 级（触发/清场/去重/静默/L1 抑制）
 *   ④ AgentChatView 全链接线（下降沿→出行→点击直发→清场）
 */

test.afterEach(() => {
  cleanup();
  __setRequestPost(null);
  useConversationStore.setState({ pendingQuickActions: {} });
  hookApi = null;
});

// ---------- 测试数据 ----------

const mkMsgs = (ts: number): Message[] => [
  { role: 'user', content: '帮我分析一下', ts: ts - 2 },
  { role: 'assistant', content: '好的，这是分析结果。', ts },
];

const noopRender = (m: Message) => <div>{m.content}</div>;

// hook 挂载桩：直取 useIdleSuggestions 出参断言内部状态流转
let hookApi: IdleSuggestionsApi | null = null;
function HookHarness({ threadId, messages, isStreaming, send, checkWritingInProgress,
  excludeActions, stage, handled, pendingGroupFilter }: {
  threadId: string; messages: Message[]; isStreaming: boolean;
  send: (t: string) => void; checkWritingInProgress?: () => Promise<boolean>;
  excludeActions?: string[]; stage?: string | null; handled?: string[];
  pendingGroupFilter?: (groups: QuickActionGroup[]) => QuickActionGroup[];
}) {
  hookApi = useIdleSuggestions({
    threadId, messages, isStreaming, send, checkWritingInProgress,
    excludeActions, stage, handled, pendingGroupFilter,
  });
  return null;
}

// ---------- ① 纯函数抑制矩阵 ----------

test('①-1 五条件全真 → 联想（下降沿基准）', () => {
  assert.equal(shouldFetchIdleSuggestions({
    wasStreaming: true, isStreaming: false, pendingGroups: 0,
    latestAiTs: 100, lastFetchedAiTs: null, messageCount: 2, writingInProgress: false,
  }), true);
});

test('①-2 抑制矩阵：五条件任一假即不联想', () => {
  const base = {
    wasStreaming: true, isStreaming: false, pendingGroups: 0,
    latestAiTs: 100, lastFetchedAiTs: null as number | null, messageCount: 2, writingInProgress: false,
  };
  // 条件1：非下降沿（重渲染 was=false / 流中 is=true）
  assert.equal(shouldFetchIdleSuggestions({ ...base, wasStreaming: false }), false, '非下降沿（重渲染）');
  assert.equal(shouldFetchIdleSuggestions({ ...base, isStreaming: true }), false, '流式中');
  // 条件2：L1 动线气泡未消费（L1 抑制 L2）
  assert.equal(shouldFetchIdleSuggestions({ ...base, pendingGroups: 1 }), false, 'L1 抑制');
  // 条件3：轮次去重（无 assistant ts / 已生成过同 ts）
  assert.equal(shouldFetchIdleSuggestions({ ...base, latestAiTs: null }), false, '无 assistant 消息');
  assert.equal(shouldFetchIdleSuggestions({ ...base, lastFetchedAiTs: 100 }), false, '同轮已生成');
  // 条件4：冷会话
  assert.equal(shouldFetchIdleSuggestions({ ...base, messageCount: 1 }), false, '会话 <2 条');
  // 条件5：在途写作
  assert.equal(shouldFetchIdleSuggestions({ ...base, writingInProgress: true }), false, '在途写作');
});

// ---------- ② ChatContainer 插槽 ctx（spec §2.4） ----------

test('②-1 空输入：ctx.hasDraft=false → 挂载方走直发分支', () => {
  const sent: string[] = [];
  render(
    <ChatContainer messages={[]} onSend={(t) => sent.push(t)} isStreaming={false}
      renderMessage={noopRender}
      renderAboveInput={(ctx) => (
        <button onClick={() => (ctx.hasDraft ? ctx.appendDraft('建议X') : sent.push('建议X'))}>pick</button>
      )}
    />
  );
  fireEvent.click(screen.getByRole('button', { name: 'pick' }));
  assert.deepEqual(sent, ['建议X'], '空输入走直发（sendSuggestion）分支');
});

test('②-2 有草稿：ctx.appendDraft 换行追加不覆盖（prefillRequest 同款语义）', () => {
  render(
    <ChatContainer messages={[]} onSend={() => {}} isStreaming={false}
      renderMessage={noopRender}
      renderAboveInput={(ctx) => <button onClick={() => ctx.appendDraft('建议X')}>pick</button>}
    />
  );
  const ta = screen.getByRole('textbox') as HTMLTextAreaElement;
  fireEvent.change(ta, { target: { value: '草稿  ' } });
  fireEvent.click(screen.getByRole('button', { name: 'pick' }));
  assert.equal(ta.value, '草稿\n建议X', '尾部空白收口+换行追加，草稿不被覆盖');
});

// ---------- ③ IdleSuggestionRow 渲染矩阵 + hook 级 ----------

test('③-1 行渲染矩阵：streaming/dismissed/空结果零渲染；loading 出「联想中…」', () => {
  const { rerender, container } = render(
    <IdleSuggestionRow suggestions={['问一？']} loading={false} dismissed={false}
      isStreaming onDismiss={() => {}} onPick={() => {}} />
  );
  assert.ok(!container.firstChild, 'streaming 中隐藏');
  rerender(
    <IdleSuggestionRow suggestions={['问一？']} loading={false} dismissed
      isStreaming={false} onDismiss={() => {}} onPick={() => {}} />
  );
  assert.ok(!container.firstChild, '✕ 关闭后本轮隐藏');
  rerender(
    <IdleSuggestionRow suggestions={[]} loading={false} dismissed={false}
      isStreaming={false} onDismiss={() => {}} onPick={() => {}} />
  );
  assert.ok(!container.firstChild, '空结果零渲染（静默无行）');
  rerender(
    <IdleSuggestionRow suggestions={[]} loading dismissed={false}
      isStreaming={false} onDismiss={() => {}} onPick={() => {}} />
  );
  assert.ok(screen.getByText('联想中…'), 'loading 行内小胶囊');
});

test('③-2 行为：候选点击 onPick(全文)、✕ 点击 onDismiss、≤3 胶囊渲染', () => {
  let picked = ''; let dismisses = 0;
  render(
    <IdleSuggestionRow
      suggestions={['问一？', '问二？', '问三？']}
      loading={false} dismissed={false} isStreaming={false}
      onDismiss={() => dismisses++} onPick={(t) => { picked = t; }}
    />
  );
  assert.ok(screen.getByText('猜你想问：'), 'label 在场');
  fireEvent.click(screen.getByRole('button', { name: '问二？' }));
  assert.equal(picked, '问二？', '点击候选回传全文');
  fireEvent.click(screen.getByTitle('本轮关闭（下一轮回复后重新出现）'));
  assert.equal(dismisses, 1, '✕ 点击触发本轮关闭');
});

test('③-3 hook：下降沿 fetch→出行（slice≤3）；URL 带 threadId', async () => {
  const urls: string[] = [];
  __setRequestPost(async (url) => { urls.push(url); return { data: { suggestions: ['问一？', '问二？', '问三？', '问四？'] } }; });
  const send = (t: string) => { void t; };
  const { rerender } = render(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send} />
  );
  rerender(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send} />
  );
  await waitFor(() => assert.ok(hookApi && hookApi.suggestions.length === 3));
  assert.deepEqual(hookApi!.suggestions, ['问一？', '问二？', '问三？'], '后端 4 条前端只显 3');
  assert.deepEqual(urls, ['/api/suggestions/t1'], 'POST /api/suggestions/{sessionId}');
  // 纯增强标记锁：请求须带 skipErrorToast（拦截器不弹全局 toast）+ 单独放宽超时
  // （共享实例 15s 早于后端 LlmClient read 120s，会先炸）——LLM 慢/挂用户零感知
  assert.equal((lastPost.config as { skipErrorToast?: boolean } | undefined)?.skipErrorToast, true,
    '联想请求带 skipErrorToast 标记');
  assert.equal((lastPost.config as { timeout?: number } | undefined)?.timeout, 30000,
    '联想请求单独放宽超时至 30s');
  assert.equal(hookApi!.loading, false, 'loading 归零');
});

test('③-4 hook：轮次去重——同 ts 重渲染不重复 fetch', async () => {
  let calls = 0;
  __setRequestPost(async () => { calls++; return { data: { suggestions: ['问一？'] } }; });
  const send = () => {};
  const { rerender } = render(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send} />
  );
  rerender(<HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send} />);
  await waitFor(() => assert.equal(calls, 1));
  // 同 ts 新数组 identity 重渲染（useReportRecovery 轮询形态）→ 不再 fetch
  rerender(<HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send} />);
  rerender(<HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send} />);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(calls, 1, '轮次去重：同 ts 只 fetch 一次');
});

test('③-5 hook：L1 抑制——未消费 quick_actions 在场不 fetch', async () => {
  let calls = 0;
  __setRequestPost(async () => { calls++; return { data: { suggestions: ['问一？'] } }; });
  useConversationStore.setState({ pendingQuickActions: { t1: [{ anchor: 'a1', actions: [] }] } });
  const send = () => {};
  const { rerender } = render(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send} />
  );
  rerender(<HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send} />);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(calls, 0, 'L1 动线气泡未消费 → L2 不联想');
});

test('③-6 hook：清场三时机——手动发送/✕/新流上升沿', async () => {
  __setRequestPost(async () => ({ data: { suggestions: ['问一？'] } }));
  const sent: string[] = [];
  const send = (t: string) => { sent.push(t); };
  const { rerender } = render(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send} />
  );
  rerender(<HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send} />);
  await waitFor(() => assert.ok(hookApi && hookApi.suggestions.length === 1));

  // 时机①：手动发送（sendWithClear）→ 清场 + 走既有 send
  act(() => { hookApi!.sendWithClear('手动消息'); });
  assert.deepEqual(sent, ['手动消息']);
  assert.equal(hookApi!.suggestions.length, 0, '手动发送即清场');

  // 时机③：✕ 本轮关闭
  act(() => { hookApi!.onDismiss(); });
  assert.equal(hookApi!.dismissed, true);

  // 时机②：新流上升沿复位（下一轮流结束重新评估）
  rerender(<HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send} />);
  assert.equal(hookApi!.dismissed, false, '上升沿复位 ✕ 态');
  assert.equal(hookApi!.suggestions.length, 0);
});

test('③-7 hook：在途写作探针=true 本轮不 fetch；下一轮（新 ts）恢复', async () => {
  let calls = 0;
  __setRequestPost(async () => { calls++; return { data: { suggestions: ['问一？'] } }; });
  const send = () => {};
  // 断流兜底场景：daemon 保底写作中（探针 true）。
  // rerender 包 async act：探针 await 的微任务续体里 setLoading 会落在 act 域外（React 警告）
  const { rerender } = render(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send}
      checkWritingInProgress={async () => true} />
  );
  await act(async () => {
    rerender(
      <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send}
        checkWritingInProgress={async () => true} />
    );
  });
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(calls, 0, '在途写作本轮不联想');

  // 下一轮：新 assistant ts + 探针 false → 恢复联想
  await act(async () => {
    rerender(
      <HookHarness threadId="t1" messages={mkMsgs(200)} isStreaming send={send}
        checkWritingInProgress={async () => false} />
    );
  });
  await act(async () => {
    rerender(
      <HookHarness threadId="t1" messages={mkMsgs(200)} isStreaming={false} send={send}
        checkWritingInProgress={async () => false} />
    );
  });
  await waitFor(() => assert.equal(calls, 1), { timeout: 3000 });
});

test('③-8 hook：纯增强——fetch 失败静默零状态残留零 unhandled rejection', async () => {
  __setRequestPost(async () => { throw new Error('boom'); });
  const send = () => {};
  const { rerender } = render(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send} />
  );
  // async act：吞错后 finally 的 setLoading(false) 落在微任务续体，须在 act 域内冲净
  await act(async () => {
    rerender(<HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send} />);
  });
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(hookApi!.suggestions.length, 0, '失败无行');
  assert.equal(hookApi!.loading, false, 'loading 不悬挂');
});

// ---------- ④ AgentChatView 全链接线 ----------

test('④ AgentChatView：下降沿出行→空输入点击直发→清场', async () => {
  __setRequestPost(async () => ({ data: { suggestions: ['下一章写什么？', '帮我总结要点'] } }));
  const sent: string[] = [];
  const props = {
    thread: { id: 't1', agent_type: null },
    messages: mkMsgs(100),
    session: { id: 'u1', username: 'tester', roleId: 'r1', roleIds: ['r1'], token: 'tk', ts: 1 },
    agent: null,
    send: async (t: string) => { sent.push(t); },
    stop: () => {},
    uploadFile: async () => ({}) as never,
  };
  const { rerender } = render(<AgentChatView {...props} isStreaming />);
  rerender(<AgentChatView {...props} isStreaming={false} />);
  await waitFor(() => assert.ok(screen.getByText('猜你想问：')));
  // 空输入直发：点击候选 → 走既有 send 通道，行清场
  fireEvent.click(screen.getByRole('button', { name: '帮我总结要点' }));
  await waitFor(() => assert.deepEqual(sent, ['帮我总结要点']));
  assert.ok(!screen.queryByText('猜你想问：'), '发送后联想行立即撤下');
});

test('④-b AgentChatView：有草稿点击 → 追加预填不发送', async () => {
  __setRequestPost(async () => ({ data: { suggestions: ['帮我总结要点'] } }));
  const sent: string[] = [];
  const props = {
    thread: { id: 't1', agent_type: null },
    messages: mkMsgs(100),
    session: { id: 'u1', username: 'tester', roleId: 'r1', roleIds: ['r1'], token: 'tk', ts: 1 },
    agent: null,
    send: async (t: string) => { sent.push(t); },
    stop: () => {},
    uploadFile: async () => ({}) as never,
  };
  const { rerender } = render(<AgentChatView {...props} isStreaming />);
  rerender(<AgentChatView {...props} isStreaming={false} />);
  await waitFor(() => assert.ok(screen.getByText('猜你想问：')));
  const ta = screen.getByRole('textbox') as HTMLTextAreaElement;
  fireEvent.change(ta, { target: { value: '另外想问' } });
  fireEvent.click(screen.getByRole('button', { name: '帮我总结要点' }));
  assert.equal(ta.value, '另外想问\n帮我总结要点', '草稿追加换行不覆盖');
  assert.deepEqual(sent, [], '有草稿不直发，发送权留给用户');
});

// ---------- ⑤ v3 扩参：body 快照（exclude/stage）+ pendingGroupFilter ----------

/** body 捕获桩：post 第二参即 hook 快照的可选 body（缺省 undefined=旧调用方现行为）。 */
function captureBodies(): { bodies: unknown[]; calls: () => number } {
  const bodies: unknown[] = [];
  __setRequestPost(async (_url, body) => {
    bodies.push(body);
    return { data: { suggestions: ['问一？'] } };
  });
  return { bodies, calls: () => bodies.length };
}

const mkAction = (id: string): QuickActionData =>
  ({ id, label: id, message: '', mode: 'send', kind: 'primary' });

// 本地字面量版 dropStateful（Task 6 才落 eventFlow.STATEFUL_QUICK_ACTION_IDS，勿提前 import
// 未实现符号）：七 id 与后端 QuickActionBuilderTest「状态级id清单锁」互锁
const STATEFUL_IDS = ['gen_list', 'recheck', 're_rate', 'gen_rewrite_plan', 'qa_entry', 'rate_entry', 'open_opt_center'];
const dropStateful = (gs: QuickActionGroup[]): QuickActionGroup[] =>
  gs.map((g) => ({ ...g, actions: g.actions.filter((a) => !STATEFUL_IDS.includes(a.id)) }))
    .filter((g) => g.actions.length > 0);

test('⑤-1 不传新参 → fetch body=undefined（旧调用方逐字节现行为回归）', async () => {
  const { bodies, calls } = captureBodies();
  const send = () => {};
  const { rerender } = render(<HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send} />);
  rerender(<HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send} />);
  await waitFor(() => assert.equal(calls(), 1));
  assert.equal(bodies[0], undefined, '缺省不发 body 对象');
});

test('⑤-2 传 exclude+stage → body={exclude, stage} 快照进请求', async () => {
  const { bodies, calls } = captureBodies();
  const send = () => {};
  const { rerender } = render(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send}
      excludeActions={['质检一下', '按质检结果优化(3)']} stage="qa_pending" />
  );
  rerender(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send}
      excludeActions={['质检一下', '按质检结果优化(3)']} stage="qa_pending" />
  );
  await waitFor(() => assert.equal(calls(), 1));
  assert.deepEqual(bodies[0], { exclude: ['质检一下', '按质检结果优化(3)'], stage: 'qa_pending' });
});

test('⑤-3 stage=null 且 exclude 空 → 不发 body；仅 stage 在场 → exclude 空数组随行', async () => {
  const { bodies, calls } = captureBodies();
  const send = () => {};
  // 场景一：stage=null + 空 exclude → undefined
  const { rerender } = render(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send} excludeActions={[]} stage={null} />
  );
  rerender(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send} excludeActions={[]} stage={null} />
  );
  await waitFor(() => assert.equal(calls(), 1));
  assert.equal(bodies[0], undefined, '两参都空不发 body');
  // 场景二：新轮次仅 stage 在场（动作空行）→ body 带 exclude:[]（后端规则 5 条件不满足自动跳过）
  const { rerender: rr2 } = render(
    <HookHarness threadId="t2" messages={mkMsgs(200)} isStreaming send={send} excludeActions={[]} stage="draft_done" />
  );
  rr2(
    <HookHarness threadId="t2" messages={mkMsgs(200)} isStreaming={false} send={send} excludeActions={[]} stage="draft_done" />
  );
  await waitFor(() => assert.equal(calls(), 2));
  assert.deepEqual(bodies[1], { exclude: [], stage: 'draft_done' });
});

test('⑤-4 pendingGroupFilter：状态级组滤后 0 组 → 不抑制联想（写作视图收敛后语义）', async () => {
  const { calls } = captureBodies();
  // 优化中心播报挂的状态级组（open_opt_center）——收敛后正文不再渲染，不应抑制问句
  useConversationStore.setState({
    pendingQuickActions: { t1: [{ anchor: 'optimization_center', actions: [mkAction('open_opt_center')] }] },
  });
  const send = () => {};
  const { rerender } = render(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send} pendingGroupFilter={dropStateful} />
  );
  rerender(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send} pendingGroupFilter={dropStateful} />
  );
  await waitFor(() => assert.equal(calls(), 1), { timeout: 3000 });
  assert.ok(hookApi && hookApi.suggestions.length === 1, '滤后 0 组=不抑制，问句正常出行');
});

test('⑤-5 对照：同组不传 filter → L1 抑制现行为不变（通用页零波及）', async () => {
  let calls = 0;
  __setRequestPost(async () => { calls++; return { data: { suggestions: ['问一？'] } }; });
  useConversationStore.setState({
    pendingQuickActions: { t1: [{ anchor: 'optimization_center', actions: [mkAction('open_opt_center')] }] },
  });
  const send = () => {};
  const { rerender } = render(<HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send} />);
  rerender(<HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send} />);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(calls, 0, '不传 filter=现状：未消费动线在场仍抑制');
});

test('⑤-6 可选键一律丢键而非置 undefined：exclude 在场 + stage=null → body 无 stage 键', async () => {
  const { bodies, calls } = captureBodies();
  const send = () => {};
  const { rerender } = render(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send}
      excludeActions={['质检一下']} stage={null} />
  );
  rerender(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send}
      excludeActions={['质检一下']} stage={null} />
  );
  await waitFor(() => assert.equal(calls(), 1));
  assert.deepEqual(bodies[0], { exclude: ['质检一下'] },
    'stage=null 必须是「键不在」而非「键为 undefined」');
  assert.ok(!Object.prototype.hasOwnProperty.call(bodies[0], 'stage'),
    'own enumerable key 必须不存在——strict deepEqual / hasOwnProperty 都判键存在（JSON.stringify 丢键只救线上报文）');
});

test('⑤-7 handled 非空 → body 带 handled 数组（S4 正路径）', async () => {
  const { bodies, calls } = captureBodies();
  const send = () => {};
  const { rerender } = render(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming send={send}
      handled={['已忽略 财务数据口径']} />
  );
  rerender(
    <HookHarness threadId="t1" messages={mkMsgs(100)} isStreaming={false} send={send}
      handled={['已忽略 财务数据口径']} />
  );
  await waitFor(() => assert.equal(calls(), 1));
  assert.deepEqual(bodies[0], { exclude: [], handled: ['已忽略 财务数据口径'] });
});
