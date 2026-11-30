import test from 'node:test';
import assert from 'node:assert/strict';
import { stableMessageKeys } from '@/components/chatMessageKeys';
import type { Message } from '@/types';

/**
 * 聊天消息稳定 key 回归测试（纯函数，node --test）。
 *
 * 锁 2026-10-13 报障「报告写作过程中，聊天框里被收起的气泡（灰色对话气泡 / 思考气泡）点击后无法展开」：
 * refreshThread 把 thread.messages **整表替换**成 DB 版，而 DB 版比本地少若干条非持久化消息
 * （thinking 只推 SSE 不落库）→ 条数变了。此前 ChatContainer 用数组下标当 key，React 按位置复用
 * 组件实例 → 气泡本地展开态被重置/错位。
 *
 * 红绿锚：
 *   ① 整表重载（去掉 thinking 条）后，**剩余每条消息的 key 必须不变**（旧实现=下标，全错位）；
 *   ② 同一 (role,phase) 的多条必须拿到不同 key（否则 React 报重复 key + 复用错实例）；
 *   ③ DB 侧把消息重排（如 upsert 把某条挪到末尾）时 key 跟着**消息**走、不跟位置走。
 * 运行：npm run test:chatkeys
 */
const m = (o: Partial<Message>): Message => ({ role: 'assistant', content: '', ts: 1, ...o } as Message);

/** 实测形态：用户消息 + 公共检索卡 + 章进度气泡 + 思考气泡 + 对话气泡 + 下一章进度气泡。 */
const LIVE: Message[] = [
  m({ role: 'user', content: '写一份尽调报告', phase: null }),
  m({ phase: 'retrieval_ch0', content: '{"t":"plan"}' }),
  m({ phase: 'progress_ch1', content: '正在撰写' }),
  m({ phase: 'thinking', content: '先看工单…' }),
  m({ phase: 'dialogue', content: '好的，已开始写作' }),
  m({ phase: 'progress_ch2', content: '正在撰写' }),
];

/** DB 版：thinking 不落库 → 少一条（正是报障时的替换）。 */
const RELOADED = LIVE.filter((x) => x.phase !== 'thinking');

test('整表重载丢非持久化消息后_剩余消息 key 不变', () => {
  const before = stableMessageKeys(LIVE);
  const keyByMsg = new Map<Message, string>();
  LIVE.forEach((x, i) => keyByMsg.set(x, before[i]));
  const after = stableMessageKeys(RELOADED);
  RELOADED.forEach((x, i) => {
    assert.equal(after[i], keyByMsg.get(x), `「${x.phase ?? 'plain'}」重载后 key 必须不变`);
  });
  // 下标 key 下这条断言必挂：thinking 之后的消息全部前移一位（见下一条用例）。
  assert.equal(after.length, LIVE.length - 1);
});

test('旧实现（下标）会错位_证明本用例有效', () => {
  // 下标 key 下：同一条 dialogue 消息在 LIVE 里是下标 4、重载后落到下标 3 → key 由 '4' 变 '3'，
  // React 按位置复用实例 → 展开态错位（这正是报障根因）。
  assert.equal(LIVE[4].phase, 'dialogue');
  assert.equal(RELOADED[3].phase, 'dialogue');
  assert.notEqual(String(3), String(4));
  // 稳定 key 下同一条消息两次得到同一个 key：
  assert.equal(stableMessageKeys(RELOADED)[3], stableMessageKeys(LIVE)[4]);
});

test('同 role+phase 多条_key 互不相同且按序稳定', () => {
  const multi = [
    m({ phase: 'dialogue', content: '第一答' }),
    m({ phase: 'dialogue', content: '第二答' }),
    m({ phase: 'progress_ch3', content: '第一轮' }),
    m({ phase: 'progress_ch3', content: '重写轮' }),
  ];
  const keys = stableMessageKeys(multi);
  assert.equal(new Set(keys).size, keys.length, '不得有重复 key');
  assert.deepEqual(keys, stableMessageKeys(multi), '同一输入两次调用结果一致');
  assert.notEqual(keys[0], keys[1]);
  assert.notEqual(keys[2], keys[3]);
});

test('重排（DB upsert 挪到末尾）时 key 跟消息走不跟位置走', () => {
  // 后端 upsertMessage 是「移除同 phase 再追加」→ 该条会挪到 messages 末尾。取检索卡做样本：
  // RELOADED = [user, retrieval_ch0, progress_ch1, dialogue, progress_ch2]
  const reordered = [
    RELOADED[0], RELOADED[2], RELOADED[3], RELOADED[4], RELOADED[1],   // retrieval_ch0 挪到末尾
  ];
  const a = stableMessageKeys(RELOADED);
  const b = stableMessageKeys(reordered);
  assert.equal(reordered[4].phase, 'retrieval_ch0', '样本前提：检索卡确实挪到了末尾');
  assert.equal(b[4], a[1], 'retrieval_ch0 从下标 1 挪到 4，key 必须不变');
  assert.equal(b[0], a[0], '其余消息 key 也不受影响');
});

test('空列表_返回空数组', () => {
  assert.deepEqual(stableMessageKeys([]), []);
});

test('phase 缺失不塌成同一 key_按 role 区分', () => {
  const keys = stableMessageKeys([m({ role: 'user', phase: null }), m({ role: 'assistant', phase: null })]);
  assert.notEqual(keys[0], keys[1]);
});
