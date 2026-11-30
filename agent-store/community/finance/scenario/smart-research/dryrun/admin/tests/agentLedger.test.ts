import test from 'node:test';
import assert from 'node:assert/strict';
import { ROLE_PREFIXES, toBusinessAgentId, aggregateByBusinessAgent, businessAgentRows } from '../src/utils/agentLedger';
import type { LedgerRow } from '../src/utils/agentLedger';

/**
 * 概览页「业务智能体 Token 消耗 Top5」显示原始 id 的回归锁（2026-10-22）。
 *
 * 现象：榜单上是 `writer-report_1791508303284` / `collector-report_1791508303284` 这种内部 id，
 * 同一份报告还会占 2~3 行。
 * 根因：后端 2026-10-15 起给 `token_usage.agent_id` 加执行角色前缀（`AgentRoles`），
 * 而页面用 `agents.find(x => x.agentId === a.agentId)` 查注册表 —— 带前缀的 id 永远匹配不上，
 * 于是 (a) 名字回退成原始 id、(b) 同一个智能体按角色拆成多行。
 *
 * ⚠️ 只锁「前缀剥不剥」这一条判据：**父 id 必须是已注册智能体**。历史脏行
 * （`collector-ivr-chapter-3`）与公共取材（`collector-__common__`）的父 id 不在注册表里，
 * 必须原样保留，不能剥成更看不懂的半截 id。
 */

const KNOWN = new Set(['report_1788859499360', 'report_1791508303284', 'free_report_v1']);

test('带角色前缀且父 id 已注册 → 归到父智能体 id', () => {
  assert.equal(toBusinessAgentId('writer-report_1791508303284', KNOWN), 'report_1791508303284');
  assert.equal(toBusinessAgentId('collector-report_1791508303284', KNOWN), 'report_1791508303284');
  assert.equal(toBusinessAgentId('deepagent-report_1788859499360', KNOWN), 'report_1788859499360');
  assert.equal(toBusinessAgentId('writer-free_report_v1', KNOWN), 'free_report_v1');
});

test('无前缀 → 原样（lead-intent / 裸父 id / 未注册智能体）', () => {
  assert.equal(toBusinessAgentId('lead-intent', KNOWN), 'lead-intent');
  assert.equal(toBusinessAgentId('free_report_v1', KNOWN), 'free_report_v1');
  assert.equal(toBusinessAgentId('report_1791508303284', KNOWN), 'report_1791508303284');
  assert.equal(toBusinessAgentId('edd_report_agent_v1', KNOWN), 'edd_report_agent_v1');
});

test('父 id 未注册 → 不剥前缀（历史脏行 / 公共取材）', () => {
  // 2026-10-15 之前的 collector 脏行：父 id 是章节 id，不在注册表里
  assert.equal(toBusinessAgentId('collector-ivr-chapter-3', KNOWN), 'collector-ivr-chapter-3');
  assert.equal(toBusinessAgentId('collector-__common__', KNOWN), 'collector-__common__');
  // 智能体被删/未注册时，宁可显示带前缀的原值，也不显示半截 id
  assert.equal(toBusinessAgentId('writer-report_gone', KNOWN), 'writer-report_gone');
});

test('空 id / 只有前缀 → 原样，不抛', () => {
  assert.equal(toBusinessAgentId('', KNOWN), '');
  assert.equal(toBusinessAgentId('writer-', KNOWN), 'writer-');
});

test('前缀清单与后端 AgentRoles 一致（改一边要同步另一边）', () => {
  assert.deepEqual([...ROLE_PREFIXES].sort(), ['collector-', 'deepagent-', 'writer-']);
});

test('同一智能体的三个角色合并成一行，token / 调用数相加', () => {
  const rows: LedgerRow[] = [
    { agentId: 'writer-report_1791508303284', tokens: 31489752, totalCalls: 1008, successCalls: 1000, failedCalls: 8 },
    { agentId: 'collector-report_1791508303284', tokens: 12647196, totalCalls: 552, successCalls: 552, failedCalls: 0 },
    { agentId: 'deepagent-report_1791508303284', tokens: 3661755, totalCalls: 175, successCalls: 175, failedCalls: 0 },
    { agentId: 'report_1788859499360', tokens: 3204766, totalCalls: 166, successCalls: 160, failedCalls: 6 },
  ];
  const agg = aggregateByBusinessAgent(rows, KNOWN);
  assert.equal(agg.length, 2, '同一智能体的三个角色应合并为一行');
  assert.equal(agg[0].agentId, 'report_1791508303284');
  assert.equal(agg[0].tokens, 31489752 + 12647196 + 3661755);
  assert.equal(agg[0].totalCalls, 1008 + 552 + 175);
  assert.equal(agg[0].failedCalls, 8);
  assert.equal(agg[1].agentId, 'report_1788859499360');
  assert.equal(agg[1].tokens, 3204766);
});

test('按 token 降序（榜单取前 5 的前提）', () => {
  const rows: LedgerRow[] = [
    { agentId: 'free_report_v1', tokens: 1, totalCalls: 1, successCalls: 1, failedCalls: 0 },
    { agentId: 'writer-report_1788859499360', tokens: 100, totalCalls: 1, successCalls: 1, failedCalls: 0 },
    { agentId: 'collector-__common__', tokens: 50, totalCalls: 1, successCalls: 1, failedCalls: 0 },
  ];
  assert.deepEqual(aggregateByBusinessAgent(rows, KNOWN).map((r) => r.agentId),
    ['report_1788859499360', 'collector-__common__', 'free_report_v1']);
});

test('归集前后 token 总量不变（不重复计也不丢）', () => {
  const rows: LedgerRow[] = [
    { agentId: 'writer-report_1788859499360', tokens: 10, totalCalls: 1, successCalls: 1, failedCalls: 0 },
    { agentId: 'deepagent-report_1788859499360', tokens: 20, totalCalls: 1, successCalls: 1, failedCalls: 0 },
    { agentId: 'collector-report_1788859499360', tokens: 30, totalCalls: 1, successCalls: 1, failedCalls: 0 },
    { agentId: 'lead-intent', tokens: 5, totalCalls: 1, successCalls: 1, failedCalls: 0 },
  ];
  const sum = (a: LedgerRow[]) => a.reduce((n, r) => n + r.tokens, 0);
  assert.equal(sum(aggregateByBusinessAgent(rows, KNOWN)), sum(rows));
});

test('空输入 → 空数组', () => {
  assert.deepEqual(aggregateByBusinessAgent([], KNOWN), []);
});

/**
 * businessAgentRows —— 榜单场景（「业务智能体 Token 消耗 Top5」）。
 *
 * 与 aggregateByBusinessAgent 的区别：归集是「查表」用的，会**原样保留**未注册的行；
 * 榜单是「列出」，内部记账桶不能当业务智能体展示。口径由后端 `BusinessAgentLedger` 权威给出
 * （接口字段 `byBusinessAgent`），这里的实现是旧 jar 的兜底。
 */
test('businessAgentRows：内部记账桶不进榜单（lead-intent 意图识别 / collector-__common__ 公共取材）', () => {
  const rows: LedgerRow[] = [
    { agentId: 'free_report_v1', tokens: 2297676, totalCalls: 96, successCalls: 96, failedCalls: 0 },
    { agentId: 'lead-intent', tokens: 6002, totalCalls: 5, successCalls: 5, failedCalls: 0 },
    { agentId: 'collector-__common__', tokens: 20631, totalCalls: 2, successCalls: 2, failedCalls: 0 },
  ];
  const out = businessAgentRows(rows, KNOWN);
  assert.deepEqual(out.map((r) => r.agentId), ['free_report_v1'], '榜单只应留下已注册的业务智能体');
  assert.equal(out[0].tokens, 2297676, '被滤掉的行不得把 token 混进来');
});

test('businessAgentRows：已注册智能体按角色归集后保留（降序）', () => {
  const rows: LedgerRow[] = [
    { agentId: 'writer-report_1791508303284', tokens: 100, totalCalls: 10, successCalls: 9, failedCalls: 1 },
    { agentId: 'collector-report_1791508303284', tokens: 50, totalCalls: 5, successCalls: 5, failedCalls: 0 },
    { agentId: 'free_report_v1', tokens: 30, totalCalls: 3, successCalls: 3, failedCalls: 0 },
    { agentId: 'collector-ivr-chapter-3', tokens: 999, totalCalls: 1, successCalls: 1, failedCalls: 0 },
  ];
  const out = businessAgentRows(rows, KNOWN);
  assert.deepEqual(out.map((r) => r.agentId), ['report_1791508303284', 'free_report_v1']);
  assert.equal(out[0].tokens, 150, '同一智能体的多个角色应相加');
  assert.equal(out[0].totalCalls, 15);
});
