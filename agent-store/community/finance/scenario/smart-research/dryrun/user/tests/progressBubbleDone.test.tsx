import test from 'node:test';
import assert from 'node:assert/strict';
import { renderToStaticMarkup } from 'react-dom/server';
import React from 'react';
import WritingProgressBubble from '@/components/writingKit/WritingProgressBubble';
import type { Message } from '@/types';

/**
 * 章级进展气泡完成态回归测试（react-dom/server 静态渲染，node --test 版）。
 *
 * 用 renderToStaticMarkup 而非 jsdom + @testing-library：本仓 devDeps 里 jsdom/@testing-library
 * 未随 node_modules 落地（构建机上只有 react/react-dom），静态渲染同样能锁"图标/文案口径"，
 * 且零新增依赖即可在任意环境跑。
 *
 * 锁 2026-10-12 报障：123 灰度 demo_tenant_007「发起写作的瞬间、还在检索的时候，章节气泡就打勾了，
 * 过一会才转圈」——截图实证 ch5 气泡**标题「撰写中」+ 图标绿勾**：图标走本组件 isDone（旧实现含
 * `streaming===false`），标题走框架 progressTitle（不看 streaming）⇒ 两处打架。`streaming=false`
 * 会被与写作全程交错的旁路相位（thinking 思考流 / result 回执）在写作中途置假
 * （根因与修法见 streamPhaseRules.ts 头注）。
 *
 * 红绿锚：
 *   ① progress_chN 且 streaming=false、但无任何正向完成信号 → **不得出现绿勾**（旧实现会打勾，红）；
 *   ② 正向信号三选一（done 事件 / 末行「已完成 N 字」/ allDone）→ 打勾；
 *   ③ 通用 progress 气泡（承载 narration 人话/"回复"）保留「轮次结束即完成」语义 → 打勾；
 *   ④ stale（待重写）→ 不打勾、不显示"正在写"。
 * 运行：npm run test:progressbubble
 */
function msgOf(o: Partial<Message>): Message {
  return { role: 'assistant', content: '', ts: 1, ...o } as Message;
}

/** antd 图标静态渲染为 class="anticon anticon-xxx"，用它判图标口径。 */
const hasCheck = (html: string) => html.includes('anticon-check-circle');
const hasLoading = (html: string) => html.includes('anticon-loading');
/** 折叠头（标题+右侧状态图标）——步骤行里的 ✓ 是"该步骤已完成"的正常语义，不参与头判据。 */
const headerOf = (html: string) => html.split('ant-collapse-content')[0];
/** 最后一步"进行中"= antd Badge status=processing 小圆点。 */
const hasProcessingStep = (html: string) => html.includes('ant-badge-status-processing');

/** 章进展气泡实测形态：检索→撰写两行，标题由框架传入。 */
const CHAPTER_MSG = msgOf({
  phase: 'progress_ch5',
  content: '\n正在检索数据\n正在撰写内容',
  streaming: false, // ← 报障时的关键：被旁路相位误置为"非流式"
});

test('章气泡_非流式但无正向完成信号_不打勾', () => {
  const html = renderToStaticMarkup(
    <WritingProgressBubble msg={CHAPTER_MSG} title="ch5 综合信用风险分析 撰写中" latest />,
  );
  assert.equal(hasCheck(headerOf(html)), false, '写作中途头部不得出现绿勾（报障复现点）');
  assert.match(headerOf(html), /撰写中/);
  assert.equal(hasLoading(headerOf(html)), true, '头部应显示"进行中"图标');
  assert.equal(hasProcessingStep(html), true, '末行步骤应是"进行中"小圆点（标题/图标同口径）');
});

test('章气泡_done事件_打勾', () => {
  const html = renderToStaticMarkup(
    <WritingProgressBubble
      msg={msgOf({ phase: 'progress_ch5', content: '\n正在检索数据\n正在撰写内容', phase_event: 'done', streaming: false })}
      title="ch5 综合信用风险分析 ✓ 已完成"
    />,
  );
  assert.equal(hasCheck(html), true);
});

test('章气泡_末行已完成N字_打勾', () => {
  const html = renderToStaticMarkup(
    <WritingProgressBubble
      msg={msgOf({ phase: 'progress_ch5', content: '\n正在撰写内容\n已完成 3373 字', streaming: true })}
      title="ch5 综合信用风险分析 撰写中"
    />,
  );
  assert.equal(hasCheck(html), true, '章完成行是正向信号（刷新后 phase_event 不落库的兜底）');
});

test('章气泡_全章完成allDone_打勾', () => {
  const html = renderToStaticMarkup(
    <WritingProgressBubble msg={CHAPTER_MSG} title="ch5 综合信用风险分析 撰写中" allDone />,
  );
  assert.equal(hasCheck(html), true);
});

test('通用progress气泡_轮次结束即完成_原语义保留', () => {
  const html = renderToStaticMarkup(
    <WritingProgressBubble
      msg={msgOf({ phase: 'progress', content: '\n检索数据…\n写作中…\n组装报告…', streaming: false })}
      title="回复"
    />,
  );
  assert.equal(hasCheck(html), true, '通用气泡没有自己的 done 信号，轮次结束即完成');
});

test('待重写stale_不打勾不转圈_与rail灰态同口径', () => {
  const html = renderToStaticMarkup(
    <WritingProgressBubble
      msg={msgOf({ phase: 'progress_ch5', content: '\n正在撰写内容\n已完成 3373 字', streaming: false, stale: true })}
      title="ch5 综合信用风险分析 待重写"
    />,
  );
  assert.equal(hasCheck(html), false, '待重写章整卡不得显示绿✓（含步骤行）');
  assert.equal(hasLoading(headerOf(html)), false, '待重写也不该显示"正在写"');
  assert.equal(hasProcessingStep(html), false, '待重写不该有"进行中"小圆点');
  assert.match(headerOf(html), /待重写/);
});
