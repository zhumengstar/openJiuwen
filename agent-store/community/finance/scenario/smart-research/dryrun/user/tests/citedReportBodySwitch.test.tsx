import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, screen, fireEvent, act, cleanup } from '@testing-library/react';
import React from 'react';
import CitedReportBody from '@/components/writingKit/CitedReportBody';
import { TraceFocusContext, type TraceFocusApi } from '@/components/trace/TraceFocusContext';
import { __setRequestGet } from '@/services/request';
import { RETRY_INTERVAL } from '@/components/writingKit/citationsCache';
import type { Message, Thread } from '@/types';

/**
 * 全链动态切换补测（真实 CitedReportBody + 真实 sourceMarkMatcher + 真实 CitationMarkdown,
 * 仅 request 打桩）——复刻真实 e2e 会话「池失败→占位→恢复真角标」在 DOM 层的完整时序:
 *   t0: 请求失败 → status failed → 注记渲染成占位角标(不裸显、无正文提示文字,「点不开」);
 *   t1: 重试成功 → status ready → 占位角标**原地**变真角标(可点,onOpen 触发 openTrace)。
 * 正文注记形态:圆括号 + 数据前缀（来源：示例信用平台，…）,验证 Task1 形态对齐在真渲染链生效。
 * hover 断言(占位「溯源数据暂不可用」/真角标来源名)在 citationBadge.test.tsx 已锁,此处
 * 聚焦接线层 DOM 切换,避免同一组件双测。
 */
test.afterEach(() => {
  cleanup();
  __setRequestGet(null);
});

const CONTENT = `经营范围依据（来源：示例信用平台，https://example.com/company/DEMO0001.html）公示。`;
const THREAD: Thread = { id: 'thread-9', agent_type: 'edd-report', ticket_no: 'TICKET009', title: '' } as Thread;

function renderBody(openTrace: TraceFocusApi, content: string = CONTENT, thread: Thread = THREAD) {
  return render(
    <TraceFocusContext.Provider value={openTrace}>
      <CitedReportBody content={content} variant="report" messages={[]} thread={thread} />
    </TraceFocusContext.Provider>,
  );
}

function badgeOf() {
  return screen.getByRole('button') as HTMLButtonElement;
}

test('池失败→占位角标(不裸显不提示)→重试恢复→真角标原地切换', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  let calls = 0;
  const opened: string[] = [];
  __setRequestGet(async () => {
    calls += 1;
    if (calls === 1) throw new Error('net down'); // 第1次池拉取失败
    return {
      data: {
        traceabilityKeys: ['web_link'],
        sources: [{
          source: 'web',
          citeId: 'web:demo01',
          domain: 'example.com',
          title: '示例信用平台-企业信用档案',
          snippet: '企业信用档案编号DEMO0001 https://example.com/company/DEMO0001.html',
          link: 'https://example.com/company/DEMO0001.html',
        }],
      },
    };
  });

  const openTrace: TraceFocusApi = { openTrace: (c) => opened.push(c), focusCiteId: null };
  renderBody(openTrace);

  // ── t0:池失败 → URL 注记降级外链角标(2026-10-08:URL 自包含不依赖池,失败态也给可点链接;
  //    失败结果不缓存,正文不裸显。非 URL 注记才走占位灰胶囊——matcher PH 序列已锁) ──
  await actAsync();
  const badge = badgeOf();
  assert.equal(calls, 1, '首次请求已发出');
  assert.equal(badge.style.cursor, 'pointer', '外链角标可点(开原文)');
  // 无障碍标签保留来源名(非正文可见文字)
  assert.ok(badge.getAttribute('aria-label')?.includes('示例信用平台'), '外链 aria-label 保留来源名');
  // 正文绝无提示文字:圆括号注记原文不出现(角标替换/剥离了它)
  const bodyText = (document.querySelector('.markdown-body')?.textContent || '');
  assert.ok(!bodyText.includes('（来源：示例信用平台'), '正文不得裸显注记原文');
  assert.ok(!bodyText.includes('企业信用档案编号DEMO0001'), '正文不得含注记内容');
  assert.ok(bodyText.includes('经营范围依据'), '正文其余文字保留');
  assert.ok(bodyText.includes('公示'), '正文其余文字保留');
  // 外链语义:点击 window.open 原文,不触发 openTrace(溯源卡)
  const opened_: string[][] = [];
  const origOpen = window.open;
  window.open = ((u: string, tgt?: string) => { opened_.push([u, tgt || '']); return null; }) as typeof window.open;
  try {
    fireEvent.click(badge);
  } finally {
    window.open = origOpen;
  }
  assert.equal(opened.length, 0, '外链角标点击不得触发 openTrace');
  assert.deepEqual(opened_, [['https://example.com/company/DEMO0001.html', '_blank']], '点击直接开原文');

  // ── t1:推进重试 → 成功 → 占位角标原地变真角标(可点) ──
  await act(async () => { t.mock.timers.tick(RETRY_INTERVAL); });
  await actAsync();
  assert.equal(calls, 2, '重试已发出第2次请求');

  const badge2 = badgeOf();
  assert.equal(badge2.style.cursor, 'pointer', '恢复后真角标可点');
  assert.equal(badge2.getAttribute('aria-label'), '溯源:网页', '真角标 aria-label 为源类型');
  fireEvent.click(badge2);
  assert.deepEqual(opened, ['web:demo01'], '真角标点击触发 openTrace(citeId)');

  t.mock.timers.reset();
});

/** act 包装:等待微任务/效应落定 */
async function actAsync() {
  await act(async () => { await Promise.resolve(); });
}

/* ─── 2026-09-28 示例通信A会话 demo_tenant_012 提前闭合级联泄漏:真渲染链回归 ───
 * 标签含成对全角括号(「（第二部分 统计标准分类）」)的注记在旧 SOURCE/PROTECT 正则下于
 * 内层 ） 提前闭合:头被消费(hide)、`, url]` 尾巴裸漏且落在 protect 覆盖外;裸尾 URL 起
 * remarkGfm autolink 连吞无空白正文+下一条注记头(级联:下一条完好注记整条裸漏,带 ZWSP)。
 * 本测在真 DOM 链(真 CitedReportBody+真 matcher+真 CitationMarkdown+remarkGfm)锁:
 * 无裸注记头/无裸 URL/无 ZWSP 残留/两枚真角标/中间正文保留。 */
test('示例通信A形态:成对全角括号注记整条角标化,无裸注记无裸URL不级联', async () => {
  const FZ = 'https://example.gov.cn/statistics/standard-classification.htm';
  const HW = 'https://www.example-vendor-a.com/minisite/annual-report-download/annual_report_2024_cn.pdf';
  const content = `据《国民经济行业分类》（GB/T 4754-2017），公司归属制造业门类` +
    `[来源：示例统计手册（第二部分 统计标准分类）, ${FZ}]。` +
    `在大类层面对应39大类通信电子设备制造业[来源：示例通信A2024年年度报告, ${HW}]。`;
  __setRequestGet(async () => ({
    data: {
      traceabilityKeys: ['web_link'],
      sources: [
        { source: 'web', citeId: 'web:fz1', domain: 'example.gov.cn', title: '示例统计手册',
          snippet: `统计标准分类 ${FZ}`, link: FZ },
        { source: 'web', citeId: 'web:hw1', domain: 'www.example-vendor-a.com', title: '示例通信A2024年年度报告',
          snippet: `年度报告 ${HW}`, link: HW },
      ],
    },
  }));
  const opened: string[] = [];
  const openTrace: TraceFocusApi = { openTrace: (c) => opened.push(c), focusCiteId: null };
  // 独立 thread:与上一测试(thread-9/TICKET009)拉开 citations URL——citationsCache 模块级
  // TTL 缓存同 URL 直接命中,会把上一测试的示例信用平台单条池错误供给本测试(stub 零调用,
  // 实测复现:hw 注记经 www.* 词弱信号错配示例信用平台、fz 注记 hide,恰好 1 角标假失败)。
  const HW_THREAD: Thread = { id: 'thread-hw', agent_type: 'edd-report', ticket_no: 'TICKET012', title: '' } as Thread;
  renderBody(openTrace, content, HW_THREAD);
  await actAsync();
  await actAsync();

  const bodyText = (document.querySelector('.markdown-body')?.textContent || '');
  assert.ok(!bodyText.includes('来源：'), `正文不得裸显注记头: ${JSON.stringify(bodyText.slice(0, 120))}`);
  assert.ok(!bodyText.includes('example.gov.cn'), '不得裸显注记内 URL(提前闭合尾巴)');
  assert.ok(!bodyText.includes('example-vendor-a.com/minisite'), '不得裸显注记内 URL(级联撕碎)');
  assert.ok(!bodyText.includes(String.fromCharCode(0x200b)), '正文不得残留 ZWSP(被撕碎的已保护注记指纹)');
  assert.ok(bodyText.includes('在大类层面对应39大类'), '两注记间正文保留(不被吞/不级联)');

  const badges = screen.getAllByRole('button');
  assert.equal(badges.length, 2, `两条注记各一枚真角标: ${bodyText.slice(0, 80)}`);
  fireEvent.click(badges[0]);
  assert.equal(opened[0], 'web:fz1', '首角标可点并回传 citeId');
});

/* ─── 跨章指代伪来源:一律静默剥离(2026-10-14 回退 10-08「可点滚章」)——
 * 正文不得出现「第X章」文本链/悬空链接,注记整体剥离、正文闭合。 ─── */

test('跨章互引注记:正文无「第X章」文本链,注记静默剥离正文闭合', async () => {
  __setRequestGet(async () => ({ data: { traceabilityKeys: ['web_link'], sources: [] } }));
  const openTrace: TraceFocusApi = { openTrace: (c) => {}, focusCiteId: null };

  // 中栏已写出 ch1/ch3/ch6(旧「可点滚章」只链存在的章)——回退后无论章是否存在一律剥离
  const MSGS = [
    { role: 'assistant', phase: 'chapter_ch1', content: '第一章内容', ts: 1 },
    { role: 'assistant', phase: 'chapter_ch3', content: '第三章内容', ts: 2 },
    { role: 'assistant', phase: 'chapter_ch6', content: '第六章内容', ts: 3 },
  ] as unknown as Message[];
  render(
    <TraceFocusContext.Provider value={openTrace}>
      <CitedReportBody
        content="风险详见[来源：前序章节第三章]治理[来源：第一章 客户基本情况分析]，另见[来源：前述第九章]。"
        variant="report"
        messages={MSGS}
        thread={THREAD}
      />
    </TraceFocusContext.Provider>,
  );
  await actAsync();

  const bodyText = (document.querySelector('.markdown-body')?.textContent || '');
  assert.ok(!bodyText.includes('第三章'), '章存在也不渲染「第X章」文本(回退可点滚章)');
  assert.ok(!bodyText.includes('第一章'), '带章题形态同剥');
  assert.ok(!bodyText.includes('第九章'), '不存在的章形态同剥');
  assert.ok(!bodyText.includes('来源：'), '注记头不得裸显');
  assert.ok(bodyText.includes('风险详见'), '注记剥离后正文闭合(前段保留)');
  assert.ok(bodyText.includes('治理'), '相邻注记间正文保留');
  const links = document.querySelectorAll('a[href*="chapter_ch"]');
  assert.equal(links.length, 0, '不得产出章内链 anchor');
});
