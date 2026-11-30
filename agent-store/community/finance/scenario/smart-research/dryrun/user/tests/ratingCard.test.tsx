import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, waitFor, cleanup, screen } from '@testing-library/react';
import RatingCard from '@/components/writingKit/RatingCard';
import { __setRequestGet } from '@/services/request';
import type { Thread } from '@/types';

/**
 * 评分卡组件层测试（jsdom 真挂载 + request mock，真 hook→组件链路）——
 * spec：doc/plans/质检评分可读性与操作收编-spec-2026-10-14.md Phase 1（RatingCard
 * 可读性：rationale 默认折叠两行 / opinion 限高滚动 / 字号五档对齐）。
 *
 * 锁三件事：
 *   ① 有结果：维度名/rationale/建议/opinion 全部在场（antd Paragraph ellipsis 在 jsdom
 *      无布局测量 → 全文渲染——折叠态文本不丢是底线；折叠交互由 live 判据 4 验），
 *      opinion 容器限高 120px；
 *   ② ratingEnabled=false → 「未启用评分能力」占位；
 *   ③ result 空占位 {} → 「暂无评分」+ 引导文案。
 * 运行：npm run test:rating-ui（esbuild bundle → node --test）
 */
test.afterEach(() => {
  cleanup();
  __setRequestGet(null);
});

const THREAD = { id: 't1', agent_type: 'a1' } as unknown as Thread;

const RATING_PAYLOAD = {
  ratingEnabled: true,
  result: {
    report_type: '投价报告',
    stake_tier: '机构',
    headline: 78,
    quality_score: 76,
    credibility_score: 80,
    gate: 'PASS',
    dimensions: [
      { key: 'accuracy', name: '数据准确性', tier: 'A', normalized: 82, rationale: '章节数据与台账对账一致，个别章节引用来源待补' },
      { key: 'logic', name: '逻辑一致性', tier: 'B', normalized: 74, rationale: '推导链完整，但第 3 章与第 5 章口径存在轻微不一致' },
    ],
    suggestions: [{ dim: '逻辑一致性', score: 74, rationale: '统一第 3/5 章口径表述' }],
    opinion: '整体质量良好，建议优先处理跨章口径。',
  },
  events: [{ runId: 'r1', action: 'RATING_COMPLETED', createdAt: '2026-10-15 10:00:00' }],
};

test('① 有结果：维度/rationale/建议/opinion 全在场，opinion 限高 120px', async () => {
  __setRequestGet(async () => ({ data: RATING_PAYLOAD }));
  const { container } = render(<RatingCard thread={THREAD} />);
  await waitFor(() => assert.ok(screen.getByText('数据准确性')));
  // rationale 折叠态文本不丢（antd Paragraph jsdom 全文渲染；折叠交互 live 验）
  assert.ok(container.textContent?.includes('台账对账一致'), 'rationale 文本在场');
  assert.ok(screen.getByText('分维度得分'));
  assert.ok(screen.getByText('改进建议'));
  // 建议行（dim 与维度名同串，须按建议 rationale 断言防多匹配）
  assert.ok(container.textContent?.includes('统一第 3/5 章口径表述'), '建议行在场');
  // opinion 限高滚动容器（「一大堆字」根修之一）
  const opinion = screen.getByText('整体质量良好，建议优先处理跨章口径。') as HTMLElement;
  assert.equal(opinion.tagName, 'DIV');
  assert.equal(opinion.style.maxHeight, '120px');
  assert.equal(opinion.style.overflow, 'auto');
  // 评分事件计数条
  assert.ok(screen.getByText(/评分事件 1 条/));
});

test('② 未启用评分能力 → 占位说明', async () => {
  __setRequestGet(async () => ({ data: { ratingEnabled: false, result: {}, events: [] } }));
  const { container } = render(<RatingCard thread={THREAD} />);
  await waitFor(() => assert.ok(container.textContent?.includes('未启用评分能力')));
  assert.ok(container.textContent?.includes('管理端编排页勾选'));
});

test('③ 已启用无结果 → 暂无评分 + 引导', async () => {
  __setRequestGet(async () => ({ data: { ratingEnabled: true, result: {}, events: [] } }));
  const { container } = render(<RatingCard thread={THREAD} />);
  await waitFor(() => assert.ok(container.textContent?.includes('暂无评分')));
  assert.ok(container.textContent?.includes('评一下分'));
});
