import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, screen, cleanup } from '@testing-library/react';
import React from 'react';
import QaTabBadge, { qaTabState } from '@/components/writingKit/QaTabBadge';
import type { ExplainabilityEvent } from '@/hooks/useExplainability';

/**
 * 质检页签徽标三态测试（spec 2026-10-12 P0a，MINOR9「从未质检与无徽标不可辨」根修）。
 * 锁四件事:
 *   1. 从未质检=灰「未质检」——零事件与纯回执(QA_OPTIMIZE/QA_DISMISS)都不算已质检;
 *   2. 已质检=最新批次最差态——旧批 fatal 不污染新批全过(批次判定与风险带单源 graphRisk);
 *   3. 质检中 spinner 优先于事件态(点击常驻入口即转,不等批次落库);
 *   4. pending=fatal+warning(hint 不进计数),gate 失败但零行级 finding → 红「!」。
 */
test.afterEach(cleanup);

const ev = (eventType: string, status?: string, runId?: string, createdAt?: string): ExplainabilityEvent =>
  ({ eventType, status, runId, createdAt });

test('① 从未质检:零事件/纯回执 → 灰「未质检」', () => {
  assert.deepEqual(qaTabState(undefined), { kind: 'never' });
  assert.deepEqual(qaTabState([]), { kind: 'never' });
  // 一键修正/忽略回执不是质检——不得把灰签点亮成已质检态
  const receipts = [
    ev('QA_OPTIMIZE', 'OK', 'r1', '2026-10-12T10:00:00'),
    ev('QA_DISMISS', 'OK', 'r1', '2026-10-12T10:00:01'),
  ];
  assert.deepEqual(qaTabState(receipts), { kind: 'never' });
  render(<QaTabBadge state={qaTabState(receipts)} />);
  assert.ok(screen.getByText('未质检'), '回执孤批应渲染灰签「未质检」');
});

test('② 已质检:最新批次最差态着色+计数(旧批不污染新批)', () => {
  const oldFatal = [
    ev('QA_CHAPTER_GATE', 'passed', 'r1', '2026-10-12T10:00:00'),
    ev('QA_RULE_OUTCOME', 'fatal', 'r1', '2026-10-12T10:00:01'),
  ];
  const newClean = [
    ...oldFatal,
    ev('QA_CHAPTER_GATE', 'passed', 'r2', '2026-10-12T11:00:00'),
    ev('QA_RULE_OUTCOME', 'passed', 'r2', '2026-10-12T11:00:01'),
  ];
  assert.deepEqual(qaTabState(oldFatal), { kind: 'done', level: 'red', pending: 1 });
  assert.deepEqual(qaTabState(newClean), { kind: 'done', level: 'green', pending: 0 }, '旧批 fatal 不得污染新批全过');
  render(<QaTabBadge state={qaTabState(oldFatal)} />);
  assert.ok(screen.getByText('1 项'), '红态应显示 pending 计数');
});

test('③ 警告琥珀/门失败零行级→「!」/质检中 spinner', () => {
  const warn = [
    ev('QA_CHAPTER_GATE', 'passed', 'r1', '2026-10-12T10:00:00'),
    ev('QA_RULE_OUTCOME', 'warning', 'r1', '2026-10-12T10:00:01'),
    ev('QA_RULE_OUTCOME', 'hint', 'r1', '2026-10-12T10:00:02'),
  ];
  assert.deepEqual(qaTabState(warn), { kind: 'done', level: 'amber', pending: 1 }, 'hint 不进 pending');
  const gateFailedNoFinding = [ev('QA_REPORT_GATE', 'failed', 'r3', '2026-10-12T12:00:00')];
  assert.deepEqual(qaTabState(gateFailedNoFinding), { kind: 'done', level: 'red', pending: 0 });
  render(<QaTabBadge state={qaTabState(gateFailedNoFinding)} />);
  assert.ok(screen.getByText('!'), '门失败零行级 finding 应渲染「!」');
  // 质检中优先于一切事件态
  assert.deepEqual(qaTabState(warn, true), { kind: 'running' });
  render(<QaTabBadge state={{ kind: 'running' }} />);
  assert.ok(document.querySelector('.anticon-loading'), '质检中应渲染 spinner');
});
