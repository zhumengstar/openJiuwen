import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, cleanup, fireEvent } from '@testing-library/react';
import Markdown from '@/components/Markdown';

/**
 * 长表格逐行折叠（2026-10-16 用户实测：优化清单 6 列表长文本把每行撑高）。
 *
 * 双层阈值：表级闸（>8 行 或 >600 字才折）+ 行级闸（单行 >120 字才折）——
 * 对应用户口径「内容不是很多的表格可以不折叠」。仅 chat variant 生效，
 * report variant（报告正文 / CitationMarkdown 溯源正文）零改动。
 *
 * 2026-10-26：裁切范围从「只首列」改为「每格」——首列是短的「项」列，只裁它等于没裁
 * （长文本都在「问题·建议」「怎么处理」列，行高从没真正降下来）；展开控件仍只挂首列。
 * 裁切容器标 .md-clamp，但裁切**只在卡片态**施加（index.css 的 @container 内）：
 * 表格态列宽够，窄列（F-id）一旦裁掉连值都读不到。
 *
 * 运行：npm run test:md-fold
 */
test.afterEach(cleanup);

const LONG_CELL = '数字精修：回复"一键修正 第n项"由我查权威源，高置信即定点替换（修正值须为数值形态；跨章主体不同只改指认章——按章给值绝不误伤另一章正确值），查不到我再与你确认。';

/** 长表：9 数据行 + 1 表头行（超表级闸），单元格文本超行级闸。 */
function longTable(rows = 9, tail = ''): string {
  const head = '| 项 | 级 | 类型 | F-id | 问题·建议 | 怎么处理 |\n|---|---|---|---|---|---|';
  const body = Array.from({ length: rows }, (_, i) =>
    `| 第${i + 1}项 | WARNING | 数字精修 | F-${i} | 跨章数字矛盾：营业收入（2024）第1章「26.5亿元」 vs 第2章「28.1亿元」 | ${LONG_CELL}${tail} |`
  ).join('\n');
  return `${head}\n${body}`;
}

/** 短表：2 行 + 短单元格（不触任何闸）。 */
const SHORT_TABLE = '| 维度 | 得分 | 依据 |\n|---|---|---|\n| 数据准确性 | 82 | 台账对账一致 |\n| 逻辑一致性 | 74 | 推导链完整 |';

/** 折叠态裁切容器（.md-clamp）：卡片态由 index.css 施加「2 行 + 省略号」，表格态不裁。 */
const clampDivs = (c: HTMLElement) =>
  Array.from(c.querySelectorAll('td div')).filter(
    (d) => (d as HTMLElement).classList.contains('md-clamp'));

test('① 长表：每个数据行默认折叠出「▸ 展开」+ 每格 clamp 容器', () => {
  const { container, getAllByText } = render(<Markdown content={longTable()} />);
  assert.equal(getAllByText('▸ 展开').length, 9, '9 个数据行各一个展开控件（仍只挂首列）');
  // 2026-10-26：裁切从「只首列」改为「每格」——首列是短的「项」列，只裁它等于没裁，
  // 长文本都在「问题·建议」「怎么处理」列。9 行 × 6 列 = 54。
  assert.equal(clampDivs(container).length, 54, '每格一个裁切容器 .md-clamp（卡片态由 CSS 施加 2 行截断）');
  // 2026-10-26：整行可点**只在卡片态**成立（表格态不裁、点了没有变化）⇒ 行光标交给
  // index.css 的 .md-foldable 按「是否卡片态」给 default / pointer，行内不再写死 cursor。
  const foldable = Array.from(container.querySelectorAll('tr.md-foldable'));
  assert.equal(foldable.length, 9, '9 个折叠行带 .md-foldable（CSS 靠它切光标）');
  for (const tr of foldable) {
    assert.equal((tr as HTMLElement).style.cursor, '', '折叠行不写行内光标（由 CSS 按卡片态给）');
  }
});

test('② 表头行恒不折（无展开控件）', () => {
  const { container } = render(<Markdown content={longTable()} />);
  const ths = Array.from(container.querySelectorAll('th'));
  assert.equal(ths.length, 6, '六列表头在场');
  for (const th of ths) assert.ok(!th.textContent?.includes('展开'), '表头单元格无展开控件：' + th.textContent);
});

test('③ 点行展开 → 「▾ 收起」且裁切解除；再点收回', () => {
  const { container, getAllByText } = render(<Markdown content={longTable()} />);
  fireEvent.click(getAllByText('▸ 展开')[0]);
  assert.equal(getAllByText('▾ 收起').length, 1, '该行切换为收起态');
  assert.equal(clampDivs(container).length, 48, '展开行 6 格解除裁切容器（54-6）');
  fireEvent.click(getAllByText('▾ 收起')[0]);
  assert.equal(getAllByText('▸ 展开').length, 9, '再点收回折叠态');
  assert.equal(clampDivs(container).length, 54, '收回后 6 格重新挂裁切容器');
});

test('④ 短表不折（表级闸：内容不多的表原样）', () => {
  const { queryByText, container } = render(<Markdown content={SHORT_TABLE} />);
  assert.equal(queryByText('▸ 展开'), null, '短表不出展开控件');
  assert.equal(clampDivs(container).length, 0, '短表无裁切容器');
});

test('⑤ report variant 不受影响（报告正文/溯源正文零改动）', () => {
  const { queryByText, container } = render(<Markdown content={longTable()} variant="report" />);
  assert.equal(queryByText('▸ 展开'), null, 'report 表行原样 <tr>');
  assert.equal(clampDivs(container).length, 0, 'report 无裁切容器');
  assert.ok(container.textContent?.includes('第9项'), 'report 表内容照常渲染');
});

test('⑥ 点行内链接不触发展开（防误触）', () => {
  const { container, getAllByText } = render(
    <Markdown content={longTable(9, ' 详见 [公告](http://example.com/a)')} />);
  const link = container.querySelector('a') as HTMLElement;
  assert.ok(link, '行内链接在场');
  fireEvent.click(link);
  assert.equal(getAllByText('▸ 展开').length, 9, '点链接不切展开态');
});
