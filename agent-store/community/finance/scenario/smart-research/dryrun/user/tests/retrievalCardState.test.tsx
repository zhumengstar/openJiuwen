import test from 'node:test';
import assert from 'node:assert/strict';
import { renderToStaticMarkup } from 'react-dom/server';
import React from 'react';
import RetrievalProcessCard from '@/components/writingKit/RetrievalProcessCard';
import type { Message } from '@/types';

/**
 * 取材卡（RetrievalProcessCard）头部状态回归测试（react-dom/server 静态渲染）。
 *
 * 锁 2026-10-12 报障（123 灰度截图）：卡头**已 ✓**，而计划里 3 个主题还是「待取材」、章节还在写。
 * 旧判据 `streaming || 有在飞行 ? 转圈 : ✓`：
 *   ① `streaming = !!msg.streaming` —— DB 回灌的消息没有该字段（undefined→false）⇒ 刷新后凭空打勾；
 *   ② 相位收口（章写完）≠ 取材完成 —— 缺料时照样 ✓。
 * 新判据按数据判：进行中→转圈；有主题没取到材→⚠；否则 ✓。
 *
 * 红绿锚：
 *   ① 4 主题只有 1 个取到材、相位已收口（streaming=false）→ ⚠「3 个主题未取到材」，**不得出现 ✓**（旧实现打勾，红）；
 *   ② 同上但消息**没有 streaming 字段**（刷新/DB 回灌形态）→ 仍 ⚠，不得 ✓（旧实现打勾，红）；
 *   ③ 全部主题取到材 + 相位收口 → ✓；
 *   ④ 有在飞检索行 → 转圈（anticon-loading），不得 ✓；
 *   ⑤ 无 plan（检索记录平铺）→ 有结果且收口 → ✓（存量行为不回归）。
 * 运行：npm run test:retrievalcard
 */
const PLAN = {
  t: 'plan',
  needs: [
    { sid: '3.1', need: '中国出行业务运营指标', kw: ['示例出行 全面尽职调查 GTV与订单量趋势'], src: 'any' },
    { sid: '3.2', need: '创新业务与自动驾驶进展', kw: ['示例出行 全面尽职调查 Robotaxi路测里程'], src: 'any' },
    { sid: '3.3', need: '国际化业务拓展现状', kw: ['示例出行 全面尽职调查 拉美市场份额'], src: 'any' },
    { sid: '3.4', need: '用户与司机生态分析', kw: ['示例出行 全面尽职调查 用户LTV与CAC'], src: 'any' },
  ],
};
/** 知识库检索命中 3.4（本轮实测：写手自己那次带 section_id 的检索） */
const KB_34 = { t: 'search', st: 'start', tool: 'search_kb', q: '示例出行 用户LTV CAC 司机流水', sid: '3.4', seq: 1 };
const KB_34_DONE = { t: 'search', st: 'done', tool: 'search_kb', q: '示例出行 用户LTV CAC 司机流水', sid: '3.4', n: 3, srcs: [{ title: 'x.json' }], ms: 832, seq: 2 };
/** 联网检索（无 sid —— web 工具 schema 无 section_id） */
const WEB_DONE = { t: 'search', st: 'done', tool: 'web_search', q: '示例出行 2026 GTV 订单量', n: 5, ms: 900, seq: 3 };
const WEB_INFLIGHT = { t: 'search', st: 'start', tool: 'web_search', q: '示例出行 拉美市场份额', seq: 4 };

const ndjson = (...evs: object[]) => evs.map((e) => JSON.stringify(e)).join('\n') + '\n';

function msgOf(content: string, extra: Partial<Message> = {}): Message {
  return { role: 'assistant', phase: 'retrieval_ch3', content, ts: 1, ...extra } as Message;
}

/** 卡头状态图标：✓=anticon-check-circle；转圈=anticon-loading；缺口=anticon-warning（body 行内无这三种图标）。 */
const hasCheck = (html: string) => html.includes('anticon-check-circle');
const hasWarning = (html: string) => html.includes('anticon-warning');
const hasLoading = (html: string) => html.includes('anticon-loading');

test('缺料_相位已收口_显缺口不显勾', () => {
  const html = renderToStaticMarkup(
    <RetrievalProcessCard embedded msg={msgOf(ndjson(PLAN, KB_34, KB_34_DONE, WEB_DONE), { streaming: false })} />,
  );
  assert.equal(hasCheck(html), false, '缺 3 个主题时不得打勾（报障复现点）');
  assert.equal(hasWarning(html), true);
  assert.match(html, /3 个主题未取到材/);
});

test('缺料_消息无streaming字段_DB回灌形态_仍显缺口', () => {
  // 刷新后 DB 消息没有 streaming 字段：旧判据 !!undefined=false → 直接打勾
  const html = renderToStaticMarkup(
    <RetrievalProcessCard embedded msg={msgOf(ndjson(PLAN, KB_34, KB_34_DONE, WEB_DONE))} />,
  );
  assert.equal(hasCheck(html), false, '刷新后取材卡不得凭空打勾');
  assert.match(html, /3 个主题未取到材/);
});

test('全部主题取到材_相位收口_打勾', () => {
  const all = [
    { t: 'search', st: 'done', tool: 'search_kb', q: 'a', sid: '3.1', n: 4, seq: 10 },
    { t: 'search', st: 'done', tool: 'search_kb', q: 'b', sid: '3.2', n: 5, seq: 11 },
    { t: 'search', st: 'done', tool: 'search_kb', q: 'c', sid: '3.3', n: 5, seq: 12 },
    KB_34_DONE,
  ];
  const html = renderToStaticMarkup(
    <RetrievalProcessCard embedded msg={msgOf(ndjson(PLAN, ...all), { streaming: false })} />,
  );
  assert.equal(hasCheck(html), true);
  assert.equal(hasWarning(html), false);
});

test('有在飞检索行_转圈不打勾', () => {
  const html = renderToStaticMarkup(
    <RetrievalProcessCard embedded msg={msgOf(ndjson(PLAN, KB_34, KB_34_DONE, WEB_INFLIGHT), { streaming: true })} />,
  );
  assert.equal(hasLoading(html), true);
  assert.equal(hasCheck(html), false);
});

test('无plan检索记录平铺_有结果且收口_打勾_存量行为不回归', () => {
  const html = renderToStaticMarkup(
    <RetrievalProcessCard embedded msg={msgOf(ndjson(WEB_DONE), { streaming: false })} />,
  );
  assert.equal(hasCheck(html), true);
  assert.match(html, /检索记录/);
});
